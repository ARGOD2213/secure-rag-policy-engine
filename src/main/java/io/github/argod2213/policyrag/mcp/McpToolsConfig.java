package io.github.argod2213.policyrag.mcp;

import org.springframework.ai.tool.ToolCallbackProvider;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the {@code @Tool} methods of {@link PolicyDocsMcpTools}. The Spring AI MCP server
 * starter picks up every {@link ToolCallbackProvider} bean and offers its tools at {@code /mcp}.
 */
@Configuration
public class McpToolsConfig {

    @Bean
    ToolCallbackProvider policyDocsTools(PolicyDocsMcpTools tools) {
        return MethodToolCallbackProvider.builder().toolObjects(tools).build();
    }
}
