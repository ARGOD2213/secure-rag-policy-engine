package io.github.argod2213.policyrag.mcp;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.github.argod2213.policyrag.support.TestInfrastructure;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The MCP endpoint end to end: a JSON-RPC message posted to {@code /mcp}, through the real JWT
 * filter, the Spring AI MCP server and the real RAG pipeline (pgvector in Docker, stand-in models).
 * Proves an AI assistant gets exactly the same access as the user whose token it carries.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
@Import(TestInfrastructure.class)
class PolicyMcpIT {

    private static final String SALARY_QUESTION = "What is the salary band for an L3 Senior Engineer?";

    @Autowired
    MockMvc mvc;
    @Autowired
    ObjectMapper json;

    @Test
    void callWithoutTokenIsRejectedBeforeReachingTheTools() throws Exception {
        mvc.perform(mcpRequest(toolCall("ask_policy", Map.of("question", SALARY_QUESTION))))
                .andExpect(status().isUnauthorized());
        mvc.perform(mcpRequest(toolCall("list_documents", Map.of()))
                        .header("Authorization", "Bearer not-a-jwt"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void toolListShowsBothTools() throws Exception {
        String request = json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/list"));
        JsonNode response = send(request, "alice");
        List<String> toolNames = response.get("result").get("tools").findValuesAsText("name");
        assertThat(toolNames).contains("ask_policy", "list_documents");
    }

    @Test
    void employeeCannotGetHrOnlyContentThroughAskPolicy() throws Exception {
        JsonNode answer = callTool("alice", "ask_policy", Map.of("question", SALARY_QUESTION));
        assertThat(answer.get("grounded").asBoolean()).isFalse();
        assertThat(answer.get("citations")).isEmpty();
        assertThat(answer.toString()).doesNotContain("135,000").doesNotContain("Compensation Bands");
    }

    @Test
    void hrUserGetsTheAnswerWithAVerifiedCitation() throws Exception {
        JsonNode answer = callTool("hana", "ask_policy", Map.of("question", SALARY_QUESTION));
        assertThat(answer.get("grounded").asBoolean()).isTrue();
        assertThat(answer.get("answer").asText()).contains("$135,000");
        JsonNode citation = answer.get("citations").get(0);
        assertThat(citation.get("title").asText()).isEqualTo("Compensation Bands and Salary Review");
        assertThat(citation.get("sourceId").asText()).matches("S\\d+");
        assertThat(citation.get("documentId").asText()).isNotBlank();
        assertThat(citation.get("snippet").asText()).isNotBlank();
    }

    @Test
    void employeeGetsGroundedAnswerWithCitationForAPolicyTheyMayRead() throws Exception {
        JsonNode answer = callTool("alice", "ask_policy", Map.of("question", "How many days per week can I work remotely?"));
        assertThat(answer.get("grounded").asBoolean()).isTrue();
        assertThat(answer.get("answer").asText()).contains("3 days");
        assertThat(answer.get("citations").get(0).get("title").asText()).isEqualTo("Remote Work Policy");
    }

    @Test
    void listDocumentsShowsOnlyWhatTheCallerMayRead() throws Exception {
        JsonNode employeeDocuments = callTool("alice", "list_documents", Map.of());
        assertThat(employeeDocuments.findValuesAsText("audience")).containsOnly("PUBLIC", "EMPLOYEE");
        assertThat(employeeDocuments.findValuesAsText("title")).doesNotContain("Compensation Bands and Salary Review");

        JsonNode hrDocuments = callTool("hana", "list_documents", Map.of());
        assertThat(hrDocuments.findValuesAsText("title")).contains("Compensation Bands and Salary Review");
    }

    @Test
    void blankQuestionComesBackAsToolError() throws Exception {
        JsonNode response = send(toolCall("ask_policy", Map.of("question", " ")), "alice");
        assertThat(response.get("result").get("isError").asBoolean()).isTrue();
    }

    // ---- helpers ----------------------------------------------------------------------------

    /** Calls a tool as the given user and returns the tool's JSON result. */
    private JsonNode callTool(String user, String tool, Map<String, Object> arguments) throws Exception {
        JsonNode response = send(toolCall(tool, arguments), user);
        JsonNode result = response.get("result");
        assertThat(result.path("isError").asBoolean(false)).as("tool error: %s", result).isFalse();
        // MCP returns the tool result as text content; our tools return JSON.
        return json.readTree(result.get("content").get(0).get("text").asText());
    }

    private JsonNode send(String request, String user) throws Exception {
        String body = mvc.perform(mcpRequest(request).header("Authorization", bearer(user)))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return json.readTree(body);
    }

    private String toolCall(String tool, Map<String, Object> arguments) throws Exception {
        Map<String, Object> params = Map.of("name", tool, "arguments", arguments);
        return json.writeValueAsString(Map.of("jsonrpc", "2.0", "id", 1, "method", "tools/call", "params", params));
    }

    private MockHttpServletRequestBuilder mcpRequest(String body) {
        List<MediaType> accept = new ArrayList<>();
        accept.add(MediaType.APPLICATION_JSON);
        accept.add(MediaType.TEXT_EVENT_STREAM);
        return post("/mcp").contentType(MediaType.APPLICATION_JSON).accept(accept.toArray(new MediaType[0])).content(body);
    }

    private String bearer(String user) throws Exception {
        String body = mvc.perform(post("/api/auth/token").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"username\":\"" + user + "\",\"password\":\"password\"}"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();
        return "Bearer " + json.readTree(body).get("accessToken").asText();
    }
}
