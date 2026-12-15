package com.mahindra.iot.service;

import java.util.List;

/** Builds {@link SensorContextEnricher.SensorContext} instances for tests. */
final class TestContexts {

    private TestContexts() {
    }

    static SensorContextEnricher.SensorContext context(int dataPoints, boolean maintHistory,
                                                       boolean weather, boolean badData) {
        return new SensorContextEnricher.SensorContext(
                "M-1", "VIBRATION", "Compressor",
                List.of(), List.of(), null, null, List.of(),
                badData ? "bad" : "ok",
                dataPoints, maintHistory, weather, badData);
    }
}
