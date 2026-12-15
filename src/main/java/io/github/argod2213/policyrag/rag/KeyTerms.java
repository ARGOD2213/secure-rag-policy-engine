package io.github.argod2213.policyrag.rag;

import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Turns text into a set of "key terms": lower-case words without common filler words, with a very
 * light plural strip ("days" -> "day"). Used by {@link Reranker} (does a chunk contain the question's
 * words?) and {@link FaithfulnessCheck} (does a cited chunk contain the answer sentence's words?).
 *
 * <p>This is deliberately simple and deterministic: no model call, no extra library. It does not
 * understand synonyms ("remote" vs "from home"); that is the vector search's job.
 */
final class KeyTerms {

    private static final Set<String> STOPWORDS = Set.of(
            "a", "an", "the", "and", "or", "but", "of", "to", "in", "on", "for", "is", "are", "was", "were", "be",
            "been", "by", "with", "at", "as", "it", "its", "if", "i", "my", "me", "we", "our", "you", "your", "do",
            "does", "can", "could", "would", "should", "will", "how", "what", "which", "who", "whom", "when",
            "where", "why", "many", "much", "may", "per", "that", "this", "these", "those", "from", "into", "than",
            "there", "their", "they", "them", "any", "all", "get", "about", "up", "not", "no", "have", "has", "had",
            "so", "such", "also", "only", "each", "other", "more", "most", "yes");

    private KeyTerms() {
    }

    /** Key terms of {@code text}, in the order they first appear. Empty for null or blank text. */
    static Set<String> of(String text) {
        Set<String> terms = new LinkedHashSet<>();
        if (text == null) {
            return terms;
        }
        // Keep letters, digits and '$' so amounts like "$500" and codes like "l3" survive.
        for (String word : text.toLowerCase(Locale.ROOT).split("[^a-z0-9$]+")) {
            if (word.isEmpty() || STOPWORDS.contains(word)) {
                continue;
            }
            boolean isNumber = Character.isDigit(word.charAt(0)) || word.charAt(0) == '$';
            if (word.length() < 2 && !isNumber) {
                continue;
            }
            terms.add(stripPlural(word));
        }
        return terms;
    }

    /** Share (0..1) of {@code wanted} terms that also appear in {@code available}; 0 when nothing is wanted. */
    static double overlap(Set<String> wanted, Set<String> available) {
        if (wanted.isEmpty()) {
            return 0.0;
        }
        int found = 0;
        for (String term : wanted) {
            if (available.contains(term)) {
                found++;
            }
        }
        return (double) found / wanted.size();
    }

    private static String stripPlural(String word) {
        if (word.length() > 4 && word.endsWith("ies")) {
            return word.substring(0, word.length() - 3) + "y";
        }
        if (word.length() > 3 && word.endsWith("s") && !word.endsWith("ss")) {
            return word.substring(0, word.length() - 1);
        }
        return word;
    }
}
