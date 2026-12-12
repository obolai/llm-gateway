package llm.gateway.route;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Per-provider degradation memory. Five consecutive retryable failures that
 * are not 429s open the circuit for 30 seconds, after which exactly one probe
 * request is admitted per window (half-open); a lost probe re-arms after
 * another window. Closing takes honest recovery evidence: three consecutive
 * successful probes, all within the ten-minute window anchored at the first
 * success. A failed probe, or a window that lapses before the third success,
 * resets the streak and re-opens; a success arriving after the lapse is
 * discarded, not re-anchored.
 *
 * <p>A 429 is not a thirty-second problem. Each 429 parks the provider in a
 * backoff that escalates with consecutive 429s — 30 s, 2 m, 10 m, then a
 * steady 30 m — and that streak survives non-429 failures (those keep the
 * ordinary accounting above) and resets on any success. Outcomes arriving
 * mid-park are absorbed; at expiry the ordinary half-open probe applies: a
 * 429 there escalates to the next slot, a success starts a fresh recovery
 * streak.
 *
 * <p>This is a preference, never a pin: with no alternative provider the
 * caller still routes here with the circuit open. The view is per replica
 * and need not agree across replicas.
 */
public final class CircuitBreaker {

    public static final int FAILURE_THRESHOLD = 5;
    public static final Duration OPEN_WINDOW = Duration.ofSeconds(30);
    public static final int RECOVERY_PROBES = 3;
    public static final Duration RECOVERY_WINDOW = Duration.ofMinutes(10);

    /** The one status that parks instead of opening: rate and quota limits
     * heal on their own schedule, not in 30 seconds. */
    public static final int TOO_MANY_REQUESTS = 429;

    public static final Duration BACKOFF_SLOT_1 = Duration.ofSeconds(30);
    public static final Duration BACKOFF_SLOT_2 = Duration.ofMinutes(2);
    public static final Duration BACKOFF_SLOT_3 = Duration.ofMinutes(10);
    public static final Duration BACKOFF_STEADY = Duration.ofMinutes(30);

    private enum Phase { CLOSED, OPEN, HALF_OPEN, BACKOFF }

    /** The phase and every instant anchored to it, swapped as one object so
     * no reader can observe a new phase against the previous phase's anchors
     * — the hybrid reading is what would admit two probes at once.
     * Invariants: streak > 0 exactly when recoveryAnchor != null;
     * backoffUntil != null exactly in BACKOFF. */
    private record State(Phase phase, Instant since, int streak, Instant recoveryAnchor,
                         Instant backoffUntil) {

        static State closed(Instant at) {
            return new State(Phase.CLOSED, at, 0, null, null);
        }

        /** A re-open: fresh 30-second window, no recovery progress. */
        static State open(Instant at) {
            return new State(Phase.OPEN, at, 0, null, null);
        }
    }

    private final Clock clock;
    private final AtomicInteger consecutiveFailures = new AtomicInteger();
    private final AtomicInteger consecutive429s = new AtomicInteger();
    private final AtomicReference<State> state;

    private CircuitBreaker(Clock clock) {
        this.clock = clock;
        this.state = new AtomicReference<>(State.closed(clock.instant()));
    }

    public static CircuitBreaker withClock(Clock clock) {
        return new CircuitBreaker(clock);
    }

    /**
     * Whether this caller may use the provider. Once the open (or backoff)
     * window elapses, the compare-and-swap admits exactly one caller as the
     * probe; a probe that never reports re-arms after another window.
     */
    public boolean allows() {
        State current = state.get();
        Instant now = clock.instant();
        switch (current.phase()) {
            case CLOSED:
                return true;
            case OPEN, HALF_OPEN:
                if (now.isBefore(current.since().plus(OPEN_WINDOW))) {
                    return false;
                }
                // Recovery progress rides the admission: the probe's report
                // reads the streak and anchor back from the half-open state.
                return state.compareAndSet(current, new State(Phase.HALF_OPEN, now,
                        current.streak(), current.recoveryAnchor(), null));
            default:
                if (now.isBefore(current.backoffUntil())) {
                    return false;
                }
                // Fresh evidence only — an elapsed backoff carries no
                // recovery progress into its probe.
                return state.compareAndSet(current,
                        new State(Phase.HALF_OPEN, now, 0, null, null));
        }
    }

    /**
     * A completed, non-retryable response. Any success resets both failure
     * streaks; while recovery is in progress it is one of the three probe
     * successes that close, and the first of them anchors the recovery
     * window. A success arriving mid-backoff is absorbed — only the probe
     * at expiry is evidence.
     */
    public void recordSuccess() {
        Instant now = clock.instant();
        State current = state.get();
        if (parked(current, now)) {
            return;
        }
        consecutiveFailures.set(0);
        consecutive429s.set(0);
        if (current.phase() == Phase.CLOSED) {
            return;
        }
        if (current.streak() > 0 && now.isAfter(current.recoveryAnchor().plus(RECOVERY_WINDOW))) {
            // Lapsed: the late success is discarded, never re-anchored.
            state.set(State.open(now));
            return;
        }
        int streak = current.streak() + 1;
        if (streak >= RECOVERY_PROBES) {
            state.set(State.closed(now));
            return;
        }
        state.set(new State(Phase.OPEN, now, streak,
                current.streak() == 0 ? now : current.recoveryAnchor(), null));
    }

    /** A retryable failure with no status to classify — the dial itself
     * failed. Ordinary accounting: it counts toward opening and re-opens an
     * in-progress probe, without touching the 429 streak; a failure arriving
     * mid-backoff is absorbed, because nothing demotes a park to the
     * 30-second window. */
    public void recordFailure() {
        Instant now = clock.instant();
        State current = state.get();
        if (parked(current, now)) {
            return;
        }
        int failures = consecutiveFailures.incrementAndGet();
        if (failures >= FAILURE_THRESHOLD || current.phase() != Phase.CLOSED) {
            consecutiveFailures.set(0);
            state.set(State.open(now));
        }
    }

    /** A retryable failure the provider answered with this status: a 429
     * parks in the escalating backoff; every other status keeps ordinary
     * accounting. */
    public void recordFailure(int status) {
        if (status == TOO_MANY_REQUESTS) {
            record429();
        } else {
            recordFailure();
        }
    }

    /** Parks in the backoff the consecutive-429 count has earned. A 429
     * arriving mid-park is absorbed — escalation happens at expiry probes. */
    private void record429() {
        Instant now = clock.instant();
        State current = state.get();
        if (parked(current, now)) {
            return;
        }
        consecutiveFailures.set(0);
        int count = consecutive429s.incrementAndGet();
        state.set(new State(Phase.BACKOFF, now, 0, null, now.plus(backoffFor(count))));
    }

    /** 30 s, 2 m, 10 m — then the 30 m steady cadence, slot four and beyond. */
    private static Duration backoffFor(int consecutiveRateLimits) {
        return switch (consecutiveRateLimits) {
            case 1 -> BACKOFF_SLOT_1;
            case 2 -> BACKOFF_SLOT_2;
            case 3 -> BACKOFF_SLOT_3;
            default -> BACKOFF_STEADY;
        };
    }

    private static boolean parked(State current, Instant now) {
        return current.phase() == Phase.BACKOFF && now.isBefore(current.backoffUntil());
    }

    /** The operator's manual resume lever: clears every streak, failure
     * count, and backoff, returning to closed — the next request is ordinary
     * traffic through a healthy-looking provider. */
    public void reset() {
        consecutiveFailures.set(0);
        consecutive429s.set(0);
        state.set(State.closed(clock.instant()));
    }

    /** Current observable state: "closed", "open", "half-open", or "backoff". */
    public String state() {
        return snapshot().state();
    }

    /** The rendering view of this breaker: the observable state name, the
     * recovery streak (of the three that close), and the backoff expiry
     * while parked — null in every other state. */
    public Snapshot snapshot() {
        State current = state.get();
        Instant now = clock.instant();
        String name = switch (current.phase()) {
            case CLOSED -> "closed";
            case OPEN -> now.isBefore(current.since().plus(OPEN_WINDOW)) ? "open" : "half-open";
            case HALF_OPEN -> "half-open";
            case BACKOFF -> now.isBefore(current.backoffUntil()) ? "backoff" : "half-open";
        };
        Instant backoffUntil = current.phase() == Phase.BACKOFF && "backoff".equals(name)
                ? current.backoffUntil() : null;
        return new Snapshot(name, current.streak(), backoffUntil);
    }

    /** One provider's breaker at one instant, for rendering. */
    public record Snapshot(String state, int streak, Instant backoffUntil) {
    }
}
