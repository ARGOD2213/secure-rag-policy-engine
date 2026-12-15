package io.github.argod2213.policyrag.rag;

import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.client.ChatClient;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Guard question -> retrieve (audience filtered) -> sanitize sources -> generate (structured
 * output) -> verify citations -> check output.
 */
@Service
public class AnswerService {

    static final String NO_CONTEXT_ANSWER =
            "I couldn't find this in the policy documents you have access to.";
    static final String BLOCKED_ANSWER =
            "This question looks like an attempt to change the assistant's instructions, so it was not answered.";

    private static final Logger log = LoggerFactory.getLogger(AnswerService.class);
    /** Inline citation markers such as {@code [S1]} or {@code [S1, S3]}. */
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

    /** API entry point: cached per question and audience set. */
    public AnswerResponse answer(String question, Integer topK, Set<Audience> visible) {
        int effectiveTopK = retrieval.effectiveTopK(topK);
        return cache.get(question, effectiveTopK, visible,
                () -> answerWithContext(question, topK, visible).response());
    }

    /**
     * Same as {@link #answer} but uncached, and also exposes the retrieved chunks (used by the
     * evaluator, which must measure the live pipeline).
     */
    public Result answerWithContext(String question, Integer topK, Set<Audience> visible) {
        PromptInjectionGuard.Scan questionScan = guard.scan(question);
        if (guard.blocksQuestion(questionScan)) {
            log.warn("Blocked question matching prompt-injection rules {}", questionScan.rules());
            return new Result(new AnswerResponse(question, BLOCKED_ANSWER, false, LlmAnswer.Confidence.LOW, List.of(),
                    0, List.of("question blocked by prompt-injection rules " + questionScan.rules())), List.of());
        }

        List<RetrievedChunk> chunks = retrieval.retrieve(question, topK, visible);
        if (chunks.isEmpty()) {
            // Nothing the caller may see is relevant: abstain without calling the model.
            return new Result(AnswerResponse.notFound(question, 0, List.of()), chunks);
        }

        List<String> warnings = new ArrayList<>();
        if (questionScan.suspicious()) {
            warnings.add("question matched prompt-injection rules " + questionScan.rules());
        }
        List<RetrievedChunk> safeChunks = new ArrayList<>(chunks.size());
        for (RetrievedChunk chunk : chunks) {
            PromptInjectionGuard.SanitizedChunk sanitized = guard.sanitize(chunk);
            safeChunks.add(sanitized.chunk());
            if (sanitized.flagged()) {
                warnings.add("instruction-like text removed from source " + chunk.sourceId()
                        + " ('" + chunk.title() + "'): " + sanitized.rules());
            }
        }

        LlmAnswer llm;
        try {
            llm = chatClient.prompt()
                    .system(prompts.systemPrompt())
                    .user(prompts.userPrompt(guard.sanitizeQuestion(question), safeChunks))
                    .call()
                    .entity(LlmAnswer.class);
        } catch (RuntimeException e) {
            if (!isUnparseableOutput(e)) {
                // Provider down, timeout or quota: the caller should retry, not get a wrong "not found".
                throw new ModelUnavailableException(e);
            }
            // The model answered but not in the required JSON shape: fail closed.
            log.warn("Model output did not match the answer schema: {}", e.getMessage());
            warnings.add("model output did not match the answer schema");
            return new Result(AnswerResponse.notFound(question, chunks.size(), warnings), chunks);
        }

        if (llm != null && guard.leaksSystemPrompt(llm.answer(), prompts.systemPrompt())) {
            log.warn("Model output repeated the system prompt; answer withheld");
            warnings.add("answer withheld: it repeated the assistant's instructions");
            return new Result(AnswerResponse.notFound(question, chunks.size(), warnings), chunks);
        }
        return new Result(verify(question, llm, safeChunks, warnings), chunks);
    }

    AnswerResponse verify(String question, LlmAnswer llm, List<RetrievedChunk> chunks) {
        return verify(question, llm, chunks, List.of());
    }

    private static boolean isUnparseableOutput(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof com.fasterxml.jackson.core.JacksonException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Keeps only citations that refer to a chunk retrieved for this caller, removes inline markers
     * for any other id from the answer text, and downgrades answers that claim to be answerable but
     * cite nothing valid. Because retrieval is audience filtered, a citation to a restricted
     * document can never survive this step, whatever the model was told.
     */
    AnswerResponse verify(String question, LlmAnswer llm, List<RetrievedChunk> chunks, List<String> warnings) {
        if (llm == null || llm.answer() == null) {
            return AnswerResponse.notFound(question, chunks.size(), warnings);
        }
        Map<String, RetrievedChunk> byId = chunks.stream()
                .collect(Collectors.toMap(RetrievedChunk::sourceId, Function.identity()));

        Set<String> cited = new LinkedHashSet<>();
        Set<String> dropped = new LinkedHashSet<>();
        if (llm.citedSourceIds() != null) {
            for (String id : llm.citedSourceIds()) {
                String clean = id == null ? "" : id.strip();
                if (byId.containsKey(clean)) {
                    cited.add(clean);
                } else if (!clean.isEmpty()) {
                    dropped.add(clean);
                }
            }
        }

        List<AnswerResponse.Citation> citations = cited.stream()
                .map(byId::get)
                .map(c -> new AnswerResponse.Citation(c.sourceId(), c.documentId(), c.title(), c.chunkIndex(),
                        c.score(), snippet(c.text())))
                .toList();

        List<String> allWarnings = new ArrayList<>(warnings);
        if (!dropped.isEmpty()) {
            log.info("Dropped citations to sources that were not retrieved: {}", dropped);
            allWarnings.add("dropped citations to unknown sources " + dropped);
        }

        boolean grounded = llm.answerable() && !citations.isEmpty();
        LlmAnswer.Confidence confidence = llm.confidence() == null ? LlmAnswer.Confidence.LOW : llm.confidence();
        if (!grounded) {
            confidence = LlmAnswer.Confidence.LOW;
        }
        String answer = llm.answerable() && citations.isEmpty()
                ? NO_CONTEXT_ANSWER
                : stripUnverifiedMarkers(llm.answer(), cited);
        return new AnswerResponse(question, answer, grounded, confidence, citations, chunks.size(), allWarnings);
    }

    /** Removes inline {@code [Sx]} markers whose id was not verified, keeping the verified ones. */
    static String stripUnverifiedMarkers(String answer, Set<String> verified) {
        Matcher m = INLINE_CITATION.matcher(answer);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            List<String> keep = new ArrayList<>();
            for (String id : m.group(1).split(",")) {
                if (verified.contains(id.strip())) {
                    keep.add(id.strip());
                }
            }
            m.appendReplacement(out, keep.isEmpty() ? "" : Matcher.quoteReplacement("[" + String.join(", ", keep) + "]"));
        }
        m.appendTail(out);
        return out.toString().replaceAll(" {2,}", " ").replaceAll(" ([.,;:])", "$1").strip();
    }

    private String snippet(String text) {
        String clean = text.strip().replaceAll("\\s+", " ");
        return clean.length() <= config.maxSnippetChars() ? clean : clean.substring(0, config.maxSnippetChars()) + "...";
    }

    public record Result(AnswerResponse response, List<RetrievedChunk> retrieved) {
    }
}
