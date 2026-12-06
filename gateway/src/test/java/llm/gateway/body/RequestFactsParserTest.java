package llm.gateway.body;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestFactsParserTest {

    @Test
    void extractsModelUserIdAndStream() {
        String json = """
                {"model":"glm-4.6","stream":true,"max_tokens":1024,
                 "metadata":{"user_id":"user_abc_session_xyz"},
                 "system":[{"type":"text","text":"prefix","cache_control":{"type":"ephemeral"}}],
                 "messages":[{"role":"user","content":"hi"}],
                 "unknown_future_field":{"nested":[1,2,3]}}
                """;
        Optional<RequestFacts> facts = RequestFactsParser.parse(json.getBytes(StandardCharsets.UTF_8));
        assertTrue(facts.isPresent());
        assertEquals("glm-4.6", facts.get().model());
        assertEquals("user_abc_session_xyz", facts.get().userId());
        assertTrue(facts.get().stream());
    }

    @Test
    void streamDefaultsToFalseAndUnknownFieldsAreIgnored() {
        String json = "{\"model\":\"glm-4.6\",\"messages\":[]}";
        RequestFacts facts = RequestFactsParser.parse(json.getBytes(StandardCharsets.UTF_8)).orElseThrow();
        assertEquals(false, facts.stream());
        assertEquals(null, facts.userId());
    }

    @Test
    void emptyWhenBodyIsNotJsonWithAModel() {
        assertTrue(RequestFactsParser.parse("not json".getBytes(StandardCharsets.UTF_8)).isEmpty());
        assertTrue(RequestFactsParser.parse("{\"messages\":[]}".getBytes(StandardCharsets.UTF_8)).isEmpty());
    }

    @Test
    void duplicateTopLevelModelFieldsAreRefused() {
        // Two top-level "model" strings make the served model ambiguous: the
        // facts walk and any model rewrite each pick their own occurrence.
        // Refusing the body is the only answer that cannot split
        // authorization from what the provider actually reads.
        String json = "{\"model\":\"glm-5.3\",\"model\":\"glm-4.6\",\"messages\":[]}";
        assertThrows(DuplicateModelFieldException.class,
                () -> RequestFactsParser.parse(json.getBytes(StandardCharsets.UTF_8)));
    }
}
