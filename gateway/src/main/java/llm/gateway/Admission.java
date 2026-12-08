package llm.gateway;

/**
 * Whether a request may be forwarded — with everything the forward needs —
 * or was turned away, its answer already written to the client. A refused
 * request is never metered: nothing was forwarded.
 */
sealed interface Admission permits Refused, Admitted {
}
