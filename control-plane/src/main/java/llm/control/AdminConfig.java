package llm.control;

import llm.log.Log;
import llm.log.StartupFailures;

import java.util.Map;

/**
 * Everything the admin service needs before it can serve, read once from
 * the environment. Loading either completes or follows the one
 * startup-failure rule — one ERROR line, exit code 2 — so a control plane
 * without its database or token never serves.
 */
public record AdminConfig(String dbUrl, String dbUser, String dbPassword, String adminToken, int port) {

    public static AdminConfig load(Map<String, String> env, Log log, StartupFailures failures) {
        String adminToken = require(env, "LLM_ADMIN_TOKEN", failures);
        String dbUrl = require(env, "LLM_PG_URL", failures);
        String dbUser = require(env, "LLM_PG_USER", failures);
        String dbPassword = require(env, "LLM_PG_PASSWORD", failures);
        int port = port(env, failures);
        log.info("starting", "port", port);
        return new AdminConfig(dbUrl, dbUser, dbPassword, adminToken, port);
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
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw failures.fail("LLM_ADMIN_PORT '" + value + "' is not a port number");
        }
    }

    /** A blank value counts as unset — a set-but-empty variable configures nothing. */
    private static String env(Map<String, String> env, String name, String fallback) {
        String value = env.get(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
