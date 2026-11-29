package app.controller;

import app.config.ResilienceProperties;
import app.service.DataService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import java.util.concurrent.TimeoutException;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * MockMvc coverage for the global HTTP error contract (Phase 1, Task 1.1).
 *
 * <p>These tests run the real controller/validation/advice chain, not a mocked
 * exception handler: status codes, headers, and the structured JSON payload are
 * all asserted from the client's perspective.</p>
 */
@WebMvcTest(controllers = DataController.class)
@EnableConfigurationProperties(ResilienceProperties.class)
@TestPropertySource(properties = "resilience.cooldownMs=5000")
class GlobalExceptionHandlerTest {

    @Autowired
    private MockMvc mockMvc;

    @MockitoBean
    private DataService dataService;

    @Test
    void upstreamUnavailableWithoutStaleDataReturns503AndStructuredBody() throws Exception {
        when(dataService.fetchData("missing")).thenThrow(
                new DataService.UpstreamUnavailableException(
                        "upstream down and no cache for 'missing'",
                        new RuntimeException("connection refused: internal-host:9999")));

        mockMvc.perform(get("/api/data").param("query", "missing"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(header().doesNotExist(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.timestamp").isString())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("Service Unavailable"))
                .andExpect(jsonPath("$.message").value(
                        "Upstream service is temporarily unavailable and no cached data is available."))
                .andExpect(jsonPath("$.path").value("/api/data"))
                .andExpect(content().string(not(containsString("internal-host"))));
    }

    @Test
    void directUpstreamTimeoutReturns503() throws Exception {
        when(dataService.fetchData("timeout")).thenAnswer(invocation -> {
            throw new TimeoutException("upstream timed out");
        });

        mockMvc.perform(get("/api/data").param("query", "timeout"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().doesNotExist(HttpHeaders.RETRY_AFTER))
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("Service Unavailable"))
                .andExpect(jsonPath("$.message").value(
                        "Upstream service is temporarily unavailable and no cached data is available."))
                .andExpect(jsonPath("$.path").value("/api/data"));
    }

    @Test
    void circuitOpenReturns503WithConfiguredRetryAfterHeader() throws Exception {
        when(dataService.fetchData("blocked")).thenThrow(
                new DataService.CircuitOpenException(
                        "Circuit breaker is OPEN for downstream API — failing fast for key blocked"));

        mockMvc.perform(get("/api/data").param("query", "blocked"))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string(HttpHeaders.RETRY_AFTER, "5"))
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.timestamp").isString())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.error").value("Service Unavailable"))
                .andExpect(jsonPath("$.message").value(
                        "Downstream service is temporarily unavailable. Please retry shortly."))
                .andExpect(jsonPath("$.path").value("/api/data"));
    }

    @Test
    void blankQueryParameterReturns400WithoutCallingTheService() throws Exception {
        mockMvc.perform(get("/api/data").param("query", "   "))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.path").value("/api/data"));

        verifyNoInteractions(dataService);
    }

    @Test
    void blankCacheKeyReturns400WithoutCallingTheService() throws Exception {
        mockMvc.perform(delete("/api/cache").param("key", "   "))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.path").value("/api/cache"));

        verifyNoInteractions(dataService);
    }

    @Test
    void missingQueryParameterReturns400() throws Exception {
        mockMvc.perform(get("/api/data"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.status").value(400))
                .andExpect(jsonPath("$.error").value("Bad Request"))
                .andExpect(jsonPath("$.message").value(containsString("query")))
                .andExpect(jsonPath("$.path").value("/api/data"));

        verifyNoInteractions(dataService);
    }

    @Test
    void unexpectedExceptionReturnsSanitized500() throws Exception {
        when(dataService.fetchData("explode")).thenThrow(
                new IllegalStateException("database password=topsecret; stack frame internals"));

        mockMvc.perform(get("/api/data").param("query", "explode"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_JSON))
                .andExpect(jsonPath("$.timestamp").isString())
                .andExpect(jsonPath("$.status").value(500))
                .andExpect(jsonPath("$.error").value("Internal Server Error"))
                .andExpect(jsonPath("$.message").value("An unexpected internal error occurred."))
                .andExpect(jsonPath("$.path").value("/api/data"))
                .andExpect(content().string(not(containsString("topsecret"))))
                .andExpect(content().string(not(containsString("IllegalStateException"))))
                .andExpect(content().string(not(containsString("at app."))));
    }
}
