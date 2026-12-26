package dev.clipsplatform.app.visibility.ops;

// 장비 수신 끊김 기록기 (작업 H39 할 일 6, docs/spec/report.md RP-R10, spec/openapi/device-registry.yaml listDeviceOutages).
//
// 장비별 수신 표(IngestTables, 5초)를 보며 마지막 수신 뒤 stale_after가 지나면 끊김을 열고(시작 = 마지막 수신), 다시 받으면 닫는다
// (끝 = 그때 본 마지막 수신). 판정 기준은 장비 수신 상태 API의 stale과 같다 — 화면의 "끊김"과 보고서의 끊긴 시간이 같은 뜻이다.
// 표를 모르는 동안(ingest 지표 없음)은 아무것도 하지 않는다: "모두 끊김"으로 잘못 열지 않는다(§4.2.4 #5와 같은 규칙).

import dev.clipsplatform.device.registry.Device;
import dev.clipsplatform.device.registry.DeviceOutages;
import dev.clipsplatform.device.registry.DeviceRegistry;
import dev.clipsplatform.device.registry.RegistryStorageException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;

/** 기록기. {@link #tick()}은 스레드 하나(ConfigApis 주기 실행)만 부른다 — 열린 끊김 기억을 잠그지 않는 이유다. */
final class OutageRecorder {

    /**
     * 기록하는 테넌트. 장비별 수신 표(ingest)에 테넌트가 없어 대장에서 붙인다 — 테넌트 대장이 아직 없어 온프레미스 기본 테넌트만
     * 본다(ADR-0002, HealthInputs.DEVICE_TENANT와 같다). TODO(H39-후속): 테넌트 대장이 생기면 모든 테넌트.
     */
    static final long TENANT = 0;

    /** 지난 끊김 지우기 간격. 보관이 400일이라 하루 한 번이면 된다. */
    static final Duration PURGE_INTERVAL = Duration.ofDays(1);

    private static final System.Logger LOG = System.getLogger(OutageRecorder.class.getName());

    /** 기록기가 쓰는 저장소(대장 + 끊김 표). 시험이 가짜를 끼운다. 실패는 {@link RegistryStorageException}. */
    interface Store {
        List<Long> liveDeviceIds();

        List<DeviceOutages.Open> openOutages();

        void markRecorderStarted(Instant now);

        void open(long deviceId, Instant startedAt);

        void close(long deviceId, Instant endedAt);

        void purge(Instant now);

        /** 장비 대장과 그 끊김 표. */
        static Store of(DeviceRegistry registry) {
            return new Store() {
                @Override
                public List<Long> liveDeviceIds() {
                    return registry.liveDevices(TENANT).stream().map(Device::id).toList();
                }

                @Override
                public List<DeviceOutages.Open> openOutages() {
                    return registry.outages().openOutages();
                }

                @Override
                public void markRecorderStarted(Instant now) {
                    registry.outages().markRecorderStarted(now);
                }

                @Override
                public void open(long deviceId, Instant startedAt) {
                    registry.outages().open(TENANT, deviceId, startedAt);
                }

                @Override
                public void close(long deviceId, Instant endedAt) {
                    registry.outages().close(TENANT, deviceId, endedAt);
                }

                @Override
                public void purge(Instant now) {
                    registry.outages().purge(now);
                }
            };
        }
    }

    private final Store store;
    private final Supplier<List<IngestTables.Tables>> tables;
    private final Duration staleAfter;
    private final DeviceStaleThreshold threshold;
    private final Clock clock;
    /** 장비 → 열린 끊김의 시작. DB와 같게 둔다(쓰기가 성공한 뒤에만 바꾼다). 첫 회차에 DB에서 읽는다. */
    private Map<Long, Instant> open;
    private Instant lastPurge = Instant.EPOCH;

    /**
     * @param staleAfter 기본 끊김 기준
     * @param threshold 장비별 끊김 기준 — 화면의 수신 상태(DeviceEndpoints)와 같은 것을 꽂는다(device-registry.yaml "끊김 기준")
     */
    OutageRecorder(Store store, Supplier<List<IngestTables.Tables>> tables, Duration staleAfter,
            DeviceStaleThreshold threshold, Clock clock) {
        this.store = store;
        this.tables = tables;
        this.staleAfter = staleAfter;
        this.threshold = threshold;
        this.clock = clock;
    }

    /** 한 회차. DB 실패는 남기고 다음 회차에 다시 한다(열기·닫기는 다시 불러도 같다). */
    void tick() {
        Instant now = clock.instant();
        Optional<Map<Long, Instant>> last = lastReceived(now);
        if (last.isEmpty()) {
            return;
        }
        try {
            if (open == null) {
                store.markRecorderStarted(now);
                Map<Long, Instant> loaded = new HashMap<>();
                for (DeviceOutages.Open row : store.openOutages()) {
                    if (row.tenantId() == TENANT) {
                        loaded.put(row.deviceId(), row.startedAt());
                    }
                }
                open = loaded;
            }
            Set<Long> live = new HashSet<>(store.liveDeviceIds());
            for (Long deviceId : live) {
                observe(deviceId, Optional.ofNullable(last.get().get(deviceId)), now);
            }
            // 지운 장비의 열린 끊김은 지금 닫는다 — 대장에서 사라진 장비는 더 볼 수 없다.
            for (Long deviceId : List.copyOf(open.keySet())) {
                if (!live.contains(deviceId)) {
                    store.close(deviceId, now);
                    open.remove(deviceId);
                }
            }
            if (Duration.between(lastPurge, now).compareTo(PURGE_INTERVAL) >= 0) {
                store.purge(now);
                lastPurge = now;
            }
        } catch (RegistryStorageException e) {
            LOG.log(System.Logger.Level.WARNING, "장비 끊김을 기록하지 못했다. 다음 회차에 다시 한다: {0}",
                    e.getClass().getName());
        }
    }

    private void observe(long deviceId, Optional<Instant> last, Instant now) {
        if (last.isEmpty()) {
            // 표에 없다 = 이 ingest가 뜬 뒤 받은 적 없다. 시작 시각을 모르므로 열지 않는다(열린 것은 그대로 둔다).
            return;
        }
        Duration deviceStaleAfter = DeviceStaleThreshold.resolve(threshold, TENANT, deviceId, staleAfter, now);
        boolean stale = Duration.between(last.get(), now).compareTo(deviceStaleAfter) > 0;
        boolean isOpen = open.containsKey(deviceId);
        if (stale && !isOpen) {
            store.open(deviceId, last.get());
            open.put(deviceId, last.get());
        } else if (!stale && isOpen) {
            store.close(deviceId, last.get());
            open.remove(deviceId);
        }
    }

    /** 신선한 표의 장비별 마지막 수신(여러 ingest면 늦은 쪽). 신선한 표가 없으면 빈 값 — 모른다. */
    private Optional<Map<Long, Instant>> lastReceived(Instant now) {
        boolean any = false;
        Map<Long, Instant> out = new HashMap<>();
        for (IngestTables.Tables table : tables.get()) {
            if (!table.fresh(now) || table.devices().isEmpty()) {
                continue;
            }
            any = true;
            for (IngestTables.DeviceReceipt receipt : table.devices().get()) {
                receipt.lastReceivedAt().ifPresent(at -> out.merge(receipt.deviceId(), at,
                        (a, b) -> a.isAfter(b) ? a : b));
            }
        }
        return any ? Optional.of(out) : Optional.empty();
    }
}
