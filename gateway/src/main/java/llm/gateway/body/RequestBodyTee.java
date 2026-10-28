package llm.gateway.body;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Reads the request body once, enforcing the size cap. The returned bytes are
 * what gets forwarded — the parser works on this copy, never a re-serialization
 * (spec D7).
 */
public final class RequestBodyTee {

    public static final int MAX_BYTES = 32 * 1024 * 1024;

    public record TeeResult(byte[] body, boolean truncated) {
    }

    private RequestBodyTee() {
    }

    public static TeeResult read(InputStream in) throws IOException {
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int n;
        while ((n = in.read(chunk)) != -1) {
            if (buffer.size() + n > MAX_BYTES) {
                return new TeeResult(new byte[0], true);
            }
            buffer.write(chunk, 0, n);
        }
        return new TeeResult(buffer.toByteArray(), false);
    }
}
