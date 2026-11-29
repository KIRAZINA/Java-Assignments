package minigit.server.handlers;

import minigit.core.ObjectStore;
import minigit.core.PackfileParser;
import minigit.core.Repository;
import minigit.model.GitObject;
import minigit.server.Request;
import minigit.server.Response;
import minigit.util.CountingInputStream;
import minigit.util.PktLine;
import minigit.util.Sha1Hasher;

import java.io.IOException;
import java.io.PushbackInputStream;
import java.util.ArrayList;
import java.util.Iterator;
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

        Set<String> wants = new LinkedHashSet<>();
        boolean sawDone = false;
        try {
            List<String> packetLines = PktLine.decodeUntilDone(request.getBodyStream());
            for (String line : packetLines) {
                String payload = line.trim();
                if (payload.startsWith("want ")) {
                    wants.add(PktLine.stripCapabilities(payload.substring(5)).split("\\s+")[0]);
                } else if (payload.equals("done")) {
                    sawDone = true;
                }
            }
        } catch (IOException e) {
            return Response.badRequest("Malformed upload-pack request: " + e.getMessage());
        }

        // The request may be chunked: consume the final zero chunk/trailers so closing
        // the connection does not discard inbound bytes and reset the response.
        try {
            if (request.isChunked() || request.getContentLengthLong() > 0) {
                drain(request.getBodyStream());
            }
        } catch (IOException e) {
            return Response.badRequest("Malformed upload-pack request: " + e.getMessage());
        }

        if (wants.isEmpty()) {
            return Response.badRequest("No want lines received");
        }
        if (!sawDone) {
            return Response.badRequest("Client never sent done");
        }

        // Expand wants to the full reachable closure so clones receive complete history.
        Set<String> seen = new LinkedHashSet<>();
        for (String want : wants) {
            collectClosure(want.toLowerCase(), seen);
        }
        ObjectStore store = repository.getObjectStore();
        Iterable<GitObject> objects = () -> new Iterator<>() {
            private final Iterator<String> hashes = seen.iterator();

            @Override
            public boolean hasNext() {
                return hashes.hasNext();
            }

            @Override
            public GitObject next() {
                String hash = hashes.next();
                GitObject object = store.retrieve(hash);
                if (object == null) {
                    throw new IllegalStateException("Object disappeared during pack write: " + hash);
                }
                return object;
            }
        };

        // NAK (no common-ack negotiation in this basic implementation) followed by raw pack.
        // Both pieces are produced straight into the chunked encoder: no pack byte[] exists,
        // and object contents are retrieved one at a time as the pack is written.
        Response response = Response.okChunkedStream(
                "application/x-git-upload-pack-result", out -> {
                    out.write(PktLine.encode("NAK\n"));
                    long packBytes = PackfileParser.writePack(seen.size(), objects, out);
                    repository.getMetrics().recordPackfileCreated();
                    repository.getMetrics().recordBytes(packBytes);
                });
        response.setHeader("Cache-Control", "no-cache");
        return response;
    }

    private static void drain(java.io.InputStream in) throws IOException {
        byte[] buffer = new byte[64 * 1024];
        while (in.read(buffer) != -1) {
            // Discard the remainder of the framed request body.
        }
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

        CountingInputStream counted = new CountingInputStream(request.getBodyStream());
        try {
            List<String> packetLines = PktLine.decodeUntilFlush(counted);

            List<PushCommand> commands = new ArrayList<>();
            for (String line : packetLines) {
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
            // Peek one byte so delete-only pushes (no pack) work without requiring a length.
            PushbackInputStream packStream = new PushbackInputStream(counted, 1);
            int first = packStream.read();
            if (first != -1) {
                packStream.unread(first);
                try {
                    ObjectStore store = repository.getObjectStore();
                    PackfileParser.readPack(packStream, store::store);
                    repository.getMetrics().recordPackfileParsed();
                } catch (IllegalArgumentException e) {
                    return receivePackReport("unpack " + e.getMessage(), List.of());
                } catch (IOException e) {
                    return receivePackReport("unpack " + e.getMessage(), List.of());
                }
            }
            // Delete-only pushes carry no packfile — fall through to command application.

            return applyCommands(commands);
        } catch (IOException e) {
            return Response.badRequest("Malformed receive-pack request: " + e.getMessage());
        } finally {
            repository.getMetrics().recordBytes(counted.getCount());
        }
    }

    private Response applyCommands(List<PushCommand> commands) {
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