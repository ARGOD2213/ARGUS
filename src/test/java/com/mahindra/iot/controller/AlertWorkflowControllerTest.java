package com.mahindra.iot.controller;

import com.mahindra.iot.config.SecurityConfig;
import com.mahindra.iot.model.SensorEvent;
import com.mahindra.iot.repository.SensorEventRepository;
import com.mahindra.iot.service.AdvisoryWorkflowService;
import com.mahindra.iot.service.AlertAcknowledgementService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import java.util.Optional;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Uses the real AdvisoryWorkflowService state machine over a mocked repository. */
@WebMvcTest(AlertWorkflowController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class, AdvisoryWorkflowService.class})
@TestPropertySource(properties = {
        "argus.dashboard.username=operator",
        "argus.dashboard.password=test-secret"
})
class AlertWorkflowControllerTest {

    @Autowired MockMvc mvc;
    @MockBean SensorEventRepository repository;
    @MockBean AlertAcknowledgementService ackService;

    private SensorEvent advisory;

    @BeforeEach
    void setUp() {
        advisory = SensorEvent.builder().alertId("alert-1").deviceId("COMP-01").sensorType("VIBRATION")
                .status("CRITICAL").aiReviewStatus("DRAFT").aiEvidenceId("evidence-1").build();
        when(repository.findByAlertId("alert-1")).thenReturn(Optional.of(advisory));
        when(repository.findByAlertId("missing")).thenReturn(Optional.empty());
        when(repository.saveIfReviewStatus(any(), anyString())).thenReturn(true);
    }

    private ResultActions postStep(String alertId, String step) throws Exception {
        return mvc.perform(post("/api/v1/alerts/{id}/{step}", alertId, step)
                .with(httpBasic("operator", "test-secret"))
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"reviewer\":\"shift-lead\",\"note\":\"checked on site\"}"));
    }

    @Test
    void reviewThenApproveFollowsTheStateMachine() throws Exception {
        postStep("alert-1", "review")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewStatus").value("REVIEWED"))
                .andExpect(jsonPath("$.reviewedBy").value("shift-lead"));
        postStep("alert-1", "approve")
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewStatus").value("APPROVED"));
    }

    @Test
    void approvingADraftIsAConflict() throws Exception {
        postStep("alert-1", "approve")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.title").value("Invalid advisory review transition"))
                .andExpect(jsonPath("$.detail").value("Invalid advisory transition from DRAFT; allowed from [REVIEWED]"));
    }

    @Test
    void rejectedAdvisoryCannotBeReviewedAgain() throws Exception {
        postStep("alert-1", "reject").andExpect(status().isOk())
                .andExpect(jsonPath("$.reviewStatus").value("REJECTED"));
        postStep("alert-1", "review").andExpect(status().isConflict());
    }

    @Test
    void reviewThatLosesARaceWithAnotherReviewerIsAConflict() throws Exception {
        when(repository.saveIfReviewStatus(any(), anyString())).thenReturn(false);
        postStep("alert-1", "review")
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.detail").value("Advisory alert-1 was changed by another reviewer; reload and try again"));
    }

    @Test
    void unknownAlertIs404() throws Exception {
        postStep("missing", "review").andExpect(status().isNotFound());
        mvc.perform(get("/api/v1/alerts/missing/evidence").with(httpBasic("operator", "test-secret")))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.detail").value("No advisory found for alertId=missing"));
    }

    @Test
    void workflowRequiresAuthentication() throws Exception {
        mvc.perform(post("/api/v1/alerts/alert-1/approve").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isUnauthorized());
    }
}
