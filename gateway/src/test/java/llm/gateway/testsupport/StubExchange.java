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
 * and force the status line to fail at an exact point. A null failure lets the
 * status line through. {@link #getResponseCode()} is the last status handed to
 * {@link #sendResponseHeaders(int, long)}, or -1 when none was.
 */
public final class StubExchange extends HttpExchange {

    private final Headers requestHeaders = new Headers();
    private final Headers responseHeaders = new Headers();
    private final InputStream requestBody;
    private final String sendHeadersFailure;
    private int responseCode = -1;

    private StubExchange(InputStream requestBody, String sendHeadersFailure) {
        this.requestBody = requestBody;
        this.sendHeadersFailure = sendHeadersFailure;
    }

    /** A POST carrying a JSON body, authorized as the given bearer token. */
    public static StubExchange post(String bearerToken, String jsonBody, String sendHeadersFailure) {
        return withBody(bearerToken,
                new ByteArrayInputStream(jsonBody.getBytes(StandardCharsets.UTF_8)), sendHeadersFailure);
    }

    /** A POST whose body stream the test supplies; a null failure lets the status line through. */
    public static StubExchange withBody(String bearerToken, InputStream requestBody, String sendHeadersFailure) {
        StubExchange exchange = new StubExchange(requestBody, sendHeadersFailure);
        exchange.requestHeaders.set("Authorization", "Bearer " + bearerToken);
        exchange.requestHeaders.set("Content-Type", "application/json");
        return exchange;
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
        return OutputStream.nullOutputStream();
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
