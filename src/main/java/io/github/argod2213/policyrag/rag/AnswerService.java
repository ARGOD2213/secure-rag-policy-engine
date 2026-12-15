package io.github.argod2213.policyrag.rag;

import com.fasterxml.jackson.core.JacksonException;
import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.config.AppProperties;
import io.github.argod2213.policyrag.web.DailyTokenBudget;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.ai.chat.client.ResponseEntity;
import org.springframework.ai.chat.metadata.Usage;
import org.springframework.ai.chat.model.ChatResponse;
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
 *   <li>verify citations against the chunks this caller actually got;</li>
 *   <li>check that each answer sentence shares enough key terms with a cited chunk (faithfulness).</li>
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
    private final DailyTokenBudget tokenBudget;
    private final AppProperties.Rag config;

    public AnswerService(RetrievalService retrieval, PromptFactory prompts, PromptInjectionGuard guard,
                         ChatClient.Builder chatClientBuilder, AnswerCache cache, DailyTokenBudget tokenBudget,
                         AppProperties properties) {
        this.retrieval = retrieval;
        this.prompts = prompts;
        this.guard = guard;
        this.chatClient = chatClientBuilder.build();
        this.cache = cache;
        this.tokenBudget = tokenBudget;
        this.config = properties.rag();
    }

    /** Same as {@link #answer(String, Integer, Set, String)} without a user, so no token budget applies. */
    public AnswerResponse answer(String question, Integer topK, Set<Audience> visible) {
        return answer(question, topK, visible, null);
    }

    /**
     * API entry point. Looks in the answer cache first; on a miss runs the full pipeline and charges
     * the model tokens to {@code userName}'s daily budget. The cache key contains the caller's
     * audiences, so users with different roles never share an answer.
     */
    public AnswerResponse answer(String question, Integer topK, Set<Audience> visible, String userName) {
        int effectiveTopK = retrieval.effectiveTopK(topK);
        return cache.get(question, effectiveTopK, visible,
                () -> answerAndChargeUser(question, topK, visible, userName));
    }

    /**
     * Runs only on a cache miss. A cached answer costs no model tokens, so it is served even when the
     * user's daily budget is used up; only new work is refused.
     */
    private AnswerResponse answerAndChargeUser(String question, Integer topK, Set<Audience> visible, String userName) {
        if (userName != null) {
            tokenBudget.checkHasBudget(userName);   // 429 when today's budget is already used up
        }
        Result result = answerWithContext(question, topK, visible);
        if (userName != null) {
            tokenBudget.record(userName, result.modelTokens());
        }
        // One line per answered (uncached) question, to follow the pipeline when debugging.
        // The question text is not logged: it may contain personal data.
        AnswerResponse response = result.response();
        log.info("Answered for user={} audiences={} retrievedChunks={} grounded={} citations={} faithfulness={} "
                        + "modelTokens={} warnings={}",
                userName, visible, result.retrieved().size(), response.grounded(), response.citations().size(),
                response.faithfulness(), result.modelTokens(), response.warnings().size());
        return response;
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
            return new Result(blockedResponse(question, questionScan), List.of(), 0);
        }

        // Step 2: retrieval. The audience filter runs inside SQL, so restricted chunks never get here.
        List<RetrievedChunk> chunks = retrieval.retrieve(question, topK, visible);

        // Step 3: nothing the caller may see is relevant -> abstain without calling the model.
        if (chunks.isEmpty()) {
            return new Result(AnswerResponse.notFound(question, 0, List.of()), chunks, 0);
        }

        List<String> warnings = new ArrayList<>();
        if (questionScan.suspicious()) {
            // Only reached when blocking is switched off: answer, but tell the caller.
            warnings.add("question matched prompt-injection rules " + questionScan.rules());
        }

        // Step 4: documents are untrusted input too.
        List<RetrievedChunk> safeChunks = sanitizeChunks(chunks, warnings);

        // Step 5: model call with structured output.
        String systemPrompt = prompts.systemPrompt();
        String userPrompt = prompts.userPrompt(guard.sanitizeQuestion(question), safeChunks);
        ModelReply reply;
        try {
            reply = callModel(systemPrompt, userPrompt);
        } catch (RuntimeException e) {
            if (!isUnparseableOutput(e)) {
                // Provider down, timeout or quota. Answering "not found" would be a wrong answer,
                // so surface it as 503 and let the caller retry.
                throw new ModelUnavailableException(e);
            }
            // The model answered, but not in the required JSON shape: fail closed.
            log.warn("Model output did not match the answer schema: {}", e.getMessage());
            warnings.add("model output did not match the answer schema");
            // The provider still billed this call, but the usage numbers were lost with the reply,
            // so charge an estimate based on the prompt size.
            long estimatedTokens = tokensUsed(null, systemPrompt, userPrompt, null);
            return new Result(AnswerResponse.notFound(question, chunks.size(), warnings), chunks, estimatedTokens);
        }
        LlmAnswer llmAnswer = reply.answer();

        // Step 6: a model that repeats its instructions was talked into it; do not show that.
        if (llmAnswer != null && guard.leaksSystemPrompt(llmAnswer.answer(), prompts.systemPrompt())) {
            log.warn("Model output repeated the system prompt; answer withheld");
            warnings.add("answer withheld: it repeated the assistant's instructions");
            return new Result(AnswerResponse.notFound(question, chunks.size(), warnings), chunks, reply.tokensUsed());
        }

        // Step 7: keep only citations that point at chunks we actually retrieved for this caller.
        AnswerResponse verified = verify(question, llmAnswer, safeChunks, warnings);
        return new Result(verified, chunks, reply.tokensUsed());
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
     * {@code responseEntity(...)} adds a JSON schema to the prompt, converts the reply with Jackson
     * and also gives back the raw {@link ChatResponse}, which carries the token usage.
     */
    private ModelReply callModel(String systemPrompt, String userPrompt) {
        ResponseEntity<ChatResponse, LlmAnswer> response = chatClient.prompt()
                .system(systemPrompt)
                .user(userPrompt)
                .call()
                .responseEntity(LlmAnswer.class);
        long tokensUsed = tokensUsed(response.getResponse(), systemPrompt, userPrompt, response.getEntity());
        return new ModelReply(response.getEntity(), tokensUsed);
    }

    /**
     * Tokens one call used, for the daily budget. Uses the number the provider reports (OpenAI and
     * Ollama both report prompt + completion tokens). When the provider reports nothing, estimates
     * about 4 characters per token, so the budget still applies.
     */
    static long tokensUsed(ChatResponse response, String systemPrompt, String userPrompt, LlmAnswer answer) {
        if (response != null && response.getMetadata() != null) {
            Usage usage = response.getMetadata().getUsage();
            if (usage != null && usage.getTotalTokens() != null && usage.getTotalTokens() > 0) {
                return usage.getTotalTokens();
            }
        }
        long characters = systemPrompt.length() + userPrompt.length();
        if (answer != null && answer.answer() != null) {
            characters = characters + answer.answer().length();
        }
        return Math.max(1, characters / 4);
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
        if (!grounded) {
            return new AnswerResponse(question, answerText, false, confidence, citations, chunks.size(), allWarnings);
        }

        // Step 8: faithfulness. A verified citation proves the source exists, not that it says what
        // the sentence says; this flags sentences no cited chunk backs. It reports, it does not block.
        List<RetrievedChunk> citedChunks = new ArrayList<>();
        for (String id : verifiedIds) {
            citedChunks.add(chunksById.get(id));
        }
        FaithfulnessCheck.Result faithfulness =
                FaithfulnessCheck.check(answerText, citedChunks, config.faithfulnessMinOverlap());
        if (faithfulness.unsupportedSentences() > 0) {
            log.info("{} answer sentence(s) not backed by a cited source", faithfulness.unsupportedSentences());
        }
        return new AnswerResponse(question, answerText, true, confidence, citations, chunks.size(), allWarnings,
                faithfulness.score(), faithfulness.unsupportedSentences());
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

    /**
     * The answer, the chunks retrieved for it (the evaluator needs both), and the model tokens the
     * request used (0 when the model was not called).
     */
    public record Result(AnswerResponse response, List<RetrievedChunk> retrieved, long modelTokens) {
    }

    /** What one model call returned: the parsed answer and the tokens it cost. */
    private record ModelReply(LlmAnswer answer, long tokensUsed) {
    }
}
