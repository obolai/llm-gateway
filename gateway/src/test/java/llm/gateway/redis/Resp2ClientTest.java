package llm.gateway.redis;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins for the hand-rolled RESP2 client. The fake server below speaks just
 * enough protocol to record what the client sends and to script what it gets
 * back; assertions are on exact wire bytes and exact thrown types, because
 * both ends of this connection are programs, not people.
 */
class Resp2ClientTest {

    /** Any script body works; short keeps the pinned byte strings readable. */
    private static final String SCRIPT = "return 1";

    private FakeRedis server;

    @AfterEach
    void stopServer() {
        if (server != null) {
            server.close();
        }
    }

    @Test
    void pingSendsExactlyTheOneElementArrayForPing() throws Exception {
        // PING is the liveness probe, the one command sent outside of EVAL, so
        // its bytes are pinned directly: one array of one bulk string.
        server = FakeRedis.start(FakeRedis.fixedReplies("+PONG\r\n"));

        newClient(1).ping();

        assertEquals(1, server.commands().size());
        assertArrayEquals(bytes("*1\r\n$4\r\nPING\r\n"), server.commands().get(0));
    }

    @Test
    void evalSendsScriptKeyCountKeysThenArguments() throws Exception {
        // The caller supplies five strings (script, one key, three arguments);
        // EVAL and the key count frame them into a seven-element array in that
        // fixed order. The byte pin catches any reordering or miscount.
        server = FakeRedis.start(FakeRedis.fixedReplies(":42\r\n"));

        long reply = newClient(1).evalLong(SCRIPT, List.of("rl:key-7"), List.of("now", "win", "id"));

        assertEquals(42L, reply);
        assertEquals(1, server.commands().size());
        assertArrayEquals(bytes(
                "*7\r\n"
                        + "$4\r\nEVAL\r\n"
                        + "$8\r\nreturn 1\r\n"
                        + "$1\r\n1\r\n"
                        + "$8\r\nrl:key-7\r\n"
                        + "$3\r\nnow\r\n"
                        + "$3\r\nwin\r\n"
                        + "$2\r\nid\r\n"),
                server.commands().get(0));
    }

    @Test
    void aPongStatusReplyIsASilentSuccess() throws Exception {
        // A clean +PONG carries no data: the probe's success signal is simply
        // returning without an exception.
        server = FakeRedis.start(FakeRedis.fixedReplies("+PONG\r\n"));

        newClient(1).ping();
    }

    @Test
    void anIntegerReplyComesBackAsALong() throws Exception {
        // The script channel's whole reply contract is the RESP2 integer type.
        server = FakeRedis.start(FakeRedis.fixedReplies(":42\r\n"));

        assertEquals(42L, newClient(1).evalLong(SCRIPT, List.of(), List.of()));
    }

    @Test
    void anArrayReplyComesBackAsItsIntegers() throws Exception {
        // The budget script answers an array — a verdict code and the two
        // totals — so every element has to come back, in order.
        server = FakeRedis.start(FakeRedis.fixedReplies("*3\r\n:0\r\n:250000\r\n:1400000\r\n"));

        assertEquals(List.of(0L, 250_000L, 1_400_000L),
                newClient(1).evalLongs(SCRIPT, List.of(), List.of()));
    }

    @Test
    void anArrayReplyToAnIntegerCallIsAProtocolError() throws Exception {
        // The other channel reads one integer: an array behind it leaves the
        // socket out of frame, so it must fail rather than read an element.
        server = FakeRedis.start(FakeRedis.fixedReplies("*1\r\n:1\r\n"));

        assertThrows(RedisUnavailableException.class,
                () -> newClient(1).evalLong(SCRIPT, List.of(), List.of()));
    }

    @Test
    void anIntegerReplyToAnArrayCallIsAProtocolError() throws Exception {
        // A script that answers one integer where an array was promised
        // breaks the contract; it is not a one-element array.
        server = FakeRedis.start(FakeRedis.fixedReplies(":1\r\n"));

        assertThrows(RedisUnavailableException.class,
                () -> newClient(1).evalLongs(SCRIPT, List.of(), List.of()));
    }

    @Test
    void aNonIntegerArrayElementIsAProtocolError() throws Exception {
        // An element that is not an integer leaves the rest of the reply
        // unread, so it must fail rather than hand back a partial list.
        server = FakeRedis.start(FakeRedis.fixedReplies("*2\r\n:0\r\n$3\r\nfoo\r\n"));

        assertThrows(RedisUnavailableException.class,
                () -> newClient(1).evalLongs(SCRIPT, List.of(), List.of()));
    }

    @Test
    void anErrorReplySurfacesTheServersOwnMessage() throws Exception {
        // A `-` line is Redis reporting a command-level failure; the exception
        // must carry that text so logs show the server's reason, not a generic
        // "unavailable".
        server = FakeRedis.start(FakeRedis.fixedReplies("-ERR bad\r\n"));

        RedisUnavailableException e = assertThrows(RedisUnavailableException.class,
                () -> newClient(1).evalLong(SCRIPT, List.of(), List.of()));

        assertTrue(e.getMessage().contains("ERR bad"), "message was: " + e.getMessage());
    }

    @Test
    void aBulkReplyIsRejectedAsAProtocolError() throws Exception {
        // This client never reads payloads, so a `$` reply leaves the socket
        // out of frame behind it — it must fail loudly, not hand back garbage.
        server = FakeRedis.start(FakeRedis.fixedReplies("$3\r\nfoo\r\n"));

        assertThrows(RedisUnavailableException.class,
                () -> newClient(1).evalLong(SCRIPT, List.of(), List.of()));
    }

    @Test
    void aReplyCutOffMidLineFails() throws Exception {
        // A reply truncated before its CRLF (server died, connection dropped)
        // must surface as unavailability, never as a parsed value.
        server = FakeRedis.start((connection, in, out, recorder) -> {
            if (readCommand(in, recorder) != null) {
                out.write(bytes(":4"));
                out.flush();
            }
        });

        assertThrows(RedisUnavailableException.class,
                () -> newClient(1).evalLong(SCRIPT, List.of(), List.of()));
    }

    @Test
    void aServerSlowerThanTheReadTimeoutFails() throws Exception {
        // The read timeout is the caller's ceiling on how long enforcement
        // waits on Redis; a silent server must hit it, not hang the caller.
        server = FakeRedis.start((connection, in, out, recorder) -> {
            readCommand(in, recorder);
            Thread.sleep(700);
            out.write(bytes(":1\r\n"));
            out.flush();
        });
        Resp2Client client = new Resp2Client("127.0.0.1", server.port(), 1, Duration.ofMillis(150));

        assertThrows(RedisUnavailableException.class,
                () -> client.evalLong(SCRIPT, List.of(), List.of()));
    }

    @Test
    void anUnreachableServerFailsClosedWithItsAddress() throws Exception {
        // Nothing listens here: the connect itself must fail as
        // unavailability naming the address, not as a raw JDK exception.
        int port = vacatedPort();
        Resp2Client client = new Resp2Client("127.0.0.1", port, 1, Duration.ofSeconds(2));

        RedisUnavailableException e = assertThrows(RedisUnavailableException.class, client::ping);

        assertTrue(e.getMessage().contains("127.0.0.1:" + port), "message was: " + e.getMessage());
    }

    @Test
    void concurrentBorrowersAreCappedAtThePoolSize() throws Exception {
        // Two sockets, four callers: every call still succeeds, the server
        // never sees a third connection, and the two in-flight exchanges
        // genuinely overlap — each waits for a partner, so an over-tight pool stalls.
        CyclicBarrier twoInFlight = new CyclicBarrier(2);
        server = FakeRedis.start((connection, in, out, recorder) -> {
            while (readCommand(in, recorder) != null) {
                twoInFlight.await(5, TimeUnit.SECONDS);
                out.write(bytes(":1\r\n"));
                out.flush();
            }
        });
        Resp2Client client = new Resp2Client("127.0.0.1", server.port(), 2, Duration.ofSeconds(5));

        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<Long>> results = new ArrayList<>();
            for (int i = 0; i < 4; i++) {
                results.add(callers.submit(() -> client.evalLong(SCRIPT, List.of(), List.of())));
            }
            for (Future<Long> result : results) {
                assertEquals(1L, result.get());
            }
        }

        assertEquals(2, server.connectionCount());
        assertEquals(4, server.commands().size());
    }

    @Test
    void aBoundedEvalDropsWithinTheWaitWhenEveryConnectionIsHeld() throws Exception {
        // A publish must not queue behind a black-holed Redis: with the pool's
        // one connection held by a caller stuck on its reply, a bounded EVAL
        // fails within its acquire wait — long before the read timeout — and
        // the failed attempt leaks nothing, so the freed connection still
        // serves the next bounded caller.
        CountDownLatch releaseHolder = new CountDownLatch(1);
        server = FakeRedis.start((connection, in, out, recorder) -> {
            readCommand(in, recorder);
            releaseHolder.await();
            out.write(bytes(":1\r\n"));
            out.flush();
            while (readCommand(in, recorder) != null) {
                out.write(bytes(":2\r\n"));
                out.flush();
            }
        });
        Resp2Client client = new Resp2Client("127.0.0.1", server.port(), 1, Duration.ofSeconds(5));

        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Long> holder = callers.submit(() -> client.evalLong(SCRIPT, List.of(), List.of()));
            awaitCommand(1);
            long start = System.nanoTime();

            RedisUnavailableException e = assertTimeoutPreemptively(Duration.ofSeconds(4), () ->
                    assertThrows(RedisUnavailableException.class,
                            () -> client.tryEvalLong(SCRIPT, List.of(), List.of(), Duration.ofMillis(150))));
            long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertTrue(e.getMessage().contains("no pooled redis connection"), "message was: " + e.getMessage());
            assertTrue(waitedMs < 4_000,
                    "the drop must cost the acquire wait, not the read timeout: " + waitedMs + " ms");
            assertFalse(holder.isDone(), "the bounded call gave up without waiting for the held connection");

            releaseHolder.countDown();
            assertEquals(1L, holder.get());
            assertEquals(2L, client.tryEvalLong(SCRIPT, List.of(), List.of(), Duration.ofSeconds(2)));
        }
    }

    @Test
    void aZeroAcquireTimeoutIsOneImmediateAttempt() throws Exception {
        // Zero is a legitimate setting, not a mistake: try the pool once and
        // drop on a miss, parking for nothing. With the only connection held,
        // the bounded call must fail as exhaustion right away.
        server = FakeRedis.start((connection, in, out, recorder) -> {
            readCommand(in, recorder);
            Thread.sleep(10_000);
        });
        Resp2Client client = new Resp2Client("127.0.0.1", server.port(), 1, Duration.ofSeconds(5));

        try (ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Long> holder = callers.submit(() -> client.evalLong(SCRIPT, List.of(), List.of()));
            awaitCommand(1);
            long start = System.nanoTime();

            assertTimeoutPreemptively(Duration.ofSeconds(2), () ->
                    assertThrows(RedisUnavailableException.class,
                            () -> client.tryEvalLong(SCRIPT, List.of(), List.of(), Duration.ZERO)));
            long waitedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);

            assertTrue(waitedMs < 1_000, "a zero wait must not park: " + waitedMs + " ms");
            assertFalse(holder.isDone());
        }
    }

    @Test
    void aBoundedEvalOnAFreePoolSendsExactlyWhatTheBlockingOneSends() throws Exception {
        // Bounding the borrow changes nothing about the exchange itself: same
        // EVAL framing on the wire, same integer reply contract.
        server = FakeRedis.start(FakeRedis.fixedReplies(":42\r\n"));

        long reply = newClient(1).tryEvalLong(SCRIPT, List.of("rl:key-7"), List.of("now", "win", "id"),
                Duration.ofMillis(100));

        assertEquals(42L, reply);
        assertEquals(1, server.commands().size());
        assertArrayEquals(bytes(
                "*7\r\n"
                        + "$4\r\nEVAL\r\n"
                        + "$8\r\nreturn 1\r\n"
                        + "$1\r\n1\r\n"
                        + "$8\r\nrl:key-7\r\n"
                        + "$3\r\nnow\r\n"
                        + "$3\r\nwin\r\n"
                        + "$2\r\nid\r\n"),
                server.commands().get(0));
    }

    @Test
    void aReleasedSlotServesTheNextBorrower() throws Exception {
        // A healthy socket goes back into its slot: the second call reuses the
        // same connection instead of opening another one.
        server = FakeRedis.start(FakeRedis.fixedReplies(":1\r\n"));
        Resp2Client client = newClient(1);

        assertEquals(1L, client.evalLong(SCRIPT, List.of(), List.of()));
        assertEquals(1L, client.evalLong(SCRIPT, List.of(), List.of()));

        assertEquals(1, server.connectionCount());
        assertEquals(2, server.commands().size());
    }

    @Test
    void anEvictedSocketIsReplacedOnTheNextBorrow() throws Exception {
        // The first connection answers with a bulk reply the client must
        // reject and evict; the very next borrower reconnects and succeeds.
        server = FakeRedis.start((connection, in, out, recorder) -> {
            while (readCommand(in, recorder) != null) {
                out.write(bytes(connection == 1 ? "$3\r\nfoo\r\n" : ":7\r\n"));
                out.flush();
            }
        });
        Resp2Client client = newClient(1);

        assertThrows(RedisUnavailableException.class,
                () -> client.evalLong(SCRIPT, List.of(), List.of()));
        assertEquals(7L, client.evalLong(SCRIPT, List.of(), List.of()));

        assertEquals(2, server.connectionCount());
        assertEquals(2, server.commands().size());
    }

    private Resp2Client newClient(int poolSize) {
        return new Resp2Client("127.0.0.1", server.port(), poolSize, Duration.ofSeconds(2));
    }

    /** Waits until the fake server has recorded its nth command, so a caller provably holds its connection. */
    private void awaitCommand(int count) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (server.commands().size() < count && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertEquals(count, server.commands().size(), () -> "fake redis saw too few commands: " + server.commands());
    }

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** Bind to an ephemeral port, then vacate it so nothing is listening. */
    private static int vacatedPort() throws IOException {
        try (ServerSocket socket = new ServerSocket()) {
            socket.bind(new InetSocketAddress("127.0.0.1", 0));
            return socket.getLocalPort();
        }
    }

    /**
     * Reads exactly one RESP2 array request and records it verbatim; null on a
     * clean end of stream. Framing-driven, so it never assumes command length.
     */
    private static byte[] readCommand(InputStream in, Consumer<byte[]> recorder) throws IOException {
        ByteArrayOutputStream raw = new ByteArrayOutputStream(128);
        int first = in.read();
        if (first == -1) {
            return null;
        }
        raw.write(first);
        if (first != '*') {
            throw new IOException("fake server expects an array request");
        }
        int count = Integer.parseInt(new String(line(in, raw), StandardCharsets.UTF_8));
        for (int i = 0; i < count; i++) {
            int dollar = in.read();
            if (dollar != '$') {
                throw new IOException("fake server expects bulk elements");
            }
            raw.write(dollar);
            int length = Integer.parseInt(new String(line(in, raw), StandardCharsets.UTF_8));
            for (int j = 0; j < length + 2; j++) {
                int b = in.read();
                if (b == -1) {
                    throw new IOException("truncated command");
                }
                raw.write(b);
            }
        }
        byte[] command = raw.toByteArray();
        recorder.accept(command);
        return command;
    }

    /** Reads one CRLF-terminated line, appending every byte read to raw. */
    private static byte[] line(InputStream in, ByteArrayOutputStream raw) throws IOException {
        ByteArrayOutputStream payload = new ByteArrayOutputStream(16);
        int b;
        while ((b = in.read()) != '\n') {
            if (b == -1) {
                throw new IOException("truncated line");
            }
            raw.write(b);
            payload.write(b);
        }
        raw.write(b);
        byte[] withCr = payload.toByteArray();
        return Arrays.copyOf(withCr, withCr.length - 1);
    }

    /** In-JVM stand-in for a Redis server: binds loopback, scripts each connection. */
    private static final class FakeRedis implements AutoCloseable {

        /** Serves one accepted connection; returning from it closes the socket. */
        @FunctionalInterface
        interface Script {
            void serve(int connection, InputStream in, OutputStream out,
                    Consumer<byte[]> recorder) throws Exception;
        }

        private final ServerSocket listener;
        private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
        private final List<byte[]> commands = new CopyOnWriteArrayList<>();
        private final List<Socket> open = new CopyOnWriteArrayList<>();
        private final AtomicInteger connections = new AtomicInteger();
        private final Script script;

        private FakeRedis(ServerSocket listener, Script script) {
            this.listener = listener;
            this.script = script;
        }

        static FakeRedis start(Script script) throws IOException {
            ServerSocket listener = new ServerSocket();
            listener.bind(new InetSocketAddress("127.0.0.1", 0));
            FakeRedis server = new FakeRedis(listener, script);
            server.threads.submit(server::acceptLoop);
            return server;
        }

        /** Replies with fixed bytes to every command on every connection. */
        static Script fixedReplies(String reply) {
            return (connection, in, out, recorder) -> {
                while (readCommand(in, recorder) != null) {
                    out.write(bytes(reply));
                    out.flush();
                }
            };
        }

        private void acceptLoop() {
            while (true) {
                try {
                    Socket socket = listener.accept();
                    open.add(socket);
                    int connection = connections.incrementAndGet();
                    threads.submit(() -> serve(connection, socket));
                } catch (IOException e) {
                    return;
                }
            }
        }

        private void serve(int connection, Socket socket) {
            try (socket) {
                script.serve(connection, socket.getInputStream(), socket.getOutputStream(),
                        commands::add);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } catch (Exception e) {
                // The client under test drops and evicts sockets by design;
                // anything left over at teardown is noise, and the assertions
                // on the recorded commands carry the verdict.
            }
        }

        int port() {
            return listener.getLocalPort();
        }

        int connectionCount() {
            return connections.get();
        }

        List<byte[]> commands() {
            return List.copyOf(commands);
        }

        @Override
        public void close() {
            // Closing accepted sockets unblocks any handler still mid-read.
            try {
                listener.close();
            } catch (IOException e) {
                // already closed during a failed test
            }
            for (Socket socket : open) {
                try {
                    socket.close();
                } catch (IOException e) {
                    // teardown double-closes are expected
                }
            }
            threads.shutdownNow();
        }
    }
}
