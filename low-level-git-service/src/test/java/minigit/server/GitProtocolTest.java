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
import java.nio.file.StandardOpenOption;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import minigit.core.PackfileParser;
import minigit.core.PackfileTest.HttpResponse;
import minigit.core.PackfileTest.HttpServerTestHarness;
import minigit.model.GitObject;
import minigit.model.ObjectType;
import minigit.model.Ref;
import minigit.util.PathUtils;
import minigit.util.PktLine;

/**
 * Tests for the Git smart HTTP protocol implementation (Task 5):
 * discovery advertisement, upload-pack fetches, receive-pack pushes,
 * plus end-to-end verification with a REAL git binary when available.
 * The native suite also covers branches, lightweight tags, thin/delta pushes,
 * parallel fetch/pull, and WAL recovery followed by an immediate push retry.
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
        Path work = newWorkDir("empty-clone");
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

        Path work = newWorkDir("e2e");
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

        Path work = newWorkDir("delta-e2e");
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
        ExecResult secondPush = execWithTrace(repo, "git", "push", "--progress",
                "--thin", "origin", "main");
        assertSuccess(secondPush, "delta push");
        assertDeltaAndThin(secondPush.output());

        ExecResult clone2 = exec(work, "git", "-c", "init.defaultBranch=main",
                "clone", url, "repo2");
        assertEquals(0, clone2.exitCode(), () -> "clone after delta push failed: " + clone2.output());
        String checkedOut = Files.readString(work.resolve("repo2/large.txt"))
                .replace("\r\n", "\n");
        assertTrue(checkedOut.contains("EPSILON-changed"),
                "clone must contain the changed line");
        assertEquals(changed, checkedOut);
    }

    /**
     * Full native Git lifecycle: clone, branch, lightweight tag, two commits, a
     * delta/thin push, and simultaneous fetch + pull from independent clones.
     */
    @Test
    public void testRealGitFullLifecycleBranchesTagsAndParallelFetchPull() throws Exception {
        assumeTrue(gitAvailable(), "git binary not available");
        Path work = newWorkDir("lifecycle");
        String url = h.baseUrl() + "/";

        ExecResult initialClone = exec(work, "git", "-c", "init.defaultBranch=main",
                "clone", url, "repo1");
        assertSuccess(initialClone, "initial clone");
        Path repo1 = work.resolve("repo1");

        StringBuilder content = new StringBuilder();
        for (int i = 0; i < 4000; i++) {
            content.append("line ").append(i)
                    .append(" alpha beta gamma delta epsilon\n");
        }
        Files.writeString(repo1.resolve("large.txt"), content.toString());
        assertSuccess(exec(repo1, "git", "add", "large.txt"), "add large file");
        assertSuccess(commit(repo1, "initial large file"), "initial commit");
        assertSuccess(exec(repo1, "git", "push", "origin", "main"), "initial push");

        // Consumers cloned before later refs move; they must converge independently.
        assertSuccess(exec(work, "git", "-c", "init.defaultBranch=main",
                "clone", url, "repo2"), "second clone");
        assertSuccess(exec(work, "git", "-c", "init.defaultBranch=main",
                "clone", url, "repo3"), "third clone");
        Path repo2 = work.resolve("repo2");
        Path repo3 = work.resolve("repo3");

        assertSuccess(exec(repo1, "git", "checkout", "-b", "feature"), "create branch");
        Files.writeString(repo1.resolve("feature.txt"), "feature work\n");
        assertSuccess(exec(repo1, "git", "add", "feature.txt"), "add feature file");
        assertSuccess(commit(repo1, "feature commit"), "feature commit");
        String featureHead = head(repo1);
        assertSuccess(exec(repo1, "git", "tag", "feature-v1"), "create lightweight tag");
        assertSuccess(exec(repo1, "git", "push", "-u", "origin", "feature"),
                "push feature branch");
        assertSuccess(exec(repo1, "git", "push", "origin", "feature-v1"),
                "push feature tag");

        assertEquals(featureHead,
                h.request("GET", "/refs/heads/feature", null).bodyAsString().trim());
        assertEquals(featureHead,
                h.request("GET", "/refs/tags/feature-v1", null).bodyAsString().trim());
        ExecResult remoteRefs = exec(repo1, "git", "ls-remote", "origin");
        assertSuccess(remoteRefs, "ls-remote");
        assertTrue(remoteRefs.output().contains(featureHead + "\trefs/heads/feature"),
                () -> "branch not advertised: " + remoteRefs.output());
        assertTrue(remoteRefs.output().contains(featureHead + "\trefs/tags/feature-v1"),
                () -> "tag not advertised: " + remoteRefs.output());

        assertSuccess(exec(repo1, "git", "checkout", "main"), "return to main");
        String changed = content.toString().replace(
                "line 2000 alpha beta gamma delta epsilon",
                "line 2000 alpha beta gamma delta EPSILON-changed");
        Files.writeString(repo1.resolve("large.txt"), changed);
        assertSuccess(exec(repo1, "git", "add", "large.txt"), "add main change");
        assertSuccess(commit(repo1, "main change"), "main commit");
        String mainHead = head(repo1);

        ExecResult mainPush = execWithTrace(repo1, "git", "push", "--progress",
                "--thin", "origin", "main");
        assertSuccess(mainPush, "delta main push");
        assertDeltaAndThin(mainPush.output());

        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<ExecResult> fetch = pool.submit(() -> exec(repo2, "git", "fetch", "origin"));
            Future<ExecResult> pull = pool.submit(
                    () -> exec(repo3, "git", "pull", "--ff-only", "origin", "main"));
            assertSuccess(fetch.get(90, TimeUnit.SECONDS), "parallel fetch");
            assertSuccess(pull.get(90, TimeUnit.SECONDS), "parallel pull");
        } finally {
            pool.shutdownNow();
        }

        assertEquals(mainHead, exec(repo2, "git", "rev-parse", "refs/remotes/origin/main")
                .output().trim());
        assertEquals(mainHead, head(repo3));
        assertEquals(changed, Files.readString(repo3.resolve("large.txt"))
                .replace("\r\n", "\n"));
        assertEquals(featureHead, exec(repo2, "git", "rev-parse", "refs/tags/feature-v1")
                .output().trim());
    }

    /**
     * Simulates a process death between WAL BEGIN and COMMIT, restarts the same server,
     * verifies rollback, then immediately retries the native push from the same clone.
     */
    @Test
    public void testRealGitPushRetriesAfterServerRestartRecoversWal() throws Exception {
        assumeTrue(gitAvailable(), "git binary not available");
        Path work = newWorkDir("recovery");
        String url = h.baseUrl() + "/";
        assertSuccess(exec(work, "git", "-c", "init.defaultBranch=main",
                "clone", url, "repo"), "initial clone");
        Path repo = work.resolve("repo");

        Files.writeString(repo.resolve("baseline.txt"), "baseline\n");
        assertSuccess(exec(repo, "git", "add", "baseline.txt"), "add baseline");
        assertSuccess(commit(repo, "baseline commit"), "baseline commit");
        assertSuccess(exec(repo, "git", "push", "origin", "main"), "baseline push");

        // This commit is created locally while the old server is still running, then pushed
        // immediately after restart; it is the retry payload the CLI must not lose.
        Files.writeString(repo.resolve("retry.txt"), "written while server is down\n");
        assertSuccess(exec(repo, "git", "add", "retry.txt"), "add retry file");
        assertSuccess(commit(repo, "retry commit"), "retry commit");
        String retryHash = head(repo);

        GitObject orphan = new GitObject(ObjectType.BLOB,
                "orphan from uncommitted transaction\n".getBytes(StandardCharsets.UTF_8));
        Path orphanPath = PathUtils.getObjectPath(tempDir, orphan.getHash());
        Files.createDirectories(orphanPath.getParent());
        Files.write(orphanPath, orphan.serialize());

        String crashRef = "refs/heads/uncommitted-crash";
        Path crashRefPath = PathUtils.getRefPath(tempDir, "heads/uncommitted-crash");
        Files.createDirectories(crashRefPath.getParent());
        Files.writeString(crashRefPath, Ref.direct(crashRef, orphan.getHash()).serialize());

        String tx = "tx-server-restart";
        String records = "BEGIN " + tx + "\n"
                + "WRITE_OBJECT " + tx + " " + orphan.getHash() + "\n"
                + "UPDATE_REF " + tx + " " + crashRef + " - " + orphan.getHash() + "\n";
        Path wal = tempDir.resolve(".mini-git/transactions/wal.log");
        Files.writeString(wal, records, StandardCharsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        assertTrue(Files.exists(orphanPath));
        assertTrue(Files.exists(crashRefPath));

        h.restart();

        assertFalse(Files.exists(orphanPath), "uncommitted object must be deleted on recovery");
        assertFalse(Files.exists(crashRefPath), "uncommitted ref must be rolled back on recovery");
        assertEquals(404, h.request("GET", "/objects/" + orphan.getHash(), null).status());
        assertEquals(404,
                h.request("GET", "/refs/heads/uncommitted-crash", null).status());

        ExecResult retry = exec(repo, "git", "push", "origin", "main");
        assertSuccess(retry, "push retry after restart");
        assertEquals(retryHash,
                h.request("GET", "/refs/heads/main", null).bodyAsString().trim());

        assertSuccess(exec(work, "git", "-c", "init.defaultBranch=main",
                "clone", url, "verify"), "clone after recovery");
        assertEquals("written while server is down\n",
                Files.readString(work.resolve("verify/retry.txt")).replace("\r\n", "\n"));
    }

    // ==================== helpers ====================

    /** Creates a per-test working directory beneath the JUnit-managed temp root. */
    private Path newWorkDir(String name) throws IOException {
        Path work = tempDir.resolve(name);
        Files.createDirectories(work);
        return work;
    }

    /** Commits with a deterministic identity so native Git does not depend on global config. */
    private ExecResult commit(Path repo, String message) throws Exception {
        return exec(repo, "git", "-c", "user.email=t@e.com", "-c", "user.name=T",
                "commit", "-m", message);
    }

    private String head(Path repo) throws Exception {
        ExecResult result = exec(repo, "git", "rev-parse", "HEAD");
        assertSuccess(result, "rev-parse HEAD");
        return result.output().trim();
    }

    private static void assertSuccess(ExecResult result, String operation) {
        assertEquals(0, result.exitCode(), () -> operation + " failed:\n" + result.output());
    }

    /**
     * Git emits the pack-objects invocation (with --thin) only under GIT_TRACE. The push
     * summary reports the number of delta entries, so both checks together prove a thin
     * delta upload rather than a full-object transfer. This server does not advertise
     * ofs-delta, so HTTP pushes use REF_DELTA entries and must not require the
     * --delta-base-offset client flag.
     */
    private static void assertDeltaAndThin(String output) {
        assertTrue(output.contains("--thin"),
                () -> "push did not request a thin pack:\n" + output);
        assertTrue(output.matches("(?s).*\\(delta [1-9][0-9]*\\).*"),
                () -> "push contained no delta objects:\n" + output);
    }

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
        return exec(cwd, Map.of(), command);
    }

    /** Runs Git with command tracing so thin-pack and delta-base arguments are observable. */
    private ExecResult execWithTrace(Path cwd, String... command) throws Exception {
        return exec(cwd, Map.of("GIT_TRACE", "1"), command);
    }

    private ExecResult exec(Path cwd, Map<String, String> environment, String... command)
            throws Exception {
        ProcessBuilder pb = new ProcessBuilder(command);
        pb.directory(cwd.toFile());
        pb.environment().putIfAbsent("GIT_TERMINAL_PROMPT", "0");
        pb.environment().putIfAbsent("LC_ALL", "C");
        if (Boolean.getBoolean("git.trace")) {
            pb.environment().put("GIT_TRACE_PACKET", "1");
        }
        environment.forEach(pb.environment()::put);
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
