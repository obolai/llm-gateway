package llm.gateway.body;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The splice is the one sanctioned body transformation: it must change the
 * model value and nothing else — byte-for-byte — because the provider prefix
 * cache matches on bytes. These tests pin the byte-diff range, not just
 * JSON-level equality.
 */
class ModelSpliceTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void changesOnlyTheModelValueBytes() throws Exception {
        byte[] body = ("{\"max_tokens\":64,\"model\":\"glm-5.3\",\"messages\":["
                + "{\"role\":\"user\",\"content\":\"你好 🌏 reply\"}]}")
                .getBytes(StandardCharsets.UTF_8);
        byte[] out = ModelSplice.rewrite(body, "deepseek-v4-pro");

        // JSON-level: identical except the model field.
        JsonNode before = JSON.readTree(body);
        JsonNode after = JSON.readTree(out);
        assertEquals("deepseek-v4-pro", after.get("model").asText());
        assertEquals(before.get("max_tokens"), after.get("max_tokens"));
        assertEquals(before.get("messages"), after.get("messages"));

        // Byte-level: the diff is confined to the replaced value; prefix and
        // suffix around it are identical.
        String oldQuoted = "\"glm-5.3\"";
        int at = indexOf(body, oldQuoted.getBytes(StandardCharsets.UTF_8));
        assertTrue(at > 0, "fixture must contain the quoted model");
        assertTrue(Arrays.equals(out, 0, at, body, 0, at));
        int suffixAt = at + oldQuoted.length();
        int suffixLen = body.length - suffixAt;
        assertTrue(Arrays.equals(out, out.length - suffixLen, out.length,
                body, suffixAt, body.length));
        assertEquals(body.length - oldQuoted.length() + "\"deepseek-v4-pro\"".length(), out.length);
    }

    @Test
    void locatesEscapedOriginalValueCorrectly() throws Exception {
        // The ORIGINAL value contains a JSON escape; the replaced range must
        // still be the whole quoted token, leaving the rest untouched.
        byte[] body = "{\"model\":\"we\\\"ird\",\"x\":1}".getBytes(StandardCharsets.UTF_8);
        byte[] out = ModelSplice.rewrite(body, "glm-5.3");
        JsonNode node = JSON.readTree(out);
        assertEquals("glm-5.3", node.get("model").asText());
        assertEquals(1, node.get("x").asInt());
        assertTrue(new String(out, StandardCharsets.UTF_8).endsWith(",\"x\":1}"));
    }

    @Test
    void modelAnywhereInTheObjectIsFound() throws Exception {
        byte[] body = "{\"messages\":[],\"model\":\"a.b\",\"stream\":true}".getBytes(StandardCharsets.UTF_8);
        assertEquals("x-y", JSON.readTree(ModelSplice.rewrite(body, "x-y")).get("model").asText());
    }

    @Test
    void multiByteUtf8BeforeTheModelValueLeavesOffsetsExact() throws Exception {
        // A char-vs-byte offset confusion in the parser would shift the splice
        // range on this body; the prefix and suffix must match byte-for-byte.
        byte[] body = ("{\"system\":\"你可以使用任何语言回答。\",\"model\":\"glm-5.3\",\"x\":\"结束\"}")
                .getBytes(StandardCharsets.UTF_8);
        byte[] out = ModelSplice.rewrite(body, "deepseek-v4-pro");
        int at = indexOf(body, "\"glm-5.3\"".getBytes(StandardCharsets.UTF_8));
        assertTrue(at > 0);
        assertTrue(Arrays.equals(out, 0, at, body, 0, at), "prefix bytes identical");
        int suffixAt = at + "\"glm-5.3\"".length();
        int suffixLen = body.length - suffixAt;
        assertTrue(Arrays.equals(out, out.length - suffixLen, out.length,
                body, suffixAt, body.length), "suffix bytes identical");
        assertEquals("结束", JSON.readTree(out).get("x").asText());
    }

    @Test
    void nestedDepthTwoModelKeyIsNeverRewritten() throws Exception {
        // Only the depth-1 model is the routing field; a "model" nested inside
        // content blocks is payload and must survive untouched.
        byte[] body = ("{\"messages\":[{\"role\":\"user\",\"model\":\"keep\"}],"
                + "\"model\":\"glm-5.3\"}").getBytes(StandardCharsets.UTF_8);
        JsonNode out = JSON.readTree(ModelSplice.rewrite(body, "deepseek-v4-pro"));
        assertEquals("deepseek-v4-pro", out.get("model").asText());
        assertEquals("keep", out.get("messages").get(0).get("model").asText());
    }

    @Test
    void equalValueReturnsTheSameArrayUntouched() {
        byte[] body = "{\"model\":\"glm-5.3\"}".getBytes(StandardCharsets.UTF_8);
        assertSame(body, ModelSplice.rewrite(body, "glm-5.3"));
    }

    @Test
    void caseVariantIsARewriteNotASkip() throws Exception {
        // "GLM-5.3" differs from "glm-5.3" only by case, but bytes differ, so
        // the splice replaces them — the provider is case-tolerant, but the
        // caller decides when to splice (equal ignoring case means no splice).
        byte[] body = "{\"model\":\"GLM-5.3\"}".getBytes(StandardCharsets.UTF_8);
        byte[] out = ModelSplice.rewrite(body, "glm-5.3");
        assertNotEquals(body, out);
        assertEquals("glm-5.3", JSON.readTree(out).get("model").asText());
    }

    @Test
    void rejectsMissingModelNonObjectAndUnsafeReplacement() {
        assertThrows(IllegalArgumentException.class,
                () -> ModelSplice.rewrite("{\"stream\":true}".getBytes(StandardCharsets.UTF_8), "x"));
        assertThrows(IllegalArgumentException.class,
                () -> ModelSplice.rewrite("[1,2]".getBytes(StandardCharsets.UTF_8), "x"));
        assertThrows(IllegalArgumentException.class,
                () -> ModelSplice.rewrite("{\"model\":\"a\"}".getBytes(StandardCharsets.UTF_8), "a\"b"));
        assertThrows(IllegalArgumentException.class,
                () -> ModelSplice.rewrite("{\"model\":\"a\"}".getBytes(StandardCharsets.UTF_8), "a\\b"));
        // A raw control character would corrupt the JSON body upstream.
        assertThrows(IllegalArgumentException.class,
                () -> ModelSplice.rewrite("{\"model\":\"a\"}".getBytes(StandardCharsets.UTF_8), "a\nb"));
        assertThrows(IllegalArgumentException.class,
                () -> ModelSplice.rewrite("{\"model\":\"a\"}".getBytes(StandardCharsets.UTF_8), null));
        // Unparseable input is a parse failure, not a shape failure.
        assertThrows(java.io.UncheckedIOException.class,
                () -> ModelSplice.rewrite("not json".getBytes(StandardCharsets.UTF_8), "x"));
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        outer:
        for (int i = 0; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }
}
