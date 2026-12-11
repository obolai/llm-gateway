package llm.gateway;

import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/** Minimal Prometheus text-format registry — no framework. */
public final class Metrics {

    private final ConcurrentHashMap<String, LongAdder> counters = new ConcurrentHashMap<>();
    private final AtomicInteger activeStreams = new AtomicInteger();

    public void request(int status) {
        counters.computeIfAbsent("gateway_requests_total{status=\"" + status + "\"}",
                k -> new LongAdder()).increment();
    }

    public void usageEvent() {
        counters.computeIfAbsent("gateway_usage_events_total", k -> new LongAdder()).increment();
    }

    /** A usage event that could not be appended to the ledger stream; the request it metered still succeeded. */
    public void usageEventDropped() {
        counters.computeIfAbsent("gateway_usage_events_dropped_total", k -> new LongAdder()).increment();
    }

    /** Redis could not be asked about a key's request rate; it degraded to unlimited for that check. */
    public void enforcementDegraded() {
        counters.computeIfAbsent("gateway_enforcement_degraded_total", k -> new LongAdder()).increment();
    }

    /** A budget tier crossed its soft-alert utilization on an admitted request. */
    public void budgetSoftAlert() {
        counters.computeIfAbsent("gateway_budget_soft_alerts_total", k -> new LongAdder()).increment();
    }

    /** A post-response budget correction could not be applied to the counters. */
    public void budgetAdjustFailure() {
        counters.computeIfAbsent("gateway_budget_adjust_failures_total", k -> new LongAdder()).increment();
    }

    /** One observable circuit-breaker state change — into open, half-open, closed, or backoff. */
    public void breakerTransition(String provider, String state) {
        counters.computeIfAbsent("gateway_breaker_transitions_total{provider=\""
                + labelValue(provider) + "\",state=\"" + labelValue(state) + "\"}", k -> new LongAdder()).increment();
    }

    /** A label value the exposition format can carry: backslash, quote, and newline escaped. */
    private static String labelValue(String raw) {
        return raw.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    public void streamsActive(boolean up) {
        activeStreams.addAndGet(up ? 1 : -1);
    }

    public String render() {
        StringBuilder out = new StringBuilder();
        out.append("# TYPE gateway_requests_total counter\n");
        out.append("# TYPE gateway_usage_events_total counter\n");
        out.append("# TYPE gateway_usage_events_dropped_total counter\n");
        out.append("# TYPE gateway_enforcement_degraded_total counter\n");
        out.append("# TYPE gateway_budget_soft_alerts_total counter\n");
        out.append("# TYPE gateway_budget_adjust_failures_total counter\n");
        out.append("# TYPE gateway_breaker_transitions_total counter\n");
        new TreeMap<>(counters).forEach((key, adder) ->
                out.append(key).append(' ').append(adder.sum()).append('\n'));
        out.append("# TYPE gateway_streams_active gauge\n")
                .append("gateway_streams_active ").append(activeStreams.get()).append('\n');
        return out.toString();
    }
}
