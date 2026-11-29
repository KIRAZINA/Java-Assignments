package minigit.server;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

import minigit.core.PackfileParser;
import minigit.core.PackfileTest.HttpResponse;
import minigit.core.PackfileTest.HttpServerTestHarness;
import minigit.model.GitObject;
import minigit.model.ObjectType;
import minigit.util.PktLine;

/**
 * Tests for the Git smart HTTP protocol implementation (Task 5):
 * discovery advertisement, upload-pack fetches, receive-pack pushes,
 * plus end-to-end verification with a REAL git binary when available.
 */
public class GitProtocolTest {

    @TempDir
    Path tempDir;

    private HttpServerTestHarness h;

    @BeforeEach
    public void setUp() throws IOException {
        h = new HttpServerTestHarness(tempDir);
        h.init();
    }

    @AfterEach
    public void tearDown() {
        if (h != null) {
            h.close();
        }
    }

    // ==================== Discovery ====================

    @Test
    public void testInfoRefsAdvertisementFormat() throws Exception {
        String blobHash = storeObject(h, "advertised-blob");
        branch(h, "heads/main", blobHash);

        HttpResponse r = h.request("GET", "/info/refs?service=git-upload-pack", null);
        assertEquals(200, r.status());
        assertTrue(r.headers().get("content-type").startsWith("application/x-git-upload-pack-advertisement"));

        String body = r.bodyAsString();
        // Service announcement must be the first pkt-line, followed by a flush-pkt...
        int firstLen = Integer.parseInt(body.substring(0, 4), 16); // includes its own prefix
        assertEquals("# service=git-upload-pack\n", body.substring(4, firstLen));
        assertEquals("0000", body.substring(firstLen, firstLen + 4),
                "flush-pkt must follow service line; body=" + body);
        // ...and the ref record afterwards.
        assertTrue(body.contains(blobHash + " refs/heads/main"),
                "advertisement must contain the ref: " + body);
        assertTrue(body.endsWith("0000"));
    }

    @Test
    public void testInfoRefsRejectsUnknownService() throws Exception {
        HttpResponse r = h.request("GET", "/info/refs?service=git-evil-pack", null);
        assertEquals(400, r.status());
        HttpResponse r2 = h.request("GET", "/info/refs", null);
        assertEquals(400, r2.status());
    }

    // ==================== Fetch (upload-pack) ====================

    @Test
    public void testUploadPackServesRequestedObjects() throws Exception {
        // Build a small chain server-side: blob <- tree <- commit.
        String blobHash = storeObject(h, "fetch-me");
        String treeHash = createTreeViaHandler(h, blobHash);
        String commitHash = createCommitViaPost(treeHash);

        // Client "wants" the commit; server must expand to the full closure.
        byte[] requestBody = PktLine.concat(
                PktLine.encode("want " + commitHash + "\n"),
                PktLine.flush(),
                PktLine.encode("done\n"));

        HttpResponse r = h.request("POST", "/git-upload-pack", requestBody);
        assertEquals(200, r.status(), () -> "upload-pack failed: " + r.bodyAsString());
        assertTrue(r.headers().get("content-type")
                .startsWith("application/x-git-upload-pack-result"));

        // NAK pkt followed by the raw packfile.
        String nak = new String(r.body(), 0, 8, StandardCharsets.UTF_8);
        assertEquals("0008NAK\n", nak);
        List<GitObject> pack = PackfileParser.readPack(
                java.util.Arrays.copyOfRange(r.body(), 8, r.body().length));

        Set<String> served = new HashSet<>();
        for (GitObject o : pack) {
            served.add(o.getHash());
        }
        assertTrue(served.contains(commitHash), "pack must contain the wanted commit");
        assertTrue(served.contains(treeHash), "pack must contain the tree");
        assertTrue(served.contains(blobHash), "pack must contain the reachable blob");
    }

    // ==================== Push (receive-pack) ====================

    @Test
    public void testReceivePackStoresObjectsAndMovesRef() throws Exception {
        // A complete blob <- tree <- commit chain pushed as one pack plus a create command.
        GitObject blob = new GitObject(ObjectType.BLOB, "pushed-blob".getBytes(StandardCharsets.UTF_8));
        var entry = new minigit.model.TreeEntry("100644", "f.txt", blob.getHash());
        GitObject tree = new GitObject(ObjectType.TREE, entry.serialize());
        GitObject commit = new GitObject(ObjectType.COMMIT,
                ("tree " + tree.getHash() + "\nauthor P <p@x>\n\npush")
                        .getBytes(StandardCharsets.UTF_8));
        String newHead = commit.getHash();

        byte[] pack = PackfileParser.writePack(List.of(blob, tree, commit));

        byte[] body = PktLine.concat(
                PktLine.encode("0000000000000000000000000000000000000000 "
                        + newHead + " refs/heads/pushed\0report-status\n"),
                PktLine.flush(),
                pack);

        HttpResponse r = h.request("POST", "/git-receive-pack", body);
        assertEquals(200, r.status(), () -> "receive-pack failed: " + r.bodyAsString());

        String report = r.bodyAsString();
        assertTrue(report.contains("unpack ok"), "report: " + report);
        assertTrue(report.contains("ok refs/heads/pushed"), "report: " + report);

        // Objects stored, ref moved atomically.
        assertTrue(tempDir.resolve(".mini-git/objects/"
                + blob.getHash().substring(0, 2)).toFile().exists());
        HttpResponse ref = h.request("GET", "/refs/heads/pushed", null);
        assertEquals(200, ref.status(), () -> "ref GET failed: " + ref.bodyAsString());
        assertEquals(newHead, ref.bodyAsString().trim());
    }

    /**
     * A stale-old-value push (someone else already moved the branch) must be rejected
     * with an ng status instead of silently clobbering the winner — the CAS guarantee.
     */
    @Test
    public void testReceivePackRejectsStaleRefUpdate() throws Exception {
        String current = "2aae6c35c94fcfb415dbe95f408b9ce91ee846ed";
        branch(h, "heads/raced", current);

        // The client's "old" does NOT match what is on the server — a lost CAS race.
        String staleOld = "1111111111111111111111111111111111111111";
        String loserNew = "3bbf7c46c94fcfb415dbe95f408b9ce91ee846ef";
        byte[] body = PktLine.concat(
                PktLine.encode(staleOld + " " + loserNew + " refs/heads/raced\n"),
                PktLine.flush()); // no packfile: the command must be rejected before unpack matters

        HttpResponse r = h.request("POST", "/git-receive-pack", body);
        assertEquals(200, r.status());
        assertTrue(r.bodyAsString().contains("ng refs/heads/raced"),
                "stale update must be rejected: " + r.bodyAsString());

        // Ref untouched.
        HttpResponse ref = h.request("GET", "/refs/heads/raced", null);
        assertEquals(current, ref.bodyAsString().trim());
    }

    // ==================== Real git integration ====================

    @Test
    public void testRealGitCloneEmptyRepository() throws Exception {
        assumeTrue(gitAvailable(), "git binary not available");
        Path work = Files.createTempDirectory("minigit-empty-clone");
        ExecResult result = exec(work, "git", "-c", "init.defaultBranch=main",
                "clone", h.baseUrl() + "/", "empty");
        assertEquals(0, result.exitCode(), () -> "clone failed: " + result.output());
        assertTrue(Files.exists(work.resolve("empty/.git")));
    }

    /**
     * Full loop with the real git binary: clone the (empty) repo, create a commit,
     * push it back through git-receive-pack, then clone again and verify the file.
     */
    @Test
    public void testRealGitCommitPushAndReClone() throws Exception {
        assumeTrue(gitAvailable(), "git binary not available");

        Path work = Files.createTempDirectory("minigit-e2e");
        String url = h.baseUrl() + "/";

        ExecResult clone1 = exec(work, "git", "-c", "init.defaultBranch=main",
                "clone", url, "repo1");
        assertEquals(0, clone1.exitCode(), () -> "initial clone failed: " + clone1.output());

        Path repo1 = work.resolve("repo1");
        Files.writeString(repo1.resolve("hello.txt"), "hello from real git\n");
        assertEquals(0, exec(repo1, "git", "-c", "user.email=t@e.com", "-c", "user.name=T",
                "add", "hello.txt").exitCode());
        ExecResult commit = exec(repo1, "git", "-c", "user.email=t@e.com", "-c", "user.name=T",
                "commit", "-m", "first real commit");
        assertEquals(0, commit.exitCode(), () -> "commit failed: " + commit.output());

        ExecResult push = exec(repo1, "git", "push", "--verbose", "origin", "main");
        assertEquals(0, push.exitCode(), () -> "push failed: " + push.output()
                + "\nstderr merged above");

        // Server must now hold the pushed ref.
        HttpResponse ref = h.request("GET", "/refs/heads/main", null);
        assertEquals(200, ref.status());
        assertTrue(ref.bodyAsString().trim().matches("[0-9a-f]{40}"));

        // Second clone must receive the pushed history via upload-pack.
        ExecResult clone2 = exec(work, "git", "-c", "init.defaultBranch=main",
                "clone", url, "repo2");
        assertEquals(0, clone2.exitCode(), () -> "second clone failed: " + clone2.output());
        // Real git on Windows may check the text out with CRLF (core.autocrlf) — compare normalized.
        String checkedOut = Files.readString(work.resolve("repo2/hello.txt"))
                .replace("\r\n", "\n");
        assertEquals("hello from real git\n", checkedOut);
    }

    /**
     * A second push of a large, barely-changed file makes Git send delta-compressed
     * objects (often a thin pack with REF deltas). The push and a fresh clone must both
     * succeed, proving that receive-pack reconstructed every delta before updating the ref.
     */
    @Test
    public void testRealGitSecondPushWithDeltaPack() throws Exception {
        assumeTrue(gitAvailable(), "git binary not available");

        Path work = Files.createTempDirectory("minigit-delta-e2e");
        String url = h.baseUrl() + "/";
        ExecResult clone = exec(work, "git", "-c", "init.defaultBranch=main",
                "clone", url, "repo");
        assertEquals(0, clone.exitCode(), () -> "initial clone failed: " + clone.output());

        Path repo = work.resolve("repo");
        StringBuilder content = new StringBuilder();
        for (int i = 0; i < 4000; i++) {
            content.append("line ").append(i)
                    .append(" alpha beta gamma delta epsilon\n");
        }
        Files.writeString(repo.resolve("large.txt"), content.toString());
        assertEquals(0, exec(repo, "git", "add", "large.txt").exitCode());
        ExecResult first = exec(repo, "git", "-c", "user.email=t@e.com",
                "-c", "user.name=T", "commit", "-m", "large initial file");
        assertEquals(0, first.exitCode(), () -> "first commit failed: " + first.output());
        ExecResult firstPush = exec(repo, "git", "push", "origin", "main");
        assertEquals(0, firstPush.exitCode(), () -> "first push failed: " + firstPush.output());

        String changed = content.toString().replace(
                "line 2000 alpha beta gamma delta epsilon",
                "line 2000 alpha beta gamma delta EPSILON-changed");
        Files.writeString(repo.resolve("large.txt"), changed);
        assertEquals(0, exec(repo, "git", "add", "large.txt").exitCode());
        ExecResult second = exec(repo, "git", "-c", "user.email=t@e.com",
                "-c", "user.name=T", "commit", "-m", "small change to large file");
        assertEquals(0, second.exitCode(), () -> "second commit failed: " + second.output());
        ExecResult secondPush = exec(repo, "git", "push", "origin", "main");
        assertEquals(0, secondPush.exitCode(), () -> "delta push failed: " + secondPush.output());

        ExecResult clone2 = exec(work, "git", "-c", "init.defaultBranch=main",
                "clone", url, "repo2");
        assertEquals(0, clone2.exitCode(), () -> "clone after delta push failed: " + clone2.output());
        String checkedOut = Files.readString(work.resolve("repo2/large.txt"))
                .replace("\r\n", "\n");
        assertTrue(checkedOut.contains("EPSILON-changed"),
                "clone must contain the changed line");
        assertEquals(changed, checkedOut);
    }

    // ==================== helpers ====================

    /** Stores a blob through PUT /objects and returns its hash. */
    private static String storeObject(HttpServerTestHarness harness, String content) throws Exception {
        HttpResponse r = harness.request("PUT", "/objects", content.getBytes(StandardCharsets.UTF_8));
        assertEquals(201, r.status());
        return r.headers().get("location").substring("/objects/".length());
    }

    /** Creates a branch pointing at an arbitrary hash (test fixture helper). */
    private static void branch(HttpServerTestHarness harness, String name, String hash) throws Exception {
        HttpResponse r = harness.request("PUT", "/refs/" + name, hash.getBytes(StandardCharsets.UTF_8));
        assertTrue(r.status() == 200 || r.status() == 201);
    }

    /** Builds a well-formed tree object locally and writes it straight into the object store. */
    private static String createTreeViaHandler(HttpServerTestHarness harness, String blobHash) throws Exception {
        var entry = new minigit.model.TreeEntry("100644", "file.bin", blobHash);
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        buf.writeBytes(entry.serialize());
        GitObject tree = new GitObject(ObjectType.TREE, buf.toByteArray());
        return writeObjectDirect(harness, tree);
    }

    /** Writes a pre-serialized Git object directly into the server's object store on disk. */
    private static String writeObjectDirect(HttpServerTestHarness harness, GitObject object) throws Exception {
        java.nio.file.Path objectPath = minigit.util.PathUtils.getObjectPath(
                harness.repoRoot(), object.getHash());
        java.nio.file.Files.createDirectories(objectPath.getParent());
        java.nio.file.Files.write(objectPath, object.serialize());
        return object.getHash();
    }

    private String createCommitViaPost(String treeHash) throws Exception {
        String parent = "";
        HttpResponse head = h.request("GET", "/HEAD", null);
        if (!head.bodyAsString().startsWith("ref:")) {
            parent = head.bodyAsString().trim();
        }
        String body = treeHash + "\n" + parent + "\nTester <t@example.com>\nprotocol-test";
        HttpResponse r = h.request("POST", "/commit", body.getBytes(StandardCharsets.UTF_8));
        assertEquals(201, r.status());
        return r.bodyAsString().replace("Commit created: ", "").trim();
    }

    private static boolean gitAvailable() {
        try {
            Process p = new ProcessBuilder("git", "--version").start();
            p.waitFor(5, TimeUnit.SECONDS);
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    record ExecResult(int exitCode, String output) {
    }

    private ExecResult exec(Path cwd, String... command) throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(cwd.toFile());
        pb.environment().putIfAbsent("GIT_TERMINAL_PROMPT", "0");
        if (Boolean.getBoolean("git.trace")) {
            pb.environment().put("GIT_TRACE_PACKET", "1");
        }
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        boolean finished = p.waitFor(90, TimeUnit.SECONDS);
        if (!finished) {
            p.destroyForcibly();
            return new ExecResult(-1, "TIMEOUT\n" + out);
        }
        return new ExecResult(p.exitValue(), out);
    }
}
