package llm.control.db;

import org.testcontainers.containers.PostgreSQLContainer;

/** One Postgres per test JVM (docker required). Ryuk tears it down on exit. */
public final class TestPg {

    public static final PostgreSQLContainer<?> PG = new PostgreSQLContainer<>("postgres:16");

    static {
        PG.start();
    }

    private TestPg() {
    }

    public static Database database() {
        return new Database(PG.getJdbcUrl(), PG.getUsername(), PG.getPassword());
    }
}
