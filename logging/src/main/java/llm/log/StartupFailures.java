package llm.log;

import java.util.function.IntConsumer;

/**
 * The one startup-failure rule: write the line, exit with the fixed code, and
 * hand back the exception to throw — so control never continues past a failed
 * startup. Callers write {@code throw failures.fail(...)}.
 */
public final class StartupFailures {

    /** One exit code for every startup failure, so an operator greps one number. */
    private static final int EXIT_CODE = 2;

    private final Log bootstrap;
    private final IntConsumer exit;

    /** The service logger on stderr: the real process entry point. */
    public StartupFailures(String service) {
        this(Log.toStderr(service, LogLevel.INFO), System::exit);
    }

    /** Tests and embedders drive failures without a real process exit. */
    public StartupFailures(Log bootstrap, IntConsumer exit) {
        this.bootstrap = bootstrap;
        this.exit = exit;
    }

    /**
     * The service logger at the threshold the LOG_LEVEL value names (blank
     * means INFO), sharing the bootstrap logger's sink and clock. A value
     * that is not a level is itself a startup failure.
     */
    public Log loggerFor(String logLevel) {
        try {
            return bootstrap.withThreshold(LogLevel.parse(logLevel));
        } catch (IllegalArgumentException e) {
            throw fail(e.getMessage());
        }
    }

    public IllegalStateException fail(String detail) {
        return fail(detail, null);
    }

    /** Writes startup_failed at ERROR with the detail, exits, and returns what to throw. */
    public IllegalStateException fail(String detail, Throwable error) {
        bootstrap.log(LogLevel.ERROR, "startup_failed", error, "detail", detail);
        exit.accept(EXIT_CODE);
        return new IllegalStateException(detail, error);
    }
}
