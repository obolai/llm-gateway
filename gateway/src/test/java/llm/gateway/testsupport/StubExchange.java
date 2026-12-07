package llm.gateway.testsupport;

import com.sun.net.httpserver.Headers;
import com.sun.net.httpserver.HttpContext;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpPrincipal;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;

/**
 * Minimal northbound exchange, so a test can drive the handler with no socket
 * and force the answer to fail at an exact point: at the status line, or
 * after a number of bytes of the response. A null failure lets the status
 * line through. {@link #getResponseCode()} is the last status handed to
 * {@link #sendResponseHeaders(int, long)}, or -1 when none was.
 */
public final class StubExchange extends HttpExchange {

    private final Headers requestHeaders = new Headers();
    private final Headers responseHeaders = new Headers();
    private final InputStream requestBody;
    private final String sendHeadersFailure;
    /** How many bytes the response stream accepts before it dies; negative when it never does. */
    private final int responseBytesAccepted;
    private int responseCode = -1;

    private StubExchange(InputStream requestBody, String sendHeadersFailure, int responseBytesAccepted) {
        this.requestBody = requestBody;
        this.sendHeadersFailure = sendHeadersFailure;
        this.responseBytesAccepted = responseBytesAccepted;
    }

    /** A POST carrying a JSON body, authorized as the given bearer token. */
    public static StubExchange post(String bearerToken, String jsonBody, String sendHeadersFailure) {
        return withBody(bearerToken,
                new ByteArrayInputStream(jsonBody.getBytes(StandardCharsets.UTF_8)), sendHeadersFailure);
    }

    /** A POST whose body stream the test supplies; a null failure lets the status line through. */
    public static StubExchange withBody(String bearerToken, InputStream requestBody, String sendHeadersFailure) {
        return new StubExchange(requestBody, sendHeadersFailure, -1).authorized(bearerToken);
    }

    /** A POST whose response stream takes the given number of bytes and then
     * fails, as the connection to a client that closed mid-answer does. */
    public static StubExchange postCut(String bearerToken, String jsonBody, int bytesAccepted) {
        return new StubExchange(new ByteArrayInputStream(jsonBody.getBytes(StandardCharsets.UTF_8)),
                null, bytesAccepted).authorized(bearerToken);
    }

    private StubExchange authorized(String bearerToken) {
        requestHeaders.set("Authorization", "Bearer " + bearerToken);
        requestHeaders.set("Content-Type", "application/json");
        return this;
    }

    @Override
    public Headers getRequestHeaders() {
        return requestHeaders;
    }

    @Override
    public Headers getResponseHeaders() {
        return responseHeaders;
    }

    @Override
    public InputStream getRequestBody() {
        return requestBody;
    }

    @Override
    public void sendResponseHeaders(int status, long responseLength) throws IOException {
        responseCode = status;
        if (sendHeadersFailure != null) {
            throw new IOException(sendHeadersFailure);
        }
    }

    @Override
    public OutputStream getResponseBody() {
        return responseBytesAccepted < 0
                ? OutputStream.nullOutputStream()
                : new ClosingStream(responseBytesAccepted);
    }

    /** Takes its bytes, then fails: a client that closed while its answer was still being written. */
    private static final class ClosingStream extends OutputStream {
        private long written;
        private final long accepted;

        ClosingStream(int accepted) {
            this.accepted = accepted;
        }

        @Override
        public void write(int b) throws IOException {
            write(new byte[] {(byte) b}, 0, 1);
        }

        @Override
        public void write(byte[] buffer, int offset, int length) throws IOException {
            if (written + length > accepted) {
                throw new IOException("client closed mid-answer");
            }
            written += length;
        }
    }

    @Override
    public void close() {
    }

    @Override
    public URI getRequestURI() {
        return URI.create("/v1/messages");
    }

    @Override
    public String getRequestMethod() {
        return "POST";
    }

    @Override
    public HttpContext getHttpContext() {
        return null;
    }

    @Override
    public InetSocketAddress getRemoteAddress() {
        return null;
    }

    @Override
    public int getResponseCode() {
        return responseCode;
    }

    @Override
    public InetSocketAddress getLocalAddress() {
        return null;
    }

    @Override
    public String getProtocol() {
        return "HTTP/1.1";
    }

    @Override
    public Object getAttribute(String name) {
        return null;
    }

    @Override
    public void setAttribute(String name, Object value) {
    }

    @Override
    public void setStreams(InputStream in, OutputStream out) {
    }

    @Override
    public HttpPrincipal getPrincipal() {
        return null;
    }
}
