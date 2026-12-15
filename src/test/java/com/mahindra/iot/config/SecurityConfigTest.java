package com.mahindra.iot.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SecurityConfigTest {

    @Test
    void blankPasswordIsRejected() {
        assertThatThrownBy(() -> SecurityConfig.validateDashboardPassword(" ", "demo"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ARGUS_DASHBOARD_PASS");
    }

    @Test
    void defaultPasswordOnlyAllowedForDemoOrLocal() {
        assertThatCode(() -> SecurityConfig.validateDashboardPassword("changeme", "demo")).doesNotThrowAnyException();
        assertThatCode(() -> SecurityConfig.validateDashboardPassword("changeme", "LOCAL")).doesNotThrowAnyException();
        assertThatThrownBy(() -> SecurityConfig.validateDashboardPassword("changeme", "prod"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void customPasswordAllowedEverywhere() {
        assertThatCode(() -> SecurityConfig.validateDashboardPassword("s3cret-value", "prod")).doesNotThrowAnyException();
    }
}
