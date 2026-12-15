package io.github.argod2213.policyrag.config;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;

class ApiKeyTrimmerTest {

    private final ApiKeyTrimmer trimmer = new ApiKeyTrimmer();

    @Test
    void removesATrailingNewlineFromThePastedKey() {
        MockEnvironment environment = new MockEnvironment().withProperty("spring.ai.openai.api-key", "sk-test-123\n");

        trimmer.postProcessEnvironment(environment, null);

        assertThat(environment.getProperty("spring.ai.openai.api-key")).isEqualTo("sk-test-123");
    }

    @Test
    void leavesACleanKeyAndAMissingKeyAlone() {
        MockEnvironment clean = new MockEnvironment().withProperty("spring.ai.openai.api-key", "sk-test-123");
        MockEnvironment missing = new MockEnvironment();

        trimmer.postProcessEnvironment(clean, null);
        trimmer.postProcessEnvironment(missing, null);

        assertThat(clean.getPropertySources().contains("trimmedApiKeys")).isFalse();
        assertThat(missing.getProperty("spring.ai.openai.api-key")).isNull();
    }
}
