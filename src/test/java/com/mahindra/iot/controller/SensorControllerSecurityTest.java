package com.mahindra.iot.controller;

import com.mahindra.iot.config.SecurityConfig;
import com.mahindra.iot.model.SensorEvent;
import com.mahindra.iot.service.DashboardService;
import com.mahindra.iot.service.PredictiveMaintenanceService;
import com.mahindra.iot.service.SensorEventService;
import com.mahindra.iot.service.WeatherService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(SensorController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@TestPropertySource(properties = {
        "argus.dashboard.username=operator",
        "argus.dashboard.password=test-secret"
})
class SensorControllerSecurityTest {

    private static final String VALID = "{\"deviceId\":\"COMP-01\",\"sensorType\":\"VIBRATION\",\"value\":12.0}";

    @Autowired MockMvc mvc;
    @MockBean SensorEventService sensorEventService;
    @MockBean DashboardService dashboardService;
    @MockBean PredictiveMaintenanceService predictiveMaintenanceService;
    @MockBean WeatherService weatherService;

    @Test
    void healthIsPublic() throws Exception {
        mvc.perform(get("/api/v1/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void ingestWithoutCredentialsIs401() throws Exception {
        mvc.perform(post("/api/v1/sensor/ingest").contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isUnauthorized());
        verify(sensorEventService, never()).ingestEvent(any());
    }

    @Test
    void ingestWithWrongPasswordIs401() throws Exception {
        mvc.perform(post("/api/v1/sensor/ingest").with(httpBasic("operator", "wrong"))
                        .contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void dashboardReadsRequireAuthentication() throws Exception {
        mvc.perform(get("/api/v1/dashboard/live")).andExpect(status().isUnauthorized());
        mvc.perform(get("/api/v1/dashboard/live").with(httpBasic("operator", "test-secret")))
                .andExpect(status().isOk());
    }

    @Test
    void authenticatedIngestReturns201WithLabelledAdvisory() throws Exception {
        when(sensorEventService.ingestEvent(any())).thenReturn(SensorEvent.builder()
                .deviceId("COMP-01").sensorType("VIBRATION").value(12.0).status("CRITICAL")
                .alertId("alert-1").advisoryStatus("UNAVAILABLE").advisoryUnavailableReason("TIMEOUT")
                .build());

        mvc.perform(post("/api/v1/sensor/ingest").with(httpBasic("operator", "test-secret"))
                        .contentType(MediaType.APPLICATION_JSON).content(VALID))
                .andExpect(status().isCreated())
                .andExpect(jsonPath("$.status").value("CRITICAL"))
                .andExpect(jsonPath("$.alertFired").value(true))
                .andExpect(jsonPath("$.aiAdvisory.available").value(false))
                .andExpect(jsonPath("$.aiAdvisory.unavailableReason").value("TIMEOUT"))
                .andExpect(jsonPath("$.aiAdvisory.notice").value("Not a control action"));
    }

    @Test
    void invalidPayloadReturnsProblemDetailWithFieldErrors() throws Exception {
        mvc.perform(post("/api/v1/sensor/ingest").with(httpBasic("operator", "test-secret"))
                        .contentType(MediaType.APPLICATION_JSON).content("{\"sensorType\":\"\"}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.title").value("Invalid request"))
                .andExpect(jsonPath("$.errors.deviceId").value("deviceId is required"))
                .andExpect(jsonPath("$.errors.sensorType").value("sensorType is required"))
                .andExpect(jsonPath("$.errors.value").value("value is required"));
        verify(sensorEventService, never()).ingestEvent(any());
    }

    @Test
    void malformedJsonIs400() throws Exception {
        mvc.perform(post("/api/v1/sensor/ingest").with(httpBasic("operator", "test-secret"))
                        .contentType(MediaType.APPLICATION_JSON).content("{oops"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.detail").value("Malformed JSON request body"));
    }
}
