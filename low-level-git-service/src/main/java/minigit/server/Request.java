package minigit.server;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.Map;

/**
 * Represents an HTTP request.
 *
 * <p>The request line and headers are always buffered (they are small). The body is
 * deliberately different: {@link RequestParser} hands over a stream that is framed by
 * Content-Length or by HTTP chunked transfer-encoding, so handlers such as the Git
 * smart-protocol endpoints can consume an upload incrementally. The legacy
 * {@link #getBody()} accessor remains for small JSON/text bodies and reads the stream
 * only when a handler actually asks for it.</p>
 */
public class Request {

    private static final int COPY_BUFFER_SIZE = 64 * 1024;

    private final String method;
    private final String path;
    private final String version;
    private final Map<String, String> headers;
    private final boolean bodyPresent;
    private byte[] body;
    private final InputStream bodyStream;

    /**
     * Creates a new Request from an already-buffered body.
     *
     * @param method the HTTP method (GET, POST, PUT, DELETE, etc.)
     * @param path the request path
     * @param version the HTTP version (e.g., "HTTP/1.1")
     * @param headers the request headers (case-insensitive keys)
     * @param body the request body (may be null)
     */
    public Request(String method, String path, String version,
                   Map<String, String> headers, byte[] body) {
        this(method, path, version, headers, body, null, body != null && body.length > 0);
    }

    private Request(String method, String path, String version,
                    Map<String, String> headers, byte[] body,
                    InputStream bodyStream, boolean bodyPresent) {
        this.method = method;
        this.path = path;
        this.version = version;
        this.headers = headers;
        this.body = body;
        this.bodyStream = bodyStream;
        this.bodyPresent = bodyPresent;
    }

    /**
     * Creates a request whose body is consumed lazily from the socket.
     * Kept package-private so the public {@code byte[]} constructor remains unambiguous.
     */
    static Request withStreamingBody(String method, String path, String version,
                                     Map<String, String> headers,
                                     InputStream bodyStream, boolean bodyPresent) {
        return new Request(method, path, version, headers, null, bodyStream, bodyPresent);
    }

    /**
     * Gets the HTTP method.
     *
     * @return the method
     */
    public String getMethod() {
        return method;
    }

    /**
     * Gets the request path.
     *
     * @return the path
     */
    public String getPath() {
        return path;
    }

    /**
     * Gets the HTTP version.
     *
     * @return the version
     */
    public String getVersion() {
        return version;
    }

    /**
     * Gets the request headers.
     *
     * @return immutable map of headers
     */
    public Map<String, String> getHeaders() {
        return headers;
    }

    /**
     * Gets a specific header value.
     *
     * @param name the header name (case-insensitive)
     * @return the header value, or null if not present
     */
    public String getHeader(String name) {
        return headers.get(name.toLowerCase());
    }

    /**
     * Gets the request body as a stream. This is the bounded, streaming view of the
     * HTTP message body: it stops at the Content-Length boundary or at the chunked
     * terminator and never loads the complete body into memory.
     *
     * @return body stream, or null when the request has no body
     */
    public InputStream getBodyStream() {
        if (bodyStream != null) {
            return bodyStream;
        }
        return body != null ? new ByteArrayInputStream(body) : null;
    }

    /**
     * Gets the request body bytes, reading and caching a streaming body if necessary.
     * Use {@link #getBodyStream()} for large payloads.
     *
     * @return the body bytes, or null if no body
     */
    public synchronized byte[] getBody() {
        if (body != null) {
            return body;
        }
        if (!bodyPresent) {
            return null;
        }
        InputStream source = bodyStream;
        if (source == null) {
            return null;
        }
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buffer = new byte[COPY_BUFFER_SIZE];
            int n;
            while ((n = source.read(buffer)) != -1) {
                out.write(buffer, 0, n);
            }
            body = out.toByteArray();
            return body;
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to read request body", e);
        }
    }

    /**
     * Gets the request body as a string (UTF-8 encoded).
     *
     * @return the body as string, or null if no body
     */
    public String getBodyAsString() {
        byte[] bytes = getBody();
        if (bytes == null) {
            return null;
        }
        return new String(bytes, java.nio.charset.StandardCharsets.UTF_8);
    }

    /**
     * Checks if the request has a body.
     *
     * @return true if the request has a body, false otherwise
     */
    public boolean hasBody() {
        return bodyPresent;
    }

    /**
     * @return true when the request body uses HTTP chunked transfer-encoding
     */
    public boolean isChunked() {
        String te = getHeader("transfer-encoding");
        if (te == null) {
            return false;
        }
        for (String token : te.split(",")) {
            if (token.trim().equalsIgnoreCase("chunked")) {
                return true;
            }
        }
        return false;
    }

    /**
     * Gets the Content-Length header value.
     *
     * @return the content length, or 0 if not specified
     */
    public int getContentLength() {
        long value = getContentLengthLong();
        return value > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) value;
    }

    /**
     * Gets the Content-Length header value as a long.
     *
     * @return the declared body length, 0 for a chunked/unspecified body
     */
    public long getContentLengthLong() {
        // Transfer-Encoding overrides Content-Length when both are present.
        if (isChunked()) {
            return 0;
        }
        String contentLength = getHeader("content-length");
        if (contentLength == null) {
            return body != null ? body.length : 0;
        }
        try {
            return Long.parseLong(contentLength);
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /**
     * Checks if the connection should be kept alive.
     *
     * @return true if keep-alive, false if close
     */
    public boolean isKeepAlive() {
        String connection = getHeader("connection");
        if (connection == null) {
            // HTTP/1.1 defaults to keep-alive, HTTP/1.0 defaults to close
            return version.equals("HTTP/1.1");
        }
        return !connection.equalsIgnoreCase("close");
    }

    @Override
    public String toString() {
        long length = body != null ? body.length : getContentLengthLong();
        return String.format("Request{method=%s, path=%s, version=%s, headers=%d, body=%d}",
                method, path, version, headers.size(), length);
    }
}