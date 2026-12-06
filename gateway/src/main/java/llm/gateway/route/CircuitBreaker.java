package llm.gateway.route;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-provider degradation memory: five consecutive retryable failures open
 * the circuit for 30 seconds, after which one probe request is admitted
 * (half-open). A successful probe closes the circuit; a failed one re-opens
 * it for another window. Provider 4xx responses never count — the provider
 * answered, so it is healthy.
 *
 * <p>This is a preference, never a pin: with no alternative provider the
 * caller still routes here with the circuit open. The view is per replica and
 * need not agree across replicas.
 */
public final class CircuitBreaker {

    public static final int FAILURE_THRESHOLD = 5;
    public static final Duration OPEN_WINDOW = Duration.ofSeconds(30);

    private enum Phase { CLOSED, OPEN, HALF_OPEN }

    /** The phase and the instant it began, swapped as a single object so no
     * reader can ever observe a new phase anchored to the previous phase's
     * window — the hybrid reading is what would admit two probes at once. */
    private record Window(Phase phase, Instant since) {
    }

    private final Clock clock;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicReference<Window> window;

    private CircuitBreaker(Clock clock) {
        this.clock = clock;
        this.window = new AtomicReference<>(new Window(Phase.CLOSED, clock.instant()));
    }

    public static CircuitBreaker withClock(Clock clock) {
        return new CircuitBreaker(clock);
    }

    /**
     * Whether this caller may use the provider. Once the open (or probe)
     * window elapses, the compare-and-swap admits exactly one caller as the
     * probe; a probe that never reports re-arms after another window.
     */
    public boolean allows() {
        Window current = window.get();
        if (current.phase() == Phase.CLOSED) {
            return true;
        }
        if (clock.instant().isBefore(current.since().plus(OPEN_WINDOW))) {
            return false;
        }
        return window.compareAndSet(current, new Window(Phase.HALF_OPEN, clock.instant()));
    }

    /** A completed, non-retryable response — closes the circuit. */
    public void recordSuccess() {
        consecutiveFailures.set(0);
        window.set(new Window(Phase.CLOSED, clock.instant()));
    }

    /** A retryable failure — counts toward opening; a failed probe re-opens. */
    public void recordFailure() {
        int failures = consecutiveFailures.incrementAndGet();
        if (failures >= FAILURE_THRESHOLD || window.get().phase() != Phase.CLOSED) {
            consecutiveFailures.set(0);
            window.set(new Window(Phase.OPEN, clock.instant()));
        }
    }

    /** Current observable state: "closed", "open", or "half-open". */
    public String state() {
        Window current = window.get();
        if (current.phase() == Phase.CLOSED) {
            return "closed";
        }
        boolean windowActive = clock.instant().isBefore(current.since().plus(OPEN_WINDOW));
        return windowActive && current.phase() == Phase.OPEN ? "open" : "half-open";
    }
}
