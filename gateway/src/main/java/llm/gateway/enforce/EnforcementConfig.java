package llm.gateway.enforce;

/**
 * The spend reserved per request before the provider is called, in
 * micro-USD, corrected to actual usage after the response. It must exceed
 * the price of a plausible small request — so a burst cannot slip under
 * the reservation between checks — while staying small enough that a
 * checked-then-abandoned request does not lock a large share of a budget
 * until its adjustment lands.
 */
public record EnforcementConfig(long estimateMicros) {
}
