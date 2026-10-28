package llm.gateway.body;

import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class RequestBodyTeeTest {

    @Test
    void returnsExactBytes() throws IOException {
        byte[] payload = "{\"model\":\"glm-4.6\"}".getBytes();
        RequestBodyTee.TeeResult result = RequestBodyTee.read(new ByteArrayInputStream(payload));
        assertArrayEquals(payload, result.body());
        assertFalse(result.truncated());
    }

    @Test
    void flagsBodiesOverTheCapWithoutBufferingThem() throws IOException {
        InputStream overCap = new InputStream() {
            private long sent;

            @Override
            public int read() {
                return ++sent <= RequestBodyTee.MAX_BYTES + 1 ? 'x' : -1;
            }
        };
        RequestBodyTee.TeeResult result = RequestBodyTee.read(overCap);
        assertTrue(result.truncated());
    }
}
