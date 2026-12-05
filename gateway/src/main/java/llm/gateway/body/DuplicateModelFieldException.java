package llm.gateway.body;

/**
 * The request body carries more than one top-level string {@code model} field.
 * Which occurrence a JSON parser honors is undefined, so the gateway refuses
 * the body rather than authorize one occurrence and rewrite another.
 */
public final class DuplicateModelFieldException extends RuntimeException {

    public DuplicateModelFieldException() {
        super();
    }
}
