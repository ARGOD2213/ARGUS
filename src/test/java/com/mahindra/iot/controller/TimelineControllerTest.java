package com.mahindra.iot.controller;

import com.mahindra.iot.config.SecurityConfig;
import com.mahindra.iot.service.TimelineService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.httpBasic;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(TimelineController.class)
@Import({SecurityConfig.class, ApiExceptionHandler.class})
@TestPropertySource(properties = {
        "argus.dashboard.username=operator",
        "argus.dashboard.password=test-secret"
})
class TimelineControllerTest {

    @Autowired MockMvc mvc;
    @MockBean TimelineService timelineService;

    @Test
    void blankMachineIdIsABadRequest() throws Exception {
        mvc.perform(get("/api/v1/timeline").param("machineId", " ").with(httpBasic("operator", "test-secret")))
                .andExpect(status().isBadRequest());
        verify(timelineService, never()).buildTimeline(anyString(), anyInt());
    }

    @Test
    void outOfRangeHoursFallBackToTwentyFour() throws Exception {
        mvc.perform(get("/api/v1/timeline").param("machineId", "COMP-01").param("hours", "500")
                        .with(httpBasic("operator", "test-secret")))
                .andExpect(status().isOk());
        verify(timelineService).buildTimeline("COMP-01", 24);
    }
}
