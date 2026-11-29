package minigit.server;

import minigit.core.PackfileParser;
import minigit.core.PackfileTest.HttpResponse;
import minigit.core.PackfileTest.HttpServerTestHarness;
import minigit.model.GitObject;
import minigit.model.ObjectType;
import minigit.util.PathUtils;
import minigit.util.PktLine;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Verifies the smart-protocol error boundary: pre-negotiation failures stay HTTP errors,
 * while execution failures after a valid negotiation become Git pkt-line {@code ERR}
 * (or an {@code unpack <status>}) payload in an HTTP 200 response.
 */
public class GitProtocolErrorTest {

    private static final String ZERO_HASH = "0000000000000000000000000000000000000000";

    @TempDir
    Path tempDir;

    private HttpServerTestHarness h;

    @BeforeEach
    public void setUp() throws Exception {
        h = new HttpServerTestHarness(tempDir);
        h.init();
    }

    @AfterEach
    public void tearDown() {
        if (h != null) {
            h.close();
        }
    }

    // ==================== pkt-line framing ====================

    @Test
    public void testErrPacketIsFramedAndSanitized() throws Exception {
        byte[] packet = PktLine.error(
                "java.lang.IllegalStateException: boom\n"
                        + "\tat com.example.Internal.secret(Internal.java:42)\n"
                        + "Caused by: java.lang.IllegalStateException: repository lock timeout");
        PktLine.Packet decoded = PktLine.readPacket(new ByteArrayInputStream(packet));

        assertNotNull(decoded);
        assertEquals("ERR boom Caused by: repository lock timeout\n", decoded.payload());
        assertFalse(decoded.payload().contains("java.lang."));
        assertFalse(decoded.payload().contains("\tat "));
        assertNull(PktLine.readPacket(new ByteArrayInputStream(new byte[0])));
    }

    // ==================== upload-pack ====================

    @Test
    public void testUploadPackInternalFailureIsPktLineErr() throws Exception {
        GitObject malformedCommit = new GitObject(ObjectType.COMMIT,
                "this is not a commit".getBytes(StandardCharsets.UTF_8));
        String hash = writeObjectDirect(h.repoRoot(), malformedCommit);

        HttpResponse response = h.request("POST", "/git-upload-pack", uploadRequest(hash));
        String payload = assertSingleUploadErr(response);

        assertTrue(payload.contains("upload-pack failed"), payload);
        assertTrue(payload.contains("Missing tree hash"), payload);
        assertFalse(payload.contains("java.lang."), payload);
        assertFalse(payload.contains("Exception"), payload);
    }

    @Test
    public void testUploadPackMissingObjectIsPktLineErr() throws Exception {
        String missing = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa";
        HttpResponse response = h.request("POST", "/git-upload-pack", uploadRequest(missing));
        String payload = assertSingleUploadErr(response);

        assertTrue(payload.contains("missing object"), payload);
        assertTrue(payload.contains(missing), payload);
    }

    @Test
    public void testMalformedUploadPackNegotiationIsHttp400() throws Exception {
        HttpResponse response = h.request("POST", "/git-upload-pack",
                "not a pkt-line".getBytes(StandardCharsets.UTF_8));

        assertEquals(400, response.status());
        assertTrue(response.headers().get("content-type").startsWith("text/plain"));
        assertFalse(response.bodyAsString().startsWith("ERR "));
    }

    @Test
    public void testUnsupportedRequestMediaTypeIsHttp415() throws Exception {
        byte[] body = uploadRequest("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa");
        int status = rawStatus("POST", "/git-upload-pack", body, "text/plain");

        assertEquals(415, status);
    }

    @Test
    public void testUninitializedRepositoryIsHttp404BeforeProtocol() throws Exception {
        Path emptyRepo = tempDir.resolve("uninitialized");
        try (HttpServerTestHarness uninitialized = new HttpServerTestHarness(emptyRepo)) {
            HttpResponse response = uninitialized.request("POST", "/git-upload-pack",
                    uploadRequest("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"));
            assertEquals(404, response.status());
        }
    }

    // ==================== receive-pack ====================

    @Test
    public void testReceivePackCorruptPackReturnsUnpackFailure() throws Exception {
        GitObject blob = new GitObject(ObjectType.BLOB,
                "corrupt-me".getBytes(StandardCharsets.UTF_8));
        byte[] pack = PackfileParser.writePack(List.of(blob));
        pack[pack.length - 1] ^= 0x01; // damage the SHA-1 trailer

        byte[] body = PktLine.concat(
                PktLine.encode(ZERO_HASH + " " + blob.getHash()
                        + " refs/heads/broken\0report-status\n"),
                PktLine.flush(),
                pack);

        HttpResponse response = h.request("POST", "/git-receive-pack", body);
        assertEquals(200, response.status());
        assertTrue(response.headers().get("content-type")
                .startsWith("application/x-git-receive-pack-result"));

        List<String> lines = PktLine.decode(response.body(), 0).lines();
        assertEquals(1, lines.size(), () -> "report: " + lines);
        assertTrue(lines.get(0).startsWith("unpack "), lines.get(0));
        assertNotEquals("unpack ok", lines.get(0));
        assertTrue(lines.get(0).contains("unpack failed"), lines.get(0));
    }

    @Test
    public void testMalformedReceivePackCommandIsHttp400() throws Exception {
        byte[] body = PktLine.concat(
                PktLine.encode("bogus-command\n"),
                PktLine.flush());

        HttpResponse response = h.request("POST", "/git-receive-pack", body);
        assertEquals(400, response.status());
    }

    // ==================== native Git client ====================

    @Test
    public void testNativeGitClonePrintsRemoteErrorWithoutHanging() throws Exception {
        assumeTrue(gitAvailable(), "git binary not available");

        GitObject malformedCommit = new GitObject(ObjectType.COMMIT,
                "not a commit".getBytes(StandardCharsets.UTF_8));
        String hash = writeObjectDirect(h.repoRoot(), malformedCommit);
        HttpResponse ref = h.request("PUT", "/refs/heads/main",
                hash.getBytes(StandardCharsets.UTF_8));
        assertTrue(ref.status() == 200 || ref.status() == 201, () -> "ref status: " + ref.status());

        Path work = Files.createDirectories(tempDir.resolve("protocol-error-clone"));
        ExecResult result = exec(work, "git", "-c", "init.defaultBranch=main",
                "clone", h.baseUrl() + "/", "target");

        assertNotEquals(0, result.exitCode(), () -> "clone unexpectedly succeeded: " + result.output());
        String output = result.output().toLowerCase(Locale.ROOT);
        assertTrue(output.contains("remote error") || output.contains("missing tree hash"),
                () -> "native Git did not surface the protocol error: " + result.output());
    }

    // ==================== helpers ====================

    private static byte[] uploadRequest(String... hashes) {
        List<byte[]> parts = new ArrayList<>();
        for (String hash : hashes) {
            parts.add(PktLine.encode("want " + hash + "\n"));
        }
        parts.add(PktLine.flush());
        parts.add(PktLine.encode("done\n"));
        return PktLine.concat(parts.toArray(new byte[0][]));
    }

    private static String assertSingleUploadErr(HttpResponse response) throws Exception {
        assertEquals(200, response.status(), () -> "body: " + response.bodyAsString());
        assertEquals("application/x-git-upload-pack-result",
                response.headers().get("content-type"));

        PktLine.Packet packet = PktLine.readPacket(new ByteArrayInputStream(response.body()));
        assertNotNull(packet, "missing ERR packet");
        assertNull(PktLine.readPacket(new ByteArrayInputStream(
                        java.util.Arrays.copyOfRange(response.body(),
                                packet.length(), response.body().length))),
                "ERR response must contain exactly one pkt-line");
        String payload = packet.payload();
        assertNotNull(payload);
        assertTrue(payload.startsWith("ERR "), payload);
        assertTrue(payload.endsWith("\n"), payload);
        return payload;
    }

    private static String writeObjectDirect(Path repoRoot, GitObject object) throws Exception {
        Path objectPath = PathUtils.getObjectPath(repoRoot, object.getHash());
        Files.createDirectories(objectPath.getParent());
        Files.write(objectPath, object.serialize());
        return object.getHash();
    }

    /** Sends one request with an explicit media type and returns only the HTTP status. */
    private int rawStatus(String method, String path, byte[] body, String contentType)
            throws Exception {
        try (Socket socket = new Socket("localhost", h.port())) {
            socket.setSoTimeout(10_000);
            String head = method + " " + path + " HTTP/1.1\r\n"
                    + "Host: localhost\r\n"
                    + "Content-Type: " + contentType + "\r\n"
                    + "Content-Length: " + body.length + "\r\n"
                    + "Connection: close\r\n\r\n";
            socket.getOutputStream().write(head.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().write(body);
            socket.getOutputStream().flush();

            BufferedReader reader = new BufferedReader(new InputStreamReader(
                    socket.getInputStream(), StandardCharsets.US_ASCII));
            String statusLine = reader.readLine();
            assertNotNull(statusLine, "server closed without an HTTP status line");
            int status = Integer.parseInt(statusLine.split(" ")[1]);
            // Drain the response so the server does not report a reset while writing it.
            while (reader.readLine() != null) {
                // discard headers and body
            }
            return status;
        }
    }

    private static boolean gitAvailable() {
        try {
            Process process = new ProcessBuilder("git", "--version").start();
            return process.waitFor(5, TimeUnit.SECONDS) && process.exitValue() == 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static ExecResult exec(Path cwd, String... command) throws Exception {
        ProcessBuilder builder = new ProcessBuilder(command);
        builder.directory(cwd.toFile());
        builder.environment().putIfAbsent("GIT_TERMINAL_PROMPT", "0");
        builder.redirectErrorStream(true);
        Process process = builder.start();
        boolean finished = process.waitFor(30, TimeUnit.SECONDS);
        if (!finished) {
            process.destroyForcibly();
            return new ExecResult(-1, "git command timed out: " + String.join(" ", command));
        }
        return new ExecResult(process.exitValue(),
                new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8));
    }

    private record ExecResult(int exitCode, String output) {
    }
}
