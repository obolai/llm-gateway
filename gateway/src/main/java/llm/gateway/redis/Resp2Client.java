package llm.gateway.redis;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.IntSupplier;

/**
 * Blocking RESP2 client over a fixed pool of plain sockets. The gateway only
 * runs Lua scripts and liveness probes against Redis, so replies are parsed
 * strictly as the integer, integer-array and status types those commands
 * produce; any other reply type, broken framing, or I/O failure closes that
 * socket and surfaces as {@link RedisUnavailableException}. A dropped slot is
 * simply reconnected by its next borrower, so the pool refills lazily. Reads
 * are plain blocking calls, which sit well on virtual threads. The one
 * caller whose work is droppable — the usage-event publish — bounds its
 * wait for a connection instead, because an exhausted pool must not hold a
 * request that can be dropped and counted.
 */
public final class Resp2Client implements BoundedRedisClient {

    /** Status, error, and integer lines are short; longer means broken framing. */
    private static final int MAX_REPLY_LINE_BYTES = 512;

    private static final byte[] CRLF = {'\r', '\n'};

    /** The reply shapes this client consumes: one integer, an array of them, or PONG for the probe. */
    private enum Reply { INTEGER, INTEGERS, PONG }

    private final String host;
    private final int port;
    private final int timeoutMs;
    private final Socket[] pool;
    private final Deque<Integer> idleSlots = new ConcurrentLinkedDeque<>();
    private final Semaphore slots;

    public Resp2Client(String host, int port, int poolSize, Duration readTimeout) {
        if (poolSize < 1) {
            throw new IllegalArgumentException("poolSize must be at least 1, was " + poolSize);
        }
        if (readTimeout == null || readTimeout.isZero() || readTimeout.isNegative()) {
            throw new IllegalArgumentException("readTimeout must be positive, was " + readTimeout);
        }
        this.host = host;
        this.port = port;
        this.timeoutMs = (int) Math.min(readTimeout.toMillis(), Integer.MAX_VALUE);
        this.pool = new Socket[poolSize];
        this.slots = new Semaphore(poolSize);
        for (int i = 0; i < poolSize; i++) {
            idleSlots.add(i);
        }
    }

    @Override
    public long evalLong(String script, List<String> keys, List<String> args) {
        return exchange(argvOf(script, keys, args), Reply.INTEGER, this::borrowSlot).getFirst();
    }

    @Override
    public long tryEvalLong(String script, List<String> keys, List<String> args, Duration acquireTimeout) {
        return exchange(argvOf(script, keys, args), Reply.INTEGER, () -> tryBorrowSlot(acquireTimeout))
                .getFirst();
    }

    @Override
    public List<Long> evalLongs(String script, List<String> keys, List<String> args) {
        return exchange(argvOf(script, keys, args), Reply.INTEGERS, this::borrowSlot);
    }

    @Override
    public void ping() {
        exchange(List.of("PING"), Reply.PONG, this::borrowSlot);
    }

    /** The EVAL command line: the verb, the script, the key count, then keys and arguments. */
    private static List<String> argvOf(String script, List<String> keys, List<String> args) {
        List<String> argv = new ArrayList<>(3 + keys.size() + args.size());
        argv.add("EVAL");
        argv.add(script);
        argv.add(Integer.toString(keys.size()));
        argv.addAll(keys);
        argv.addAll(args);
        return argv;
    }

    /** One borrow-send-read cycle on one pooled slot, borrowing as the given strategy dictates. */
    private List<Long> exchange(List<String> argv, Reply expected, IntSupplier borrowSlot) {
        int slot = borrowSlot.getAsInt();
        try {
            Socket socket = pool[slot];
            if (socket == null || socket.isClosed()) {
                closeQuietly(socket);
                socket = connect(slot);
            }
            try {
                OutputStream out = socket.getOutputStream();
                out.write(encode(argv));
                out.flush();
                return readReply(socket.getInputStream(), expected);
            } catch (IOException | NumberFormatException e) {
                // A timed-out, truncated, or mis-framed reply leaves the socket
                // out of frame: evict it so its next borrower reconnects.
                pool[slot] = null;
                closeQuietly(socket);
                throw new RedisUnavailableException("redis reply unreadable: " + e.getMessage(), e);
            }
        } finally {
            idleSlots.add(slot);
            slots.release();
        }
    }

    private int borrowSlot() {
        try {
            slots.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RedisUnavailableException("interrupted while waiting for a pooled connection", e);
        }
        // Invariant: one idle slot index exists per available permit, so this
        // poll always finds a slot.
        return idleSlots.poll();
    }

    /** As {@link #borrowSlot}, except the wait is bounded: an exhausted pool fails instead of queueing. */
    private int tryBorrowSlot(Duration acquireTimeout) {
        if (acquireTimeout == null || acquireTimeout.isNegative()) {
            throw new IllegalArgumentException("acquireTimeout must not be negative, was " + acquireTimeout);
        }
        boolean acquired;
        try {
            acquired = slots.tryAcquire(acquireTimeout.toMillis(), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new RedisUnavailableException("interrupted while waiting for a pooled connection", e);
        }
        if (!acquired) {
            throw new RedisUnavailableException(
                    "no pooled redis connection free within " + acquireTimeout.toMillis() + " ms", null);
        }
        return idleSlots.poll();
    }

    private Socket connect(int slot) {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            socket.setSoTimeout(timeoutMs);
            socket.setTcpNoDelay(true);
        } catch (IOException e) {
            closeQuietly(socket);
            throw new RedisUnavailableException(
                    "cannot connect to redis at " + host + ":" + port + ": " + e.getMessage(), e);
        }
        pool[slot] = socket;
        return socket;
    }

    /** RESP2 array of bulk strings: `*<n>\r\n`, then `$<len>\r\n<utf8>\r\n` per element. */
    private static byte[] encode(List<String> argv) {
        ByteArrayOutputStream request = new ByteArrayOutputStream(64 + 48 * argv.size());
        request.writeBytes(("*" + argv.size() + "\r\n").getBytes(StandardCharsets.US_ASCII));
        for (String element : argv) {
            byte[] utf8 = element.getBytes(StandardCharsets.UTF_8);
            request.writeBytes(("$" + utf8.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            request.writeBytes(utf8);
            request.writeBytes(CRLF);
        }
        return request.toByteArray();
    }

    /**
     * Reads one reply and interprets it for the command sent. A `-` error
     * reply leaves the connection in frame, so it throws without evicting;
     * everything unreadable throws {@link IOException} for the caller's
     * evict-and-wrap path.
     */
    private static List<Long> readReply(InputStream in, Reply expected) throws IOException {
        int type = in.read();
        if (type == -1) {
            throw new IOException("connection closed before a reply");
        }
        String payload = readLine(in);
        return switch (type) {
            case ':' -> {
                if (expected != Reply.INTEGER) {
                    throw mismatch(expected == Reply.PONG ? "PONG" : "array", payload);
                }
                yield List.of(Long.parseLong(payload));
            }
            case '+' -> {
                if (expected == Reply.PONG && "PONG".equals(payload)) {
                    yield List.of(0L);
                }
                throw mismatch(expected == Reply.PONG ? "PONG" : "integer", payload);
            }
            case '-' -> throw new RedisUnavailableException("redis error reply: " + payload, null);
            case '*' -> {
                if (expected != Reply.INTEGERS) {
                    throw mismatch("integer", payload);
                }
                yield readIntegers(in, Integer.parseInt(payload));
            }
            case '$' -> throw mismatch(expected == Reply.INTEGERS ? "array" : "integer", payload);
            default -> throw mismatch("integer", (char) type + payload);
        };
    }

    /** The elements of an array reply; anything but an integer leaves the socket out of frame. */
    private static List<Long> readIntegers(InputStream in, int count) throws IOException {
        List<Long> values = new ArrayList<>(Math.max(count, 0));
        for (int i = 0; i < count; i++) {
            int type = in.read();
            if (type == -1) {
                throw new IOException("connection closed inside an array reply");
            }
            String payload = readLine(in);
            if (type != ':') {
                throw mismatch("integer", (char) type + payload);
            }
            values.add(Long.parseLong(payload));
        }
        return List.copyOf(values);
    }

    private static IOException mismatch(String expected, String actual) {
        return new IOException("expected " + expected + " reply, got: " + actual);
    }

    /** One CRLF-terminated line without the terminator; EOF or a bare LF is a framing failure. */
    private static String readLine(InputStream in) throws IOException {
        StringBuilder line = new StringBuilder(16);
        int b;
        while ((b = in.read()) != '\n') {
            if (b == -1) {
                throw new IOException("reply truncated before CRLF");
            }
            if (line.length() >= MAX_REPLY_LINE_BYTES) {
                throw new IOException("reply line exceeds " + MAX_REPLY_LINE_BYTES + " bytes");
            }
            line.append((char) b);
        }
        int length = line.length();
        if (length == 0 || line.charAt(length - 1) != '\r') {
            throw new IOException("reply line not CRLF-terminated");
        }
        line.deleteCharAt(length - 1);
        return line.toString();
    }

    private static void closeQuietly(Socket socket) {
        if (socket == null) {
            return;
        }
        try {
            socket.close();
        } catch (IOException e) {
            // the socket was already failing; nothing to salvage
        }
    }
}
