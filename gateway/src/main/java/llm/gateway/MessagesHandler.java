package llm.gateway;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import llm.contract.UsageEvent;
import llm.gateway.auth.StaticKeyAuthenticator;
import llm.gateway.body.RequestBodyTee;
import llm.gateway.body.RequestFacts;
import llm.gateway.body.RequestFactsParser;
import llm.gateway.errors.AnthropicErrors;
import llm.gateway.proxy.ForwardHeaders;
import llm.gateway.proxy.ProviderClient;
import llm.gateway.proxy.ProviderConfig;
import llm.gateway.proxy.ProviderResult;
import llm.gateway.proxy.ProviderUnavailableException;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * The /v1/messages request path (spec steps 1-9 minus routing/enforcement,
 * which arrive in phases 3-4): authenticate, tee, forward, stream through,
 * emit usage. The forwarded body is the exact byte array that arrived.
 */
public final class MessagesHandler implements HttpHandler {

    private static final int COPY_BUFFER = 8192;
    private static final List<String> RESPONSE_HEADERS_PASSED =
            List.of("content-type", "request-id", "anthropic-version");

    private final StaticKeyAuthenticator auth;
    private final ProviderConfig config;
    private final ProviderClient client;
    private final Consumer<UsageEvent> usageSink;

    public MessagesHandler(StaticKeyAuthenticator auth, ProviderConfig config, ProviderClient client) {
        this(auth, config, client, event -> System.out.println(toJsonLine(event)));
    }

    public MessagesHandler(StaticKeyAuthenticator auth, ProviderConfig config, ProviderClient client,
                           Consumer<UsageEvent> usageSink) {
        this.auth = auth;
        this.config = config;
        this.client = client;
        this.usageSink = usageSink;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        if (!auth.authenticate(exchange.getRequestHeaders().getFirst("Authorization"))) {
            respond(exchange, 401, AnthropicErrors.unauthorized());
            return;
        }
        RequestBodyTee.TeeResult tee;
        try {
            tee = RequestBodyTee.read(exchange.getRequestBody());
        } catch (IOException e) {
            respond(exchange, 400, AnthropicErrors.badRequest("unreadable request body"));
            return;
        }
        if (tee.truncated()) {
            respond(exchange, 413, AnthropicErrors.requestTooLarge());
            return;
        }
        RequestFacts facts = RequestFactsParser.parse(tee.body()).orElse(null);
        if (facts == null) {
            respond(exchange, 400, AnthropicErrors.badRequest("body must be a JSON object with a model field"));
            return;
        }
        if (config.apiKey() == null || config.apiKey().isBlank()) {
            // Fail-closed (D11): a missing provider key is a route refusal, never a silent fallback.
            respond(exchange, 502, AnthropicErrors.apiError("provider not configured: " + config.name()));
            return;
        }

        long start = System.nanoTime();
        long ttftMs = -1;
        int status;
        try {
            Map<String, String> forwardHeaders = new HashMap<>(ForwardHeaders.build(exchange.getRequestHeaders()));
            forwardHeaders.put("authorization", "Bearer " + config.apiKey());
            ProviderResult result = client.send(config.endpoint(), tee.body(), forwardHeaders);
            status = result.status();

            exchange.getResponseHeaders().set("content-type",
                    result.headers().getOrDefault("content-type", List.of("application/json")).get(0));
            result.headers().forEach((name, values) -> {
                if (RESPONSE_HEADERS_PASSED.contains(name.toLowerCase()) && !values.isEmpty()) {
                    exchange.getResponseHeaders().put(name, values);
                }
            });
            exchange.sendResponseHeaders(status, 0);
            try (InputStream in = result.body(); OutputStream out = exchange.getResponseBody()) {
                byte[] chunk = new byte[COPY_BUFFER];
                int n;
                while ((n = in.read(chunk)) != -1) {
                    if (ttftMs < 0) {
                        ttftMs = elapsedMs(start);
                    }
                    out.write(chunk, 0, n);
                    out.flush();
                }
            }
        } catch (ProviderUnavailableException e) {
            respond(exchange, 502, AnthropicErrors.apiError("provider unreachable"));
            status = 502;
        }
        emitUsage(facts, status, ttftMs, elapsedMs(start));
    }

    private void emitUsage(RequestFacts facts, int status, long ttftMs, long latencyMs) {
        // Phase 1: token counts arrive with the SSE tee parser (Task 8); zero here.
        UsageEvent event = new UsageEvent(
                "static", sessionId(facts.userId()), facts.model(), facts.model(), config.name(),
                0, 0, 0, 0, ttftMs, latencyMs, status, "home", Instant.now());
        usageSink.accept(event);
    }

    private static String sessionId(String userId) {
        // Claude Code sends user_..._session_...; the session part is the affinity key (D8).
        if (userId == null) {
            return null;
        }
        int idx = userId.indexOf("session_");
        return idx >= 0 ? userId.substring(idx + "session_".length()) : userId;
    }

    private static long elapsedMs(long startNanos) {
        return (System.nanoTime() - startNanos) / 1_000_000;
    }

    private void respond(HttpExchange exchange, int status, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("content-type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static String toJsonLine(UsageEvent event) {
        return llm.gateway.UsageJson.serialize(event);
    }
}
