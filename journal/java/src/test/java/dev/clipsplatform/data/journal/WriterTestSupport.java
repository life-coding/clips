package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.text.MessageFormat;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.ResourceBundle;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Java writer 테스트의 공통 도구. 레코드는 Go {@code fixture_test.go}의 {@code fixtureRecord(i)}와 <b>같은
 * 규칙</b>으로 만든다 — 그래야 Java가 쓴 픽스처를 Go가 {@code fixtureRecord(i)}와 비교할 수 있다.
 */
final class WriterTestSupport {

    /** 2025-12-01T00:00:00Z. Go {@code fixtureClockUS}와 같다. */
    static final long CLOCK_US = 1764547200_000_000L;

    private WriterTestSupport() {}

    /** 테스트용 설정: 작은 세그먼트, 최소 블록, LZ4, 타이머는 길게(직접 commit한다). */
    static WriterConfig.Builder smallConfig(Path base) {
        return WriterConfig.builder(base.resolve("primary"), JournalNames.STREAM_RECEIVED)
                .mode(WriterConfig.Mode.DURABLE)
                .segmentBytes(256 << 10)
                .blockBytes(SegmentFormat.MIN_BLOCK_BYTES)
                .maxRecordBytes(8 << 10)
                .compression(SegmentFormat.COMPRESSION_LZ4)
                .commitInterval(Duration.ofHours(1))
                .retentionInterval(Duration.ofHours(1))
                .logger(new CapturingLogger());
    }

    static ReaderConfig readerConfig(WriterConfig cfg, String consumer) {
        return new ReaderConfig(cfg.root(), cfg.spillRoot(), cfg.stream(), consumer,
                ReaderConfig.StartPosition.EARLIEST, Duration.ofMillis(5), cfg.maxRecordBytes());
    }

    /** {@code fixture_test.go fixtureRecord(i)}와 같은 레코드를 채운다. */
    static JournalRecordBuilder fixtureRecord(JournalRecordBuilder b, int i) {
        b.reset()
                .eventTimeUs(CLOCK_US + i * 1_000_000L)
                .recvTimeUs(CLOCK_US + i * 1_000_000L + 1234)
                .tenantId(0)
                .siteId(i % 7)
                .deviceId(1000 + i % 13)
                .deviceType(100 + i % 3)
                .moduleId(2101 + i % 5)
                .schemaVersion(1)
                .flags(fixtureFlags(i))
                .raw(rawLineFor(i).getBytes(StandardCharsets.UTF_8))
                .addInt64(10, i - 60L)
                .addString(20, "session-" + i)
                .addString(21, "한글 메시지 " + i)
                .addIp(30, new byte[] {10, 0, (byte) (i >> 8), (byte) i}, 0, 4)
                .addIp(31, ipv6(i), 0, 16)
                .addBool(40, i % 3 == 0)
                .addDouble(50, i * 1.5)
                .addDouble(51, -0.125)
                .addTimestampMicros(60, CLOCK_US + i)
                .addString(70, "KR")
                .beginStringList(80)
                .addStringListValue("a" + i)
                .addStringListValue("b")
                .addStringListValue("")
                .beginInt64List(90)
                .addInt64ListValue(i)
                .addInt64ListValue(i * 2L)
                .addInt64ListValue(-1);
        return b;
    }

    /** {@code fixture_test.go incompressibleRecord()}와 같다. */
    static JournalRecordBuilder incompressibleRecord(JournalRecordBuilder b) {
        return b.reset()
                .eventTimeUs(CLOCK_US + 999_000_000L)
                .recvTimeUs(CLOCK_US + 999_000_000L)
                .moduleId(9999)
                .schemaVersion(1)
                .raw(incompressibleRaw())
                .addInt64(10, 42);
    }

    static byte[] incompressibleRaw() {
        byte[] raw = new byte[4096];
        int state = 12345;
        for (int i = 0; i < raw.length; i++) {
            state = state * 1664525 + 1013904223;
            raw[i] = (byte) (state >>> 24);
        }
        return raw;
    }

    static int fixtureFlags(int i) {
        int flags = 0;
        if (i % 2 == 0) {
            flags |= 256; // FLAG_PARSE_PARTIAL
        }
        if (i % 5 == 0) {
            flags |= 2; // FLAG_SKIP_ARCHIVE
        }
        if (i % 7 == 0) {
            flags |= 1024; // FLAG_RAW_TRUNCATED
        }
        return flags;
    }

    static byte[] ipv6(int i) {
        byte[] ip = new byte[16];
        ip[0] = 0x20;
        ip[1] = 0x01;
        ip[14] = (byte) (i >> 8);
        ip[15] = (byte) i;
        return ip;
    }

    /** Go {@code helper_test.go rawLineFor(i)}와 같다. */
    static String rawLineFor(int i) {
        return "date=2025-12-01 time=00:00:00 devname=\"test-fw-01\" devid=\"FG100ETEST\" "
                + "logid=\"0000000013\" type=\"traffic\" subtype=\"forward\" level=\"notice\" "
                + "srcip=10.0.0." + (i % 256) + " dstip=192.168.1." + (i % 128) + " "
                + "srcport=" + (10000 + i % 5000) + " dstport=443 proto=6 action=\"accept\" "
                + "policyid=1 sessionid=" + i + " sentbyte=" + (1000 + i) + " rcvdbyte=" + (2000 + i);
    }

    /** {@link #fixtureRecord}가 만든 레코드를 읽은 값과 대조한다. */
    static void assertFixtureRecord(int i, JournalRecordView r) {
        assertEquals(CLOCK_US + i * 1_000_000L, r.eventTimeUs(), "event_time_us");
        assertEquals(CLOCK_US + i * 1_000_000L + 1234, r.recvTimeUs(), "recv_time_us");
        assertEquals(i % 7, r.siteId());
        assertEquals(1000 + i % 13, r.deviceId());
        assertEquals(100 + i % 3, r.deviceType());
        assertEquals(2101 + i % 5, r.moduleId());
        assertEquals(1, r.schemaVersion());
        assertEquals(fixtureFlags(i), r.flags());
        assertArrayEquals(rawLineFor(i).getBytes(StandardCharsets.UTF_8), r.rawBytes());
        assertEquals(12, r.fieldCount());
        assertEquals(i - 60L, field(r, 10).longValue());
        assertEquals("session-" + i, field(r, 20).stringValue());
        assertEquals("한글 메시지 " + i, field(r, 21).stringValue());
        assertArrayEquals(new byte[] {10, 0, (byte) (i >> 8), (byte) i}, field(r, 30).ipBytes());
        assertArrayEquals(ipv6(i), field(r, 31).ipBytes());
        assertEquals(i % 3 == 0, field(r, 40).booleanValue());
        assertEquals(i * 1.5, field(r, 50).doubleValue(), 0.0);
        assertEquals(-0.125, field(r, 51).doubleValue(), 0.0);
        assertEquals(CLOCK_US + i, field(r, 60).longValue());
        assertEquals("KR", field(r, 70).stringValue());
        FieldView sl = field(r, 80);
        assertEquals(3, sl.stringListSize());
        assertEquals("a" + i, sl.stringListValue(0));
        assertEquals("b", sl.stringListValue(1));
        assertEquals("", sl.stringListValue(2));
        FieldView il = field(r, 90);
        assertEquals(3, il.int64ListSize());
        assertEquals(i, il.int64ListValue(0));
        assertEquals(i * 2L, il.int64ListValue(1));
        assertEquals(-1L, il.int64ListValue(2));
    }

    static FieldView field(JournalRecordView r, int fieldId) {
        FieldView v = r.findField(fieldId);
        assertNotNull(v, "field " + fieldId);
        return v;
    }

    /** 앞으로만 가는 시계. 보관 테스트가 실제로 기다리지 않게 한다. */
    static final class TestClock extends Clock {
        private final AtomicLong micros;

        TestClock(long startMicros) {
            micros = new AtomicLong(startMicros);
        }

        void advance(Duration d) {
            micros.addAndGet(d.toNanos() / 1000);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            long us = micros.get();
            return Instant.ofEpochSecond(Math.floorDiv(us, 1_000_000L), Math.floorMod(us, 1_000_000L) * 1000);
        }
    }

    /** 경고를 모으는 로거. writer가 명세가 요구한 경고를 남겼는지 본다. */
    static final class CapturingLogger implements System.Logger {
        private final List<String> messages = new ArrayList<>();

        @Override
        public String getName() {
            return "test";
        }

        @Override
        public boolean isLoggable(Level level) {
            return true;
        }

        @Override
        public synchronized void log(Level level, ResourceBundle bundle, String msg, Throwable thrown) {
            messages.add(level + " " + msg + (thrown == null ? "" : " : " + thrown));
        }

        @Override
        public synchronized void log(Level level, ResourceBundle bundle, String format, Object... params) {
            messages.add(level + " " + (params == null || params.length == 0
                    ? format
                    : MessageFormat.format(format, params)));
        }

        synchronized List<String> messages() {
            return List.copyOf(messages);
        }

        synchronized long count(String substring) {
            return messages.stream().filter(m -> m.contains(substring)).count();
        }
    }
}
