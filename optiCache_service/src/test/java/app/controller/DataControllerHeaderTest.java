package app.controller;

import app.model.CacheStatus;
import app.model.DataResponse;
import app.service.DataService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Web-layer verification that the {@code X-Cache-Status} header (Task 4) faithfully reports
 * the {@link CacheStatus} the service decided on — most importantly the STALE case, which is
 * the client-visible signal of stale-while-revalidate in action.
 */
class DataControllerHeaderTest {

    private MockMvc mockMvc;
    private DataService dataService;

    @BeforeEach
    void setUp() {
        dataService = mock(DataService.class);
        mockMvc = MockMvcBuilders.standaloneSetup(new DataController(dataService)).build();
    }

    @Test
    void shouldExposeCacheStatusHeaderForStaleServes() throws Exception {
        when(dataService.fetchData("stale-key")).thenReturn(new DataResponse(
                "stale-key", "old-but-gold", true, 1_700_000_000L, CacheStatus.STALE));

        mockMvc.perform(get("/api/data").param("query", "stale-key"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Cache-Status", "STALE"))
                .andExpect(jsonPath("$.data").value("old-but-gold"))
                .andExpect(jsonPath("$.cacheStatus").value("STALE"));
    }

    @Test
    void shouldExposeCacheStatusHeaderForHits() throws Exception {
        when(dataService.fetchData(anyString())).thenReturn(new DataResponse(
                "q", "data:q", true, 1_700_000_000L, CacheStatus.HIT));

        mockMvc.perform(get("/api/data").param("query", "q"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Cache-Status", "HIT"));
    }

    @Test
    void shouldExposeCacheStatusHeaderForCoalescedRequests() throws Exception {
        when(dataService.fetchData(anyString())).thenReturn(new DataResponse(
                "q", "data:q", false, 1_700_000_000L, CacheStatus.COALESCED));

        mockMvc.perform(get("/api/data").param("query", "q"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Cache-Status", "COALESCED"));
    }
}
