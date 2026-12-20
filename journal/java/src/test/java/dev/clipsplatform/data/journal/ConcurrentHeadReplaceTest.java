package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * writer가 {@code head}를 바꿔치는 동안 reader(소비자 런너와 같은 모양)가 그것을 계속 읽고 자기 offset을
 * 커밋해도 둘 다 실패하지 않는다(C6).
 *
 * <p>왜 필요한가: Windows는 다른 핸들이 열고 있는 파일을 rename으로 덮어쓰지 못한다
 * ({@code AccessDeniedException}). reader가 {@code head}를 읽는 그 짧은 순간에 writer가 commit하면 commit이
 * 실패했다(E1 #66 남은 문제 1). Linux에서는 원래 문제가 없고, 이 테스트는 두 OS 모두에서 돈다.
 */
class ConcurrentHeadReplaceTest {

    private static final int COMMITS = 500;

    @TempDir Path tempDir;

    @Test
    void writerCommitsWhileReaderPollsHead() throws Exception {
        WriterConfig cfg = WriterTestSupport.smallConfig(tempDir).build();
        AtomicBoolean done = new AtomicBoolean();
        AtomicReference<Throwable> readerFailure = new AtomicReference<>();
        long[] read = new long[1];
        try (JournalWriter writer = JournalWriter.open(cfg)) {
            Thread reader = Thread.ofPlatform().name("c6-reader").start(() -> {
                try (JournalReader r = new JournalReader(WriterTestSupport.readerConfig(cfg, "store"))) {
                    // 런너처럼 head를 자주 다시 읽고(next·lag) 지속 위치를 커밋한다(consumers/*.offset 교체).
                    while (!done.get() || r.nextReadOffset() < COMMITS) {
                        if (r.next(Duration.ofMillis(1))) {
                            read[0]++;
                            r.commit(r.offset() + 1, r.eventTimeUs());
                        }
                        r.lagRecords();
                    }
                } catch (Throwable t) {
                    readerFailure.set(t);
                }
            });
            JournalRecordBuilder b = new JournalRecordBuilder();
            try {
                for (int i = 0; i < COMMITS; i++) {
                    writer.append(WriterTestSupport.fixtureRecord(b, i));
                    writer.commit(); // 매번 head를 바꿔친다
                }
            } finally {
                done.set(true);
            }
            reader.join(Duration.ofSeconds(60).toMillis());
        }
        assertNull(readerFailure.get(), () -> "reader 실패: " + readerFailure.get());
        assertEquals(COMMITS, read[0]);
    }
}
