package llm.control.db;

import java.sql.SQLException;

/**
 * Unchecked wrapper for SQLException, mirroring java.io.UncheckedIOException
 * (the JDK ships no SQL counterpart): repositories surface failures without
 * forcing throws clauses on every caller, while the cause stays inspectable.
 */
public class UncheckedSQLException extends RuntimeException {

    public UncheckedSQLException(String message, SQLException cause) {
        super(message, cause);
    }
}
