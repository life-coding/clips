package dev.clipsplatform.data.alerting;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class AlertingMetricsTest {

    @Test
    void bucketsAndQuantile() {
        AlertingMetrics metrics = new AlertingMetrics();
        for (int i = 0; i < 95; i++) {
            metrics.firstHandover(Duration.ofMillis(40));
        }
        for (int i = 0; i < 5; i++) {
            metrics.firstHandover(Duration.ofMillis(4_000));
        }
        AlertingMetrics.Snapshot snapshot = metrics.snapshot();
        assertEquals(100, snapshot.handovers());
        assertEquals(4_000, snapshot.handoverMaxMs());
        assertEquals(50, snapshot.approximateQuantileMs(0.95));
        assertEquals(5_000, snapshot.approximateQuantileMs(0.99));
    }
}
