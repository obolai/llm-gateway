package llm.gateway.testsupport;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FakeProviderTest {

    private FakeProvider provider;

    @AfterEach
    void stop() {
        if (provider != null) {
            provider.close();
        }
    }

    @Test
    void jsonModeServesBodyAndCapturesRequestBytes() throws Exception {
        provider = FakeProvider.startJson(200, "{\"ok\":true}");
        HttpClient client = HttpClient.newHttpClient();
        byte[] payload = "{\"model\":\"glm-4.6\"}".getBytes(StandardCharsets.UTF_8);

        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(provider.baseUri().resolve("/v1/messages"))
                        .header("content-type", "application/json")
                        .header("authorization", "Bearer provider-key")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
                        .build(),
                HttpResponse.BodyHandlers.ofString());

        assertEquals(200, response.statusCode());
        assertEquals("{\"ok\":true}", response.body());
        FakeProvider.CapturedRequest captured = provider.capturedRequests().get(0);
        assertEquals("/v1/messages", captured.path());
        assertArrayEquals(payload, captured.body());
        assertTrue(captured.headers().get("Authorization").contains("Bearer provider-key"));
    }

    @Test
    void sseModeServesEventsAsStream() throws Exception {
        provider = FakeProvider.startSse(
                "event: message_start\ndata: {\"type\":\"message_start\"}\n",
                "event: message_stop\ndata: {\"type\":\"message_stop\"}\n");
        HttpClient client = HttpClient.newHttpClient();

        HttpResponse<String> response = client.send(
                HttpRequest.newBuilder(provider.baseUri().resolve("/v1/messages")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertTrue(response.body().contains("message_start"));
        assertTrue(response.body().contains("message_stop"));
    }
}
