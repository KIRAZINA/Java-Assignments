package minigit.server.handlers;

import minigit.core.Repository;
import minigit.core.TransactionManager;
import minigit.server.Request;
import minigit.server.Response;

/**
 * Maintenance and observability endpoints (Tasks 1 &amp; 6).
 *
 * <ul>
 *   <li>{@code GET /stats} — storage analytics: object count, total/average/largest sizes and
 *       live operation counters.</li>
 *   <li>{@code GET /orphans} — reachability report: objects not reachable from any ref.</li>
 *   <li>{@code POST /gc} — deletes unreachable objects (Git's {@code git gc} analogue).</li>
 * </ul>
 */
public class MaintenanceHandlers {

    private final Repository repository;

    public MaintenanceHandlers(Repository repository) {
        this.repository = repository;
    }

    /**
     * Handles GET /stats.
     */
    public Response handleStats(Request request) {
        try {
            var analytics = repository.getObjectStore().analyze();
            int refCount = repository.getRefManager().listRefs().size();

            StringBuilder body = new StringBuilder();
            body.append("Storage Analytics:\n");
            body.append("Total objects: ").append(analytics.count()).append("\n");
            body.append("Total refs: ").append(refCount).append("\n");
            body.append("Total storage size: ").append(analytics.totalBytes()).append(" bytes\n");
            body.append("Average object size: ").append(analytics.averageBytes()).append(" bytes\n");
            if (analytics.largestHash() != null) {
                body.append("Largest object: ").append(analytics.largestHash())
                    .append(" (").append(analytics.largestBytes()).append(" bytes)\n");
            } else {
                body.append("Largest object: None\n");
            }

            body.append("\nOperation metrics:\n");
            for (var e : repository.getMetrics().getSummary().entrySet()) {
                body.append(e.getKey()).append(": ").append(e.getValue()).append("\n");
            }

            return Response.ok("text/plain", body.toString());
        } catch (Exception e) {
            return Response.internalServerError("Failed to compute stats: " + e.getMessage());
        }
    }

    /**
     * Handles GET /orphans — lists unreachable object hashes without deleting them.
     */
    public Response handleOrphans(Request request) {
        try {
            TransactionManager tx = repository.getTransactionManager();
            var orphans = tx.findOrphans();

            StringBuilder body = new StringBuilder();
            body.append("Orphaned objects: ").append(orphans.size()).append("\n");
            for (String hash : orphans) {
                body.append(hash).append("\n");
            }
            return Response.ok("text/plain", body.toString());
        } catch (Exception e) {
            return Response.internalServerError("Failed to scan orphans: " + e.getMessage());
        }
    }

    /**
     * Handles POST /gc — deletes unreachable objects.
     */
    public Response handleGc(Request request) {
        try {
            int deleted = repository.getTransactionManager().garbageCollect();
            return Response.ok("text/plain", "Garbage collection complete. Deleted " + deleted + " objects.");
        } catch (Exception e) {
            return Response.internalServerError("GC failed: " + e.getMessage());
        }
    }
}
