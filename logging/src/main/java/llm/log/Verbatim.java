package llm.log;

import java.util.Objects;

/**
 * A string the caller may log beyond the line's usual length cut: its length
 * is bounded by an explicit, sanctioned rule of the feature writing it, not
 * by the renderer's guard against accidental long values. Escaping and the
 * ASCII-only line rule still apply — only the cut is waived.
 */
public record Verbatim(String value) {

    public Verbatim {
        Objects.requireNonNull(value, "value");
    }
}
