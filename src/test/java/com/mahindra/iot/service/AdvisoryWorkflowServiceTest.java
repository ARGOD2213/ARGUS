package com.mahindra.iot.service;

import com.mahindra.iot.model.SensorEvent;
import com.mahindra.iot.repository.SensorEventRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AdvisoryWorkflowServiceTest {

    @Mock SensorEventRepository repository;
    @InjectMocks AdvisoryWorkflowService service;

    private static SensorEvent alert(String reviewStatus) {
        SensorEvent event = new SensorEvent();
        event.setDeviceId("COMP-01");
        event.setTimestamp("2026-12-01T10:00:00Z");
        event.setAlertId("alert-1");
        event.setAiReviewStatus(reviewStatus);
        return event;
    }

    @Test
    void reviewSavesOnlyIfTheAdvisoryIsStillDraft() {
        when(repository.findByAlertId("alert-1")).thenReturn(Optional.of(alert("DRAFT")));
        when(repository.saveIfReviewStatus(any(), eq("DRAFT"))).thenReturn(true);

        AdvisoryWorkflowService.AdvisoryDecision decision = service.review("alert-1", "asha", "looks right");

        assertThat(decision.reviewStatus()).isEqualTo("REVIEWED");
        verify(repository).saveIfReviewStatus(any(), eq("DRAFT"));
        verify(repository, never()).save(any());
    }

    @Test
    void approveFailsWithConflictWhenAnotherReviewerChangedTheStatusFirst() {
        when(repository.findByAlertId("alert-1")).thenReturn(Optional.of(alert("REVIEWED")));
        when(repository.saveIfReviewStatus(any(), eq("REVIEWED"))).thenReturn(false);

        assertThatThrownBy(() -> service.approve("alert-1", "ravi", null))
                .isInstanceOf(AdvisoryWorkflowService.InvalidAdvisoryTransitionException.class)
                .hasMessageContaining("another reviewer");
    }

    @Test
    void approvingADraftIsRejectedBeforeAnyWrite() {
        when(repository.findByAlertId("alert-1")).thenReturn(Optional.of(alert(null)));

        assertThatThrownBy(() -> service.approve("alert-1", "ravi", null))
                .isInstanceOf(AdvisoryWorkflowService.InvalidAdvisoryTransitionException.class);
        verify(repository, never()).saveIfReviewStatus(any(), any());
    }
}
