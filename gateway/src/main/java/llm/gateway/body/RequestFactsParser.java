package llm.gateway.body;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.JsonToken;

import java.io.IOException;
import java.util.Optional;

/**
 * Streaming extraction of model / metadata.user_id / stream. Walks tokens
 * without building a tree, so unknown and future fields pass through
 * unnoticed. A body carrying more than one top-level string {@code model}
 * field is refused — which occurrence a consumer honors is undefined, and
 * picking one silently would split authorization from what the provider
 * reads.
 */
public final class RequestFactsParser {

    private static final JsonFactory FACTORY = new JsonFactory();

    private RequestFactsParser() {
    }

    public static Optional<RequestFacts> parse(byte[] body) {
        try (JsonParser parser = FACTORY.createParser(body)) {
            if (parser.nextToken() != JsonToken.START_OBJECT) {
                return Optional.empty();
            }
            String model = null;
            String userId = null;
            boolean stream = false;
            boolean haveModel = false;
            while (parser.nextToken() != JsonToken.END_OBJECT) {
                String field = parser.currentName();
                parser.nextToken();
                if ("model".equals(field) && parser.currentToken() == JsonToken.VALUE_STRING) {
                    if (haveModel) {
                        throw new DuplicateModelFieldException();
                    }
                    model = parser.getText();
                    haveModel = true;
                } else if ("stream".equals(field) && parser.currentToken() == JsonToken.VALUE_TRUE) {
                    stream = true;
                } else if ("metadata".equals(field) && parser.currentToken() == JsonToken.START_OBJECT) {
                    userId = parseUserId(parser);
                } else {
                    parser.skipChildren();
                }
            }
            return haveModel ? Optional.of(new RequestFacts(model, userId, stream)) : Optional.empty();
        } catch (IOException e) {
            return Optional.empty();
        }
    }

    private static String parseUserId(JsonParser parser) throws IOException {
        String userId = null;
        while (parser.nextToken() != JsonToken.END_OBJECT) {
            String field = parser.currentName();
            parser.nextToken();
            if ("user_id".equals(field) && parser.currentToken() == JsonToken.VALUE_STRING) {
                userId = parser.getText();
            } else {
                parser.skipChildren();
            }
        }
        return userId;
    }
}
