package llm.gateway.route;

import llm.gateway.testsupport.MutableClock;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The breaker state machine in one place: five consecutive non-429 failures
 * open it, the window is exactly 30 seconds, one probe is admitted after it,
 * closing takes three probe successes inside a ten-minute recovery window,
 * each consecutive 429 parks in an escalating backoff (30 s, 2 m, 10 m, then
 * a steady 30 m), and a lost probe re-arms instead of wedging the provider
 * out forever.
 */
class CircuitBreakerTest {

    private final MutableClock clock = new MutableClock(Instant.parse("2026-10-29T10:00:00Z"));
    private final CircuitBreaker breaker = CircuitBreaker.withClock(clock);

    private void tripOpen() {
        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD; i++) {
            breaker.recordFailure();
        }
    }

    /** Advance exactly to the current backoff expiry. */
    private void elapsePark() {
        clock.advance(Duration.between(clock.instant(), breaker.snapshot().backoffUntil()));
    }

    /** How many of {@code threads} simultaneous callers allows() admits. */
    private int concurrentlyAdmitted(int threads) throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(threads);
        AtomicInteger admitted = new AtomicInteger();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        try {
            for (int i = 0; i < threads; i++) {
                pool.submit(() -> {
                    barrier.await();
                    if (breaker.allows()) {
                        admitted.incrementAndGet();
                    }
                    return null;
                });
            }
        } finally {
            pool.shutdown();
            assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
        }
        return admitted.get();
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
    void oneSuccessfulProbeDoesNotClose() {
        // The inverse of the old one-probe close: a single success is weak
        // evidence, so the circuit re-opens and keeps probing.
        tripOpen();
        clock.advance(CircuitBreaker.OPEN_WINDOW);
        assertTrue(breaker.allows());
        breaker.recordSuccess();
        assertFalse(breaker.allows(), "one success is not recovery evidence — the next probe waits");
        assertTrue(breaker.state().equals("open"));
        assertEquals(1, breaker.snapshot().streak());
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

    @Test
    void threeConsecutiveProbeSuccessesWithinTheRecoveryWindowClose() {
        tripOpen();
        for (int i = 1; i <= CircuitBreaker.RECOVERY_PROBES; i++) {
            clock.advance(CircuitBreaker.OPEN_WINDOW);
            assertTrue(breaker.allows());
            breaker.recordSuccess();
            assertEquals(i == CircuitBreaker.RECOVERY_PROBES ? "closed" : "open", breaker.state());
            assertEquals(i == CircuitBreaker.RECOVERY_PROBES ? 0 : i, breaker.snapshot().streak());
        }
        assertTrue(breaker.allows());
    }

    @Test
    void aFlappingUpstreamNeverCloses() {
        tripOpen();
        for (int cycle = 0; cycle < 6; cycle++) {
            clock.advance(CircuitBreaker.OPEN_WINDOW);
            assertTrue(breaker.allows());
            if (cycle % 2 == 0) {
                breaker.recordSuccess();
            } else {
                breaker.recordFailure();
            }
            assertEquals("open", breaker.state(), "cycle " + cycle + " must not close");
            assertFalse(breaker.allows());
        }
    }

    @Test
    void aLapsedRecoveryWindowResetsTheStreakAndDiscardsTheLateSuccess() {
        tripOpen();
        clock.advance(CircuitBreaker.OPEN_WINDOW);
        assertTrue(breaker.allows());
        breaker.recordSuccess(); // streak 1 — anchors the recovery window
        clock.advance(CircuitBreaker.OPEN_WINDOW);
        assertTrue(breaker.allows());
        breaker.recordSuccess(); // streak 2
        // Land the third probe past anchor + 10 min (the second sits at
        // anchor + 30 s — each success re-anchors the probe window).
        clock.advance(CircuitBreaker.RECOVERY_WINDOW.plusSeconds(1)
                .minus(CircuitBreaker.OPEN_WINDOW));
        assertTrue(breaker.allows());
        breaker.recordSuccess(); // late — discarded, not re-anchored
        assertEquals("open", breaker.state());
        assertEquals(0, breaker.snapshot().streak());
        // The next three close: the late success counted for nothing.
        for (int i = 0; i < CircuitBreaker.RECOVERY_PROBES; i++) {
            clock.advance(CircuitBreaker.OPEN_WINDOW);
            assertTrue(breaker.allows());
            breaker.recordSuccess();
            assertEquals(i == CircuitBreaker.RECOVERY_PROBES - 1 ? "closed" : "open", breaker.state());
        }
    }

    @Test
    void aSuccessLandingExactlyAtTheWindowBoundaryCloses() {
        // The recovery window is inclusive: a third success at exactly
        // anchor + 10 min closes, where one second later would lapse and
        // discard it. The boundary is the machine's, not an artifact of how
        // the clock advances to it.
        tripOpen();
        clock.advance(CircuitBreaker.OPEN_WINDOW);
        assertTrue(breaker.allows());
        breaker.recordSuccess(); // streak 1 — anchors the recovery window
        clock.advance(CircuitBreaker.OPEN_WINDOW);
        assertTrue(breaker.allows());
        breaker.recordSuccess(); // streak 2, at anchor + 30 s
        clock.advance(CircuitBreaker.RECOVERY_WINDOW.minus(CircuitBreaker.OPEN_WINDOW));
        assertTrue(breaker.allows());
        breaker.recordSuccess(); // exactly anchor + RECOVERY_WINDOW
        assertEquals("closed", breaker.state());
    }

    @Test
    void aThirdSuccessExactlyAtTheWindowBoundaryCloses() {
        tripOpen();
        clock.advance(CircuitBreaker.OPEN_WINDOW);
        assertTrue(breaker.allows());
        breaker.recordSuccess(); // streak 1 — anchors the recovery window
        clock.advance(CircuitBreaker.OPEN_WINDOW);
        assertTrue(breaker.allows());
        breaker.recordSuccess(); // streak 2, at anchor + 30 s
        // The third lands exactly on anchor + 10 m. The lapse check is a
        // strict isAfter, so the window is inclusive: this success counts
        // and closes — one nanosecond later it would be discarded instead.
        clock.advance(CircuitBreaker.RECOVERY_WINDOW.minus(CircuitBreaker.OPEN_WINDOW));
        assertTrue(breaker.allows());
        breaker.recordSuccess();
        assertEquals("closed", breaker.state());
    }

    @Test
    void a429FromClosedParksInBackoffImmediately() {
        breaker.recordFailure(429);
        assertEquals("backoff", breaker.state());
        assertFalse(breaker.allows(), "a parked breaker denies exactly like an open one");
        assertEquals(clock.instant().plus(CircuitBreaker.BACKOFF_SLOT_1),
                breaker.snapshot().backoffUntil());
        clock.advance(CircuitBreaker.BACKOFF_SLOT_1.minusSeconds(1));
        assertFalse(breaker.allows(), "one second before expiry the park holds");
        clock.advance(Duration.ofSeconds(1));
        assertTrue(breaker.allows(), "at expiry exactly one probe caller is admitted");
    }

    @Test
    void eachConsecutive429EscalatesThroughTheSchedule() {
        breaker.recordFailure(429); // 1st — 30 s
        assertParkedFor(CircuitBreaker.BACKOFF_SLOT_1);
        // Every expiry probe that answers 429 escalates one slot.
        assertExpiryProbe429ParksFor(CircuitBreaker.BACKOFF_SLOT_2); // 2nd — 2 m
        assertExpiryProbe429ParksFor(CircuitBreaker.BACKOFF_SLOT_3); // 3rd — 10 m
        assertExpiryProbe429ParksFor(CircuitBreaker.BACKOFF_STEADY); // 4th — the 30 m cap
    }

    @Test
    void beyondTheCapTheBackoffStaysAtThirtyMinutes() {
        breaker.recordFailure(429);
        for (int i = 0; i < 4; i++) { // climb to the cap and one past it
            elapsePark();
            assertTrue(breaker.allows());
            breaker.recordFailure(429);
        }
        assertEquals(clock.instant().plus(CircuitBreaker.BACKOFF_STEADY),
                breaker.snapshot().backoffUntil());
        for (int i = 0; i < 2; i++) { // slot 4 and beyond: steady 30 m probing
            elapsePark();
            assertTrue(breaker.allows(), "probing continues at the steady cadence");
            breaker.recordFailure(429);
            assertEquals(clock.instant().plus(CircuitBreaker.BACKOFF_STEADY),
                    breaker.snapshot().backoffUntil());
        }
    }

    @Test
    void non429FailuresKeepOrdinaryAccountingWhileThe429StreakSurvives() {
        breaker.recordFailure(429); // 429 streak 1 — park 30 s
        elapsePark();
        assertTrue(breaker.allows());
        breaker.recordFailure(503); // non-429 failed probe — ordinary re-open
        assertEquals("open", breaker.state());
        clock.advance(CircuitBreaker.OPEN_WINDOW);
        assertTrue(breaker.allows());
        breaker.recordFailure(429); // the earlier 429 still counts — slot 2
        assertEquals("backoff", breaker.state());
        assertEquals(clock.instant().plus(CircuitBreaker.BACKOFF_SLOT_2),
                breaker.snapshot().backoffUntil());
    }

    @Test
    void anySuccessAtTheExpiryProbeResetsThe429Streak() {
        breaker.recordFailure(429);
        elapsePark();
        assertTrue(breaker.allows());
        breaker.recordSuccess(); // resets the 429 streak; recovery streak 1
        clock.advance(CircuitBreaker.OPEN_WINDOW);
        assertTrue(breaker.allows());
        breaker.recordFailure(429); // fresh streak — slot 1 again, not slot 2
        assertEquals("backoff", breaker.state());
        assertEquals(clock.instant().plus(CircuitBreaker.BACKOFF_SLOT_1),
                breaker.snapshot().backoffUntil());
    }

    @Test
    void outcomesArrivingMidBackoffAreAbsorbed() {
        breaker.recordFailure(429);
        Instant parkedUntil = breaker.snapshot().backoffUntil();
        clock.advance(Duration.ofSeconds(5));
        breaker.recordSuccess();
        breaker.recordFailure(503);
        breaker.recordFailure(429); // no escalation mid-park
        assertEquals("backoff", breaker.state());
        assertEquals(parkedUntil, breaker.snapshot().backoffUntil());
        elapsePark();
        assertTrue(breaker.allows(), "the park never moved");
        breaker.recordFailure(429); // the absorbed 429 did not count — slot 2
        assertEquals(clock.instant().plus(CircuitBreaker.BACKOFF_SLOT_2),
                breaker.snapshot().backoffUntil());
    }

    @Test
    void resetClearsABackedOffBreaker() {
        breaker.recordFailure(429);
        assertEquals("backoff", breaker.state());
        breaker.reset();
        assertEquals("closed", breaker.state());
        assertTrue(breaker.allows());
        breaker.recordFailure(429); // the 429 streak is gone — slot 1 again
        assertEquals(clock.instant().plus(CircuitBreaker.BACKOFF_SLOT_1),
                breaker.snapshot().backoffUntil());
    }

    @Test
    void resetClearsTheConsecutiveFailureCount() {
        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD - 1; i++) {
            breaker.recordFailure();
        }
        breaker.reset();
        for (int i = 0; i < CircuitBreaker.FAILURE_THRESHOLD - 1; i++) {
            breaker.recordFailure();
        }
        assertTrue(breaker.allows(), "the failure count restarted at zero");
    }

    @Test
    void resetReturnsAMidRecoveryBreakerToClosed() {
        tripOpen();
        clock.advance(CircuitBreaker.OPEN_WINDOW);
        assertTrue(breaker.allows());
        breaker.recordSuccess();
        assertEquals(1, breaker.snapshot().streak());
        breaker.reset();
        CircuitBreaker.Snapshot after = breaker.snapshot();
        assertEquals("closed", after.state());
        assertEquals(0, after.streak());
        assertNull(after.backoffUntil());
        assertTrue(breaker.allows());
    }

    @Test
    void snapshotRendersEveryStateShape() {
        CircuitBreaker.Snapshot closed = breaker.snapshot();
        assertEquals("closed", closed.state());
        assertEquals(0, closed.streak());
        assertNull(closed.backoffUntil());

        tripOpen();
        assertEquals("open", breaker.snapshot().state());

        clock.advance(CircuitBreaker.OPEN_WINDOW);
        breaker.allows();
        assertEquals("half-open", breaker.snapshot().state());

        breaker.recordFailure(429);
        CircuitBreaker.Snapshot parked = breaker.snapshot();
        assertEquals("backoff", parked.state());
        assertEquals(clock.instant().plus(CircuitBreaker.BACKOFF_SLOT_1), parked.backoffUntil());
    }

    @Test
    void concurrentCallersAtWindowExpiryAdmitExactlyOneProbe() throws Exception {
        // Phase and its window anchor must move as one object. If they were
        // separate writes, a racing caller could observe the fresh half-open
        // phase against the stale anchor, decide the window had already
        // elapsed, and take a second probe slot.
        tripOpen();
        clock.advance(CircuitBreaker.OPEN_WINDOW);
        assertEquals(1, concurrentlyAdmitted(16), "exactly one probe caller is admitted at expiry");
    }

    @Test
    void concurrentCallersAtBackoffExpiryAdmitExactlyOneProbe() throws Exception {
        // The same single-admission guarantee at the backoff expiry: phase
        // and backoff-until move as one object or two probes could fly.
        breaker.recordFailure(429);
        clock.advance(CircuitBreaker.BACKOFF_SLOT_1);
        assertEquals(1, concurrentlyAdmitted(16),
                "exactly one probe caller is admitted when the backoff elapses");
    }

    private void assertParkedFor(Duration slot) {
        assertEquals("backoff", breaker.state());
        assertFalse(breaker.allows());
        assertEquals(clock.instant().plus(slot), breaker.snapshot().backoffUntil());
    }

    private void assertExpiryProbe429ParksFor(Duration slot) {
        elapsePark();
        assertTrue(breaker.allows(), "backoff expiry admits exactly one probe");
        breaker.recordFailure(429);
        assertParkedFor(slot);
    }
}
