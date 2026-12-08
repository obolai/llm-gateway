package llm.gateway;

/**
 * A request turned away before any provider was dialled. The client already
 * holds its answer; the outcome says why, for the request's line.
 */
record Refused(RequestOutcome outcome) implements Admission, Intake {
}
