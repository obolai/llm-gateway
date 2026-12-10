package llm.gateway;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import llm.contract.KeyPolicy;
import llm.contract.ModelEntry;
import llm.contract.ModelRegistry;
import llm.gateway.auth.KeyPolicySource;
import llm.gateway.auth.ModelAllowlist;
import llm.gateway.auth.PolicyLookupException;
import llm.gateway.errors.AnthropicErrors;
import llm.log.Log;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

/**
 * Lists the model ids a key may request, in the shape Anthropic clients parse.
 * The listing is the fleet filtered by the same allowlist rule routing uses, so
 * it never names an id the next request would refuse. Nothing here reaches
 * Redis, meters usage, or reserves budget: it reads the registry already in
 * memory, and a key whose cap is spent still deserves to see its options.
 */
final class ModelsHandler implements HttpHandler {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** A registry version that starts with an ISO date may date the rows; anything else cannot. */
    private static final Pattern VERSION_DATE = Pattern.compile("^(\\d{4}-\\d{2}-\\d{2})");

    private final KeyPolicySource authSource;
    private final ModelRegistry registry;
    private final Log log;

    ModelsHandler(KeyPolicySource authSource, ModelRegistry registry, Log log) {
        this.authSource = authSource;
        this.registry = registry;
        this.log = log;
    }

    @Override
    public void handle(HttpExchange exchange) throws IOException {
        long arrival = System.nanoTime();
        RequestContext context = RequestContext.start();
        Log requestLog = log.with("requestId", context.requestId());
        String method = exchange.getRequestMethod();
        String path = exchange.getRequestURI().getPath();
        RequestOutcome outcome;
        try {
            outcome = serve(exchange, context);
        } catch (RuntimeException e) {
            RequestLine.write(requestLog, method, path, RequestOutcome.crashed(exchange, context, e),
                    RequestLine.elapsedMs(arrival));
            throw e;
        }
        RequestLine.write(requestLog, method, path, outcome, RequestLine.elapsedMs(arrival));
    }

    private RequestOutcome serve(HttpExchange exchange, RequestContext context) throws IOException {
        if (!"GET".equals(exchange.getRequestMethod())) {
            return RequestOutcome.rejected(exchange, 405, AnthropicErrors.methodNotAllowed(),
                    "method_not_allowed", context);
        }
        KeyPolicy policy;
        try {
            policy = authSource.lookup(bearerToken(exchange)).orElse(null);
        } catch (PolicyLookupException e) {
            return RequestOutcome.rejectedWithStack(exchange, 401, AnthropicErrors.unauthorized(),
                    "policy_lookup_failed", context, e);
        }
        if (policy == null) {
            return RequestOutcome.rejected(exchange, 401, AnthropicErrors.unauthorized(),
                    "unknown_key", context);
        }
        RequestContext identified = context.identified(policy);
        byte[] body = listing(policy);
        RequestOutcome.respond(exchange, 200, body);
        return new RequestOutcome(identified, 200, null, null, null,
                null, null, null, 0, null, (long) body.length);
    }

    /** The permitted ids, sorted, in Anthropic's list shape. */
    private byte[] listing(KeyPolicy policy) {
        List<ModelEntry> permitted = registry.models().values().stream()
                .filter(entry -> ModelAllowlist.permits(policy, registry, entry))
                .sorted(Comparator.comparing(ModelEntry::id))
                .toList();
        String createdAt = createdAt();
        ObjectNode root = MAPPER.createObjectNode();
        ArrayNode data = root.putArray("data");
        for (ModelEntry entry : permitted) {
            ObjectNode row = data.addObject();
            row.put("id", entry.id());
            row.put("type", "model");
            row.put("display_name", entry.id());
            if (createdAt == null) {
                row.putNull("created_at");
            } else {
                row.put("created_at", createdAt);
            }
        }
        boundary(root, "first_id", permitted.isEmpty() ? null : permitted.getFirst().id());
        boundary(root, "last_id", permitted.isEmpty() ? null : permitted.getLast().id());
        root.put("has_more", false);
        try {
            return MAPPER.writeValueAsBytes(root);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private static void boundary(ObjectNode root, String field, String value) {
        if (value == null) {
            root.putNull(field);
        } else {
            root.put(field, value);
        }
    }

    /**
     * The registry version's date at midnight UTC, identical on every row. The
     * registry carries no per-model creation time, and inventing one would be
     * false precision; a version that is not date-led yields no date at all.
     */
    private String createdAt() {
        var matcher = VERSION_DATE.matcher(registry.version());
        if (!matcher.find()) {
            return null;
        }
        try {
            return LocalDate.parse(matcher.group(1)) + "T00:00:00Z";
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    /** The bearer token, or empty when the header is absent or not a bearer. */
    private static String bearerToken(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        return header != null && header.startsWith("Bearer ") ? header.substring(7) : "";
    }
}
