package minigit.server.handlers;

import minigit.core.ObjectStore;
import minigit.core.PackfileParser;
import minigit.core.Repository;
import minigit.model.GitObject;
import minigit.server.Request;
import minigit.server.Response;
import minigit.util.CountingInputStream;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * HTTP endpoints for packfile operations (Task 3).
 *
 * <ul>
 *   <li>{@code POST /pack} — accepts a binary packfile, unpacks every entry into the object
 *       store and answers with the list of ingested hashes (one per line).</li>
 *   <li>{@code GET /pack?hash=X&amp;hash=Y} — packs the requested objects and streams them back
 *       with <strong>chunked transfer-encoding</strong>, closing the catalog's
 *       "no chunked TE on responses" gap.</li>
 * </ul>
 */
public class PackfileHandler {

    private final Repository repository;

    public PackfileHandler(Repository repository) {
        this.repository = repository;
    }

    /**
     * Handles POST /pack — upload + unpack a packfile.
     */
    public Response handleUploadPack(Request request) {
        if (!request.hasBody()) {
            return Response.badRequest("Packfile body is required");
        }
        CountingInputStream counted = new CountingInputStream(request.getBodyStream());
        StringBuilder hashes = new StringBuilder();
        try {
            ObjectStore store = repository.getObjectStore();
            PackfileParser.readPack(counted, obj -> {
                store.store(obj);
                hashes.append(obj.getHash()).append('\n');
            }, store::retrieve);
            repository.getMetrics().recordPackfileParsed();
            return Response.ok("text/plain", hashes.toString());
        } catch (IllegalArgumentException | IOException e) {
            return Response.badRequest("Invalid packfile: " + e.getMessage());
        } catch (Exception e) {
            return Response.internalServerError("Failed to unpack: " + e.getMessage());
        } finally {
            repository.getMetrics().recordBytes(counted.getCount());
        }
    }

    /**
     * Handles GET /pack — build a packfile for the requested hashes.
     * Accepts {@code ?hash=a&hash=b} query parameters.
     */
    public Response handleGetPack(Request request) {
        Set<String> wanted = extractHashes(request.getPath());
        if (wanted.isEmpty()) {
            return Response.badRequest("Provide at least one ?hash= parameter");
        }

        ObjectStore store = repository.getObjectStore();
        List<String> hashes = new ArrayList<>();
        List<String> missing = new ArrayList<>();
        for (String hash : wanted) {
            if (store.retrieve(hash) == null) {
                missing.add(hash);
            } else {
                hashes.add(hash);
            }
        }
        if (!missing.isEmpty()) {
            return Response.notFound("Objects not found: " + String.join(",", missing));
        }

        // Chunked transfer-encoding: retrieve one object at a time while writing, so the
        // response never holds the whole pack or all object contents in memory.
        return Response.okChunkedStream("application/x-git-packfile", out -> {
            long packBytes = PackfileParser.writePack(hashes.size(),
                    lazyObjects(hashes, store), out);
            repository.getMetrics().recordPackfileCreated();
            repository.getMetrics().recordBytes(packBytes);
        });
    }

    /** Retrieves object contents on demand, in pack order. */
    private static Iterable<GitObject> lazyObjects(List<String> hashes, ObjectStore store) {
        return () -> new Iterator<>() {
            private final Iterator<String> remaining = hashes.iterator();

            @Override
            public boolean hasNext() {
                return remaining.hasNext();
            }

            @Override
            public GitObject next() {
                String hash = remaining.next();
                GitObject object = store.retrieve(hash);
                if (object == null) {
                    throw new IllegalStateException("Object disappeared during pack write: " + hash);
                }
                return object;
            }
        };
    }

    /** Parses repeated {@code hash=} query params from the raw request path. */
    private Set<String> extractHashes(String path) {
        Set<String> hashes = new LinkedHashSet<>();
        int q = path.indexOf('?');
        if (q < 0) {
            return hashes;
        }
        for (String pair : path.substring(q + 1).split("&")) {
            int eq = pair.indexOf('=');
            String key = eq > 0 ? pair.substring(0, eq) : pair;
            if ("hash".equals(key) && eq > 0 && eq + 1 < pair.length()) {
                hashes.add(pair.substring(eq + 1));
            }
        }
        return hashes;
    }
}