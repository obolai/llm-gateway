package llm.control;

import llm.control.db.AuditRepository;
import llm.control.db.Database;
import llm.control.db.KeyRepository;
import llm.control.db.Migrations;
import llm.control.db.TeamRepository;
import llm.control.db.TestPg;
import llm.control.db.UsageRepository;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LlmCliTest {

    private static final Database DB = TestPg.database();
    private static AdminServer server;
    private static String base;

    @BeforeAll
    static void boot() throws Exception {
        new Migrations(DB).run();
        server = new AdminServer(0, "cli-token",
                new TeamRepository(DB), new KeyRepository(DB), new AuditRepository(DB),
                new UsageRepository(DB), LogCapture.silent());
        base = server.baseUrl();
    }

    @AfterAll
    static void stop() {
        server.close();
    }

    private static int cli(String... args) {
        return cliWith("cli-token", args);
    }

    /** The CLI with the given token, its stdout captured into {@link #lastOutput}. */
    private static int cliWith(String token, String... args) {
        PrintStream out = System.out;
        ByteArrayOutputStream captured = new ByteArrayOutputStream();
        System.setOut(new PrintStream(captured, true, StandardCharsets.UTF_8));
        try {
            return LlmCli.run(base, token, args);
        } finally {
            System.setOut(out);
            LlmCliTest.lastOutput = captured.toString(StandardCharsets.UTF_8);
        }
    }

    static String lastOutput;

    @Test
    void fullLifecycleThroughCli() {
        String team = "cli-team-" + System.nanoTime();
        assertEquals(0, cli("team", "create", "--name", team, "--monthly-budget", "20"));
        assertEquals(0, cli("key", "create", "--team", team, "--models", "glm-4.6,*", "--daily-budget", "5"));
        assertTrue(lastOutput.contains("sk-llm-") && lastOutput.contains("shown once"), lastOutput);
        assertEquals(0, cli("keys"));
        assertTrue(lastOutput.contains(team));
        long keyId = Long.parseLong(lastOutput.lines()
                .filter(l -> l.startsWith("key ") && l.contains(team))
                .findFirst().orElseThrow().replaceAll(".*key (\\d+).*", "$1"));
        assertEquals(0, cli("key", "revoke", String.valueOf(keyId)));
        assertTrue(lastOutput.contains("revoked"));
        assertEquals(0, cli("usage"));
        assertTrue(lastOutput.contains("no usage events") || lastOutput.contains("events"), lastOutput);
    }

    @Test
    void unknownCommandFailsWithUsage() {
        assertEquals(2, cli("bogus"));
        assertTrue(lastOutput.contains("usage:"));
    }

    @Test
    void non2xxPrintsTheAdminErrorAndExitsOne() {
        assertEquals(1, cli("key", "create", "--team", "no-such-team-" + System.nanoTime(),
                "--models", "glm-4.6"));
        assertTrue(lastOutput.contains("team_not_found"), lastOutput);
        assertTrue(lastOutput.contains("hint:"), lastOutput);

        assertEquals(1, cli("usage", "--day", "not-a-date"));
        assertTrue(lastOutput.contains("error 400"), lastOutput);
    }

    @Test
    void flagsInAnyPositionConvertDollarsExactly() {
        String team = "cli-flags-" + System.nanoTime();
        assertEquals(0, cli("team", "create", "--monthly-budget", "0.50", "--name", team));
        // Reversed flag order; 12.34 dollars must land as 1234 cents (decimal
        // shift, no double rounding).
        assertEquals(0, cli("key", "create", "--models", "glm-4.6,*", "--team", team,
                "--daily-budget", "12.34", "--rpm", "30"));

        assertEquals(0, cli("keys"));
        String keyLine = lastOutput.lines().filter(l -> l.contains(team)).findFirst().orElseThrow();
        assertTrue(keyLine.contains("dailyBudgetCents=1234"), keyLine);
        assertTrue(keyLine.contains("rpm=30"), keyLine);

        assertEquals(0, cli("teams"));
        String teamLine = lastOutput.lines().filter(l -> l.contains(team)).findFirst().orElseThrow();
        assertTrue(teamLine.contains("monthlyBudgetCents=50"), teamLine);

        assertEquals(0, cli("usage", "--team", team, "--day", "2026-01-02"));
        assertTrue(lastOutput.contains("no usage events"), lastOutput);
    }

    @Test
    void aTokenThatCannotBeSentStopsTheCliBeforeAnyRequest() {
        // The token rides the Authorization header. The JDK's refusal of a bad
        // header value quotes the whole value — the token, on the terminal —
        // so the token is checked first, and the message names no value.
        String marker = "SENTINEL_CLI_TOKEN_5c1d";

        assertEquals(2, cliWith("cli-token-" + marker + "\n", "teams"));

        assertEquals("FATAL: LLM_ADMIN_TOKEN is not a valid HTTP header value"
                + System.lineSeparator(), lastOutput);
        assertFalse(lastOutput.contains(marker), lastOutput);
    }

    @Test
    void argumentMistakesAreUsageErrors() {
        assertEquals(2, cli());
        assertEquals(2, cli("key"));
        assertEquals(2, cli("team", "create"));
        assertEquals(2, cli("key", "revoke"));
        assertEquals(2, cli("key", "revoke", "not-a-number"));
        assertEquals(2, cli("key", "revoke", "5", "extra"));
        assertEquals(2, cli("key", "create", "--team", "x", "--models", "m", "--bogus", "1"));
        assertEquals(2, cli("key", "create", "--team", "x", "--team", "y", "--models", "m"));
        assertEquals(2, cli("key", "create", "--team", "x", "--models", "m", "--daily-budget", "abc"));
        assertEquals(2, cli("key", "create", "--team", "x", "--models", "m", "--rpm", "abc"));
        assertEquals(2, cli("key", "create", "--team", "x", "--models", ","));
        assertEquals(2, cli("usage", "--team"));
        assertTrue(lastOutput.contains("usage:"), lastOutput);
    }
}
