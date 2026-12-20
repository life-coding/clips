package dev.clipsplatform.data.store.clickhouse.writer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.clipsplatform.data.store.ConsumerRunnerConfig;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ClickHouseStoreSettingsTest {

    @Test
    void defaultsAndOverrides() {
        ClickHouseStoreSettings s = ClickHouseStoreSettings.from(Map.of(
                "data.store.clickhouse.database", "clips_f",
                "data.store.clickhouse.request-timeout", "90s"));
        assertEquals("http://127.0.0.1:8123", s.url());
        assertEquals(Duration.ofSeconds(90), s.requestTimeout());
        assertEquals(10_000, s.maxBatchRecords());
        assertEquals(Duration.ofDays(1), s.maxFutureSkew());
    }

    @Test
    void runnerKeysMapToTheRunnerConfig() {
        ConsumerRunnerConfig c = ClickHouseStoreSettings.runnerConfig(Map.of(
                "data.store.runner.max-retries", "5", "data.store.runner.retry-backoff-max", "10s"));
        assertEquals(5, c.maxRetries());
        assertEquals(Duration.ofSeconds(10), c.retryBackoffMax());
        assertEquals(ConsumerRunnerConfig.defaults().retryBackoffInitial(), c.retryBackoffInitial());
    }

    @Test
    void typosAndBadValuesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> ClickHouseStoreSettings.from(Map.of(
                "data.store.clickhouse.database", "clips_f", "data.store.clickhouse.passwrd", "x")));
        assertThrows(IllegalArgumentException.class, () -> ClickHouseStoreSettings.from(Map.of()));
        assertThrows(IllegalArgumentException.class, () -> ClickHouseStoreSettings.from(Map.of(
                "data.store.clickhouse.database", "clips_f; DROP")));
        assertThrows(IllegalArgumentException.class, () -> ClickHouseStoreSettings.from(Map.of(
                "data.store.clickhouse.database", "clips_f", "data.store.clickhouse.retry-after", "soon")));
    }

    @Test
    void secretIsNeverPrinted() {
        ClickHouseStoreSettings s = ClickHouseStoreSettings.from(Map.of(
                "data.store.clickhouse.database", "clips_f", "data.store.clickhouse.password", "fake-test-value"));
        assertFalse(s.toString().contains("fake-test-value"));
    }
}
