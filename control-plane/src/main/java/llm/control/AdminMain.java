package llm.control;

import llm.control.db.AuditRepository;
import llm.control.db.Database;
import llm.control.db.KeyRepository;
import llm.control.db.Migrations;
import llm.control.db.TeamRepository;
import llm.control.db.UsageRepository;
import llm.log.Log;
import llm.log.StartupFailures;

import java.io.IOException;

/**
 * The control-plane process: applies the Postgres schema, then serves the
 * admin API over it — teams, virtual keys, the audit trail, usage.
 */
public final class AdminMain {

    public static void main(String[] args) throws Exception {
        StartupFailures failures = new StartupFailures("admin");
        Log log = failures.loggerFor(System.getenv("LOG_LEVEL"));
        AdminConfig config = AdminConfig.load(System.getenv(), log, failures);
        Database db = new Database(config.dbUrl(), config.dbUser(), config.dbPassword());
        try {
            new Migrations(db).run();
        } catch (RuntimeException e) {
            throw failures.fail("schema migrations failed", e);
        }
        AdminServer server;
        try {
            server = new AdminServer(config.port(), config.adminToken(),
                    new TeamRepository(db), new KeyRepository(db), new AuditRepository(db),
                    new UsageRepository(db), log);
        } catch (IOException e) {
            throw failures.fail("cannot bind port " + config.port(), e);
        }
        log.info("listening", "port", config.port());
        Runtime.getRuntime().addShutdownHook(new Thread(server::close));
        Thread.currentThread().join();
    }
}
