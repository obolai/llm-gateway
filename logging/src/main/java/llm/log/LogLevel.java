package llm.log;

/** The four levels a line can carry, least to most severe. */
public enum LogLevel {
    DEBUG, INFO, WARN, ERROR;

    private static final String ACCEPTED = "DEBUG, INFO, WARN, ERROR";

    /**
     * Reads a LOG_LEVEL value: trimmed, ASCII case-insensitive; null or blank
     * means INFO; anything else is a configuration error, never a guess.
     */
    public static LogLevel parse(String value) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty()) {
            return INFO;
        }
        String folded = asciiUppercase(trimmed);
        for (LogLevel level : values()) {
            if (level.name().equals(folded)) {
                return level;
            }
        }
        throw new IllegalArgumentException(
                "LOG_LEVEL '" + LogJson.echo(trimmed) + "' is not one of " + ACCEPTED);
    }

    /** A threshold admits its own level and every more severe one. */
    public boolean admits(LogLevel level) {
        return level.ordinal() >= ordinal();
    }

    /** ASCII-only uppercasing: a value with non-ASCII letters never matches a level name. */
    private static String asciiUppercase(String value) {
        StringBuilder folded = new StringBuilder(value.length());
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            folded.append(c >= 'a' && c <= 'z' ? (char) (c - ('a' - 'A')) : c);
        }
        return folded.toString();
    }
}
