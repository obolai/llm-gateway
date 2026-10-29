package llm.control;

import llm.control.db.AuditRepository;
import llm.control.db.Database;
import llm.control.db.KeyRepository;
import llm.control.db.Migrations;
import llm.control.db.TeamRepository;
import llm.control.db.UsageRepository;
import llm.control.AdminServer;

/** Env: LLM_ADMIN_PORT (8081), LLM_ADMIN_TOKEN (required), LLM_PG_URL/USER/PASSWORD (required). */
public final class AdminMain {

    public static void main(String[] args) throws Exception {
        String token = require("LLM_ADMIN_TOKEN");
        Database db = new Database(require("LLM_PG_URL"), require("LLM_PG_USER"), require("LLM_PG_PASSWORD"));
        new Migrations(db).run();
        int port = Integer.parseInt(env("LLM_ADMIN_PORT", "8081"));
        AdminServer server = new AdminServer(port, token,
                new TeamRepository(db), new KeyRepository(db), new AuditRepository(db),
                new UsageRepository(db));
        System.out.println("llm-admin listening on " + port);
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }

    private static String require(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            System.err.println("FATAL: " + name + " not set (fail-closed, D11)");
            System.exit(2);
        }
        return value;
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }
}
