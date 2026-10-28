package llm.gateway;

import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/** Minimal Prometheus text-format registry — no framework (spec D3). */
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

    public void streamsActive(boolean up) {
        activeStreams.addAndGet(up ? 1 : -1);
    }

    public String render() {
        StringBuilder out = new StringBuilder();
        out.append("# TYPE gateway_requests_total counter\n");
        out.append("# TYPE gateway_usage_events_total counter\n");
        new TreeMap<>(counters).forEach((key, adder) ->
                out.append(key).append(' ').append(adder.sum()).append('\n'));
        out.append("# TYPE gateway_streams_active gauge\n")
                .append("gateway_streams_active ").append(activeStreams.get()).append('\n');
        return out.toString();
    }
}
