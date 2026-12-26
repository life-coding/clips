package dev.clipsplatform.app.visibility.ops;

// 수집 결과 → 상태 평가기 입력 (작업 H32, alerting.md §4.1 "server 상태 평가기 — 기존 1초 수집", §4.2.4 #2·#3).
//
// 수집기가 이미 1초마다 모으고 걸러 둔 값(Scrape)과 장비별 수신 표(IngestTables)를 data-alerting HealthReading 모양으로 옮긴다.
// 수집·HTTP는 다시 하지 않는다. 값이 없는 것은 빈 값으로 두고 0으로 채우지 않는다(ops-metrics.yaml 규칙 1).
//
// | 입력 | 원천(ops-metrics.yaml) |
// | 수집 실패 | Scrape 상태 unreachable·error (stale은 실패가 아니다 — 표시와 알람 판정을 나눈다, AL-R9) |
// | 디스크 사용률 | io.disk_used_bytes / io.disk_total_bytes → 파티션 "disk", io.tmpfs_used_ratio → "tmpfs" |
// | store·realtime 지연 | consumers[] 중 consumer = store·realtime 행의 lag_seconds |
// | 역압·UDP 버림 | stages[].backpressure, ingest.listeners[].udp_dropped_total의 합이 지난 회차보다 늘었나 |
// | 롤업 오류 누적 | io.store_rollup_errors_total(H39 PA-4). null이면 모른다 |
// | 보관 기간보다 일찍 지운 날 | io.store_retention_early_deleted_days_total(FX11). null이면 모른다(디스크 상한 없음) |
// | 장비 마지막 수신 | IngestTables(5초 주기, 신선한 표만) — 여러 ingest면 늦은 쪽 |

import dev.clipsplatform.data.alerting.HealthReading;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.device.registry.Device;
import dev.clipsplatform.device.registry.DeviceRegistry;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;

/** 옮기기. 상태 평가 스레드 하나만 부른다(지난 회차 값을 기억한다 — 스레드 안전하지 않다, 그래서 그 스레드가 쓴다). */
final class HealthInputs {

    /** 장비 대장(테넌트·켜짐)을 다시 읽는 간격. 매초 DB를 읽지 않으려고 둔다. 새 장비는 이 안에 판정에 들어간다. */
    static final Duration REGISTRY_REFRESH = Duration.ofSeconds(10);

    /**
     * 장비 로그 끊김을 판정하는 테넌트. 장비별 수신 표(ingest)에 테넌트가 없어 대장에서 붙인다 — 테넌트 대장이 아직 없어
     * 온프레미스 기본 테넌트만 본다(ADR-0002). TODO(H32-후속): 테넌트 대장이 생기면 모든 테넌트의 장비를 본다.
     */
    static final long DEVICE_TENANT = 0;

    private static final Set<Scrape.Status> FAILED = Set.of(Scrape.Status.UNREACHABLE, Scrape.Status.ERROR);

    private final Clock clock;
    private final Map<String, Long> udpDropped = new HashMap<>();
    private Map<Long, Long> deviceTenants = Map.of();
    private Instant registryReadAt = Instant.MIN;

    HealthInputs(Clock clock) {
        this.clock = clock;
    }

    /** 수집 한 회차. server 자신과 쓰지 않는 구성(not_configured)은 뺀다 — server가 판정하는 쪽이다. */
    HealthReading.ProcessRound processes(CollectedSnapshot snapshot) {
        List<HealthReading.ProcessReading> out = new ArrayList<>();
        for (Scrape scrape : snapshot.scrapes()) {
            ScrapeTarget target = scrape.target();
            if (ScrapeTarget.SERVER_PROCESS.equals(target.process())
                    || scrape.status() == Scrape.Status.NOT_CONFIGURED) {
                continue;
            }
            boolean failed = FAILED.contains(scrape.status());
            Optional<JsonObject> metrics = scrape.usable() ? scrape.metrics() : Optional.empty();
            out.add(new HealthReading.ProcessReading(target.process(), target.instance(), failed,
                    metrics.map(HealthInputs::disks).orElse(Map.of()),
                    metrics.map(m -> consumerLag(m, "store")).orElse(OptionalDouble.empty()),
                    metrics.flatMap(m -> dropping(target.label(), m)),
                    metrics.map(m -> consumerLag(m, "realtime")).orElse(OptionalDouble.empty()),
                    metrics.flatMap(m -> object(m, "io")).map(io -> count(io, "store_rollup_errors_total"))
                            .orElse(OptionalLong.empty()),
                    metrics.flatMap(m -> object(m, "io"))
                            .map(io -> count(io, "store_retention_early_deleted_days_total"))
                            .orElse(OptionalLong.empty())));
        }
        return new HealthReading.ProcessRound(snapshot.sequence(), out);
    }

    /**
     * 회차 안 store 소비자 지연의 최대(초). 상태를 고치지 않아 어느 스레드에서 불러도 된다(OpsApi.storeLag). 수집 실패·server 자신은
     * 뺀다. 아무도 내지 않으면 빈 값.
     */
    static Optional<Double> storeLagSeconds(CollectedSnapshot snapshot) {
        double worst = -1;
        for (Scrape scrape : snapshot.scrapes()) {
            if (ScrapeTarget.SERVER_PROCESS.equals(scrape.target().process()) || !scrape.usable()) {
                continue;
            }
            OptionalDouble lag = scrape.metrics().map(m -> consumerLag(m, "store")).orElse(OptionalDouble.empty());
            if (lag.isPresent() && Double.isFinite(lag.getAsDouble())) {
                worst = Math.max(worst, lag.getAsDouble());
            }
        }
        return worst < 0 ? Optional.empty() : Optional.of(worst);
    }

    /**
     * 장비별 마지막 수신.
     *
     * @return 신선한 표가 하나도 없으면 빈 값 — ingest 표를 모르는 동안은 끊김을 판정하지 않는다("모두 끊김" 오판 방지, §4.2.4 #5)
     */
    Optional<List<HealthReading.DeviceReading>> devices(List<IngestTables.Tables> tables, DeviceRegistry registry) {
        Instant now = clock.instant();
        Map<Long, Instant> last = new LinkedHashMap<>();
        boolean anyFresh = false;
        for (IngestTables.Tables table : tables) {
            if (!table.fresh(now) || table.devices().isEmpty()) {
                continue;
            }
            anyFresh = true;
            for (IngestTables.DeviceReceipt receipt : table.devices().get()) {
                receipt.lastReceivedAt().ifPresent(at -> last.merge(receipt.deviceId(), at,
                        (a, b) -> a.isAfter(b) ? a : b));
            }
        }
        if (!anyFresh) {
            return Optional.empty();
        }
        Map<Long, Long> tenants = tenants(registry, now);
        List<HealthReading.DeviceReading> out = new ArrayList<>();
        // 대장에 있는(삭제되지 않고 켜진) 장비만 본다. 표에 없는 장비는 아직 한 번도 받지 않은 것이다 — 기준이 없어 판정하지 않는다.
        tenants.forEach((deviceId, tenantId) -> out.add(new HealthReading.DeviceReading(tenantId, deviceId,
                Optional.ofNullable(last.get(deviceId)))));
        return Optional.of(out);
    }

    private Map<Long, Long> tenants(DeviceRegistry registry, Instant now) {
        if (Duration.between(registryReadAt, now).compareTo(REGISTRY_REFRESH) >= 0) {
            Map<Long, Long> fresh = new LinkedHashMap<>();
            for (Device device : registry.liveDevices(DEVICE_TENANT)) {
                if (device.enabled()) {
                    fresh.put(device.id(), device.tenantId());
                }
            }
            deviceTenants = Map.copyOf(fresh);
            registryReadAt = now;
        }
        return deviceTenants;
    }

    private static Map<String, Double> disks(JsonObject metrics) {
        Map<String, Double> out = new LinkedHashMap<>();
        Optional<JsonObject> io = object(metrics, "io");
        if (io.isEmpty()) {
            return out;
        }
        OptionalLong used = count(io.get(), "disk_used_bytes");
        OptionalLong total = count(io.get(), "disk_total_bytes");
        if (used.isPresent() && total.isPresent() && total.getAsLong() > 0) {
            out.put("disk", (double) used.getAsLong() / total.getAsLong());
        }
        number(io.get(), "tmpfs_used_ratio").ifPresent(ratio -> out.put("tmpfs", ratio));
        return out;
    }

    private static OptionalDouble consumerLag(JsonObject metrics, String consumer) {
        Optional<JsonArray> rows = metrics.find("consumers").filter(JsonArray.class::isInstance)
                .map(JsonArray.class::cast);
        if (rows.isEmpty()) {
            return OptionalDouble.empty();
        }
        double worst = -1;
        for (Json item : rows.get().items()) {
            if (item instanceof JsonObject row && row.find("consumer").filter(value -> value instanceof JsonString text
                    && consumer.equals(text.value())).isPresent()) {
                OptionalDouble lag = number(row, "lag_seconds");
                if (lag.isPresent()) {
                    worst = Math.max(worst, lag.getAsDouble());
                }
            }
        }
        return worst < 0 ? OptionalDouble.empty() : OptionalDouble.of(worst);
    }

    /** 이번 회차에 역압이 섰거나 UDP 버림이 늘었나. 둘 다 모르면 빈 값. */
    private Optional<Boolean> dropping(String label, JsonObject metrics) {
        boolean known = false;
        boolean backpressure = false;
        Optional<JsonArray> stages = metrics.find("stages").filter(JsonArray.class::isInstance)
                .map(JsonArray.class::cast);
        if (stages.isPresent()) {
            for (Json item : stages.get().items()) {
                if (item instanceof JsonObject stage && stage.find("backpressure").orElse(null) instanceof JsonBool flag) {
                    known = true;
                    backpressure |= flag.value();
                }
            }
        }
        boolean udpIncreased = false;
        OptionalLong dropped = udpDropped(metrics);
        if (dropped.isPresent()) {
            known = true;
            Long previous = udpDropped.put(label, dropped.getAsLong());
            // 처음 본 값·되감김(ingest 재시작)은 기준만 잡는다.
            udpIncreased = previous != null && dropped.getAsLong() > previous;
        }
        return known ? Optional.of(backpressure || udpIncreased) : Optional.empty();
    }

    private static OptionalLong udpDropped(JsonObject metrics) {
        Optional<JsonArray> listeners = object(metrics, "ingest").flatMap(ingest -> ingest.find("listeners"))
                .filter(JsonArray.class::isInstance).map(JsonArray.class::cast);
        if (listeners.isEmpty()) {
            return OptionalLong.empty();
        }
        long sum = 0;
        boolean any = false;
        for (Json item : listeners.get().items()) {
            if (item instanceof JsonObject listener) {
                OptionalLong value = count(listener, "udp_dropped_total");
                if (value.isPresent()) {
                    any = true;
                    sum += value.getAsLong();
                }
            }
        }
        return any ? OptionalLong.of(sum) : OptionalLong.empty();
    }

    private static Optional<JsonObject> object(JsonObject parent, String name) {
        return parent.find(name).filter(JsonObject.class::isInstance).map(JsonObject.class::cast);
    }

    private static OptionalLong count(JsonObject parent, String name) {
        return parent.find(name).filter(value -> value instanceof JsonNumber number && number.integral()
                && number.longValue() >= 0).map(value -> OptionalLong.of(((JsonNumber) value).longValue()))
                .orElse(OptionalLong.empty());
    }

    private static OptionalDouble number(JsonObject parent, String name) {
        return parent.find(name).filter(JsonNumber.class::isInstance)
                .map(value -> OptionalDouble.of(((JsonNumber) value).doubleValue())).orElse(OptionalDouble.empty());
    }
}
