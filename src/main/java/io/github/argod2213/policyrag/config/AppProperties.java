package io.github.argod2213.policyrag.config;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;
import org.springframework.validation.annotation.Validated;

import java.time.Duration;
import java.util.List;

/**
 * Typed application configuration bound from the {@code app.*} namespace.
 */
@Validated
@ConfigurationProperties(prefix = "app")
public record AppProperties(@Valid @NotNull Security security,
                            @Valid @NotNull Rag rag,
                            @Valid @NotNull Ingestion ingestion,
                            @Valid @NotNull Seed seed,
                            @Valid @DefaultValue Guard guard,
                            @Valid @DefaultValue RateLimit rateLimit,
                            @Valid @DefaultValue AnswerCache cache,
                            @Valid @DefaultValue TokenBudget tokenBudget) {

    public record Security(
            @NotBlank @Size(min = 32, message = "app.security.jwt-secret must be at least 32 characters (256 bits)")
            String jwtSecret,
            @NotBlank String issuer,
            @NotNull Duration tokenTtl,
            @DefaultValue("8h") Duration refreshTokenTtl,
            @Valid List<DemoUser> users,
            @Valid @DefaultValue LoginThrottle loginThrottle) {

        public List<DemoUser> users() {
            return users == null ? List.of() : users;
        }
    }

    /** Brute-force protection on login, see {@code LoginThrottle}. */
    public record LoginThrottle(@DefaultValue("true") boolean enabled,
                                @Min(1) @DefaultValue("5") int maxFailures,
                                @NotNull @DefaultValue("15m") Duration lockDuration) {
    }

    /** A bootstrap user. Real deployments should replace this with an identity provider. */
    public record DemoUser(@NotBlank String username, @NotBlank String password, List<String> roles) {
        public List<String> roles() {
            return roles == null ? List.of() : roles;
        }
    }

    public record Rag(@Min(1) @DefaultValue("5") int topK,
                      @Min(1) @DefaultValue("10") int maxTopK,
                      @DecimalMin("0.0") @DecimalMax("1.0") @DefaultValue("0.3") double similarityThreshold,
                      @Min(50) @DefaultValue("600") int maxSnippetChars,
                      @DefaultValue("true") boolean hybridSearch,
                      @Min(1) @DefaultValue("60") int rrfK,
                      @Valid @DefaultValue Rerank rerank,
                      @DecimalMin("0.0") @DecimalMax("1.0") @DefaultValue("0.5") double faithfulnessMinOverlap) {
    }

    /**
     * Second-pass re-ranking, see {@code Reranker}: fetch {@code candidates} chunks, re-score them and
     * keep topK. {@code lexicalWeight} is how much the question-term overlap counts (0..1).
     */
    public record Rerank(@DefaultValue("true") boolean enabled,
                         @Min(1) @DefaultValue("20") int candidates,
                         @DecimalMin("0.0") @DecimalMax("1.0") @DefaultValue("0.5") double lexicalWeight) {
    }

    /**
     * Chunking settings. {@code chunkOverlapWords}: how many words from the end of the previous chunk
     * are repeated at the start of the next one (0 = no overlap). Changing any of these affects only
     * documents ingested afterwards; existing chunks keep their old split until re-ingested.
     */
    public record Ingestion(@Min(50) @DefaultValue("350") int chunkSizeTokens,
                            @Min(1) @DefaultValue("200") int minChunkSizeChars,
                            @Min(1) @DefaultValue("10") int minChunkLengthToEmbed,
                            @Min(0) @Max(200) @DefaultValue("40") int chunkOverlapWords) {
    }

    /** Prompt-injection defenses, see {@code PromptInjectionGuard}. */
    public record Guard(@DefaultValue("true") boolean blockSuspiciousQuestions,
                        @DefaultValue("true") boolean redactSuspiciousSources) {
    }

    /** Per-user limit on {@code POST /api/ask}, the endpoint that costs model tokens. */
    public record RateLimit(@DefaultValue("true") boolean enabled,
                            @Min(1) @DefaultValue("30") int askRequestsPerMinute) {
    }

    /** Per-user daily limit on model tokens (prompt + completion), see {@code DailyTokenBudget}. */
    public record TokenBudget(@DefaultValue("true") boolean enabled,
                              @Min(1) @DefaultValue("200000") long dailyTokensPerUser) {
    }

    /** In-process answer cache, keyed by question and the caller's visible audiences. */
    public record AnswerCache(@DefaultValue("true") boolean enabled,
                              @NotNull @DefaultValue("10m") Duration ttl,
                              @Min(1) @DefaultValue("1000") int maxEntries) {
    }

    public record Seed(@DefaultValue("true") boolean enabled,
                       @DefaultValue("classpath:seed/*.md") String location) {
    }
}
