package llm.gateway;

import java.io.IOException;

/**
 * The client left after the provider answered: carries what was known, and the
 * original IOException. Thrown past the metering block, which must still run;
 * the handler then writes the line and rethrows the original failure.
 */
final class ClientGone extends RuntimeException {

    private final RequestOutcome outcome;

    ClientGone(RequestOutcome outcome, IOException cause) {
        super(cause);
        this.outcome = outcome;
    }

    RequestOutcome outcome() {
        return outcome;
    }

    IOException cause() {
        return (IOException) getCause();
    }
}
