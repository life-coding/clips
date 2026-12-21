package dev.clipsplatform.data.realtime;

// 시험용 Journal(임시 디렉터리, durable 모드 — 쓰고 commit하면 head가 공개된다).

import dev.clipsplatform.data.journal.JournalNames;
import dev.clipsplatform.data.journal.JournalRecordBuilder;
import dev.clipsplatform.data.journal.JournalWriter;
import dev.clipsplatform.data.journal.ReaderConfig;
import dev.clipsplatform.data.journal.WriterConfig;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;

final class TestJournal implements AutoCloseable {

    final Path root;
    final JournalWriter writer;
    final JournalRecordBuilder builder = new JournalRecordBuilder();

    TestJournal(Path base) throws IOException {
        this.root = base.resolve("journal");
        this.writer = JournalWriter.open(WriterConfig.builder(root, JournalNames.STREAM_RECEIVED)
                .mode(WriterConfig.Mode.DURABLE)
                // 시험이 commit을 직접 부른다. 자동 commit·보관 정리가 끼어들지 않게 길게 둔다.
                .commitInterval(Duration.ofHours(1))
                .retentionInterval(Duration.ofHours(1))
                .build());
    }

    /** 방화벽 로그 하나를 붙인다(commit은 따로). */
    void firewall(long recvUs, int tenant, String action, String srcIp) throws IOException {
        writer.append(TestRecords.firewall(builder, recvUs, tenant, action, srcIp));
    }

    void firewall(long recvUs, int tenant, String action, String srcIp, int deviceType) throws IOException {
        TestRecords.firewall(builder, recvUs, tenant, action, srcIp).deviceType(deviceType);
        writer.append(builder);
    }

    void commit() throws IOException {
        writer.commit();
    }

    /** 처음부터 읽는 realtime 소비자(시험은 쓴 것을 전부 본다). */
    ReaderConfig readerFromEarliest() {
        return new ReaderConfig(root, null, JournalNames.STREAM_RECEIVED, JournalNames.CONSUMER_REALTIME,
                ReaderConfig.StartPosition.EARLIEST, Duration.ofMillis(5), 1 << 20);
    }

    @Override
    public void close() throws IOException {
        writer.close();
    }
}
