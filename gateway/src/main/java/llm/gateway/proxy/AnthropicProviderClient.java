package llm.gateway.proxy;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.Map;

/**
 * Bearer-auth forward to an Anthropic-compatible endpoint. Request timeout is
 * 60s: with ofInputStream() the JDK future completes on response headers, so
 * this is a first-byte timeout — streams themselves never time out (spec step 6).
 */
public final class AnthropicProviderClient implements ProviderClient {

    private final HttpClient client = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    @Override
    public ProviderResult send(URI endpoint, byte[] body, Map<String, String> forwardHeaders) {
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(endpoint)
                    .timeout(Duration.ofSeconds(60))
                    .POST(HttpRequest.BodyPublishers.ofByteArray(body));
            forwardHeaders.forEach(builder::header);
            HttpResponse<InputStream> response =
                    client.send(builder.build(), HttpResponse.BodyHandlers.ofInputStream());
            return new ProviderResult(response.statusCode(), response.headers().map(), response.body());
        } catch (IOException | InterruptedException e) {
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            throw new ProviderUnavailableException("provider unreachable: " + e.getMessage(), e);
        } catch (IllegalArgumentException e) {
            // A header the JDK refuses is rejected before anything is sent.
            // Its exception quotes the whole header value — the provider key —
            // so neither the exception nor a cause may leave this method.
            throw new ProviderUnavailableException("provider request rejected before it was sent", null);
        }
    }
}
