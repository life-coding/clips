package dev.clipsplatform.data.ingestconfig;

// 장비 유형 코드표 캐시(H36 lead 결정 ①·③): 리비전 신호로만 다시 읽는다, 사용자 정의 표가 바뀔 때만 통지한다, 통지 실패는 다시 한다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class DeviceTypeCodeIndexTest {

    private static final ContentPack CONTENT = ContentPack.load();

    private final RevisionSignal signal = new RevisionSignal();
    private final AtomicReference<Map<String, Long>> table = new AtomicReference<>(Map.of("MAIL_GW", 1000L));
    private final AtomicInteger loads = new AtomicInteger();
    private final DeviceTypeCodeIndex index = new DeviceTypeCodeIndex(CONTENT, signal, () -> {
        loads.incrementAndGet();
        return table.get();
    });

    @Test
    void builtinNamesNeverTouchTheTable() {
        signal.observe(7);
        assertEquals(OptionalLong.of(5), index.codeOf("ips"), "폐기된 옛 IPS(6)가 아니라 이어받은 코드");
        assertTrue(index.codeOf("x".repeat(33)).isEmpty(), "이름 길이 규칙 밖");
        assertEquals(0, loads.get());
    }

    @Test
    void readsCustomTableOncePerRevision() {
        signal.observe(7);
        assertEquals(OptionalLong.of(1000), index.codeOf("mail-gw"));
        assertTrue(index.codeOf("NO-SUCH").isEmpty());
        assertEquals(OptionalLong.of(1000), index.codeOf("MAIL_GW"));
        assertEquals(1, loads.get(), "리비전이 그대로면 메모리만 본다(발동 저장·스냅샷 도중 연결을 더 쓰지 않는다)");

        table.set(Map.of("MAIL_GW", 1000L, "WAF", 1001L));
        signal.raise(8);
        assertEquals(OptionalLong.of(1001), index.codeOf("waf"), "신호가 오르면 다시 읽는다 — 방금 만든 유형");
        assertEquals(2, loads.get());

        table.set(Map.of("WAF", 1001L));
        signal.raise(9);
        assertTrue(index.codeOf("MAIL-GW").isEmpty(), "폐기된 유형은 다음 리비전에 빠진다");
    }

    @Test
    void unknownSignalAlwaysRereads() {
        index.codeOf("MAIL-GW");
        index.codeOf("MAIL-GW");
        assertEquals(2, loads.get(), "신호를 아직 모르면 바뀌었는지 알 길이 없다");
    }

    @Test
    void storageFailureIsNotAnEmptyAnswer() {
        DeviceTypeCodeIndex broken = new DeviceTypeCodeIndex(CONTENT, signal, () -> {
            throw new ConfigStorageException("시험", new java.sql.SQLException("down"));
        });
        assertThrows(ConfigStorageException.class, () -> broken.codeOf("MAIL-GW"));
        assertEquals(OptionalLong.of(5), broken.codeOf("IPS"), "내장 이름은 DB 없이 푼다");
    }

    @Test
    void announcesOnlyWhenCustomNamesOrCodesChange() {
        signal.observe(7);
        AtomicInteger announced = new AtomicInteger();
        index.refreshAndAnnounce(announced::incrementAndGet);
        assertEquals(0, announced.get(), "처음 읽은 표가 기준이다");

        signal.raise(8);
        index.refreshAndAnnounce(announced::incrementAndGet);
        assertEquals(0, announced.get(), "다른 설정 변경(장비·리스너)으로 리비전만 올랐다");

        table.set(Map.of("MAIL_GW", 1000L, "WAF", 1001L));
        signal.raise(9);
        index.refreshAndAnnounce(announced::incrementAndGet);
        assertEquals(1, announced.get());
        index.refreshAndAnnounce(announced::incrementAndGet);
        assertEquals(1, announced.get(), "같은 변경을 두 번 알리지 않는다");
    }

    @Test
    void failedAnnouncementIsRetried() {
        signal.observe(7);
        index.refreshAndAnnounce(() -> { });
        table.set(Map.of("WAF", 1001L));
        signal.raise(8);
        assertThrows(IllegalStateException.class, () -> index.refreshAndAnnounce(() -> {
            throw new IllegalStateException("알람 DB 실패");
        }));
        AtomicInteger announced = new AtomicInteger();
        index.refreshAndAnnounce(announced::incrementAndGet);
        assertEquals(1, announced.get(), "실패한 통지는 다음 차례에 다시 간다");
    }

    @Test
    void watcherAnnouncesAfterReloading() throws Exception {
        signal.observe(7);
        CountDownLatch changed = new CountDownLatch(1);
        AtomicReference<OptionalLong> seenAtAnnouncement = new AtomicReference<>();
        try (DeviceTypeCodeIndex watched = new DeviceTypeCodeIndex(CONTENT, signal, table::get)) {
            watched.codeOf("MAIL-GW");
            watched.start(() -> {
                seenAtAnnouncement.set(watched.codeOf("WAF"));
                changed.countDown();
            });
            table.set(Map.of("MAIL_GW", 1000L, "WAF", 1001L));
            signal.raise(8);
            assertTrue(changed.await(5, TimeUnit.SECONDS), "신호를 받고 바뀐 표를 알린다");
            assertEquals(OptionalLong.of(1001), seenAtAnnouncement.get(), "통지 때는 이미 새 표다");
        }
    }
}
