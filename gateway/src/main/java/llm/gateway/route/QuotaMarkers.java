package llm.gateway.route;

import java.util.List;

/**
 * One provider's HTTP-429 quota markers. Matching is substring containment
 * over a bounded prefix of the response body: providers render their
 * exhaustion code as a dedicated field and again inside the message text,
 * so a bare code matches either rendering. Pure classification — reading
 * the prefix is the caller's job; this class does no I/O.
 */
public record QuotaMarkers(List<String> markers) {

    public QuotaMarkers {
        markers = List.copyOf(markers);
    }

    /** The classifier for a provider with no marker row: nothing matches. */
    public static QuotaMarkers none() {
        return new QuotaMarkers(List.of());
    }

    /** True when any marker occurs in the prefix (OR) — one match is enough
     * to classify the 429 as quota exhaustion. */
    public boolean matches(String bodyPrefix) {
        if (bodyPrefix == null || bodyPrefix.isEmpty()) {
            return false;
        }
        return markers.stream().anyMatch(bodyPrefix::contains);
    }
}
