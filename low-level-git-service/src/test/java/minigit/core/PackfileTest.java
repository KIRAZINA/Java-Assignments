package minigit.core;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import minigit.model.GitObject;
import minigit.model.ObjectType;
import minigit.util.PathUtils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Tests for {@link PackfileParser} (Task 3): varint size encoding, zlib round-trips,
 * checksum verification, and the HTTP packfile endpoints.
 */
public class PackfileTest {

    @TempDir
    Path tempDir;

    // ==================== Unit: codec round trip ====================

    @Test
    public void testPackRoundTripTenObjects() {
        List<GitObject> objects = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            objects.add(new GitObject(minigit.model.ObjectType.BLOB,
                    ("pack-payload-" + i + "-" + "x".repeat(i * 37)).getBytes(StandardCharsets.UTF_8)));
        }
        objects.add(new GitObject(minigit.model.ObjectType.TREE, "100644 a\0abc".getBytes(StandardCharsets.UTF_8)));

        byte[] pack = PackfileParser.writePack(objects);
        List<GitObject> unpacked = PackfileParser.readPack(pack);

        assertEquals(objects.size(), unpacked.size());
        Set<String> expected = new HashSet<>();
        Set<String> actual = new HashSet<>();
        for (int i = 0; i < objects.size(); i++) {
            expected.add(objects.get(i).getHash());
            actual.add(unpacked.get(i).getHash());
            assertArrayEquals(objects.get(i).getContent(), unpacked.get(i).getContent());
            assertEquals(objects.get(i).getType(), unpacked.get(i).getType());
        }
        assertEquals(expected, actual);
    }

    @Test
    public void testVarintSizeEncoding() {
        long[] sizes = {0, 1, 15, 16, 127, 128, 4095, 4096, 100_000, Long.MAX_VALUE / 1024};
        for (long size : sizes) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            PackfileParser.writeEntryHeader(out, PackfileParser.OBJ_BLOB, size);
            PackfileParser.EntryHeader header =
                    PackfileParser.readEntryHeader(out.toByteArray(), 0);
            assertEquals(PackfileParser.OBJ_BLOB, header.typeCode());
            assertEquals(size, header.size());
            assertEquals(out.size(), header.nextOffset(), "offset mismatch for size " + size);
        }
    }

    @Test
    public void testChecksumTamperingDetected() {
        List<GitObject> objects = List.of(
                new GitObject(minigit.model.ObjectType.BLOB, "tamper-me".getBytes(StandardCharsets.UTF_8)));
        byte[] pack = PackfileParser.writePack(objects);

        pack[pack.length - 1] ^= 0xFF; // corrupt trailer
        assertThrows(IllegalArgumentException.class, () -> PackfileParser.readPack(pack));

        byte[] badMagic = PackfileParser.writePack(objects);
        badMagic[0] = 'X';
        assertThrows(IllegalArgumentException.class, () -> PackfileParser.readPack(badMagic));
    }

    // ==================== HTTP endpoints ====================

    @Test
    public void testPackUploadDownloadRoundTripViaHttp() throws Exception {
        try (HttpServerTestHarness h = new HttpServerTestHarness(tempDir)) {
            h.init();

            // Build 10 objects locally, then pack them exactly as a client would.
            List<GitObject> objects = new ArrayList<>();
            for (int i = 0; i < 10; i++) {
                objects.add(new GitObject(minigit.model.ObjectType.BLOB,
                        ("http-pack-" + i).getBytes(StandardCharsets.UTF_8)));
            }
            byte[] pack = PackfileParser.writePack(objects);

            // POST /pack — upload
            HttpResponse post = h.request("POST", "/pack", pack);
            assertEquals(200, post.status());
            String[] hashes = post.bodyAsString().trim().split("\n");
            assertEquals(10, hashes.length);

            // GET /pack?hash=..&hash=.. — download (chunked TE)
            StringBuilder query = new StringBuilder("/pack?");
            for (String hash : hashes) {
                query.append("hash=").append(hash).append("&");
            }
            HttpResponse get = h.request("GET", query.toString(), null);
            assertEquals(200, get.status());
            assertTrue(get.transferEncodingChunked(), "response must use chunked TE");

            List<GitObject> downloaded = PackfileParser.readPack(get.body());
            assertEquals(10, downloaded.size());
            for (GitObject obj : downloaded) {
                assertTrue(hashesContains(hashes, obj.getHash()));
            }
        }
    }

    private static boolean hashesContains(String[] hashes, String hash) {
        for (String h : hashes) {
            if (h.equals(hash)) {
                return true;
            }
        }
        return false;
    }

    /** Minimal raw-socket HTTP client used by these tests. */
    public record HttpResponse(int status, java.util.Map<String, String> headers, byte[] body) {
        public String bodyAsString() {
            return body == null ? "" : new String(body, StandardCharsets.UTF_8);
        }
        public boolean transferEncodingChunked() {
            String te = headers.get("transfer-encoding");
            return te != null && te.toLowerCase().contains("chunked");
        }
    }

    public static class HttpServerTestHarness implements AutoCloseable {
        private final minigit.server.HttpServer server;
        private Thread thread;
        private final String baseUrl;

        public HttpServerTestHarness(Path repoDir) throws IOException {
            server = new minigit.server.HttpServer(0, repoDir.toString());
            thread = newServerThread();
            thread.start();
            waitForServer();
            baseUrl = "http://localhost:" + server.getPort();
        }

        private Thread newServerThread() {
            return new Thread(() -> {
                try {
                    server.start();
                } catch (IOException ignored) {
                }
            }, "minigit-test-http-server");
        }

        /**
         * Stops and restarts the server on the same port and repository. Used by recovery tests:
         * startup must replay the WAL before accepting the first request after the restart.
         */
        public void restart() {
            server.stop();
            try {
                thread.join(5000);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while stopping test server", e);
            }
            if (thread.isAlive()) {
                throw new IllegalStateException("Old test server thread did not terminate");
            }
            thread = newServerThread();
            thread.start();
            waitForServer();
        }

        public void init() throws IOException {
            HttpResponse r = request("POST", "/init", null);
            if (r.status() != 201 && r.status() != 409) {
                throw new IllegalStateException("init failed: " + r.status());
            }
        }

        /** The on-disk repository root this server instance serves. */
        public Path repoRoot() {
            return server.getRepository().getGitRoot();
        }

        public int port() {
            return server.getPort();
        }

        public String baseUrl() {
            return baseUrl;
        }

        public HttpResponse request(String method, String pathWithQuery, byte[] body) throws IOException {
            try (java.net.Socket socket = new java.net.Socket("localhost", port())) {
                socket.setSoTimeout(15000);
                var out = socket.getOutputStream();
                StringBuilder head = new StringBuilder();
                head.append(method).append(' ').append(pathWithQuery).append(" HTTP/1.1\r\n");
                head.append("Host: localhost\r\n");
                if (body != null) {
                    head.append("Content-Length: ").append(body.length).append("\r\n");
                    head.append("Content-Type: application/octet-stream\r\n");
                } else {
                    head.append("Content-Length: 0\r\n");
                }
                head.append("Connection: close\r\n\r\n");
                out.write(head.toString().getBytes(StandardCharsets.US_ASCII));
                if (body != null) {
                    out.write(body);
                }
                out.flush();

                ByteArrayOutputStream raw = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = socket.getInputStream().read(buf)) != -1) {
                    raw.write(buf, 0, n);
                }
                return parseResponse(raw.toByteArray(), method);
            }
        }

        /** Parses a raw HTTP response, decoding chunked bodies when present. */
        private static HttpResponse parseResponse(byte[] raw, String method) {
            int headerEnd = indexOf(raw, "\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
            if (headerEnd < 0) {
                throw new IllegalStateException("Malformed HTTP response");
            }
            String headerBlock = new String(raw, 0, headerEnd, StandardCharsets.US_ASCII);
            String[] lines = headerBlock.split("\r\n");
            int status = Integer.parseInt(lines[0].split("\\s+")[1]);

            java.util.Map<String, String> headers = new java.util.HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                headers.put(lines[i].substring(0, colon).trim().toLowerCase(),
                        lines[i].substring(colon + 1).trim());
            }

            byte[] rawBody = java.util.Arrays.copyOfRange(raw, headerEnd + 4, raw.length);
            byte[] body;
            String te = headers.get("transfer-encoding");
            if (te != null && te.toLowerCase().contains("chunked")) {
                body = dechunk(rawBody);
            } else {
                String cl = headers.get("content-length");
                int len = cl == null ? rawBody.length : Integer.parseInt(cl);
                body = len <= rawBody.length
                        ? java.util.Arrays.copyOfRange(rawBody, 0, len) : rawBody;
            }
            if ("HEAD".equalsIgnoreCase(method)) {
                body = new byte[0];
            }
            return new HttpResponse(status, headers, body);
        }

        private static byte[] dechunk(byte[] data) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            int pos = 0;
            while (pos < data.length) {
                int lineEnd = pos;
                while (lineEnd + 1 < data.length
                        && !(data[lineEnd] == '\r' && data[lineEnd + 1] == '\n')) {
                    lineEnd++;
                }
                int chunkLen = Integer.parseInt(
                        new String(data, pos, lineEnd - pos, StandardCharsets.US_ASCII).trim(), 16);
                if (chunkLen == 0) {
                    break;
                }
                out.write(data, lineEnd + 2, chunkLen);
                pos = lineEnd + 2 + chunkLen + 2; // skip data + trailing CRLF
            }
            return out.toByteArray();
        }

        private static int indexOf(byte[] hay, byte[] needle) {
            outer:
            for (int i = 0; i <= hay.length - needle.length; i++) {
                for (int j = 0; j < needle.length; j++) {
                    if (hay[i + j] != needle[j]) {
                        continue outer;
                    }
                }
                return i;
            }
            return -1;
        }

        void waitForServer() {
            for (int i = 0; i < 30; i++) {
                try {
                    HttpResponse r = request("GET", "/", null);
                    if (r.status() == 200) {
                        return;
                    }
                } catch (IOException e) {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
            throw new RuntimeException("Server failed to start");
        }

        @Override
        public void close() {
            server.stop();
            try {
                thread.join(500);
            } catch (InterruptedException e) {
                thread.interrupt();
            }
        }
    }
}



