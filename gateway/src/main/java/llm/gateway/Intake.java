package llm.gateway;

/**
 * The result of taking a request in: its key is identified and its body read
 * in full, or it was refused before either could be settled. Whether what was
 * received may be forwarded is the rest of admission's call.
 */
sealed interface Intake permits Refused, Received {
}
