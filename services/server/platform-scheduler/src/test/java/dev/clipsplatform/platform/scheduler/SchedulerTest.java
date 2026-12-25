package dev.clipsplatform.platform.scheduler;

// 스케줄러: 등록된 종류를 차례로 부르고, 한 종류의 실패가 다른 종류를 막지 않는다.

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class SchedulerTest {

    @Test
    void failingWorkDoesNotBlockOthers() {
        Clock clock = Clock.fixed(Instant.parse("2026-12-28T00:00:00Z"), ZoneOffset.UTC);
        List<Instant> seen = new ArrayList<>();
        try (Scheduler scheduler = new Scheduler(clock)) {
            scheduler.register(new ScheduledWork() {
                @Override
                public String name() {
                    return "broken";
                }

                @Override
                public void runDue(Instant now) {
                    throw new IllegalStateException("깨짐");
                }
            });
            scheduler.register(new ScheduledWork() {
                @Override
                public String name() {
                    return "ok";
                }

                @Override
                public void runDue(Instant now) {
                    seen.add(now);
                }
            });
            scheduler.tick();
            scheduler.tick();
        }
        assertEquals(List.of(clock.instant(), clock.instant()), seen);
    }
}
