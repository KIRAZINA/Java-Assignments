package app.controller;

import app.cache.CacheStats;
import app.exception.InvalidRequestException;
import app.model.CacheStatsResponse;
import app.model.DataResponse;
import app.service.DataService;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.ResponseEntity;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@Validated
@RestController
@RequestMapping("/api")
public class DataController {
    private final DataService dataService;

    public DataController(DataService dataService) {
        this.dataService = dataService;
    }

    @GetMapping("/data")
    public ResponseEntity<DataResponse> getData(
            @RequestParam("query") @NotBlank(message = "must not be blank") String query) {
        if (query == null || query.isBlank()) {
            // Also enforced in plain MockMvc setups where @Validated advice is absent.
            throw new InvalidRequestException("Request parameter 'query' must not be blank.");
        }
        DataResponse response = dataService.fetchData(query);
        // Task 3/4: surface WHY the response looks the way it does. Clients (and CDN layers in
        // front of us) can honour X-Cache-Status: STALE to decide on revalidation behaviour.
        return ResponseEntity.ok()
                .header("X-Cache-Status", response.getCacheStatus().name())
                .body(response);
    }

    @GetMapping("/cache/stats")
    public CacheStatsResponse getCacheStats() {
        CacheStats stats = dataService.getCacheStats();
        return new CacheStatsResponse(stats.getHits(), stats.getMisses(), stats.getHitRate(), stats.getEvictions());
    }

    @DeleteMapping("/cache")
    public ResponseEntity<Void> invalidateCache(
            @RequestParam("key") @NotBlank(message = "must not be blank") String key) {
        if (key == null || key.isBlank()) {
            throw new InvalidRequestException("Request parameter 'key' must not be blank.");
        }
        dataService.invalidate(key);
        return ResponseEntity.noContent().build();
    }
}
