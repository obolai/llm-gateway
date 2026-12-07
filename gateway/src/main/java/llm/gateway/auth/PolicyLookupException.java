package llm.gateway.auth;

/** The policy store could not be asked. Not a verdict on the key: the caller decides
 * what an unanswerable lookup means — the gateway still answers 401, and says why in the log. */
public final class PolicyLookupException extends RuntimeException {
    public PolicyLookupException(Throwable cause) {
        super("key policy lookup failed: " + cause, cause);
    }
}
