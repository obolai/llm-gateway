package llm.control;

import java.io.IOException;
import java.io.InputStream;

/**
 * The admin panel shell: one static HTML page served at {@code GET /}. It is
 * read once at startup — a control-plane that cannot serve its own panel does
 * not start — and holds no data and no secrets; every value the page shows
 * arrives through the token-gated JSON routes.
 */
public final class PanelAsset {

    private PanelAsset() {
    }

    /** Reads the classpath bytes; the caller owns fail-closed startup. */
    public static byte[] load() throws IOException {
        try (InputStream in = PanelAsset.class.getResourceAsStream("/panel/index.html")) {
            if (in == null) {
                throw new IOException("/panel/index.html is not on the classpath");
            }
            return in.readAllBytes();
        }
    }
}
