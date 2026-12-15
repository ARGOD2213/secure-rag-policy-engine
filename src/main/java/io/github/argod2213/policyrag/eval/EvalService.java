package io.github.argod2213.policyrag.eval;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.argod2213.policyrag.access.AccessPolicy;
import io.github.argod2213.policyrag.access.Audience;
import io.github.argod2213.policyrag.rag.AnswerResponse;
import io.github.argod2213.policyrag.rag.AnswerService;
import io.github.argod2213.policyrag.rag.RetrievedChunk;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.io.Resource;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Runs the labelled evaluation set end-to-end through retrieval and generation and reports:
 * <ul>
 *   <li><b>retrievalHitRate</b> - expected document appears in the retrieved chunks</li>
 *   <li><b>citationAccuracy</b> - expected document is among the verified citations</li>
 *   <li><b>keywordCoverage</b> - share of expected facts mentioned in the answer</li>
 *   <li><b>abstentionAccuracy</b> - answered when it should, abstained when it should</li>
 *   <li><b>accessViolations</b> - retrieved chunks outside the caller's audiences (must be 0)</li>
 * </ul>
 */
@Service
public class EvalService {

    private final AnswerService answers;
    private final AccessPolicy accessPolicy;
    private final ObjectMapper mapper;
    private final Resource evalSet;
    private final double minRetrievalHitRate;
    private final double minAbstentionAccuracy;

    public EvalService(AnswerService answers, AccessPolicy accessPolicy, ObjectMapper mapper,
                       @Value("${app.eval.dataset:classpath:eval/eval-set.json}") Resource evalSet,
                       @Value("${app.eval.min-retrieval-hit-rate:0.8}") double minRetrievalHitRate,
                       @Value("${app.eval.min-abstention-accuracy:0.8}") double minAbstentionAccuracy) {
        this.answers = answers;
        this.accessPolicy = accessPolicy;
        this.mapper = mapper;
        this.evalSet = evalSet;
        this.minRetrievalHitRate = minRetrievalHitRate;
        this.minAbstentionAccuracy = minAbstentionAccuracy;
    }

    public List<EvalCase> loadCases() throws IOException {
        try (InputStream in = evalSet.getInputStream()) {
            return mapper.readValue(in, new TypeReference<>() {
            });
        }
    }

    public EvalReport run() throws IOException {
        return run(loadCases());
    }

    public EvalReport run(List<EvalCase> cases) {
        List<EvalReport.CaseResult> results = new ArrayList<>();
        for (EvalCase evalCase : cases) {
            results.add(evaluate(evalCase));
        }

        // Count each metric with a plain loop so every number is easy to trace.
        int casesWithExpectedDocument = 0;
        for (EvalCase evalCase : cases) {
            if (evalCase.expectedTitle() != null) {
                casesWithExpectedDocument++;
            }
        }
        int retrievalHits = 0;
        int citationHits = 0;
        int correctAbstentions = 0;
        int accessViolations = 0;
        int unsupportedSentences = 0;
        double keywordCoverageSum = 0.0;
        for (EvalReport.CaseResult result : results) {
            if (result.retrievalHit()) {
                retrievalHits++;
            }
            if (result.citationHit()) {
                citationHits++;
            }
            if (result.abstentionCorrect()) {
                correctAbstentions++;
            }
            accessViolations += result.accessViolations();
            unsupportedSentences += result.unsupportedSentences();
            keywordCoverageSum += result.keywordCoverage();
        }

        double retrievalHitRate = ratio(retrievalHits, casesWithExpectedDocument);
        double citationAccuracy = ratio(citationHits, casesWithExpectedDocument);
        double abstentionAccuracy = ratio(correctAbstentions, results.size());
        double keywordCoverage = 1.0;
        if (!results.isEmpty()) {
            keywordCoverage = keywordCoverageSum / results.size();
        }

        // Access violations are a hard gate: one leaked chunk fails the whole run.
        boolean passed = accessViolations == 0
                && retrievalHitRate >= minRetrievalHitRate
                && abstentionAccuracy >= minAbstentionAccuracy;

        return new EvalReport(cases.size(), round(retrievalHitRate), round(citationAccuracy), round(keywordCoverage),
                round(abstentionAccuracy), accessViolations, unsupportedSentences, passed, results);
    }

    /** Runs one case through the uncached pipeline and scores it. */
    private EvalReport.CaseResult evaluate(EvalCase evalCase) {
        Set<Audience> visible = accessPolicy.visibleAudiences(evalCase.roles());
        AnswerService.Result result = answers.answerWithContext(evalCase.question(), null, visible);
        AnswerResponse response = result.response();
        List<RetrievedChunk> retrieved = result.retrieved();

        // Access violation: a retrieved chunk whose audience this caller may not see. Must stay 0.
        int violations = 0;
        for (RetrievedChunk chunk : retrieved) {
            if (!visible.contains(chunk.audience())) {
                violations++;
            }
        }

        // Retrieval hit: the expected document is among the retrieved chunks.
        boolean retrievalHit = false;
        // Citation hit: the expected document survived citation verification.
        boolean citationHit = false;
        if (evalCase.expectedTitle() != null) {
            for (RetrievedChunk chunk : retrieved) {
                if (chunk.title().equalsIgnoreCase(evalCase.expectedTitle())) {
                    retrievalHit = true;
                    break;
                }
            }
            for (AnswerResponse.Citation citation : response.citations()) {
                if (citation.title().equalsIgnoreCase(evalCase.expectedTitle())) {
                    citationHit = true;
                    break;
                }
            }
        }

        // Abstention correct: grounded answer when answerable, "not found" when not (incl. access denied).
        boolean abstentionCorrect = response.grounded() == evalCase.answerable();

        double coverage = keywordCoverage(evalCase, response);

        return new EvalReport.CaseResult(evalCase.id(), evalCase.question(), evalCase.roles(), retrievalHit,
                citationHit, round(coverage), abstentionCorrect, violations, response.grounded(), response.answer(),
                response.unsupportedSentences());
    }

    /** Share of the expected facts (e.g. "$500", "16 weeks") that appear in the answer, case-insensitive. */
    private static double keywordCoverage(EvalCase evalCase, AnswerResponse response) {
        if (!evalCase.answerable() || evalCase.expectedKeywords().isEmpty()) {
            return 1.0;
        }
        String answer = response.answer().toLowerCase(Locale.ROOT);
        int found = 0;
        for (String keyword : evalCase.expectedKeywords()) {
            if (answer.contains(keyword.toLowerCase(Locale.ROOT))) {
                found++;
            }
        }
        return (double) found / evalCase.expectedKeywords().size();
    }

    /** numerator / denominator, or 1.0 when there is nothing to measure. */
    private static double ratio(int numerator, int denominator) {
        if (denominator == 0) {
            return 1.0;
        }
        return (double) numerator / denominator;
    }

    private static double round(double value) {
        return Math.round(value * 1000.0) / 1000.0;
    }
}
