package dev.clipsplatform.data.ingestconfig;

// 장비 끊김 기록 통합 테스트(작업 H39 할 일 6, 공유 PostgreSQL, DB clips_h39). 열기·닫기·기간 합계(걸친 부분만, 열린 끊김은 지금까지,
// 유형 거르기, 삭제된 장비 제외)와 기록 시작 시각.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.device.registry.Device;
import dev.clipsplatform.device.registry.DeviceOutages;
import dev.clipsplatform.device.registry.DeviceSpec;
import dev.clipsplatform.device.registry.IdentMode;
import dev.clipsplatform.device.registry.MatchKeys;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.postgresql.ds.PGSimpleDataSource;

@Tag("postgres")
class DeviceOutagesIT {

    /** 이 흐름의 DB. 다른 이름이면 스키마를 지우지 않고 멈춘다. */
    private static final String DATABASE = "clips_h39";
    private static final Instant T0 = Instant.parse("2026-12-20T00:00:00Z");

    @Test
    void recordsAndSumsOutagesInsideThePeriod() throws Exception {
        ContentPack content = ContentPack.load();
        // 유형 거르기를 보려면 다른 유형이 하나 더 있어야 한다 — 5(IPS, schema/dictionaries/device-type.json).
        long other = 5;
        try (IngestConfig config = IngestConfig.start(fresh(), IngestConfig.Settings.defaults(), content,
                Clock.systemUTC())) {
            Device a = config.registry().create(0, device("FW-A", "10.0.0.1", 1), "test");
            Device b = config.registry().create(0, device("IPS-B", "10.0.0.2", other), "test");
            Device gone = config.registry().create(0, device("FW-C", "10.0.0.3", 1), "test");
            DeviceOutages outages = config.registry().outages();
            outages.markRecorderStarted(T0.minus(Duration.ofDays(1)));

            outages.open(0, a.id(), T0.plus(Duration.ofHours(1)));
            outages.open(0, a.id(), T0.plus(Duration.ofHours(1)));   // 다시 불러도 하나
            outages.close(0, a.id(), T0.plus(Duration.ofHours(3)));  // A: 2시간
            outages.open(0, a.id(), T0.plus(Duration.ofHours(23)));  // A: 기간 끝을 넘는 열린 끊김
            outages.open(0, b.id(), T0.minus(Duration.ofHours(2)));  // B: 기간 시작 전부터
            outages.close(0, b.id(), T0.plus(Duration.ofMinutes(30)));
            outages.open(0, gone.id(), T0.plus(Duration.ofHours(2)));
            config.registry().delete(0, gone.id(), "test");

            Instant to = T0.plus(Duration.ofDays(1));
            DeviceOutages.Totals totals = outages.totals(0, T0, to, Set.of(), to.plus(Duration.ofDays(1)));
            assertEquals(2, totals.deviceCount(), "삭제된 장비는 뺀다: " + totals);
            DeviceOutages.DeviceTotal first = totals.devices().get(0);
            assertEquals(a.id(), first.deviceId());
            assertEquals(3 * 3600, first.outageSeconds(), "2시간 + 기간 끝까지 1시간");
            assertEquals(2, first.outages());
            assertTrue(first.open());
            assertEquals(30 * 60, totals.devices().get(1).outageSeconds(), "B는 기간에 걸친 30분만");
            assertEquals(3 * 3600 + 30 * 60, totals.totalSeconds());
            assertEquals(Optional.of(T0.minus(Duration.ofDays(1))), totals.recordedSince(),
                    "기록 시작 = 기록기 표시와 가장 이른 끊김 중 이른 것");

            // 열린 끊김은 지금까지만, 유형으로 거른다.
            Instant now = T0.plus(Duration.ofHours(23).plusMinutes(10));
            DeviceOutages.Totals fw = outages.totals(0, T0, to, Set.of(1L), now);
            assertEquals(List.of(a.id()), fw.devices().stream().map(DeviceOutages.DeviceTotal::deviceId).toList());
            assertEquals(2 * 3600 + 600, fw.totalSeconds());
            assertEquals(1, outages.openOutages().stream().filter(open -> open.deviceId() == a.id()).count());
        }
    }

    private static DeviceSpec device(String name, String ip, long type) {
        return new DeviceSpec(name, type, 0, IdentMode.IP, new MatchKeys(List.of(ip), List.of(), List.of(), List.of()),
                Optional.empty(), Optional.empty(), true);
    }

    private static DataSource fresh() throws Exception {
        String url = System.getenv().getOrDefault("POSTGRES_URL_H39", "jdbc:postgresql://127.0.0.1:15432/" + DATABASE);
        PGSimpleDataSource dataSource = new PGSimpleDataSource();
        dataSource.setUrl(url);
        dataSource.setUser(System.getenv("POSTGRES_USER"));
        dataSource.setPassword(System.getenv("POSTGRES_PASSWORD"));
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            if (!DATABASE.equals(connection.getCatalog())) {
                throw new IllegalStateException("이 시험은 " + DATABASE + "에만 붙는다: " + connection.getCatalog());
            }
            statement.execute("DROP SCHEMA IF EXISTS device CASCADE");
            statement.execute("DROP SCHEMA IF EXISTS data CASCADE");
        }
        return dataSource;
    }
}
