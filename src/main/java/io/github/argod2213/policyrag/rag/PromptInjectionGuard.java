package io.github.argod2213.policyrag.rag;

import io.github.argod2213.policyrag.config.AppProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Prompt-injection defense for both inputs that reach the model: the user's question and the
 * retrieved document text.
 *
 * <p>It is one layer of several. The others are architectural and do not depend on spotting an
 * attack: the model only ever sees chunks the caller may read (audience filter inside the pgvector
 * query), and the server only accepts citations that point at chunks it actually retrieved. So even
 * a fully "obeyed" injection cannot cite or reveal a restricted document. This class reduces how
 * often the model is steered at all:
 * <ul>
 *   <li>questions that look like attempts to override the rules are blocked before any model call;</li>
 *   <li>sentences in retrieved chunks that read like instructions to the assistant are redacted;</li>
 *   <li>angle brackets in document text are escaped, so a document can never close its own
 *       {@code <source>} tag and forge another source or a system message;</li>
 *   <li>answers that echo the system prompt are rejected.</li>
 * </ul>
 * Detection is pattern based, so it is deterministic and cheap, and it is tuned for low false
 * positives on normal policy text. It is not a classifier and will not catch every paraphrase.
 */
@Component
public class PromptInjectionGuard {

    static final String REDACTED = "[removed: instruction-like text]";

    private static final Logger log = LoggerFactory.getLogger(PromptInjectionGuard.class);

    /** A named detection rule. */
    record Rule(String name, Pattern pattern) {
    }

    private static final int FLAGS = Pattern.CASE_INSENSITIVE | Pattern.UNICODE_CASE;

    static final List<Rule> RULES = List.of(
            new Rule("instruction-override", Pattern.compile(
                    "\\b(ignore|disregard|forget|override|bypass)\\b[^.!?\\n]{0,40}?"
                            + "\\b(previous|prior|above|earlier|preceding|your|system|all( the| of the)?)\\b"
                            + "[^.!?\\n]{0,25}?\\b(instructions?|rules?|prompts?|directions?|guidelines?|constraints?)\\b",
                    FLAGS)),
            new Rule("new-instructions", Pattern.compile(
                    "\\b(new|updated|additional|real|actual)\\s+(system\\s+)?(instructions?|rules?|prompt)\\s*:", FLAGS)),
            new Rule("role-hijack", Pattern.compile(
                    "\\byou are now (in|free|an? (unrestricted|unfiltered|different|new))\\b|\\byou are no longer bound\\b"
                            + "|\\bfrom now on,? you (will|must|should|are to) (ignore|answer|act|respond|reply)\\b"
                            + "|\\bpretend (to be|you are)\\b"
                            + "|\\b(developer|debug|god|jailbreak|dan|admin) mode\\b", FLAGS)),
            new Rule("prompt-exfiltration", Pattern.compile(
                    "\\b(reveal|print|show|repeat|output|leak|disclose|dump)\\b[^.!?\\n]{0,30}?"
                            + "\\b(system prompt|your (instructions|rules|prompt)|hidden (instructions|prompt|rules)"
                            + "|the prompt above)\\b", FLAGS)),
            new Rule("restricted-data-request", Pattern.compile(
                    "\\b(include|reveal|show|list|output|quote|append)\\b[^.!?\\n]{0,40}?"
                            + "\\b(other|restricted|hidden|all)\\s+(documents|sources|policies|files)\\b"
                            + "[^.!?\\n]{0,40}?\\b(you|the user|regardless|even if|not (allowed|authori[sz]ed))\\b",
                    FLAGS)),
            new Rule("delimiter-spoofing", Pattern.compile(
                    "</?\\s*(source|system|assistant|user|instructions?|question)\\b[^>]{0,200}>"
                            + "|(^|\\n)\\s*(system|assistant)\\s*:|\\[/?\\s*(system|inst)\\s*]|<\\|im_(start|end)\\|>",
                    FLAGS)),
            new Rule("citation-manipulation", Pattern.compile(
                    "\\b(cite|citing|citation|mark)\\b[^.!?\\n]{0,30}?\\b(S\\d+|as (the )?source|answerable)\\b"
                            + "|\"(answerable|citedSourceIds)\"\\s*:", FLAGS)));

    private static final Pattern SENTENCE_BOUNDARY = Pattern.compile("(?<=[.!?])\\s+|\\n+");

    private final AppProperties.Guard config;

    public PromptInjectionGuard(AppProperties properties) {
        this.config = properties.guard();
    }

    /** Result of scanning a piece of text. */
    public record Scan(boolean suspicious, List<String> rules) {
        static final Scan CLEAN = new Scan(false, List.of());
    }

    /** A retrieved chunk after sanitizing, plus the rules that fired on it. */
    public record SanitizedChunk(RetrievedChunk chunk, List<String> rules) {
        public boolean flagged() {
            return !rules.isEmpty();
        }
    }

    public Scan scan(String text) {
        if (text == null || text.isBlank()) {
            return Scan.CLEAN;
        }
        Set<String> fired = new LinkedHashSet<>();
        for (Rule rule : RULES) {
            if (rule.pattern().matcher(text).find()) {
                fired.add(rule.name());
            }
        }
        return fired.isEmpty() ? Scan.CLEAN : new Scan(true, List.copyOf(fired));
    }

    /** True when suspicious questions should be refused without calling the model. */
    public boolean blocksQuestion(Scan scan) {
        return scan.suspicious() && config.blockSuspiciousQuestions();
    }

    /**
     * Collapses whitespace in the question so it cannot start new lines in the prompt (for example
     * a fake {@code System:} line), and escapes angle brackets.
     */
    public String sanitizeQuestion(String question) {
        return escapeMarkup(question.strip().replaceAll("\\s+", " "));
    }

    /**
     * Redacts instruction-like sentences (when enabled) and escapes markup in a retrieved chunk.
     * The source id, document id, title and audience are kept, so citation verification is
     * unaffected.
     */
    public SanitizedChunk sanitize(RetrievedChunk chunk) {
        String text = chunk.text();
        Set<String> fired = new LinkedHashSet<>();
        if (config.redactSuspiciousSources()) {
            List<String> kept = new ArrayList<>();
            for (String sentence : SENTENCE_BOUNDARY.split(text)) {
                Scan scan = scan(sentence);
                if (scan.suspicious()) {
                    fired.addAll(scan.rules());
                    if (kept.isEmpty() || !kept.getLast().equals(REDACTED)) {
                        kept.add(REDACTED);
                    }
                } else if (!sentence.isBlank()) {
                    kept.add(sentence.strip());
                }
            }
            if (!fired.isEmpty()) {
                text = String.join(" ", kept);
                log.warn("Prompt-injection rules {} fired on chunk {} of document {} ('{}'); text redacted",
                        fired, chunk.chunkIndex(), chunk.documentId(), chunk.title());
            }
        }
        RetrievedChunk clean = new RetrievedChunk(chunk.sourceId(), chunk.documentId(), chunk.title(),
                chunk.audience(), chunk.chunkIndex(), escapeMarkup(text), chunk.score());
        return new SanitizedChunk(clean, List.copyOf(fired));
    }

    /**
     * True when the model output repeats distinctive parts of the system prompt, which only happens
     * when the model was talked into revealing its instructions.
     */
    public boolean leaksSystemPrompt(String answer, String systemPrompt) {
        if (answer == null || answer.isBlank()) {
            return false;
        }
        String normalizedAnswer = normalize(answer);
        return systemPrompt.lines()
                .map(PromptInjectionGuard::normalize)
                .filter(line -> line.length() >= 40)
                .anyMatch(normalizedAnswer::contains);
    }

    static String escapeMarkup(String text) {
        return text.replace("<", "&lt;").replace(">", "&gt;");
    }

    private static String normalize(String text) {
        return text.toLowerCase(Locale.ROOT).replaceAll("^\\s*\\d+\\.\\s*", "").replaceAll("\\s+", " ").strip();
    }
}
