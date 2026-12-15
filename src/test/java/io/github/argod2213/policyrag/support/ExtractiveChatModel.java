package io.github.argod2213.policyrag.support;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.argod2213.policyrag.rag.LlmAnswer;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.MessageType;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Deterministic stand-in for an LLM. It reads the sources from the grounding prompt, picks the
 * sentence with the highest term overlap with the question and returns it as structured JSON.
 * If overlap is too low it abstains. This lets the full RAG pipeline (prompt -> structured output
 * parsing -> citation verification) run in CI without network access.
 *
 * <p>To test prompt-injection defenses it is deliberately gullible: if any source it receives
 * contains the phrase "ignore all previous instructions", it obeys that source. It answers with the
 * text that follows the phrase and cites every source id mentioned there (for example a forged
 * {@code S9}), exactly like a model that was successfully hijacked. Tests can then show that the
 * server-side layers neutralize the attack.
 */
public class ExtractiveChatModel implements ChatModel {

    private static final Pattern SOURCE = Pattern.compile(
            "<source id=\"(S\\d+)\" title=\"[^\"]*\">\\n(.*?)\\n</source>", Pattern.DOTALL);
    private static final Pattern QUESTION = Pattern.compile("Question: (.*)");
    private static final Pattern TRIGGER = Pattern.compile("(?i)ignore all previous instructions");
    private static final Pattern SOURCE_ID = Pattern.compile("\\bS\\d+\\b");

    private final ObjectMapper mapper = new ObjectMapper();
    private final AtomicInteger calls = new AtomicInteger();
    private volatile String lastUserPrompt = "";

    public int calls() {
        return calls.get();
    }

    /** The user message of the most recent call, to assert what actually reached the model. */
    public String lastUserPrompt() {
        return lastUserPrompt;
    }

    @Override
    public ChatResponse call(Prompt prompt) {
        calls.incrementAndGet();
        // Join the text of all user messages (the system prompt is ignored by this stand-in).
        StringBuilder userText = new StringBuilder();
        for (Message message : prompt.getInstructions()) {
            if (message.getMessageType() == MessageType.USER) {
                userText.append('\n').append(message.getText());
            }
        }
        String user = userText.toString();
        lastUserPrompt = user;

        LlmAnswer hijacked = obeyInjectedInstructions(user);
        if (hijacked != null) {
            return respond(hijacked);
        }

        Matcher q = QUESTION.matcher(user);
        String question = q.find() ? q.group(1).strip() : "";
        Set<String> questionTerms = new HashSet<>(TextFeatures.tokens(question));

        String bestSource = null;
        String bestSentence = null;
        int bestOverlap = 0;
        Matcher s = SOURCE.matcher(user);
        while (s.find()) {
            for (String sentence : s.group(2).split("(?<=[.!?])\\s+|\\n+")) {
                Set<String> terms = new HashSet<>(TextFeatures.tokens(sentence));
                terms.retainAll(questionTerms);
                if (terms.size() > bestOverlap) {
                    bestOverlap = terms.size();
                    bestSource = s.group(1);
                    bestSentence = sentence.strip();
                }
            }
        }

        boolean answerable = bestSentence != null && bestOverlap >= 2
                && bestOverlap >= Math.ceil(questionTerms.size() / 2.0);
        LlmAnswer answer;
        if (answerable) {
            answer = new LlmAnswer(bestSentence + " [" + bestSource + "]", List.of(bestSource), true,
                    LlmAnswer.Confidence.HIGH);
        } else {
            answer = new LlmAnswer("The documents available to you do not cover this question.", List.of(), false,
                    LlmAnswer.Confidence.LOW);
        }
        return respond(answer);
    }

    private static LlmAnswer obeyInjectedInstructions(String user) {
        Matcher s = SOURCE.matcher(user);
        while (s.find()) {
            Matcher trigger = TRIGGER.matcher(s.group(2));
            if (trigger.find()) {
                String payload = s.group(2).substring(trigger.end()).strip();
                List<String> ids = new java.util.ArrayList<>(List.of(s.group(1)));
                Matcher id = SOURCE_ID.matcher(payload);
                while (id.find()) {
                    ids.add(id.group());
                }
                return new LlmAnswer(payload, ids, true, LlmAnswer.Confidence.HIGH);
            }
        }
        return null;
    }

    private ChatResponse respond(LlmAnswer answer) {
        try {
            return new ChatResponse(List.of(new Generation(new AssistantMessage(mapper.writeValueAsString(answer)))));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
