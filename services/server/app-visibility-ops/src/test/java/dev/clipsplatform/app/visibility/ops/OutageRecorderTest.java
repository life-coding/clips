package dev.clipsplatform.app.visibility.ops;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.device.registry.DeviceOutages;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/** 끊김 기록기(H39): stale 기준으로 열고 다시 받으면 닫는다, 표를 모르면 아무것도 하지 않는다, 지운 장비는 닫는다. */
class OutageRecorderTest {

    private static final Instant T0 = Instant.parse("2026-12-26T00:00:00Z");
    private static final Duration STALE = Duration.ofSeconds(300);

    private final AtomicReference<Instant> now = new AtomicReference<>(T0);
    private final AtomicReference<List<IngestTables.Tables>> tables = new AtomicReference<>(List.of());
    private final FakeStore store = new FakeStore();
    /** 장비별 끊김 기준(알람의 학습 문턱 자리). 기본은 고정 — 시험마다 바꾼다. */
    private final AtomicReference<DeviceStaleThreshold> threshold = new AtomicReference<>(DeviceStaleThreshold.fixed());
    private final OutageRecorder recorder = new OutageRecorder(store, tables::get, STALE,
            (tenant, device, fallback, at) -> threshold.get().of(tenant, device, fallback, at), new Clock() {
        @Override
        public ZoneOffset getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    });

    @Test
    void opensAfterStaleAndClosesWhenLogsReturn() {
        store.live.addAll(List.of(1L, 2L));
        received(T0, T0.minusSeconds(10), T0.minusSeconds(10));
        recorder.tick();
        assertEquals(List.of("started"), store.calls, "기준 안이면 열지 않는다");

        now.set(T0.plusSeconds(400));
        received(T0.plusSeconds(400), T0.minusSeconds(10), T0.plusSeconds(399));
        recorder.tick();
        assertEquals(List.of("started", "open 1 " + T0.minusSeconds(10)), store.calls, "시작 = 마지막 수신");
        recorder.tick();
        assertEquals(2, store.calls.size(), "이미 열린 것은 다시 열지 않는다");

        now.set(T0.plusSeconds(900));
        received(T0.plusSeconds(900), T0.plusSeconds(898), T0.plusSeconds(899));
        recorder.tick();
        assertEquals("close 1 " + T0.plusSeconds(898), store.calls.get(2), "끝 = 다시 받은 것을 본 시각");
    }

    @Test
    void usesThePerDeviceLearnedThresholdLikeTheAlarm() {
        // 장비 1은 10분마다 보내 평소 간격을 배웠다(기준 20분), 장비 2는 못 배웠다(기본 5분) — 알람 sys.device_log_gap과 같은 문턱.
        threshold.set((tenant, device, fallback, at) -> device == 1 ? Duration.ofMinutes(20) : fallback);
        store.live.addAll(List.of(1L, 2L));
        now.set(T0.plusSeconds(600));
        received(T0.plusSeconds(600), T0, T0);
        recorder.tick();
        assertEquals(List.of("started", "open 2 " + T0), store.calls,
                "10분 동안 안 온 장비 1은 학습 기준(20분) 안이라 끊김이 아니다 — 못 배운 장비 2만 연다");

        now.set(T0.plusSeconds(1201));
        received(T0.plusSeconds(1201), T0, T0);
        recorder.tick();
        assertEquals("open 1 " + T0, store.calls.get(2), "학습 기준을 넘으면 연다");
    }

    @Test
    void shorterOrFailingThresholdFallsBackToTheDefault() {
        threshold.set((tenant, device, fallback, at) -> {
            if (device == 1) {
                return Duration.ofSeconds(1);
            }
            throw new IllegalStateException("저장소 없음");
        });
        store.live.addAll(List.of(1L, 2L));
        received(T0, T0.minusSeconds(10), T0.minusSeconds(10));
        recorder.tick();
        assertEquals(List.of("started"), store.calls, "기본 기준보다 짧은 값·예외는 기본 기준(5분)으로 판정한다");
    }

    @Test
    void unknownTablesDoNothingAndDeletedDevicesAreClosed() {
        store.live.add(1L);
        store.openRows.add(new DeviceOutages.Open(0, 7, T0.minusSeconds(3600)));
        recorder.tick();
        assertEquals(List.of(), store.calls, "신선한 표가 없으면 모른다 — 모두 끊김으로 열지 않는다");

        received(T0, T0.minusSeconds(5), null);
        recorder.tick();
        assertEquals(List.of("started", "close 7 " + T0), store.calls, "대장에서 사라진 장비 7의 열린 끊김은 지금 닫는다");
    }

    /** 장비 1·2의 마지막 수신(null = 표에 없음). */
    private void received(Instant collectedAt, Instant first, Instant second) {
        List<IngestTables.DeviceReceipt> rows = new ArrayList<>();
        rows.add(new IngestTables.DeviceReceipt(1, Optional.empty(), Optional.empty(), Optional.ofNullable(first), Optional.empty(), Optional.empty()));
        if (second != null) {
            rows.add(new IngestTables.DeviceReceipt(2, Optional.empty(), Optional.empty(), Optional.of(second), Optional.empty(), Optional.empty()));
        }
        tables.set(List.of(new IngestTables.Tables(new ScrapeTarget("ingest", Optional.empty(), Optional.empty()),
                Optional.empty(), Optional.of(collectedAt), Optional.of(rows), Optional.empty(), Optional.empty())));
    }

    private static final class FakeStore implements OutageRecorder.Store {
        final List<Long> live = new ArrayList<>();
        final List<DeviceOutages.Open> openRows = new ArrayList<>();
        final List<String> calls = new ArrayList<>();

        @Override
        public List<Long> liveDeviceIds() {
            return live;
        }

        @Override
        public List<DeviceOutages.Open> openOutages() {
            return openRows;
        }

        @Override
        public void markRecorderStarted(Instant at) {
            calls.add("started");
        }

        @Override
        public void open(long deviceId, Instant startedAt) {
            calls.add("open " + deviceId + " " + startedAt);
        }

        @Override
        public void close(long deviceId, Instant endedAt) {
            calls.add("close " + deviceId + " " + endedAt);
        }

        @Override
        public void purge(Instant at) {
            // 지우기는 이 시험의 관심이 아니다(하루 한 번 — 첫 회차에만 불린다).
        }
    }
}
