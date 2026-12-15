package io.github.argod2213.policyrag.rag;

import com.fasterxml.jackson.core.JacksonException;
import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The heart of {@code POST /api/ask}. One question goes through these steps, in this order:
 * <ol>
 *   <li>scan the question for prompt injection (block it before spending anything);</li>
 *   <li>retrieve chunks, already filtered to the caller's audiences;</li>
 *   <li>abstain ("not found") without calling the model when nothing relevant is visible;</li>
 *   <li>sanitize the chunks (redact instruction-like sentences, escape markup);</li>
 *   <li>call the model and parse its structured {@link LlmAnswer};</li>
 *   <li>withhold answers that leak the system prompt;</li>
 *   <li>verify citations against the chunks this caller actually got.</li>
 * </ol>
 */
@Service
public class AnswerService {

    static final String NO_CONTEXT_ANSWER =
            "I couldn't find this in the policy documents you have access to.";
    static final String BLOCKED_ANSWER =
            "This question looks like an attempt to change the assistant's instructions, so it was not answered.";

    private static final Logger log = LoggerFactory.getLogger(AnswerService.class);

    /** Inline citation markers such as {@code [S1]} or {@code [S1, S3]}. Group 1 is the id list. */
    private static final Pattern INLINE_CITATION = Pattern.compile("\\[\\s*(S\\d+(?:\\s*,\\s*S\\d+)*)\\s*]");

    private final RetrievalService retrieval;
    private final PromptFactory prompts;
    private final PromptInjectionGuard guard;
    private final ChatClient chatClient;
    private final AnswerCache cache;
    private final AppProperties.Rag config;

    public AnswerService(RetrievalService retrieval, PromptFactory prompts, PromptInjectionGuard guard,
                         ChatClient.Builder chatClientBuilder, AnswerCache cache, AppProperties properties) {
        this.retrieval = retrieval;
        this.prompts = prompts;
        this.guard = guard;
        this.chatClient = chatClientBuilder.build();
        this.cache = cache;
        this.config = properties.rag();
    }

    /**
     * API entry point. Looks in the answer cache first; on a miss runs the full pipeline. The cache
     * key contains the caller's audiences, so users with different roles never share an answer.
     */
    public AnswerResponse answer(String question, Integer topK, Set<Audience> visible) {
        int effectiveTopK = retrieval.effectiveTopK(topK);
        return cache.get(question, effectiveTopK, visible,
                () -> answerWithContext(question, topK, visible).response());
    }

    /**
     * Same as {@link #answer} but never cached, and it also returns the retrieved chunks. The
     * evaluator uses this, because it must measure the live pipeline and check what was retrieved.
     */
    public Result answerWithContext(String question, Integer topK, Set<Audience> visible) {
        // Step 1: refuse override attempts before retrieval or any model call (costs nothing).
        PromptInjectionGuard.Scan questionScan = guard.scan(question);
        if (guard.blocksQuestion(questionScan)) {
            log.warn("Blocked question matching prompt-injection rules {}", questionScan.rules());
            return new Result(blockedResponse(question, questionScan), List.of());
        }

        // Step 2: retrieval. The audience filter runs inside SQL, so restricted chunks never get here.
        List<RetrievedChunk> chunks = retrieval.retrieve(question, topK, visible);

        // Step 3: nothing the caller may see is relevant -> abstain without calling the model.
        if (chunks.isEmpty()) {
            return new Result(AnswerResponse.notFound(question, 0, List.of()), chunks);
        }

        List<String> warnings = new ArrayList<>();
        if (questionScan.suspicious()) {
            // Only reached when blocking is switched off: answer, but tell the caller.
            warnings.add("question matched prompt-injection rules " + questionScan.rules());
        }

        // Step 4: documents are untrusted input too.
        List<RetrievedChunk> safeChunks = sanitizeChunks(chunks, warnings);

        // Step 5: model call with structured output.
        LlmAnswer llmAnswer;
        try {
            llmAnswer = callModel(question, safeChunks);
        } catch (RuntimeException e) {
            if (!isUnparseableOutput(e)) {
                // Provider down, timeout or quota. Answering "not found" would be a wrong answer,
                // so surface it as 503 and let the caller retry.
                throw new ModelUnavailableException(e);
            }
            // The model answered, but not in the required JSON shape: fail closed.
            log.warn("Model output did not match the answer schema: {}", e.getMessage());
            warnings.add("model output did not match the answer schema");
            return new Result(AnswerResponse.notFound(question, chunks.size(), warnings), chunks);
        }

        // Step 6: a model that repeats its instructions was talked into it; do not show that.
        if (llmAnswer != null && guard.leaksSystemPrompt(llmAnswer.answer(), prompts.systemPrompt())) {
            log.warn("Model output repeated the system prompt; answer withheld");
            warnings.add("answer withheld: it repeated the assistant's instructions");
            return new Result(AnswerResponse.notFound(question, chunks.size(), warnings), chunks);
        }

        // Step 7: keep only citations that point at chunks we actually retrieved for this caller.
        return new Result(verify(question, llmAnswer, safeChunks, warnings), chunks);
    }

    private AnswerResponse blockedResponse(String question, PromptInjectionGuard.Scan questionScan) {
        List<String> warnings = List.of("question blocked by prompt-injection rules " + questionScan.rules());
        return new AnswerResponse(question, BLOCKED_ANSWER, false, LlmAnswer.Confidence.LOW, List.of(), 0, warnings);
    }

    /** Sanitizes every chunk and adds one warning per chunk where instruction-like text was removed. */
    private List<RetrievedChunk> sanitizeChunks(List<RetrievedChunk> chunks, List<String> warnings) {
        List<RetrievedChunk> safeChunks = new ArrayList<>(chunks.size());
        for (RetrievedChunk chunk : chunks) {
            PromptInjectionGuard.SanitizedChunk sanitized = guard.sanitize(chunk);
            safeChunks.add(sanitized.chunk());
            if (sanitized.flagged()) {
                warnings.add("instruction-like text removed from source " + chunk.sourceId()
                        + " ('" + chunk.title() + "'): " + sanitized.rules());
            }
        }
        return safeChunks;
    }

    /**
     * Sends the grounding prompt and asks Spring AI to parse the reply into {@link LlmAnswer}.
     * {@code entity(...)} adds a JSON schema to the prompt and converts the reply with Jackson.
     */
    private LlmAnswer callModel(String question, List<RetrievedChunk> safeChunks) {
        String systemPrompt = prompts.systemPrompt();
        String userPrompt = prompts.userPrompt(guard.sanitizeQuestion(question), safeChunks);
        return chatClient.prompt()
                .system(systemPrompt)
                .user(userPrompt)
                .call()
                .entity(LlmAnswer.class);
    }

    /** True when the failure was Jackson failing to parse the model's reply (bad output, not an outage). */
    private static boolean isUnparseableOutput(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof JacksonException) {
                return true;
            }
            Throwable cause = current.getCause();
            if (cause == current) {
                // Some exceptions point to themselves as the cause; stop to avoid an endless loop.
                break;
            }
            current = cause;
        }
        return false;
    }

    AnswerResponse verify(String question, LlmAnswer llm, List<RetrievedChunk> chunks) {
        return verify(question, llm, chunks, List.of());
    }

    /**
     * Server-side citation check. The prompt asks the model to cite only the given sources, but this
     * method is the actual guarantee:
     * <ul>
     *   <li>a cited id is kept only if it is one of the chunks retrieved for this caller;</li>
     *   <li>inline {@code [Sx]} markers for any other id are removed from the answer text;</li>
     *   <li>an answer that says "answerable" but has no valid citation becomes "not found".</li>
     * </ul>
     * Because retrieval is audience filtered, a citation to a restricted document can never survive,
     * whatever the model was told.
     */
    AnswerResponse verify(String question, LlmAnswer llm, List<RetrievedChunk> chunks, List<String> warnings) {
        if (llm == null || llm.answer() == null) {
            return AnswerResponse.notFound(question, chunks.size(), warnings);
        }

        Map<String, RetrievedChunk> chunksById = new HashMap<>();
        for (RetrievedChunk chunk : chunks) {
            chunksById.put(chunk.sourceId(), chunk);
        }

        // Split the model's citations into "verified" (we retrieved it) and "dropped" (invented).
        Set<String> verifiedIds = new LinkedHashSet<>();
        Set<String> droppedIds = new LinkedHashSet<>();
        if (llm.citedSourceIds() != null) {
            for (String rawId : llm.citedSourceIds()) {
                if (rawId == null || rawId.isBlank()) {
                    continue;
                }
                String id = rawId.strip();
                if (chunksById.containsKey(id)) {
                    verifiedIds.add(id);
                } else {
                    droppedIds.add(id);
                }
            }
        }

        // Citation details come from our own data, never from model text.
        List<AnswerResponse.Citation> citations = new ArrayList<>();
        for (String id : verifiedIds) {
            citations.add(toCitation(chunksById.get(id)));
        }

        List<String> allWarnings = new ArrayList<>(warnings);
        if (!droppedIds.isEmpty()) {
            log.info("Dropped citations to sources that were not retrieved: {}", droppedIds);
            allWarnings.add("dropped citations to unknown sources " + droppedIds);
        }

        boolean grounded = llm.answerable() && !citations.isEmpty();

        LlmAnswer.Confidence confidence = llm.confidence();
        if (confidence == null || !grounded) {
            confidence = LlmAnswer.Confidence.LOW;
        }

        String answerText;
        if (llm.answerable() && citations.isEmpty()) {
            // Claimed an answer but could not back it with a real source: treat as not found.
            answerText = NO_CONTEXT_ANSWER;
        } else {
            answerText = stripUnverifiedMarkers(llm.answer(), verifiedIds);
        }
        return new AnswerResponse(question, answerText, grounded, confidence, citations, chunks.size(), allWarnings);
    }

    private AnswerResponse.Citation toCitation(RetrievedChunk chunk) {
        return new AnswerResponse.Citation(chunk.sourceId(), chunk.documentId(), chunk.title(), chunk.chunkIndex(),
                chunk.score(), snippet(chunk.text()));
    }

    /**
     * Removes inline {@code [Sx]} markers whose id was not verified, keeping the verified ones.
     * Example with only S1 verified: {@code "3 days [S1, S9]."} becomes {@code "3 days [S1]."}.
     */
    static String stripUnverifiedMarkers(String answer, Set<String> verifiedIds) {
        Matcher marker = INLINE_CITATION.matcher(answer);
        StringBuilder result = new StringBuilder();
        while (marker.find()) {
            List<String> keptIds = new ArrayList<>();
            for (String id : marker.group(1).split(",")) {
                String cleanId = id.strip();
                if (verifiedIds.contains(cleanId)) {
                    keptIds.add(cleanId);
                }
            }
            String replacement;
            if (keptIds.isEmpty()) {
                replacement = "";
            } else {
                replacement = "[" + String.join(", ", keptIds) + "]";
            }
            marker.appendReplacement(result, Matcher.quoteReplacement(replacement));
        }
        marker.appendTail(result);

        // Removing a marker can leave "word  ." behind; tidy the spacing.
        String text = result.toString();
        text = text.replaceAll(" {2,}", " ");
        text = text.replaceAll(" ([.,;:])", "$1");
        return text.strip();
    }

    /** Short, single-line preview of a chunk for the citation list. */
    private String snippet(String text) {
        String singleLine = text.strip().replaceAll("\\s+", " ");
        int maxChars = config.maxSnippetChars();
        if (singleLine.length() <= maxChars) {
            return singleLine;
        }
        return singleLine.substring(0, maxChars) + "...";
    }

    /** The answer plus the chunks retrieved for it (the evaluator needs both). */
    public record Result(AnswerResponse response, List<RetrievedChunk> retrieved) {
    }
}
