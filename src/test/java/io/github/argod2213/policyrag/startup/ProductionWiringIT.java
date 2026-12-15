package io.github.argod2213.policyrag.startup;

import io.github.argod2213.policyrag.mcp.PolicyDocsMcpTools;
import io.github.argod2213.policyrag.rag.AnswerService;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Starts the app the way Render starts it: the real OpenAI chat and embedding beans from Spring AI's
 * auto-configuration, not the offline stand-in models the other tests use.
 *
 * Why this test exists: the stand-in models skipped the OpenAI auto-configuration, so a circular
 * dependency (AnswerService -> OpenAiChatModel -> tool resolver -> MCP tools -> AnswerService)
 * passed every other test and only failed on the real deployment.
 *
 * No network call is made at startup. The API key is a dummy and the base URL points at a closed
 * local port, so the seed loader's embedding call fails and is only logged (startup must not
 * depend on the model provider being reachable).
 */
@SpringBootTest(properties = {
        "spring.ai.model.chat=openai",
        "spring.ai.model.embedding=openai",
        "spring.ai.openai.api-key=dummy-key-for-startup-test",
        "spring.ai.openai.base-url=http://localhost:9",
        "spring.ai.retry.max-attempts=1",
        "spring.ai.vectorstore.pgvector.dimensions=1536"
})
@ActiveProfiles("test")
@Import(ProductionWiringIT.Database.class)
class ProductionWiringIT {

    @Autowired
    ChatModel chatModel;

    @Autowired
    AnswerService answerService;

    @Autowired
    PolicyDocsMcpTools mcpTools;

    @Test
    void contextStartsWithTheRealOpenAiBeansAndTheMcpTools() {
        assertThat(chatModel).isInstanceOf(OpenAiChatModel.class);
        assertThat(answerService).isNotNull();
        assertThat(mcpTools).isNotNull();
    }

    /** Only the database; the AI models come from the real auto-configuration. */
    @TestConfiguration(proxyBeanMethods = false)
    static class Database {
        @Bean
        @ServiceConnection
        PostgreSQLContainer<?> postgres() {
            return new PostgreSQLContainer<>(DockerImageName.parse("pgvector/pgvector:pg16")
                    .asCompatibleSubstituteFor("postgres"));
        }
    }
}
