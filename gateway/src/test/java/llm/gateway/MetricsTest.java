package llm.gateway;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

class MetricsTest {

    @Test
    void rendersPrometheusTextFormatWithCountersAndGauge() {
        Metrics metrics = new Metrics();
        metrics.request(200);
        metrics.request(200);
        metrics.request(413);
        metrics.usageEvent();
        metrics.usageEventDropped();
        metrics.streamsActive(true);

        String rendered = metrics.render();

        assertTrue(rendered.contains("# TYPE gateway_requests_total counter"));
        assertTrue(rendered.contains("gateway_requests_total{status=\"200\"} 2"));
        assertTrue(rendered.contains("gateway_requests_total{status=\"413\"} 1"));
        assertTrue(rendered.contains("gateway_usage_events_total 1"));
        assertTrue(rendered.contains("gateway_usage_events_dropped_total 1"));
        assertTrue(rendered.contains("gateway_streams_active 1"));
    }

    @Test
    void breakerTransitionsRenderPerProviderAndState() {
        Metrics metrics = new Metrics();
        metrics.breakerTransition("glm", "open");
        metrics.breakerTransition("glm", "open");
        metrics.breakerTransition("deepseek", "backoff");

        String rendered = metrics.render();

        assertTrue(rendered.contains("# TYPE gateway_breaker_transitions_total counter"));
        assertTrue(rendered.contains("gateway_breaker_transitions_total{provider=\"glm\",state=\"open\"} 2"));
        assertTrue(rendered.contains("gateway_breaker_transitions_total{provider=\"deepseek\",state=\"backoff\"} 1"));
    }

    @Test
    void breakerLabelValuesEscapeExpositionMetacharacters() {
        // A registry-authored provider name carrying a quote must not corrupt
        // the exposition line — labels escape backslash, quote, and newline.
        Metrics metrics = new Metrics();
        metrics.breakerTransition("gl\"m", "open");
        String rendered = metrics.render();
        assertTrue(rendered.contains("gateway_breaker_transitions_total{provider=\"gl\\\"m\",state=\"open\"} 1"),
                rendered);
    }
}
