package llm.control;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import llm.control.http.AdminJson;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * bin/llm — the operator CLI against the admin API. Thin by design: hand-rolled
 * argument parsing (no frameworks), one HTTP call per command, human-readable
 * stdout. Exit codes: 0 ok, 1 error response or unreachable server, 2 usage or
 * argument error. The plaintext key is printed exactly once, from the 201 that
 * returns it, and nowhere else.
 */
public final class LlmCli {

    private static final String USAGE = """
            usage: llm <command> [flags]
              llm key create --team NAME --models A,B [--daily-budget DOLLARS] [--rpm N]
              llm keys
              llm key revoke <id>
              llm team create --name NAME [--monthly-budget DOLLARS]
              llm teams
              llm usage [--team NAME] [--day YYYY-MM-DD]
            global flags (any position, override env): --url URL, --token TOKEN
            env: LLM_ADMIN_URL, LLM_ADMIN_TOKEN""";

    public static void main(String[] args) {
        String url = override(args, "--url", env("LLM_ADMIN_URL", "http://127.0.0.1:8081"));
        String token = override(args, "--token", System.getenv("LLM_ADMIN_TOKEN"));
        if (token == null || token.isBlank()) {
            System.err.println("FATAL: LLM_ADMIN_TOKEN not set (or pass --token) — fail-closed");
            System.exit(2);
        }
        System.exit(run(url, token, withoutGlobalFlags(args)));
    }

    /** --url/--token may appear anywhere; the flag wins over the env fallback. */
    private static String override(String[] args, String flag, String fallback) {
        for (int i = 0; i + 1 < args.length; i++) {
            if (flag.equals(args[i])) {
                return args[i + 1];
            }
        }
        return fallback;
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String[] withoutGlobalFlags(String[] args) {
        List<String> rest = new ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            if (i + 1 < args.length && ("--url".equals(args[i]) || "--token".equals(args[i]))) {
                i++;
            } else {
                rest.add(args[i]);
            }
        }
        return rest.toArray(new String[0]);
    }

    /** Testable seam: everything except the env/exit wiring lives here. */
    public static int run(String baseUrl, String token, String[] args) {
        if (token != null && !isHeaderValue(token)) {
            // Checked before any request is built. The JDK's own refusal of
            // the header quotes the whole value — the token, on the terminal
            // — so the message here names the variable and nothing else.
            out("FATAL: LLM_ADMIN_TOKEN is not a valid HTTP header value");
            return 2;
        }
        if (args.length == 0) {
            return usage("no command given");
        }
        try (HttpClient http = HttpClient.newHttpClient()) {
            return dispatch(http, baseUrl, token, args);
        } catch (UsageError e) {
            return usage(e.getMessage());
        } catch (AdminError e) {
            printAdminError(e);
            return 1;
        } catch (IOException | InterruptedException e) {
            out("error: cannot reach admin server at " + baseUrl + ": " + e.getMessage());
            return 1;
        }
    }

    private static int dispatch(HttpClient http, String base, String token, String[] args)
            throws IOException, InterruptedException {
        String sub = args.length > 1 ? args[1] : "";
        switch (args[0]) {
            case "key":
                if ("create".equals(sub)) {
                    return createKey(http, base, token,
                            parse(args, 2, List.of("team", "models", "daily-budget", "rpm"), 0));
                }
                if ("revoke".equals(sub)) {
                    return revokeKey(http, base, token, parse(args, 2, List.of(), 1));
                }
                throw new UsageError("unknown key subcommand '" + sub + "' (create, revoke)");
            case "keys":
                return listKeys(http, base, token);
            case "team":
                if ("create".equals(sub)) {
                    return createTeam(http, base, token,
                            parse(args, 2, List.of("name", "monthly-budget"), 0));
                }
                throw new UsageError("unknown team subcommand '" + sub + "' (create)");
            case "teams":
                return listTeams(http, base, token);
            case "usage":
                return usageEvents(http, base, token, parse(args, 1, List.of("team", "day"), 0));
            default:
                throw new UsageError("unknown command '" + args[0] + "'");
        }
    }

    private static int createKey(HttpClient http, String base, String token, Args a)
            throws IOException, InterruptedException {
        String team = required(a, "team");
        List<String> models = models(a.flags().get("models"));
        long dailyCents = a.flags().containsKey("daily-budget")
                ? cents(a.flags().get("daily-budget"), "--daily-budget") : 0L;
        int rpm = a.flags().containsKey("rpm") ? rpm(a.flags().get("rpm")) : 0;
        ObjectNode body = AdminJson.MAPPER.createObjectNode()
                .put("team", team).put("dailyBudgetCents", dailyCents).put("rpmLimit", rpm);
        body.set("models", AdminJson.MAPPER.valueToTree(models));
        JsonNode res = send(http, base, token, "POST", "/keys", body.toString());
        out("key: " + res.path("key").asText() + "  (store it now — shown once)");
        out("keyId " + res.path("keyId").asLong() + "  team=" + team
                + "  models=" + models + "  dailyBudgetCents=" + dailyCents + "  rpm=" + rpm);
        return 0;
    }

    private static int listKeys(HttpClient http, String base, String token)
            throws IOException, InterruptedException {
        JsonNode keys = send(http, base, token, "GET", "/keys", null);
        if (keys.isEmpty()) {
            out("no keys yet");
            return 0;
        }
        for (JsonNode k : keys) {
            out("key " + k.path("keyId").asLong()
                    + "  team=" + k.path("team").asText()
                    + "  models=" + k.path("models").toString()
                    + "  dailyBudgetCents=" + k.path("dailyBudgetCents").asLong()
                    + "  rpm=" + k.path("rpmLimit").asInt()
                    + "  revoked=" + k.path("revoked").asBoolean()
                    + "  createdAt=" + k.path("createdAt").asText());
        }
        return 0;
    }

    private static int revokeKey(HttpClient http, String base, String token, Args a)
            throws IOException, InterruptedException {
        if (a.positionals().isEmpty()) {
            throw new UsageError("key revoke needs an id: llm key revoke <id>");
        }
        long keyId = id(a.positionals().get(0));
        JsonNode res = send(http, base, token, "DELETE", "/keys/" + keyId, null);
        out("key " + res.path("keyId").asLong() + " revoked=" + res.path("revoked").asBoolean());
        return 0;
    }

    private static int createTeam(HttpClient http, String base, String token, Args a)
            throws IOException, InterruptedException {
        String name = required(a, "name");
        long monthlyCents = a.flags().containsKey("monthly-budget")
                ? cents(a.flags().get("monthly-budget"), "--monthly-budget") : 0L;
        String body = AdminJson.MAPPER.createObjectNode()
                .put("name", name).put("monthlyBudgetCents", monthlyCents).toString();
        JsonNode res = send(http, base, token, "POST", "/teams", body);
        out("team " + res.path("teamId").asLong() + " created  name=" + name
                + "  monthlyBudgetCents=" + monthlyCents);
        return 0;
    }

    private static int listTeams(HttpClient http, String base, String token)
            throws IOException, InterruptedException {
        JsonNode teams = send(http, base, token, "GET", "/teams", null);
        if (teams.isEmpty()) {
            out("no teams yet");
            return 0;
        }
        for (JsonNode t : teams) {
            out("team " + t.path("teamId").asLong()
                    + "  name=" + t.path("name").asText()
                    + "  monthlyBudgetCents=" + t.path("monthlyBudgetCents").asLong());
        }
        return 0;
    }

    private static int usageEvents(HttpClient http, String base, String token, Args a)
            throws IOException, InterruptedException {
        StringBuilder query = new StringBuilder();
        appendParam(query, "team", a.flags().get("team"));
        appendParam(query, "day", a.flags().get("day"));
        String qs = query.length() == 0 ? "" : "?" + query;
        JsonNode rows = send(http, base, token, "GET", "/usage" + qs, null).path("rows");
        if (rows.isEmpty()) {
            out("no usage events yet");
            return 0;
        }
        out(rows.size() + " events (newest first):");
        for (JsonNode e : rows) {
            out("event " + e.path("id").asLong()
                    + "  key=" + e.path("key_id").asLong()
                    + "  team=" + e.path("team_id").asLong()
                    + "  model=" + e.path("logical_model").asText()
                    + "  in=" + e.path("input_tokens").asLong()
                    + "  out=" + e.path("output_tokens").asLong()
                    + "  " + costField(e.path("cost_micros"))
                    + "  status=" + e.path("status").asInt()
                    + "  ts=" + e.path("ts").asText());
        }
        return 0;
    }

    /** A NULL cost is unpriced, not free — never rendered as a number it is not. */
    private static String costField(JsonNode cost) {
        return cost.isNumber() ? "costMicros=" + cost.asLong() : "cost=unpriced";
    }

    /** Parsed command tail: --flag value pairs in any position, then positional words. */
    private record Args(Map<String, String> flags, List<String> positionals) {
    }

    private static Args parse(String[] args, int from, List<String> allowed, int maxPositional) {
        Map<String, String> flags = new LinkedHashMap<>();
        List<String> positional = new ArrayList<>();
        for (int i = from; i < args.length; i++) {
            if (args[i].startsWith("--")) {
                String name = args[i].substring(2);
                if (!allowed.contains(name)) {
                    throw new UsageError("unknown flag " + args[i] + " (allowed: " + allowed + ")");
                }
                if (i + 1 >= args.length) {
                    throw new UsageError("flag needs a value: " + args[i]);
                }
                if (flags.containsKey(name)) {
                    throw new UsageError("flag given twice: --" + name);
                }
                flags.put(name, args[++i]);
            } else if (positional.size() < maxPositional) {
                positional.add(args[i]);
            } else {
                throw new UsageError("unexpected argument: " + args[i]);
            }
        }
        return new Args(Map.copyOf(flags), List.copyOf(positional));
    }

    private static String required(Args a, String flag) {
        String value = a.flags().get(flag);
        if (value == null || value.isBlank()) {
            throw new UsageError("--" + flag + " is required");
        }
        return value;
    }

    /** Dollar budgets to cents by decimal shift — exact, never through a double. */
    private static long cents(String dollars, String flag) {
        try {
            return new BigDecimal(dollars).movePointRight(2).longValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            throw new UsageError(flag + " must be a dollar amount like 5 or 0.50, got: " + dollars);
        }
    }

    private static int rpm(String value) {
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw new UsageError("--rpm must be a non-negative integer, got: " + value);
        }
    }

    private static List<String> models(String csv) {
        if (csv == null || csv.isBlank()) {
            throw new UsageError("--models is required, comma-separated (e.g. glm-4.6,*)");
        }
        List<String> models = new ArrayList<>();
        for (String model : csv.split(",")) {
            if (!model.isBlank()) {
                models.add(model.trim());
            }
        }
        if (models.isEmpty()) {
            throw new UsageError("--models must name at least one model");
        }
        return List.copyOf(models);
    }

    private static long id(String text) {
        try {
            return Long.parseLong(text);
        } catch (NumberFormatException e) {
            throw new UsageError("key id must be an integer, got: " + text);
        }
    }

    private static void appendParam(StringBuilder query, String name, String value) {
        if (value == null || value.isBlank()) {
            return;
        }
        if (query.length() > 0) {
            query.append('&');
        }
        query.append(name).append('=').append(URLEncoder.encode(value, StandardCharsets.UTF_8));
    }

    /** The token rides the Authorization header, never the URL. */
    private static JsonNode send(HttpClient http, String base, String token, String method,
                                 String pathAndQuery, String body) throws IOException, InterruptedException {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(base + pathAndQuery))
                .header("authorization", "Bearer " + token);
        if (body == null) {
            request.method(method, HttpRequest.BodyPublishers.noBody());
        } else {
            request.header("content-type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body));
        }
        HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new AdminError(response.statusCode(), response.body());
        }
        String json = response.body();
        return AdminJson.MAPPER.readTree(json == null || json.isEmpty() ? "{}" : json);
    }

    private static void printAdminError(AdminError e) {
        try {
            JsonNode failed = AdminJson.MAPPER.readTree(e.body);
            if (failed.has("error")) {
                out("error " + e.status + " " + failed.path("error").asText()
                        + ": " + failed.path("detail").asText());
                out("hint: " + failed.path("hint").asText());
                return;
            }
        } catch (Exception notJson) {
            // fall through and show the raw body
        }
        out("error " + e.status + ": " + e.body);
    }

    private static int usage(String problem) {
        if (problem != null) {
            out("error: " + problem);
        }
        out(USAGE);
        return 2;
    }

    private static void out(String line) {
        // stdout, not stderr: run()'s contract is that all output lands on the
        // captured stream the tests (and piping operators) read.
        System.out.println(line);
    }

    /** Printable ASCII only — narrower than what the HTTP client takes, so such a value is always sent as written. */
    private static boolean isHeaderValue(String value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c < 0x20 || c > 0x7E) {
                return false;
            }
        }
        return true;
    }

    /** Argument problem (unknown command/flag, bad number) — usage error, exit 2. */
    private static final class UsageError extends RuntimeException {
        UsageError(String message) {
            super(message);
        }
    }

    /** Non-2xx from the admin API; body stays verbatim for printing. */
    private static final class AdminError extends RuntimeException {
        final int status;
        final String body;

        AdminError(int status, String body) {
            super(status + ": " + body);
            this.status = status;
            this.body = body;
        }
    }
}
