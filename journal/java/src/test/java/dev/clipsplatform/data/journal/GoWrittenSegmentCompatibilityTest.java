package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>언어 호환 테스트 (C1 §5의 핵심 완료 기준).</b>
 *
 * <p>Go writer가 쓴 세그먼트를 Java reader가 읽어 <b>같은 값을 복원하는지</b> 본다.
 * 기대값은 {@code journal/go/fixture_test.go}의 {@code fixtureRecord(i)}와 같은 규칙으로
 * 여기서 다시 만든다 — 양쪽이 독립적으로 같은 값을 계산해야 비교에 뜻이 있다.
 *
 * <p>픽스처는 {@code journal/testdata/go-written-v1/}에 커밋되어 있고, 낡지 않았는지는
 * Go 쪽 {@code TestFixtureIsCurrent}가 지킨다. 그 결정의 이유는 그 파일의 머리 주석에 있다.
 *
 * <p>픽스처가 덮는 것:
 *
 * <ul>
 *   <li>{@code Field}의 <b>모든 값 타입</b>: str, i64(음수 포함), f64, b, ip(v4·v6),
 *       ts_us, str_list(빈 문자열 포함), i64_list(음수 포함)
 *   <li>UTF-8 한글 문자열
 *   <li>두 압축 코덱: LZ4 블록 하나와 비압축 블록 하나(세그먼트 하나 안에서 블록마다
 *       다를 수 있다, §4.4)
 *   <li>{@code flags} 비트 조합
 *   <li>소비자 offset 파일 형식
 * </ul>
 */
class GoWrittenSegmentCompatibilityTest {

    /** Go 픽스처의 고정 시각(2025-12-01T00:00:00Z). {@code fixture_test.go}와 같아야 한다. */
    private static final long FIXTURE_CLOCK_US = 1764547200_000_000L;

    /** 픽스처의 일반 레코드 수. {@code fixtureRecordCount}와 같아야 한다. */
    private static final int FIXTURE_RECORD_COUNT = 120;

    /** 커밋된 픽스처. <b>읽기만 한다.</b> */
    private static Path committedFixture;

    /**
     * 이 테스트가 쓰는 픽스처 사본.
     *
     * <p><b>왜 복사하는가:</b> {@link #commit()}을 부르는 테스트가 있고, 그것은
     * {@code consumers/<name>.offset}을 <b>쓴다</b>. 커밋된 픽스처에 직접 쓰면
     * (1) 저장소의 픽스처가 오염되어 Go 쪽 최신성 검사가 깨지고,
     * (2) 다음 실행이 남은 offset에서 시작해 테스트가 실행 순서에 의존하게 된다.
     * 실제로 그 두 가지가 한 번에 터져서 이 구조로 바꿨다.
     */
    private Path primaryRoot;

    @BeforeAll
    static void locateFixture() {
        String dir = System.getProperty("clips.journal.fixtureDir");
        assertNotNull(dir, "clips.journal.fixtureDir 시스템 속성이 없다 (journal/java/build.gradle.kts)");
        committedFixture = Path.of(dir, "go-written-v1", "primary");
        assertTrue(
                Files.isDirectory(committedFixture),
                () ->
                        "픽스처가 없다: %s. `go test ./journal/go/ -run TestFixtureIsCurrent -update-fixture`로 만든다"
                                .formatted(committedFixture));
    }

    @BeforeEach
    void copyFixture(@TempDir Path tempDir) throws IOException {
        primaryRoot = tempDir.resolve("primary");
        try (java.util.stream.Stream<Path> paths = Files.walk(committedFixture)) {
            for (Path source : paths.toList()) {
                Path target = primaryRoot.resolve(committedFixture.relativize(source).toString());
                if (Files.isDirectory(source)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(source, target);
                }
            }
        }
    }

    private ReaderConfig config(String consumer) {
        return new ReaderConfig(
                primaryRoot,
                // durable 모드 픽스처다. spill 위치가 없다 (segment-format.md §2.1).
                null,
                JournalNames.STREAM_RECEIVED,
                consumer,
                ReaderConfig.StartPosition.EARLIEST,
                ReaderConfig.DEFAULT_POLL_INTERVAL,
                8 << 10);
    }

    @Test
    @DisplayName("Go writer가 쓴 세대 파일을 같은 값으로 읽는다(segment-format.md §8.1, C7)")
    void readsGenerationWrittenByGo() throws IOException {
        try (JournalReader reader = new JournalReader(config("compat-gen"))) {
            // 고정값은 Go fixture_test.go fixtureGeneration.
            assertEquals("f0e1d2c3b4a5968778695a4b3c2d1e0f", reader.generation().orElseThrow().toString());
        }
    }

    @Test
    @DisplayName("Go writer가 쓴 모든 레코드를 같은 값으로 복원한다")
    void restoresEveryRecordWrittenByGo() throws IOException {
        // 픽스처에 커밋된 store.offset(=10)이 시작 위치를 바꾸지 않게 다른 이름을 쓴다.
        // 사본에 쓰므로 커밋된 픽스처는 건드리지 않는다.
        try (JournalReader reader = new JournalReader(config("compat-all"))) {
            long expectedOffset = 0;
            while (reader.next()) {
                assertEquals(expectedOffset, reader.offset(), "offset이 연속이어야 한다");
                JournalRecordView record = reader.record();
                if (expectedOffset < FIXTURE_RECORD_COUNT) {
                    assertNormalRecord((int) expectedOffset, record);
                } else {
                    assertIncompressibleRecord(record);
                }
                expectedOffset++;
            }
            assertEquals(
                    FIXTURE_RECORD_COUNT + 1,
                    expectedOffset,
                    "일반 레코드 %d건 + 비압축 블록 1건을 읽어야 한다".formatted(FIXTURE_RECORD_COUNT));
            assertEquals(0, reader.skippedRecords(), "온전한 픽스처에서 건너뛴 레코드가 있으면 안 된다");
        }
    }

    /** {@code fixture_test.go}의 {@code fixtureRecord(i)}가 담은 값을 그대로 확인한다. */
    private static void assertNormalRecord(int i, JournalRecordView record) {
        assertEquals(FIXTURE_CLOCK_US + (long) i * 1_000_000L, record.eventTimeUs(), "event_time_us");
        assertEquals(
                FIXTURE_CLOCK_US + (long) i * 1_000_000L + 1234L, record.recvTimeUs(), "recv_time_us");
        assertEquals(0, record.tenantId(), "tenant_id는 온프레미스 기본값 0이다 (ADR-0002)");
        assertEquals(i % 7, record.siteId(), "site_id");
        assertEquals(1000 + i % 13, record.deviceId(), "device_id");
        assertEquals(100 + i % 3, record.deviceType(), "device_type");
        assertEquals(2101 + i % 5, record.moduleId(), "module_id");
        assertEquals(1, record.schemaVersion(), "schema_version (ADR-0009 §4)");
        assertEquals(expectedFlags(i), record.flags(), "flags");

        // raw는 바이트 단위로 같아야 한다. 원본 전송과 법적 보관에 쓰이므로 한 바이트도
        // 달라지면 안 된다.
        assertArrayEquals(
                rawLineFor(i).getBytes(StandardCharsets.UTF_8),
                record.rawBytes(),
                () -> "raw (i=%d)".formatted(i));

        assertEquals(12, record.fieldCount(), () -> "필드 수 (i=%d)".formatted(i));

        assertEquals(FieldView.Kind.I64, field(record, 10).kind(), "field 10 종류");
        assertEquals(i - 60L, field(record, 10).longValue(), "field 10 i64 (음수 포함)");

        assertEquals("session-" + i, field(record, 20).stringValue(), "field 20 str");
        assertEquals("한글 메시지 " + i, field(record, 21).stringValue(), "field 21 str (UTF-8)");

        assertArrayEquals(
                new byte[] {10, 0, (byte) (i >> 8), (byte) i},
                field(record, 30).ipBytes(),
                "field 30 ip (IPv4 4바이트)");
        assertArrayEquals(expectedIpv6(i), field(record, 31).ipBytes(), "field 31 ip (IPv6 16바이트)");

        assertEquals(i % 3 == 0, field(record, 40).booleanValue(), "field 40 b");
        assertEquals(i * 1.5, field(record, 50).doubleValue(), 0.0, "field 50 f64");
        assertEquals(-0.125, field(record, 51).doubleValue(), 0.0, "field 51 f64 (음수)");
        assertEquals(FIXTURE_CLOCK_US + i, field(record, 60).longValue(), "field 60 ts_us");
        assertEquals("KR", field(record, 70).stringValue(), "field 70 country는 str로 담는다");

        FieldView strList = field(record, 80);
        assertEquals(FieldView.Kind.STR_LIST, strList.kind(), "field 80 종류");
        assertEquals(3, strList.stringListSize(), "field 80 원소 수");
        assertEquals("a" + i, strList.stringListValue(0), "field 80[0]");
        assertEquals("b", strList.stringListValue(1), "field 80[1]");
        assertEquals("", strList.stringListValue(2), "field 80[2]는 빈 문자열이다");

        FieldView i64List = field(record, 90);
        assertEquals(FieldView.Kind.I64_LIST, i64List.kind(), "field 90 종류");
        assertEquals(3, i64List.int64ListSize(), "field 90 원소 수");
        assertEquals(i, i64List.int64ListValue(0), "field 90[0]");
        assertEquals((long) i * 2, i64List.int64ListValue(1), "field 90[1]");
        assertEquals(-1L, i64List.int64ListValue(2), "field 90[2]는 음수다");
    }

    /** 비압축 블록에 혼자 든 레코드 ({@code incompressibleRecord}). */
    private static void assertIncompressibleRecord(JournalRecordView record) {
        assertEquals(FIXTURE_CLOCK_US + 999_000_000L, record.eventTimeUs(), "event_time_us");
        assertEquals(9999, record.moduleId(), "module_id");
        assertEquals(4096, record.rawLength(), "raw 길이");
        assertArrayEquals(expectedIncompressibleRaw(), record.rawBytes(), "비압축 raw 바이트");
        assertEquals(1, record.fieldCount(), "필드 수");
        assertEquals(42L, field(record, 10).longValue(), "field 10 i64");
    }

    @Test
    @DisplayName("비압축 블록과 LZ4 블록을 한 세그먼트에서 모두 읽는다")
    void readsBothCompressionCodecsInOneSegment() throws IOException {
        // 세그먼트 하나 안에서 블록마다 compression이 다를 수 있다 (§4.4). 마지막 레코드가
        // 비압축 블록에 있으므로, 거기까지 읽혔다는 것이 두 코덱을 모두 통과했다는 뜻이다.
        try (JournalReader reader = new JournalReader(config("compat-codecs"))) {
            long last = -1;
            while (reader.next()) {
                last = reader.offset();
            }
            assertEquals(FIXTURE_RECORD_COUNT, last, "비압축 블록의 마지막 레코드까지 읽어야 한다");
        }
    }

    @Test
    @DisplayName("Go가 쓴 소비자 offset 파일을 같은 형식으로 읽는다")
    void readsConsumerOffsetWrittenByGo() throws IOException {
        Path offsetPath =
                primaryRoot
                        .resolve(JournalNames.STREAM_RECEIVED)
                        .resolve("consumers")
                        .resolve(JournalNames.CONSUMER_STORE + ".offset");
        assertTrue(Files.isRegularFile(offsetPath), () -> "픽스처에 store.offset이 없다: " + offsetPath);

        ConsumerOffset offset = ConsumerOffset.read(Files.readAllBytes(offsetPath));
        // fixture_test.go가 SetConsumerOffset(..., 10)으로 박은 값이다.
        assertEquals(10, offset.committedNextOffset(), "committed_next_offset");
        // SetConsumerOffset은 last_event_time_us를 0으로 둔다("모르면 0", §9).
        assertEquals(0, offset.lastEventTimeUs(), "last_event_time_us");
    }

    @Test
    @DisplayName("소비자 offset을 Java가 써도 바이트가 Go 형식과 같다")
    void writesConsumerOffsetInGoFormat() throws IOException {
        ConsumerOffset offset = new ConsumerOffset(12345, FIXTURE_CLOCK_US, FIXTURE_CLOCK_US + 7);
        byte[] bytes = offset.toBytes();
        assertEquals(SegmentFormat.CONSUMER_OFFSET_LEN, bytes.length, "56바이트 고정이다 (§9)");
        // 다시 읽어 같은 값이 나오는지 본다. magic·version·CRC를 모두 거친다.
        assertEquals(offset, ConsumerOffset.read(bytes), "round-trip");
    }

    @Test
    @DisplayName("Go가 쓴 head를 읽고 그 지점까지만 읽는다")
    void readsHeadWrittenByGo() throws IOException {
        Path headPath = primaryRoot.resolve(JournalNames.STREAM_RECEIVED).resolve("head");
        Head head = Head.read(Files.readAllBytes(headPath));
        assertEquals(
                FIXTURE_RECORD_COUNT + 1,
                head.nextOffset(),
                "head.next_offset은 지속된 레코드 수와 같아야 한다");
        assertEquals(0, head.segmentBaseOffset(), "픽스처는 세그먼트 하나다");
    }

    @Test
    @DisplayName("offset으로 탐색하면 그 위치부터 읽는다")
    void seeksToOffset() throws IOException {
        try (JournalReader reader = new JournalReader(config("compat-seek"))) {
            reader.seek(50);
            assertTrue(reader.next(), "50번 레코드가 있어야 한다");
            assertEquals(50, reader.offset(), "탐색한 위치부터 읽어야 한다");
            assertNormalRecord(50, reader.record());
        }
    }

    @Test
    @DisplayName("시간으로 탐색하면 그 시각 이후 레코드를 놓치지 않는다")
    void seeksToTimeWithoutLosingRecords() throws IOException {
        // 레코드 i의 event_time은 base + i초다. 70초 지점을 노린다.
        long target = FIXTURE_CLOCK_US + 70L * 1_000_000L;
        try (JournalReader reader = new JournalReader(config("compat-seek-time"))) {
            reader.seekToTime(target);
            // 블록 단위 탐색이므로 요청 시각보다 **이르거나 같은** 위치에서 시작해야 한다.
            // 넉넉한 쪽으로 틀리는 것이 맞다 — 놓치는 것보다 겹치는 것이 낫다 (§5.1).
            assertTrue(
                    reader.nextReadOffset() <= 70,
                    () -> "시간 탐색이 offset %d로 갔다. 70보다 뒤면 레코드를 놓친다"
                            .formatted(reader.nextReadOffset()));

            // 그 뒤로 읽으면 목표 시각 이후 레코드가 전부 나와야 한다.
            List<Long> seen = new ArrayList<>();
            while (reader.next()) {
                if (reader.eventTimeUs() >= target) {
                    seen.add(reader.offset());
                }
            }
            // 70..119번 레코드(50건) + 비압축 레코드(event_time이 훨씬 뒤다) = 51건
            assertEquals(51, seen.size(), () -> "목표 시각 이후 레코드 수: " + seen.size());
            assertEquals(70L, seen.get(0), "첫 레코드는 70번이다");
        }
    }

    @Test
    @DisplayName("커밋한 위치에서 다시 시작한다 (최소 1회 전달)")
    void resumesFromCommittedOffset() throws IOException {
        ReaderConfig cfg = config("compat-resume");
        try (JournalReader reader = new JournalReader(cfg)) {
            for (int i = 0; i < 30; i++) {
                assertTrue(reader.next(), "30건은 있어야 한다");
            }
            assertEquals(29, reader.offset(), "29번까지 읽었다");
            reader.commit();
        }
        // 다시 열면 커밋 지점(=30)부터다.
        try (JournalReader reader = new JournalReader(cfg)) {
            assertEquals(30, reader.nextReadOffset(), "커밋된 위치에서 시작해야 한다");
            assertTrue(reader.next());
            assertEquals(30, reader.offset(), "30번부터 읽어야 한다");
        }
    }

    @Test
    @DisplayName("재사용하는 뷰는 다음 next()에서 덮어쓰인다")
    void viewIsReusedAcrossRecords() throws IOException {
        try (JournalReader reader = new JournalReader(config("compat-reuse"))) {
            assertTrue(reader.next());
            JournalRecordView first = reader.record();
            long firstEventTime = first.eventTimeUs();

            assertTrue(reader.next());
            JournalRecordView second = reader.record();

            // 계약: 같은 객체를 돌려준다. 그래서 값을 보관하려면 복사해야 한다.
            assertTrue(first == second, "reader는 뷰를 재사용해야 한다 (C1 §2)");
            assertFalse(
                    firstEventTime == second.eventTimeUs(),
                    "두 번째 레코드를 읽으면 값이 덮어쓰여야 한다");
        }
    }

    @Test
    @DisplayName("lag은 head까지 남은 레코드 수다")
    void reportsLagRecords() throws IOException {
        try (JournalReader reader = new JournalReader(config("compat-lag"))) {
            assertEquals(FIXTURE_RECORD_COUNT + 1, reader.lagRecords(), "처음에는 전부 밀려 있다");
            while (reader.next()) {
                // 끝까지 읽는다
            }
            assertEquals(0, reader.lagRecords(), "다 읽으면 0이다");
        }
    }

    // --- Go 쪽 픽스처와 같은 규칙으로 기대값을 만든다 ------------------------------

    /** {@code fixture_test.go}의 {@code fixtureFlags(i)}와 같아야 한다. */
    private static int expectedFlags(int i) {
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

    /** {@code fixture_test.go}의 {@code fixtureIPv6(i)}와 같아야 한다. */
    private static byte[] expectedIpv6(int i) {
        byte[] ip = new byte[16];
        ip[0] = 0x20;
        ip[1] = 0x01;
        ip[14] = (byte) (i >> 8);
        ip[15] = (byte) i;
        return ip;
    }

    /** {@code fixture_test.go}의 {@code incompressibleRecord()}와 같아야 한다. */
    private static byte[] expectedIncompressibleRaw() {
        byte[] raw = new byte[4096];
        int state = 12345;
        for (int i = 0; i < raw.length; i++) {
            state = state * 1664525 + 1013904223;
            raw[i] = (byte) (state >>> 24);
        }
        return raw;
    }

    /** {@code helper_test.go}의 {@code rawLineFor(i)}와 같아야 한다. */
    private static String rawLineFor(int i) {
        return "date=2025-12-01 time=00:00:00 devname=\"test-fw-01\" devid=\"FG100ETEST\" "
                + "logid=\"0000000013\" type=\"traffic\" subtype=\"forward\" level=\"notice\" "
                + "srcip=10.0.0." + (i % 256) + " dstip=192.168.1." + (i % 128) + " "
                + "srcport=" + (10000 + i % 5000) + " dstport=443 proto=6 action=\"accept\" "
                + "policyid=1 sessionid=" + i + " sentbyte=" + (1000 + i) + " rcvdbyte=" + (2000 + i);
    }

    private static FieldView field(JournalRecordView record, int fieldId) {
        FieldView view = record.findField(fieldId);
        assertNotNull(view, () -> "field %d가 없다".formatted(fieldId));
        return view;
    }
}
