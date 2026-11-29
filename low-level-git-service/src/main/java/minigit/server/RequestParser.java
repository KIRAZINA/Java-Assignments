package minigit.server;

import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Parses raw HTTP requests into {@link Request} objects.
 *
 * <p>Request lines and headers are read eagerly (they are bounded and small), but the
 * message body is wrapped in a framing stream and consumed lazily by the handler.
 * Content-Length bodies use {@link BoundedInputStream}; chunked bodies use
 * {@link ChunkedInputStream}. This is what prevents a large
 * {@code git-receive-pack} upload from being expanded into one byte array before the
 * packfile parser ever sees it.</p>
 */
public class RequestParser {

    /**
     * Parses an HTTP request from an InputStream.
     *
     * @param inputStream the input stream to read from
     * @return parsed Request object
     * @throws IOException if reading fails or request is malformed
     */
    public static Request parse(InputStream inputStream) throws IOException {
        // Read the request line
        String requestLine = readLine(inputStream);
        if (requestLine == null || requestLine.isEmpty()) {
            throw new IOException("Empty request line");
        }

        String[] requestParts = requestLine.split(" ");
        if (requestParts.length != 3) {
            throw new IOException("Invalid request line format: " + requestLine);
        }

        String method = requestParts[0];
        String path = requestParts[1];
        String version = requestParts[2];

        // Validate HTTP version
        if (!version.equals("HTTP/1.1") && !version.equals("HTTP/1.0")) {
            throw new IOException("Unsupported HTTP version: " + version);
        }

        // Parse headers
        Map<String, String> headers = new HashMap<>();
        String headerLine;
        while ((headerLine = readLine(inputStream)) != null && !headerLine.isEmpty()) {
            int colonIndex = headerLine.indexOf(':');
            if (colonIndex <= 0) {
                throw new IOException("Invalid header format: " + headerLine);
            }

            String name = headerLine.substring(0, colonIndex).trim();
            String value = headerLine.substring(colonIndex + 1).trim();
            headers.put(name.toLowerCase(), value); // Normalize header names to lowercase
        }

        String transferEncoding = headers.get("transfer-encoding");
        boolean chunked = transferEncoding != null
                && hasToken(transferEncoding, "chunked");

        // Chunked framing wins when both headers are present (RFC 7230 §3.3.3).
        if (chunked) {
            return Request.withStreamingBody(method, path, version, headers,
                    new ChunkedInputStream(inputStream), true);
        }

        if (transferEncoding != null && !transferEncoding.isBlank()) {
            throw new IOException("Unsupported Transfer-Encoding: " + transferEncoding);
        }

        String contentLengthStr = headers.get("content-length");
        if (contentLengthStr != null) {
            long contentLength;
            try {
                contentLength = Long.parseLong(contentLengthStr.trim());
            } catch (NumberFormatException e) {
                throw new IOException("Invalid Content-Length: " + contentLengthStr);
            }
            if (contentLength < 0) {
                throw new IOException("Negative Content-Length: " + contentLengthStr);
            }
            if (contentLength == 0) {
                return Request.withStreamingBody(method, path, version, headers, null, false);
            }
            return Request.withStreamingBody(method, path, version, headers,
                    new BoundedInputStream(inputStream, contentLength), true);
        }

        // No length or chunk framing: only a closing connection delimits the body.
        // GET/HEAD never carry a meaningful body without a length, so do not block on them.
        boolean methodCanHaveBody = !"GET".equalsIgnoreCase(method)
                && !"HEAD".equalsIgnoreCase(method)
                && !"OPTIONS".equalsIgnoreCase(method);
        if (methodCanHaveBody
                && headers.containsKey("connection")
                && headers.get("connection").equalsIgnoreCase("close")) {
            return Request.withStreamingBody(method, path, version, headers, inputStream, true);
        }

        return Request.withStreamingBody(method, path, version, headers, null, false);
    }

    /** Case-insensitive comma-separated token lookup for header values such as Transfer-Encoding. */
    private static boolean hasToken(String headerValue, String token) {
        for (String part : headerValue.split(",")) {
            if (part.trim().equalsIgnoreCase(token)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Reads a line from the input stream.
     * Handles both CRLF and LF line endings.
     *
     * @param inputStream the input stream
     * @return the line without line ending, or null if end of stream
     * @throws IOException if reading fails
     */
    private static String readLine(InputStream inputStream) throws IOException {
        StringBuilder line = new StringBuilder();
        int b;

        while ((b = inputStream.read()) != -1) {
            if (b == '\r') {
                // Check for LF
                int next = inputStream.read();
                if (next == '\n') {
                    break; // CRLF line ending
                }
                // Bare CR: preserve following char as part of the line
                line.append('\r');
                if (next != -1) {
                    line.append((char) next);
                }
                continue;
            }
            if (b == '\n') {
                break; // LF line ending
            }
            line.append((char) b);
        }

        if (line.length() == 0 && b == -1) {
            return null;
        }
        return line.toString();
    }
}
