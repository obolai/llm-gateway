package llm.control.meter;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The reader parses exactly what the consumer's scripts produce — one
 * integer or one flat array of bulk strings — and turns anything else,
 * including I/O failure, into one IOException.
 */
class StreamRedisReaderTest {

    @Test
    void readsIntegerReplies() throws Exception {
        try (StreamRedisReader reader = TestRedis.reader()) {
            assertEquals(42, reader.evalLong("return 42", List.of(), List.of()));
            assertEquals(-7, reader.evalLong("return -7", List.of(), List.of()));
            assertEquals(1, reader.evalLong(
                    "return redis.call('INCR', KEYS[1])", List.of("t3-reader-increment"), List.of()));
        }
    }

    @Test
    void readsFlatArraysOfBulkStringsAndTheEmptyArray() throws Exception {
        try (StreamRedisReader reader = TestRedis.reader()) {
            assertEquals(List.of("a", "b", "c"),
                    reader.evalStrings("return {'a','b','c'}", List.of(), List.of()));
            // The empty table is what a read with nothing to deliver replies.
            assertEquals(List.of(), reader.evalStrings("return {}", List.of(), List.of()));
        }
    }

    @Test
    void aReplyOfTheWrongShapeFailsAndTheNextCallReconnects() throws Exception {
        try (StreamRedisReader reader = TestRedis.reader()) {
            assertThrows(IOException.class,
                    () -> reader.evalLong("return 'a bulk string'", List.of(), List.of()));
            // The failed call closed the connection; the next one reconnects.
            assertEquals(7, reader.evalLong("return 7", List.of(), List.of()));
            assertThrows(IOException.class,
                    () -> reader.evalStrings("return 1", List.of(), List.of()));
            assertEquals(List.of("ok"), reader.evalStrings("return {'ok'}", List.of(), List.of()));
        }
    }

    @Test
    void anErrorReplyFailsAsUnreadable() throws Exception {
        try (StreamRedisReader reader = TestRedis.reader()) {
            IOException e = assertThrows(IOException.class, () -> reader.evalLong(
                    "return redis.error_reply('boom')", List.of(), List.of()));
            assertTrue(e.getMessage().contains("boom"), e.getMessage());
        }
    }

    @Test
    void anUnreachableRedisFailsToConnect() {
        try (StreamRedisReader reader = new StreamRedisReader("no-such-host-llm", 6379)) {
            assertThrows(IOException.class, () -> reader.evalLong("return 1", List.of(), List.of()));
        }
    }
}
