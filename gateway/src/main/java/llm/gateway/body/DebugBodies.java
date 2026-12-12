package llm.gateway.body;

import llm.log.Log;
import llm.log.Verbatim;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;

/**
 * The opt-in body debugger. When enabled, a served request leaves one DEBUG
 * line carrying its request body as admitted and one carrying its response
 * body as copied to the client — the accumulated frames when the answer is a
 * stream. Each line's text is capped at {@link #MAX_BODY_BYTES} with a marker
 * naming the truncation and the full size, and headers never ride either
 * line: headers are where keys live.
 */
public final class DebugBodies {

    /** One logged body never exceeds this many bytes; the marker names the rest. */
    public static final int MAX_BODY_BYTES = 64 * 1024;

    private final boolean enabled;
    private final int maxBodyBytes;

    public DebugBodies(boolean enabled) {
        this(enabled, MAX_BODY_BYTES);
    }

    public DebugBodies(boolean enabled, int maxBodyBytes) {
        this.enabled = enabled;
        this.maxBodyBytes = maxBodyBytes;
    }

    public boolean enabled() {
        return enabled;
    }

    /**
     * One line carrying the body exactly as it was admitted — the client's
     * bytes, before any routing re-addresses the model field. A ruled-off
     * level skips building the line's text at all.
     */
    public void requestBody(Log requestLog, byte[] body) {
        if (enabled && requestLog.isDebugEnabled()) {
            line(requestLog, "debug_request_body", body, body.length, maxBodyBytes);
        }
    }

    /** A capture for one response: fed every byte as it is copied out, emitted once when the copy ends. */
    public Capture responseCapture() {
        return new Capture(enabled, maxBodyBytes);
    }

    /** The capped text of a body: its first bytes, plus a marker when more were left out. */
    private static void line(Log requestLog, String event, byte[] captured, long fullBytes, int maxBodyBytes) {
        int kept = (int) Math.min(captured.length, maxBodyBytes);
        StringBuilder text = new StringBuilder(kept + 64);
        text.append(new String(captured, 0, kept, StandardCharsets.UTF_8));
        if (fullBytes > maxBodyBytes) {
            text.append("\n[truncated: first ").append(maxBodyBytes)
                    .append(" of ").append(fullBytes).append(" bytes]");
        }
        requestLog.debug(event, "body", new Verbatim(text.toString()), "bytes", fullBytes);
    }

    /**
     * What one response's copy kept: the bytes that went by, up to the cap,
     * and the count of all of them. A response the flag is off for writes
     * nothing and keeps nothing — not even the buffer — and a stream that
     * today passes unbuffered gains at most the cap of capture, and only
     * while debugging is on. A ruled-off level (the line would not render)
     * skips building the text at all.
     */
    public static final class Capture {

        private final boolean active;
        private final int maxBodyBytes;
        private ByteArrayOutputStream buffer;
        private long totalBytes;

        private Capture(boolean active, int maxBodyBytes) {
            this.active = active;
            this.maxBodyBytes = maxBodyBytes;
        }

        /** Counts a chunk that went by and keeps it, up to the cap. */
        public void write(byte[] chunk, int n) {
            if (!active) {
                return;
            }
            totalBytes += n;
            if (buffer == null) {
                buffer = new ByteArrayOutputStream();
            }
            int room = maxBodyBytes - buffer.size();
            if (room > 0) {
                buffer.write(chunk, 0, Math.min(n, room));
            }
        }

        /** The capture's one line, written when the response copy ends — whole, cut short, whatever arrived. */
        public void emit(Log requestLog) {
            if (active && requestLog.isDebugEnabled()) {
                line(requestLog, "debug_response_body",
                        buffer == null ? new byte[0] : buffer.toByteArray(), totalBytes, maxBodyBytes);
            }
        }
    }
}
