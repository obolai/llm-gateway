package llm.gateway.route;

import llm.gateway.testsupport.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The breaker state machine in one place: five consecutive retryable failures
 * open it, the window is exactly 30 seconds, one probe is admitted after it,
 * and a lost probe re-arms instead of wedging the provider out forever.
 */
class CircuitBreakerTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-10-29T10:00:00Z"));
    private final CircuitBreaker breaker = CircuitBreaker.withClock(clock);

    private void tripOpen() {
        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD; i++) {
            breaker.recordFailure();
        }
    }

    @Test
    void opensAtExactlyFiveConsecutiveFailures() {
        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD - 1; i++) {
            breaker.recordFailure();
        }
        assertTrue(breaker.allows());
        assertTrue(breaker.state().equals("closed"));

        breaker.recordFailure();
        assertFalse(breaker.allows());
        assertTrue(breaker.state().equals("open"));
    }

    @Test
    void staysOpenUntilTheWindowElapsesThenAdmitsOneProbe() {
        tripOpen();
        clock.advance(Duration.ofSeconds(29));
        assertFalse(breaker.allows(), "29s into a 30s window the circuit is still open");
        assertTrue(breaker.state().equals("open"));

        clock.advance(Duration.ofSeconds(1));
        assertTrue(breaker.allows(), "after the window one probe caller is admitted");
        assertFalse(breaker.allows(), "a second concurrent caller must not get the probe slot");
        assertTrue(breaker.state().equals("half-open"));
    }

    @Test
    void successfulProbeClosesTheCircuit() {
        tripOpen();
        clock.advance(Duration.ofSeconds(30));
        assertTrue(breaker.allows());
        breaker.recordSuccess();
        assertTrue(breaker.allows());
        assertTrue(breaker.state().equals("closed"));
    }

    @Test
    void failedProbeReopensForAnotherWindow() {
        tripOpen();
        clock.advance(Duration.ofSeconds(30));
        assertTrue(breaker.allows());
        breaker.recordFailure();
        assertFalse(breaker.allows());
        assertTrue(breaker.state().equals("open"));
        clock.advance(Duration.ofSeconds(29));
        assertFalse(breaker.allows());
        clock.advance(Duration.ofSeconds(1));
        assertTrue(breaker.allows());
    }

    @Test
    void lostProbeRearmsAfterAnotherWindow() {
        // A probe whose request never reported must not wedge the provider
        // out permanently — after another window a new probe is admitted.
        tripOpen();
        clock.advance(Duration.ofSeconds(30));
        assertTrue(breaker.allows());
        // ...probe caller dies without reporting...
        clock.advance(Duration.ofSeconds(30));
        assertTrue(breaker.allows(), "a stale probe re-arms after its window");
    }

    @Test
    void successResetsTheConsecutiveCount() {
        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD - 1; i++) {
            breaker.recordFailure();
        }
        breaker.recordSuccess();
        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD - 1; i++) {
            breaker.recordFailure();
        }
        assertTrue(breaker.allows(), "interleaved successes keep the circuit closed");
    }
}
