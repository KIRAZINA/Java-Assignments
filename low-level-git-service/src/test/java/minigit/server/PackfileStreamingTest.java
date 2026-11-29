package minigit.server;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FilterInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import minigit.core.PackfileParser;
import minigit.core.PackfileTest.HttpResponse;
import minigit.core.PackfileTest.HttpServerTestHarness;
import minigit.model.GitObject;
import minigit.model.ObjectType;
import minigit.util.PktLine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Task 2.1 regression tests: packfiles and HTTP bodies are parsed/emitted incrementally,
 * with fixed-size buffers and streaming SHA-1 trailer verification.
 */
public class PackfileStreamingTest {

    @TempDir
    Path tempDir;

    // ==================== Packfile codec ====================

    @Test
    public void testPackWriterAndReaderUseBoundedBuffers() throws Exception {
        byte[] largeContent = patternedBytes(2 * 1024 * 1024 + 17);
        List<GitObject> objects = List.of(
                new GitObject(ObjectType.BLOB, largeContent),
                new GitObject(ObjectType.TREE, "100644 f\0".getBytes(StandardCharsets.US_ASCII)),
                new GitObject(ObjectType.BLOB, "small".getBytes(StandardCharsets.US_ASCII)));

        MaxWriteOutputStream out = new MaxWriteOutputStream();
        long written = PackfileParser.writePack(objects, out);
        byte[] pack = out.toByteArray();

        assertEquals(pack.length, written);
        assertTrue(out.maxWrite <= PackfileParser.BUFFER_SIZE,
                "writer must not request more than 64 KB at a time");
        assertFalse(out.closed, "pack writer must not close the caller's stream");

        MaxWriteOutputStream lazyOut = new MaxWriteOutputStream();
        long lazyWritten = PackfileParser.writePack(objects.size(), objects, lazyOut);
        assertEquals(written, lazyWritten);
        assertArrayEquals(pack, lazyOut.toByteArray());
        assertTrue(lazyOut.maxWrite <= PackfileParser.BUFFER_SIZE);

        MaxReadInputStream in = new MaxReadInputStream(new ByteArrayInputStream(pack));
        List<GitObject> decoded = PackfileParser.readPack(in);
        assertEquals(objects.size(), decoded.size());
        assertArrayEquals(largeContent, decoded.get(0).getContent());
        assertTrue(in.maxRead <= PackfileParser.BUFFER_SIZE,
                "reader must not request more than 64 KB at a time");
    }

    @Test
    public void testChecksumIsVerifiedAfterStreamingEntries() throws Exception {
        byte[] payload = patternedBytes(512 * 1024);
        GitObject object = new GitObject(ObjectType.BLOB, payload);
        byte[] pack = PackfileParser.writePack(List.of(object));
        pack[pack.length - 1] ^= 0x7F;

        AtomicInteger seen = new AtomicInteger();
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> PackfileParser.readPack(new ByteArrayInputStream(pack),
                        ignored -> seen.incrementAndGet()));
        assertTrue(error.getMessage().contains("checksum"), error.getMessage());
        assertEquals(1, seen.get(), "entry should have been consumed before the trailer check");
    }

    @Test
    public void testTruncatedStreamIsRejected() throws Exception {
        GitObject object = new GitObject(ObjectType.BLOB,
                patternedBytes(256 * 1024));
        byte[] pack = PackfileParser.writePack(List.of(object));
        byte[] truncated = java.util.Arrays.copyOf(pack, pack.length - 7);
        assertThrows(IllegalArgumentException.class,
                () -> PackfileParser.readPack(new ByteArrayInputStream(truncated)));
    }

    // ==================== Chunked HTTP requests ====================

    @Test
    public void testChunkedRequestBodyIsDecodedLazily() throws Exception {
        byte[] body = patternedBytes(300_000);
        byte[] requestBytes = rawChunkedRequest("POST", "/git-receive-pack",
                "Transfer-Encoding: chunked\r\nConnection: close\r\n", body, 4093);

        Request request = RequestParser.parse(new ByteArrayInputStream(requestBytes));
        assertTrue(request.hasBody());
        assertTrue(request.isChunked());
        assertEquals(0, request.getContentLength());

        ByteArrayOutputStream decoded = new ByteArrayOutputStream();
        byte[] buffer = new byte[777];
        int n;
        try (InputStream in = request.getBodyStream()) {
            while ((n = in.read(buffer)) != -1) {
                decoded.write(buffer, 0, n);
            }
        }
        assertArrayEquals(body, decoded.toByteArray());
    }

    @Test
    public void testChunkedRequestWithTrailersAndGetBodyCompatibility() throws Exception {
        byte[] body = "trailer-compatible".getBytes(StandardCharsets.UTF_8);
        byte[] requestBytes = rawChunkedRequest("POST", "/objects",
                "Transfer-Encoding: chunked\r\nConnection: close\r\n", body, 3,
                "X-Trace: yes\r\n");

        Request request = RequestParser.parse(new ByteArrayInputStream(requestBytes));
        assertArrayEquals(body, request.getBody());
        assertArrayEquals(body, request.getBody());
    }

    @Test
    public void testContentLengthBodyDoesNotBleedIntoFollowingBytes() throws Exception {
        byte[] requestBytes = ("POST /objects HTTP/1.1\r\n"
                + "Host: localhost\r\nContent-Length: 5\r\n\r\nhelloEXTRA")
                .getBytes(StandardCharsets.US_ASCII);
        Request request = RequestParser.parse(new ByteArrayInputStream(requestBytes));
        assertEquals(5, request.getContentLength());
        assertArrayEquals("hello".getBytes(StandardCharsets.US_ASCII),
                request.getBodyStream().readAllBytes());
    }

    // ==================== Chunked HTTP responses ====================

    @Test
    public void testStreamingResponseUsesChunkedEncodingAndBoundedChunks() throws Exception {
        byte[] payload = patternedBytes(350_000);
        Response response = Response.okChunkedStream("application/x-git-packfile", out -> {
            for (int offset = 0; offset < payload.length; offset += 1000) {
                out.write(payload, offset, Math.min(1000, payload.length - offset));
            }
        });

        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        ResponseWriter.write(response, wire);

        RawHttpResponse parsed = parseResponse(wire.toByteArray());
        assertEquals(200, parsed.status);
        assertEquals("chunked", parsed.headers.get("transfer-encoding"));
        assertNull(parsed.headers.get("content-length"));
        assertArrayEquals(payload, parsed.body);
        assertTrue(parsed.maxChunk <= 64 * 1024,
                "chunk size must stay bounded, was " + parsed.maxChunk);
    }

    // ==================== End-to-end HTTP ====================

    @Test
    public void testChunkedReceivePackUploadStoresLargeObject() throws Exception {
        try (HttpServerTestHarness h = new HttpServerTestHarness(tempDir)) {
            h.init();

            byte[] content = patternedBytes(2 * 1024 * 1024 + 3);
            GitObject blob = new GitObject(ObjectType.BLOB, content);
            var entry = new minigit.model.TreeEntry("100644", "large.bin", blob.getHash());
            GitObject tree = new GitObject(ObjectType.TREE, entry.serialize());
            GitObject commit = new GitObject(ObjectType.COMMIT,
                    ("tree " + tree.getHash() + "\nauthor T <t@x>\n\nchunked upload")
                            .getBytes(StandardCharsets.UTF_8));

            byte[] pack = PackfileParser.writePack(List.of(blob, tree, commit));
            byte[] requestBody = PktLine.concat(
                    PktLine.encode("0000000000000000000000000000000000000000 "
                            + commit.getHash() + " refs/heads/chunked\0report-status\n"),
                    PktLine.flush(),
                    pack);

            RawHttpResponse response = sendChunked(h.port(), "/git-receive-pack", requestBody, 3079);
            assertEquals(200, response.status);
            String report = new String(response.body, StandardCharsets.UTF_8);
            assertTrue(report.contains("unpack ok"), report);
            assertTrue(report.contains("ok refs/heads/chunked"), report);

            HttpResponse ref = h.request("GET", "/refs/heads/chunked", null);
            assertEquals(200, ref.status());
            assertEquals(commit.getHash(), ref.bodyAsString().trim());
        }
    }

    @Test
    public void testUploadPackResponseIsStreamedWithChunkedEncoding() throws Exception {
        try (HttpServerTestHarness h = new HttpServerTestHarness(tempDir)) {
            h.init();

            byte[] content = patternedBytes(1024 * 1024 + 11);
            GitObject blob = new GitObject(ObjectType.BLOB, content);
            HttpResponse put = h.request("PUT", "/objects", content);
            assertEquals(201, put.status());
            String hash = put.headers().get("location").substring("/objects/".length());
            HttpResponse ref = h.request("PUT", "/refs/heads/main",
                    hash.getBytes(StandardCharsets.US_ASCII));
            assertTrue(ref.status() == 200 || ref.status() == 201);

            byte[] request = PktLine.concat(
                    PktLine.encode("want " + hash + "\n"),
                    PktLine.flush(),
                    PktLine.encode("done\n"));
            HttpResponse response = h.request("POST", "/git-upload-pack", request);
            assertEquals(200, response.status());
            assertTrue(response.transferEncodingChunked(),
                    "pack response must use chunked TE");
            assertNull(response.headers().get("content-length"));

            assertEquals("0008NAK\n",
                    new String(response.body(), 0, 8, StandardCharsets.US_ASCII));
            List<GitObject> pack = PackfileParser.readPack(
                    java.util.Arrays.copyOfRange(response.body(), 8, response.body().length));
            assertTrue(pack.stream().anyMatch(o -> o.getHash().equals(blob.getHash())));

            // The same exchange must work when the request body itself is chunked.
            RawHttpResponse chunked = sendChunked(h.port(), "/git-upload-pack", request, 7);
            assertEquals(200, chunked.status);
            assertEquals("chunked", chunked.headers.get("transfer-encoding"));
            assertEquals("0008NAK\n",
                    new String(chunked.body, 0, 8, StandardCharsets.US_ASCII));
        }
    }

    // ==================== helpers ====================

    private static byte[] patternedBytes(int length) {
        byte[] data = new byte[length];
        for (int i = 0; i < length; i++) {
            data[i] = (byte) ((i * 31 + (i >>> 8)) & 0xFF);
        }
        return data;
    }

    private static byte[] rawChunkedRequest(String method, String path, String extraHeaders,
                                            byte[] body, int chunkSize) {
        return rawChunkedRequest(method, path, extraHeaders, body, chunkSize, "");
    }

    private static byte[] rawChunkedRequest(String method, String path, String extraHeaders,
                                            byte[] body, int chunkSize, String trailers) {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        String head = method + " " + path + " HTTP/1.1\r\n"
                + "Host: localhost\r\n" + extraHeaders + "\r\n";
        out.writeBytes(head.getBytes(StandardCharsets.US_ASCII));
        for (int offset = 0; offset < body.length; offset += chunkSize) {
            int len = Math.min(chunkSize, body.length - offset);
            out.writeBytes(Integer.toHexString(len).getBytes(StandardCharsets.US_ASCII));
            out.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
            out.write(body, offset, len);
            out.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
        }
        out.writeBytes("0\r\n".getBytes(StandardCharsets.US_ASCII));
        out.writeBytes(trailers.getBytes(StandardCharsets.US_ASCII));
        out.writeBytes("\r\n".getBytes(StandardCharsets.US_ASCII));
        return out.toByteArray();
    }

    private static RawHttpResponse sendChunked(int port, String path, byte[] body,
                                               int chunkSize) throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(30000);
            OutputStream out = socket.getOutputStream();
            out.write(("POST " + path + " HTTP/1.1\r\n"
                    + "Host: localhost\r\n"
                    + "Transfer-Encoding: chunked\r\n"
                    + "Content-Type: application/octet-stream\r\n"
                    + "Connection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            for (int offset = 0; offset < body.length; offset += chunkSize) {
                int len = Math.min(chunkSize, body.length - offset);
                out.write(Integer.toHexString(len).getBytes(StandardCharsets.US_ASCII));
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
                out.write(body, offset, len);
                out.write("\r\n".getBytes(StandardCharsets.US_ASCII));
            }
            out.write("0\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            return parseResponse(socket.getInputStream().readAllBytes());
        }
    }

    private static RawHttpResponse parseResponse(byte[] raw) {
        int headerEnd = indexOf(raw, "\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
        if (headerEnd < 0) {
            throw new IllegalStateException("Malformed HTTP response");
        }
        String head = new String(raw, 0, headerEnd, StandardCharsets.US_ASCII);
        String[] lines = head.split("\r\n");
        int status = Integer.parseInt(lines[0].split("\\s+")[1]);
        Map<String, String> headers = new HashMap<>();
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            headers.put(lines[i].substring(0, colon).trim().toLowerCase(),
                    lines[i].substring(colon + 1).trim());
        }
        byte[] rawBody = java.util.Arrays.copyOfRange(raw, headerEnd + 4, raw.length);
        String te = headers.get("transfer-encoding");
        if (te != null && te.toLowerCase().contains("chunked")) {
            return decodeChunked(status, headers, rawBody);
        }
        int length = headers.containsKey("content-length")
                ? Integer.parseInt(headers.get("content-length"))
                : rawBody.length;
        byte[] body = java.util.Arrays.copyOf(rawBody, Math.min(length, rawBody.length));
        return new RawHttpResponse(status, headers, body, 0);
    }

    private static RawHttpResponse decodeChunked(int status, Map<String, String> headers,
                                                 byte[] raw) {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int pos = 0;
        int maxChunk = 0;
        while (pos < raw.length) {
            int lineEnd = indexOf(raw, "\r\n".getBytes(StandardCharsets.US_ASCII), pos);
            if (lineEnd < 0) {
                break;
            }
            String sizeText = new String(raw, pos, lineEnd - pos, StandardCharsets.US_ASCII).trim();
            if (sizeText.isEmpty()) {
                break;
            }
            int chunkSize = Integer.parseInt(sizeText, 16);
            if (chunkSize == 0) {
                break;
            }
            maxChunk = Math.max(maxChunk, chunkSize);
            pos = lineEnd + 2;
            body.write(raw, pos, chunkSize);
            pos += chunkSize + 2;
        }
        return new RawHttpResponse(status, headers, body.toByteArray(), maxChunk);
    }

    private static int indexOf(byte[] haystack, byte[] needle) {
        return indexOf(haystack, needle, 0);
    }

    private static int indexOf(byte[] haystack, byte[] needle, int from) {
        outer:
        for (int i = from; i <= haystack.length - needle.length; i++) {
            for (int j = 0; j < needle.length; j++) {
                if (haystack[i + j] != needle[j]) {
                    continue outer;
                }
            }
            return i;
        }
        return -1;
    }

    private record RawHttpResponse(int status, Map<String, String> headers,
                                   byte[] body, int maxChunk) {
    }

    private static final class MaxReadInputStream extends FilterInputStream {
        int maxRead;

        MaxReadInputStream(InputStream in) {
            super(in);
        }

        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            maxRead = Math.max(maxRead, len);
            return super.read(b, off, len);
        }
    }

    private static final class MaxWriteOutputStream extends FilterOutputStream {
        final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        int maxWrite;
        boolean closed;

        MaxWriteOutputStream() {
            super(new ByteArrayOutputStream());
        }

        @Override
        public void write(int b) throws IOException {
            maxWrite = Math.max(maxWrite, 1);
            buffer.write(b);
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            maxWrite = Math.max(maxWrite, len);
            buffer.write(b, off, len);
        }

        @Override
        public void close() throws IOException {
            closed = true;
        }

        byte[] toByteArray() {
            return buffer.toByteArray();
        }
    }
}