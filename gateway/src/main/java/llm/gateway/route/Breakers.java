package llm.gateway.route;

import java.time.Clock;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** One circuit breaker per provider name, created on first use. */
public final class Breakers {

    private final Clock clock;
    private final Map<String, CircuitBreaker> byProvider = new ConcurrentHashMap<>();

    public Breakers(Clock clock) {
        this.clock = clock;
    }

    public CircuitBreaker forProvider(String name) {
        return byProvider.computeIfAbsent(name, ignored -> CircuitBreaker.withClock(clock));
    }
}
