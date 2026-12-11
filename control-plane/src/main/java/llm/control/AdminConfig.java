package llm.control;

import llm.log.Log;
import llm.log.LogJson;
import llm.log.StartupFailures;

import java.util.Map;

/**
 * Everything the admin service needs before it can serve, read once from
 * the environment. Loading either completes or follows the one
 * startup-failure rule — one ERROR line, exit code 2 — so a control plane
 * without its database or token never serves.
 */
public record AdminConfig(String dbUrl, String dbUser, String dbPassword, String adminToken, int port,
                          String redisHost, int redisPort) {

    /** The ports a socket can bind. */
    private static final int MIN_PORT = 1;
    private static final int MAX_PORT = 65535;

    public static AdminConfig load(Map<String, String> env, Log log, StartupFailures failures) {
        String adminToken = require(env, "LLM_ADMIN_TOKEN", failures);
        String dbUrl = require(env, "LLM_PG_URL", failures);
        String dbUser = require(env, "LLM_PG_USER", failures);
        String dbPassword = require(env, "LLM_PG_PASSWORD", failures);
        int port = port(env, failures);
        int redisPort = redisPort(env, failures);
        log.info("starting", "port", port);
        return new AdminConfig(dbUrl, dbUser, dbPassword, adminToken, port,
                env(env, "REDIS_HOST", "redis"), redisPort);
    }

    private static String require(Map<String, String> env, String name, StartupFailures failures) {
        String value = env.get(name);
        if (value == null || value.isBlank()) {
            throw failures.fail(name + " not set");
        }
        return value;
    }

    private static int port(Map<String, String> env, StartupFailures failures) {
        String value = env(env, "LLM_ADMIN_PORT", "8081");
        if (!isPort(value)) {
            // The value is quoted in part: a port variable holding something
            // else may be holding a credential pasted into the wrong place.
            throw failures.fail("LLM_ADMIN_PORT '" + LogJson.echo(value) + "' is not a port number");
        }
        return Integer.parseInt(value);
    }

    /** Where the usage-event stream lives; the ledger consumer reads it, not the admin API. */
    private static int redisPort(Map<String, String> env, StartupFailures failures) {
        String value = env(env, "REDIS_PORT", "6379");
        if (!isPort(value)) {
            throw failures.fail("REDIS_PORT '" + LogJson.echo(value) + "' is not a port number");
        }
        return Integer.parseInt(value);
    }

    /** A decimal number a socket can bind: 1 through 65535. */
    private static boolean isPort(String value) {
        try {
            int port = Integer.parseInt(value);
            return port >= MIN_PORT && port <= MAX_PORT;
        } catch (NumberFormatException e) {
            return false;
        }
    }

    /** A blank value counts as unset — a set-but-empty variable configures nothing. */
    private static String env(Map<String, String> env, String name, String fallback) {
        String value = env.get(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
