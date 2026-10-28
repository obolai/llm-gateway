package llm.gateway.testsupport;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

/**
 * Canned southbound provider: serves a fixed JSON body or a fixed SSE script,
 * capturing every request verbatim for byte-fidelity assertions. Plays the
 * "provider down" role in later phases by serving 500s.
 */
public final class FakeProvider implements AutoCloseable {

    public record CapturedRequest(String method, String path, Map<String, List<String>> headers, byte[] body) {
    }

    private final HttpServer server;
    private final List<CapturedRequest> captured = new CopyOnWriteArrayList<>();
    private final Responder responder;

    @FunctionalInterface
    private interface Responder {
        void respond(HttpExchange exchange) throws IOException;
    }

    private FakeProvider(HttpServer server, Responder responder) {
        this.server = server;
        this.responder = responder;
    }

    public static FakeProvider startJson(int status, String body) {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return start(exchange -> {
            exchange.getResponseHeaders().set("content-type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
    }

    public static FakeProvider startSse(String... events) {
        return start(exchange -> {
            exchange.getResponseHeaders().set("content-type", "text/event-stream");
            exchange.sendResponseHeaders(200, 0);
            try (OutputStream out = exchange.getResponseBody()) {
                for (String event : events) {
                    out.write(event.getBytes(StandardCharsets.UTF_8));
                    out.write('\n');
                    out.flush();
                    Thread.sleep(20);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
    }

    private static FakeProvider start(Responder responder) {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            FakeProvider provider = new FakeProvider(server, responder);
            server.createContext("/", provider::handle);
            server.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
            server.start();
            return provider;
        } catch (IOException e) {
            throw new IllegalStateException("cannot start fake provider", e);
        }
    }

    private void handle(HttpExchange exchange) throws IOException {
        byte[] body = exchange.getRequestBody().readAllBytes();
        captured.add(new CapturedRequest(
                exchange.getRequestMethod(),
                exchange.getRequestURI().getPath(),
                exchange.getRequestHeaders(),
                body));
        responder.respond(exchange);
    }

    public URI baseUri() {
        return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
    }

    public List<CapturedRequest> capturedRequests() {
        return List.copyOf(captured);
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
