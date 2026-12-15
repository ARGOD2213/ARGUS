package com.mahindra.iot.controller;

import com.mahindra.iot.config.SecurityConfig;
import com.mahindra.iot.service.AdvisoryWorkflowService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;

import static org.mockito.Mockito.when;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** The compliance dashboard calls the /api/v1/compliance/... paths; the old bare paths still work. */
@WebMvcTest(ComplianceController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@TestPropertySource(properties = {
        "argus.dashboard.username=operator",
        "argus.dashboard.password=test-secret"
})
class ComplianceControllerTest {

    @Autowired MockMvc mvc;
    @MockBean AdvisoryWorkflowService advisoryWorkflowService;

    @Test
    void reportIsServedOnTheDashboardPathAndTheOldPath() throws Exception {
        when(advisoryWorkflowService.getApprovalSummary())
                .thenReturn(Map.of("DRAFT", 2L, "REVIEWED", 1L, "APPROVED", 4L, "REJECTED", 0L));

        for (String path : new String[] {"/api/v1/compliance/report", "/report"}) {
            mvc.perform(get(path).with(httpBasic("operator", "test-secret")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.reportTitle").value("ARGUS Monthly Safety Compliance Report"));
        }
    }

    @Test
    void silStatusIsServedOnTheDashboardPathAndTheOldPath() throws Exception {
        for (String path : new String[] {"/api/v1/compliance/sil-status", "/sil-status"}) {
            mvc.perform(get(path).with(httpBasic("operator", "test-secret")))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.lopaStatus").value("NOT_COMPLETED"));
        }
    }

    @Test
    void complianceEndpointsNeedCredentials() throws Exception {
        mvc.perform(get("/api/v1/compliance/sil-status")).andExpect(status().isUnauthorized());
    }
}
