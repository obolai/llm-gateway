package llm.gateway.errors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AnthropicErrorsTest {

    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void unauthorizedIsAnthropicShaped() throws Exception {
        JsonNode node = mapper.readTree(AnthropicErrors.unauthorized());
        assertEquals("error", node.get("type").asText());
        assertEquals("authentication_error", node.path("error").get("type").asText());
    }

    @Test
    void requestTooLargeIsAnthropicShaped() throws Exception {
        JsonNode node = mapper.readTree(AnthropicErrors.requestTooLarge());
        assertEquals("request_too_large", node.path("error").get("type").asText());
    }

    @Test
    void apiErrorCarriesMessage() throws Exception {
        JsonNode node = mapper.readTree(AnthropicErrors.apiError("provider unreachable"));
        assertEquals("api_error", node.path("error").get("type").asText());
        assertEquals("provider unreachable", node.path("error").get("message").asText());
    }
}
