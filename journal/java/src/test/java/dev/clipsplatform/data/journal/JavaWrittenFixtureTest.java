package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>언어 호환 테스트의 Java 쪽 (C4 산출물 3).</b>
 *
 * <h2>Java writer → Go reader</h2>
 *
 * <p>Go {@code TestFixtureIsCurrent}(Go writer → Java reader)와 대칭이다. CI의 java 잡에는 Go가 없고 go 잡에는
 * JDK가 없으므로 상대 언어를 실행하지 않고 <b>픽스처를 커밋한다:</b> {@code journal/go/testdata/java-written-v1/}.
 *
 * <ul>
 *   <li>{@link #fixtureIsCurrent()}: 지금 Java writer로 다시 만들어 <b>바이트 단위로</b> 비교한다. writer·인코더가
 *       바뀌면 여기서 먼저 깨진다. 다시 만들 때는
 *       {@code ./gradlew :journal:java:test --tests '*JavaWrittenFixtureTest*' -PupdateJavaFixture=true}.
 *   <li>Go {@code TestJavaWrittenFixture}가 그 픽스처를 Go reader로 읽어 {@code fixtureRecord(i)}와
 *       {@code proto.Equal}로, 그리고 Go {@code proto.Marshal} 바이트와 비교하고 {@code Verify}(= journal-cli
 *       verify)를 돌린다.
 *   <li>proto가 바뀌면: 인코더 필드 번호는 {@code RecordProtoFieldNumberTest}가, Go 쪽 기대값은 Go 생성 코드가
 *       잡는다. 픽스처만 낡으면 위 바이트 비교가 잡는다.
 * </ul>
 *
 * <h2>Go writer → Java writer 이어쓰기</h2>
 *
 * <p>{@link #javaWriterContinuesGoWrittenStream()}: Go가 쓰다 둔 스트림을 Java writer가 복구해 이어 쓴다(언어를
 * 바꿔 ingest를 재시작하는 경우).
 */
class JavaWrittenFixtureTest {

    /** 고정본의 세대 ID. 텍스트 표기 0f1e2d3c4b5a69788796a5b4c3d2e1f0. */
    static final byte[] FIXTURE_GENERATION = {0x0f, 0x1e, 0x2d, 0x3c, 0x4b, 0x5a, 0x69, 0x78, (byte) 0x87, (byte) 0x96,
        (byte) 0xa5, (byte) 0xb4, (byte) 0xc3, (byte) 0xd2, (byte) 0xe1, (byte) 0xf0};


    static final String FIXTURE_DIR = "java-written-v1";
    static final int RECORD_COUNT = 120;

    @TempDir Path temp;

    /** Go {@code writeFixtureInto}와 같은 절차·설정·시계로 Java 픽스처를 만든다. */
    static void writeFixtureInto(Path root) throws IOException {
        Clock fixed = Clock.fixed(
                Instant.ofEpochSecond(WriterTestSupport.CLOCK_US / 1_000_000L), ZoneOffset.UTC);
        // 세대 ID도 고정한다(segment-format.md §8.1) — 고정본 바이트가 늘 같아야 한다. Go 쪽 시험이 이 값을 읽는다.
        WriterConfig cfg = WriterTestSupport.smallConfig(root).clock(fixed).generationSource(() -> FIXTURE_GENERATION.clone()).build();
        JournalRecordBuilder b = new JournalRecordBuilder();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            for (int i = 0; i < RECORD_COUNT; i++) {
                w.append(WriterTestSupport.fixtureRecord(b, i));
            }
            w.commit(); // 다음 레코드가 자기 블록을 갖게 한다
            w.append(WriterTestSupport.incompressibleRecord(b)); // 비압축 블록(compression=0)
            w.commit();
        }
        // Go SetConsumerOffset(cfg, store, 10)과 같은 값(last_event_time_us는 "모르면 0").
        new OffsetStore(cfg.layout()).writeConsumer(JournalNames.CONSUMER_STORE,
                new ConsumerOffset(10, WriterTestSupport.CLOCK_US, 0));
    }

    private static Path committedFixture() {
        String dir = System.getProperty("clips.journal.javaFixtureDir");
        assertNotNull(dir, "clips.journal.javaFixtureDir 시스템 속성이 없다 (journal/java/build.gradle.kts)");
        return Path.of(dir, FIXTURE_DIR);
    }

    @Test
    void fixtureIsCurrent() throws IOException {
        Path generated = temp.resolve("gen");
        writeFixtureInto(generated);
        Path want = committedFixture();
        if (Boolean.getBoolean("clips.journal.updateJavaFixture")) {
            deleteTree(want);
            copyTree(generated, want);
            return;
        }
        assertTrue(Files.isDirectory(want), () -> "픽스처가 없다: %s. -PupdateJavaFixture=true로 만든다".formatted(want));
        Map<String, byte[]> wantFiles = files(want);
        Map<String, byte[]> gotFiles = files(generated);
        assertEquals(wantFiles.keySet(), gotFiles.keySet(), "파일 목록");
        for (String name : wantFiles.keySet()) {
            assertArrayEquals(wantFiles.get(name), gotFiles.get(name),
                    () -> name + "의 바이트가 다르다. writer를 의도적으로 바꿨다면 -PupdateJavaFixture=true로 다시 "
                            + "만들고 Go TestJavaWrittenFixture도 돌린다");
        }
    }

    @Test
    void javaReaderReadsJavaFixture() throws IOException {
        Path root = temp.resolve("copy");
        copyTree(committedFixture(), root);
        WriterConfig cfg = WriterTestSupport.smallConfig(root).build();
        try (JournalReader r = new JournalReader(WriterTestSupport.readerConfig(cfg, "compat-java"))) {
            for (int i = 0; i < RECORD_COUNT; i++) {
                assertTrue(r.next());
                assertEquals(i, r.offset());
                WriterTestSupport.assertFixtureRecord(i, r.record());
            }
            assertTrue(r.next());
            assertArrayEquals(WriterTestSupport.incompressibleRaw(), r.record().rawBytes());
            assertFalse(r.next());
        }
    }

    @Test
    void javaWriterContinuesGoWrittenStream() throws IOException {
        String goDir = System.getProperty("clips.journal.fixtureDir");
        assertNotNull(goDir);
        Path root = temp.resolve("go-copy");
        copyTree(Path.of(goDir, "go-written-v1"), root);
        WriterConfig cfg = WriterTestSupport.smallConfig(root).build();
        try (JournalWriter w = JournalWriter.open(cfg)) {
            assertEquals(RECORD_COUNT + 1, w.nextOffset(), "Go가 지속한 위치에서 이어 쓴다");
            JournalRecordBuilder b = new JournalRecordBuilder();
            for (int i = RECORD_COUNT + 1; i < RECORD_COUNT + 51; i++) {
                w.append(WriterTestSupport.fixtureRecord(b, i));
            }
        }
        assertEquals(1, cfg.layout().listSegments().size(), "Go 세그먼트에 이어 쓴다(새 세그먼트를 만들지 않는다)");
        try (JournalReader r = new JournalReader(WriterTestSupport.readerConfig(cfg, "compat-continue"))) {
            for (int i = 0; i < RECORD_COUNT + 51; i++) {
                assertTrue(r.next(), "offset " + i);
                assertEquals(i, r.offset());
                if (i != RECORD_COUNT) {
                    WriterTestSupport.assertFixtureRecord(i, r.record());
                }
            }
            assertFalse(r.next());
        }
    }

    private static Map<String, byte[]> files(Path root) throws IOException {
        Map<String, byte[]> out = new TreeMap<>();
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path p : (Iterable<Path>) paths::iterator) {
                if (Files.isRegularFile(p)) {
                    out.put(root.relativize(p).toString().replace('\\', '/'), Files.readAllBytes(p));
                }
            }
        }
        return out;
    }

    static void copyTree(Path src, Path dst) throws IOException {
        try (Stream<Path> paths = Files.walk(src)) {
            for (Path p : (Iterable<Path>) paths::iterator) {
                Path target = dst.resolve(src.relativize(p).toString());
                if (Files.isDirectory(p)) {
                    Files.createDirectories(target);
                } else {
                    Files.createDirectories(target.getParent());
                    Files.copy(p, target);
                }
            }
        }
    }

    private static void deleteTree(Path root) throws IOException {
        if (!Files.exists(root)) {
            return;
        }
        try (Stream<Path> paths = Files.walk(root)) {
            for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
                Files.delete(p);
            }
        }
    }
}
