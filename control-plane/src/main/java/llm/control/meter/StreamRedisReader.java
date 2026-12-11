package llm.control.meter;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The ledger consumer's own RESP2 client: one blocking connection, EVAL
 * commands only, replies parsed strictly as the two shapes the consumer's
 * scripts produce — one integer, one flat array of bulk strings. Any I/O
 * or protocol failure closes the connection and surfaces as one
 * {@link IOException} for the loop to retry; the next call reconnects.
 * Single-connection means single-thread: the consumer loop is the only user.
 */
public final class StreamRedisReader implements AutoCloseable {

    /** Status, error, and integer lines are short; longer means broken framing. */
    private static final int MAX_REPLY_LINE_BYTES = 512;

    /** Connect and read ceiling: the commands are instant, so this long is a stuck peer. */
    private static final int TIMEOUT_MS = 5_000;

    private final String host;
    private final int port;
    private Socket socket;

    public StreamRedisReader(String host, int port) {
        this.host = host;
        this.port = port;
    }

    /** Runs one script whose reply is an integer. */
    public long evalLong(String script, List<String> keys, List<String> args) throws IOException {
        Object reply = exchange(script, keys, args);
        if (!(reply instanceof Long value)) {
            throw failed("expected an integer reply");
        }
        return value;
    }

    /** Runs one script whose reply is a flat array of bulk strings. */
    public List<String> evalStrings(String script, List<String> keys, List<String> args)
            throws IOException {
        Object reply = exchange(script, keys, args);
        if (!(reply instanceof List<?> strings)) {
            throw failed("expected an array of bulk strings");
        }
        @SuppressWarnings("unchecked")
        List<String> values = (List<String>) strings;
        return values;
    }

    @Override
    public void close() {
        closeQuietly(socket);
        socket = null;
    }

    /** One send-and-read cycle; every failure leaves the connection closed for the next one to reopen. */
    private Object exchange(String script, List<String> keys, List<String> args) throws IOException {
        // The EVAL command line: the verb, the script, the key count, then keys and arguments.
        List<String> argv = new ArrayList<>(3 + keys.size() + args.size());
        argv.add("EVAL");
        argv.add(script);
        argv.add(Integer.toString(keys.size()));
        argv.addAll(keys);
        argv.addAll(args);
        try {
            Socket connection = socket();
            OutputStream out = connection.getOutputStream();
            out.write(encode(argv));
            out.flush();
            return readReply(connection.getInputStream());
        } catch (IOException | NumberFormatException e) {
            close();
            throw new IOException("redis unreadable: " + e.getMessage(), e);
        }
    }

    /** Connects lazily, replacing a connection some earlier failure closed. */
    private Socket socket() throws IOException {
        if (socket == null || socket.isClosed()) {
            Socket fresh = new Socket();
            try {
                fresh.connect(new InetSocketAddress(host, port), TIMEOUT_MS);
                fresh.setSoTimeout(TIMEOUT_MS);
                fresh.setTcpNoDelay(true);
            } catch (IOException e) {
                closeQuietly(fresh);
                throw new IOException(
                        "cannot connect to redis at " + host + ":" + port + ": " + e.getMessage(), e);
            }
            socket = fresh;
        }
        return socket;
    }

    /**
     * Reads one reply: an integer, or an array of bulk strings. Anything
     * else — an error reply included — throws, so the caller closes the
     * connection rather than guess where the next reply begins.
     */
    private static Object readReply(InputStream in) throws IOException {
        int type = in.read();
        if (type == -1) {
            throw new IOException("connection closed before a reply");
        }
        String payload = readLine(in);
        return switch (type) {
            case ':' -> Long.parseLong(payload);
            case '*' -> readBulkStrings(in, Integer.parseInt(payload));
            case '-' -> throw new IOException("redis error reply: " + payload);
            default -> throw new IOException(
                    "expected an integer or a bulk-string array, got: " + (char) type + payload);
        };
    }

    /** The members of an array reply; anything but a bulk string is out of frame. */
    private static List<String> readBulkStrings(InputStream in, int count) throws IOException {
        List<String> values = new ArrayList<>(Math.max(count, 0));
        for (int i = 0; i < count; i++) {
            int type = in.read();
            if (type == -1) {
                throw new IOException("connection closed inside an array reply");
            }
            String header = readLine(in);
            if (type != '$') {
                throw new IOException("expected a bulk string, got: " + (char) type + header);
            }
            int length = Integer.parseInt(header);
            if (length < 0) {
                throw new IOException("null member inside an array reply");
            }
            byte[] utf8 = in.readNBytes(length);
            if (utf8.length != length) {
                throw new IOException("bulk string truncated");
            }
            readLine(in); // the payload's terminating CRLF
            values.add(new String(utf8, StandardCharsets.UTF_8));
        }
        return List.copyOf(values);
    }

    /** RESP2 array of bulk strings: `*<n>\r\n`, then `$<len>\r\n<utf8>\r\n` per element. */
    private static byte[] encode(List<String> argv) {
        ByteArrayOutputStream request = new ByteArrayOutputStream(64 + 48 * argv.size());
        request.writeBytes(("*" + argv.size() + "\r\n").getBytes(StandardCharsets.US_ASCII));
        for (String element : argv) {
            byte[] utf8 = element.getBytes(StandardCharsets.UTF_8);
            request.writeBytes(("$" + utf8.length + "\r\n").getBytes(StandardCharsets.US_ASCII));
            request.writeBytes(utf8);
            request.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        return request.toByteArray();
    }

    /** One CRLF-terminated line without the terminator; EOF, a bare LF, or excessive length is broken framing. */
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

    /** A shape mismatch is a failure like any other: close, and let the next call reconnect. */
    private IOException failed(String detail) {
        close();
        return new IOException(detail);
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
