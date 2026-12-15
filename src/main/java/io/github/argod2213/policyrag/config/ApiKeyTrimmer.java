package io.github.argod2213.policyrag.config;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

import java.util.HashMap;
import java.util.Map;

/**
 * Removes spaces and line breaks around the model provider API keys before Spring AI reads them.
 *
 * Why: a key pasted into a hosting dashboard often carries a trailing newline. Java's HTTP client
 * then rejects the header ("invalid header value: Bearer ...") and prints the whole header,
 * key included, into the log. Trimming here means the key works and is never echoed.
 *
 * How: Spring Boot runs every EnvironmentPostProcessor listed in META-INF/spring.factories before
 * any bean is created. We read the configured value, and if it has extra whitespace we add a
 * property source with the trimmed value at the front, so it wins over the env variable.
 */
public class ApiKeyTrimmer implements EnvironmentPostProcessor {

    static final String[] KEYS = {"spring.ai.openai.api-key"};

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> trimmed = new HashMap<>();
        for (String key : KEYS) {
            String value = environment.getProperty(key);
            if (value != null && !value.equals(value.strip())) {
                trimmed.put(key, value.strip());
            }
        }
        if (!trimmed.isEmpty()) {
            environment.getPropertySources().addFirst(new MapPropertySource("trimmedApiKeys", trimmed));
        }
    }
}
