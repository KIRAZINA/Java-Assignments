package minigit.server.handlers;

import minigit.core.ObjectStore;
import minigit.core.PackfileParser;
import minigit.core.Repository;
import minigit.model.GitObject;
import minigit.server.Request;
import minigit.server.Response;
import minigit.util.PktLine;
import minigit.util.Sha1Hasher;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * Git <strong>smart HTTP protocol</strong> endpoints (Task 5) — the same wire protocol used by
 * GitHub, GitLab and Bitbucket. Implemented from scratch over the raw HTTP layer.
 *
 * <h2>Protocol flow</h2>
 * <ol>
 *   <li><b>Discovery</b> — {@code GET /info/refs?service=git-upload-pack} answers with a
 *       pkt-line advertisement: {@code # service=<svc>\n}, a flush-pkt, then one
 *       {@code <hash> <refname>} line per ref.</li>
 *   <li><b>Fetch</b> — {@code POST /git-upload-pack}: the client lists {@code want <hash>} lines
 *       and finishes with flush-pkt + {@code done}. We expand the wants to their full reachable
 *       closure (a clone must receive every ancestor), build a packfile and answer
 *       {@code NAK} + pack bytes as {@code application/x-git-upload-pack-result}.</li>
 *   <li><b>Push</b> — {@code POST /git-receive-pack}: pkt-line commands
 *       {@code <old> <new> <ref>} (old = 40 zeros means "create"), then flush-pkt, then the raw
 *       packfile with the new objects. We unpack, store every object, then CAS each ref from old
 *       to new so a racing push is rejected instead of silently lost. The status report
 *       ({@code unpack ok} / {@code ok <ref>}) is sent back as pkt-lines.</li>
 * </ol>
 */
public class GitProtocolHandler {

    private static final String ZERO_HASH = "0000000000000000000000000000000000000000";

    private final Repository repository;

    public GitProtocolHandler(Repository repository) {
        this.repository = repository;
    }

    // ==================== Discovery ====================

    /**
     * Handles GET /info/refs?service=git-&lt;svc&gt;-pack.
     */
    public Response handleInfoRefs(Request request) {
        String service = queryParam(request.getPath(), "service");
        if (service == null) {
            return Response.badRequest("Missing ?service= parameter (dumb HTTP not supported)");
        }
        if (!service.equals("git-upload-pack") && !service.equals("git-receive-pack")) {
            return Response.badRequest("Unknown service: " + service);
        }

        StringBuilder body = new StringBuilder();
        body.append(pktLine("# service=" + service + "\n"));
        body.append("0000"); // flush-pkt after the service header

        // Capabilities ride on the FIRST ref line (or on a synthetic "<zero-id>
        // capabilities^{}" record for empty repositories — without it git clients refuse
        // to continue because they cannot learn what the server supports).
        boolean firstRef = true;

        for (minigit.model.Ref ref : repository.getRefManager().listRefs()) {
            String target;
            if (ref.isDirect()) {
                target = ref.getTarget();
            } else {
                String resolved = repository.getRefManager().resolveRef(ref);
                if (resolved == null) {
                    continue; // unborn branch (e.g. fresh HEAD -> refs/heads/main)
                }
                target = resolved;
            }
            String fullName = "HEAD".equals(ref.getName()) ? "HEAD" : "refs/" + ref.getName();
            String line = target + " " + fullName;
            if (firstRef) {
                line += "\0report-status delete-refs";
                firstRef = false;
            }
            body.append(pktLine(line + "\n"));
        }

        if (firstRef) {
            // Empty repository: advertise capabilities on the all-zeros sentinel.
            body.append(pktLine(ZERO_HASH + " capabilities^{}\0report-status delete-refs\n"));
        }
        body.append("0000"); // terminating flush-pkt

        Response response = Response.ok(
                "application/x-" + service + "-advertisement", body.toString());
        response.setHeader("Cache-Control", "no-cache");
        return response;
    }

    // ==================== Fetch (upload-pack) ====================

    /**
     * Handles POST /git-upload-pack — serves a pack of all objects reachable from the wants.
     */
    public Response handleUploadPack(Request request) {
        if (!request.hasBody()) {
            return Response.badRequest("Request body is required");
        }

        byte[] body = request.getBody();
        PktLine.PktLines decoded = PktLine.decode(body, 0);

        Set<String> wants = new LinkedHashSet<>();
        boolean sawDone = false;
        int pos = 0;
        while (pos <= body.length - 4 && !sawDone) {
            String lenHex = new String(body, pos, 4, java.nio.charset.StandardCharsets.US_ASCII);
            int len;
            try {
                len = Integer.parseInt(lenHex, 16);
            } catch (NumberFormatException e) {
                break;
            }
            if (len == 0) { // flush between want list and done
                pos += 4;
                continue;
            }
            if (len < 4 || pos + len > body.length) {
                break;
            }
            String payload = new String(body, pos + 4, len - 4,
                    java.nio.charset.StandardCharsets.UTF_8).trim();
            pos += len;
            if (payload.startsWith("want ")) {
                wants.add(PktLine.stripCapabilities(payload.substring(5)).split("\\s+")[0]);
            } else if (payload.equals("done")) {
                sawDone = true;
                break;
            }
        }

        if (wants.isEmpty()) {
            return Response.badRequest("No want lines received");
        }
        if (!sawDone) {
            return Response.badRequest("Client never sent done");
        }

        // Expand wants to the full reachable closure so clones receive complete history.
        List<GitObject> objects = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String want : wants) {
            collectClosure(want.toLowerCase(), seen);
        }
        ObjectStore store = repository.getObjectStore();
        for (String hash : seen) {
            GitObject obj = store.retrieve(hash);
            if (obj != null) {
                objects.add(obj);
            }
        }

        byte[] pack = PackfileParser.writePack(objects);
        repository.getMetrics().recordPackfileCreated();

        // NAK (no common-ack negotiation in this basic implementation) followed by raw pack.
        byte[] response = PktLine.concat(PktLine.encode("NAK\n"), pack);
        return binaryResponse("application/x-git-upload-pack-result", response);
    }

    /** Depth-first walk collecting commit/tree/blob closure into {@code out}. */
    private void collectClosure(String hash, Set<String> out) {
        if (hash == null || !Sha1Hasher.isValidHash(hash) || !out.add(hash)) {
            return;
        }
        GitObject obj = repository.getObjectStore().retrieve(hash);
        if (obj == null) {
            return; // shallow/partial data — serve what we have
        }
        switch (obj.getType()) {
            case COMMIT -> {
                var commit = minigit.model.Commit.parse(obj.getContent());
                collectClosure(commit.getTreeHash(), out);
                if (commit.getParentHash() != null) {
                    collectClosure(commit.getParentHash(), out);
                }
            }
            case TREE -> {
                byte[] content = obj.getContent();
                for (int offset = 0; offset < content.length; ) {
                    minigit.model.TreeEntry entry = minigit.model.TreeEntry.parse(content, offset);
                    collectClosure(entry.getHash(), out);
                    offset += entry.getSerializedSize();
                }
            }
            default -> { /* blob: leaf */ }
        }
    }

    // ==================== Push (receive-pack) ====================

    record PushCommand(String oldHash, String newHash, String refName) {
    }

    /**
     * Handles POST /git-receive-pack — ingest pushed objects and CAS-update refs.
     */
    public Response handleReceivePack(Request request) {
        if (!request.hasBody()) {
            return Response.badRequest("Request body is required");
        }

        byte[] body = request.getBody();
        PktLine.PktLines decoded = PktLine.decode(body, 0);

        List<PushCommand> commands = new ArrayList<>();
        for (String line : decoded.lines()) {
            String clean = PktLine.stripCapabilities(line).trim();
            if (clean.isEmpty() || clean.equals("done")) {
                continue;
            }
            String[] parts = clean.split("\\s+", 3);
            if (parts.length == 3) {
                commands.add(new PushCommand(parts[0].toLowerCase(),
                        parts[1].toLowerCase(), parts[2]));
            }
        }
        if (commands.isEmpty()) {
            return Response.badRequest("No push commands received");
        }

        // The packfile follows immediately after the flush-pkt (raw, not pkt-lined).
        if (decoded.packOffset() > 0 && decoded.packOffset() < body.length) {
            byte[] packBytes = java.util.Arrays.copyOfRange(body, decoded.packOffset(), body.length);
            try {
                List<GitObject> objects = PackfileParser.readPack(packBytes);
                repository.getMetrics().recordPackfileParsed();
                ObjectStore store = repository.getObjectStore();
                for (GitObject obj : objects) {
                    store.store(obj);
                }
            } catch (IllegalArgumentException e) {
                return receivePackReport("unpack " + e.getMessage(), List.of());
            }
        }
        // Delete-only pushes carry no packfile — fall through to command application.

        // Apply each command atomically via CAS: create (old=0s), fast-forward update, delete.
        List<String> refStatuses = new ArrayList<>();
        for (PushCommand cmd : commands) {
            try {
                boolean ok;
                if (ZERO_HASH.equals(cmd.newHash())) {
                    ok = repository.getRefManager().deleteRef(cmd.refName());
                    refStatuses.add(ok ? "ok " + cmd.refName() + "\n"
                            : "ng " + cmd.refName() + " delete failed\n");
                } else {
                    String expectedOld = ZERO_HASH.equals(cmd.oldHash())
                            ? null : cmd.oldHash(); // null => require absence
                    ok = repository.getRefManager()
                            .updateRefIfCurrent(cmd.refName(), expectedOld, cmd.newHash());
                    refStatuses.add(ok ? "ok " + cmd.refName() + "\n"
                            : "ng " + cmd.refName() + " non-fast-forward or stale ref\n");
                }
            } catch (RuntimeException e) {
                refStatuses.add("ng " + cmd.refName() + " " + e.getMessage() + "\n");
            }
        }
        return receivePackReport("unpack ok", refStatuses);
    }

    /** Assembles the pkt-line status report git clients expect after a push. */
    private Response receivePackReport(String unpackStatus, List<String> refStatuses) {
        StringBuilder report = new StringBuilder();
        report.append(pktLine(unpackStatus + "\n"));
        for (String s : refStatuses) {
            report.append(pktLine(s));
        }
        report.append("0000");

        Response response = Response.ok("application/x-git-receive-pack-result", report.toString());
        response.setHeader("Cache-Control", "no-cache");
        return response;
    }

    private static String pktLine(String payload) {
        return new String(PktLine.encode(payload), java.nio.charset.StandardCharsets.UTF_8);
    }

    /** Builds an octet-stream response without Content-Length auto-set conflicts. */
    private static Response binaryResponse(String contentType, byte[] body) {
        Response r = new Response(Response.OK, contentType, body);
        r.setHeader("Cache-Control", "no-cache");
        return r;
    }

    private static String queryParam(String path, String name) {
        int q = path.indexOf('?');
        if (q < 0) {
            return null;
        }
        for (String pair : path.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && pair.substring(0, eq).equals(name)) {
                return pair.substring(eq + 1);
            }
        }
        return null;
    }
}
