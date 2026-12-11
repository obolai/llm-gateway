package llm.gateway.route;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The classification prefix read is bounded on both ends: it never asks the
 * stream for more than the cap — error bodies are small, but a runaway read
 * on the discard path would buffer provider responses for nothing — and it
 * never closes, because connection release belongs to the discard path that
 * owns the body.
 */
class BodyPrefixesTest {

    /** Counts the bytes actually handed out, and remembers any close. */
    private static final class TrackingInputStream extends InputStream {
        private final InputStream delegate;
        private int consumed;
        private boolean closed;

        TrackingInputStream(InputStream delegate) {
            this.delegate = delegate;
        }

        @Override
        public int read() throws IOException {
            int value = delegate.read();
            if (value >= 0) {
                consumed++;
            }
            return value;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int read = delegate.read(buffer, offset, length);
            if (read > 0) {
                consumed += read;
            }
            return read;
        }

        @Override
        public void close() throws IOException {
            closed = true;
            delegate.close();
        }
    }

    private static byte[] megabyte() {
        byte[] data = new byte[1024 * 1024];
        for (int i = 0; i < data.length; i++) {
            data[i] = (byte) ('a' + (i % 26));
        }
        return data;
    }

    @Test
    void readsAtMostTheCapFromALargerStream() throws Exception {
        TrackingInputStream in = new TrackingInputStream(new ByteArrayInputStream(megabyte()));
        String prefix = BodyPrefixes.read(in, BodyPrefixes.CLASSIFY_PREFIX_BYTES);

        // Exactly the cap: one byte more would buffer a 429 body beyond what
        // classification can ever read; one byte less would miss a marker.
        assertEquals(BodyPrefixes.CLASSIFY_PREFIX_BYTES, in.consumed);
        assertEquals(BodyPrefixes.CLASSIFY_PREFIX_BYTES, prefix.length());
        assertEquals("abcd", prefix.substring(0, 4));
        assertFalse(in.closed, "the caller owns the close");
    }

    @Test
    void returnsTheWholeStreamWhenShorterThanTheCap() throws Exception {
        TrackingInputStream in = new TrackingInputStream(
                new ByteArrayInputStream("short body".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        String prefix = BodyPrefixes.read(in, BodyPrefixes.CLASSIFY_PREFIX_BYTES);
        assertEquals("short body", prefix);
        assertEquals("short body".length(), in.consumed);
        assertTrue(in.consumed < BodyPrefixes.CLASSIFY_PREFIX_BYTES);
    }
}
