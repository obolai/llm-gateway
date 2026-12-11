package llm.gateway.route;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Bounded body-prefix reading for 429 classification. Reads at most the
 * requested bytes, decodes UTF-8 leniently (malformed bytes become
 * replacement characters, never an exception — classification must not turn
 * a mangled body into a dropped one), and never closes the stream:
 * connection release belongs to the discard path that owns the body.
 */
public final class BodyPrefixes {

    /** The classification prefix size: quota markers and reset renderings
     * live well inside the first 4 KiB of a provider error body. */
    public static final int CLASSIFY_PREFIX_BYTES = 4096;

    private BodyPrefixes() {
    }

    public static String read(InputStream in, int maxBytes) throws IOException {
        byte[] buffer = new byte[maxBytes];
        int total = 0;
        while (total < maxBytes) {
            int read = in.read(buffer, total, maxBytes - total);
            if (read < 0) {
                break;
            }
            total += read;
        }
        return new String(buffer, 0, total, StandardCharsets.UTF_8);
    }
}
