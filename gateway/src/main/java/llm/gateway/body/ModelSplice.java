package llm.gateway.body;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;

/**
 * Rewrites the model a client asked for into the serving provider's own
 * model id, directly on the raw request bytes. The body is otherwise opaque
 * to the gateway: provider prompt caches match on exact bytes, so nothing
 * here may re-serialize — a parse-and-reprint that shuffled keys or spacing
 * would bust the cache and re-pay full prefill on every request.
 *
 * <p>Only the request's top-level "model" field is replaced. The same key
 * nested deeper — inside message content, tool schemas, user-pasted JSON —
 * is left untouched; every non-model member is skipped wholesale, and every
 * byte outside the model value's own quotes is copied verbatim.
 *
 * <p>The replacement is written unescaped between the original quotes. That
 * is safe because registry model ids are validated as printable ASCII
 * without quotes or backslashes; this class re-checks and fails closed, so
 * a non-conforming id can never corrupt a body. When the value already
 * equals the replacement, the same array reference is returned — a no-op
 * rewrite must stay observable and free.
 *
 * <p>Fails with {@link IllegalArgumentException} when the body has no
 * top-level string model field or the replacement is not JSON-safe, and with
 * {@link UncheckedIOException} when the body is not parseable JSON — the
 * request path catches that type when shaping the client error.
 */
public final class ModelSplice {

    private static final JsonFactory FACTORY = new JsonFactory();

    private ModelSplice() {
    }

    /**
     * Returns a new body with the model value replaced, or the same array
     * reference when the value already equals the replacement (a rewrite that
     * changes nothing would still bust the provider cache prefix).
     *
     * @throws IllegalArgumentException when the body has no top-level string
     *                                  model field, or the replacement is not
     *                                  JSON-safe (null, or contains a quote,
     *                                  backslash, or control character)
     */
    public static byte[] rewrite(byte[] body, String replacementModelId) {
        if (replacementModelId == null || !isJsonSafe(replacementModelId)) {
            throw new IllegalArgumentException("replacement model id is not JSON-safe: " + replacementModelId);
        }
        try (JsonParser parser = FACTORY.createParser(body)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                throw new IllegalArgumentException("body is not a JSON object");
            }
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = parser.currentName();
                JsonToken token = parser.nextToken();
                if ("model".equals(field) && token == JsonToken.VALUE_STRING) {
                    return splice(parser, body, replacementModelId);
                }
                parser.skipChildren();
            }
        } catch (IOException e) {
            throw new UncheckedIOException("body is not parseable JSON", e);
        }
        throw new IllegalArgumentException("body has no top-level string model field");
    }

    private static byte[] splice(JsonParser parser, byte[] body, String replacementModelId)
            throws IOException {
        if (parser.getText().equals(replacementModelId)) {
            return body;
        }
        // UTF-8 is byte-identical to ASCII for the JSON-safe fleet, and stays
        // correct if a provider model id ever isn't — silent '?' substitution
        // would corrupt the body this class exists to protect.
        byte[] quoted = ('"' + replacementModelId + '"').getBytes(StandardCharsets.UTF_8);
        // Token location is the opening quote; current location is just past
        // the closing quote — the replaced range is the quoted value exactly.
        int start = Math.toIntExact(parser.currentTokenLocation().getByteOffset());
        int end = Math.toIntExact(parser.currentLocation().getByteOffset());
        byte[] out = new byte[body.length - (end - start) + quoted.length];
        System.arraycopy(body, 0, out, 0, start);
        System.arraycopy(quoted, 0, out, start, quoted.length);
        System.arraycopy(body, end, out, start + quoted.length, body.length - end);
        return out;
    }

    private static boolean isJsonSafe(String value) {
        return value.chars().allMatch(c -> c != '"' && c != '\\' && c >= 0x20);
    }
}
