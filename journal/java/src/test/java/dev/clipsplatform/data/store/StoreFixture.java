package dev.clipsplatform.data.store;

import dev.clipsplatform.data.journal.ConsumerOffset;
import dev.clipsplatform.data.journal.JournalNames;
import dev.clipsplatform.data.journal.ReaderConfig;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.stream.Stream;

/**
 * 런너 테스트의 공유 픽스처: Go writer가 만든 저널(journal/go/store/testdata/journal-v1)과 시나리오 표.
 *
 * <p>Go 쪽 fixture_test.go가 만들고 낡지 않았는지 지킨다. 여기서는 읽기만 한다.
 */
final class StoreFixture {

    /** 픽스처 레코드 수와 FLAG_SKIP_STORE offset. scenarios.json 머리값과 같다(ScenarioTest가 대조). */
    static final int RECORD_COUNT = 12;

    /** 픽스처의 고정 시각(2025-12-01T00:00:00Z, epoch 마이크로초). Go scenarioClockUS와 같다. */
    static final long CLOCK_US = 1764547200_000_000L;

    private StoreFixture() {}

    static Path scenarioDir() {
        String dir = System.getProperty("clips.storeScenarioDir");
        if (dir == null) {
            throw new IllegalStateException("clips.storeScenarioDir가 없다. Gradle로 돌린다 (journal/java/build.gradle.kts)");
        }
        return Path.of(dir);
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> scenarioTable() throws IOException {
        String json = Files.readString(scenarioDir().resolve("scenarios.json"), StandardCharsets.UTF_8);
        return (Map<String, Object>) MiniJson.parse(json);
    }

    /**
     * 픽스처 저널을 {@code target} 아래로 복사한다. 테스트가 offset 파일을 쓰므로 원본을 쓰지 않는다.
     * writer가 만드는 빈 {@code consumers/}는 git에 없으므로 만들어 둔다(운영에서는 writer가 먼저 만든다).
     */
    static Path copyJournal(Path target) throws IOException {
        Path source = scenarioDir().resolve("journal-v1");
        try (Stream<Path> paths = Files.walk(source)) {
            paths.forEach(path -> {
                Path dest = target.resolve(source.relativize(path).toString());
                try {
                    if (Files.isDirectory(path)) {
                        Files.createDirectories(dest);
                    } else {
                        Files.copy(path, dest);
                    }
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        }
        Files.createDirectories(consumersDir(target));
        return target;
    }

    static ReaderConfig readerConfig(Path root) {
        ReaderConfig base =
                ReaderConfig.of(
                        root.resolve("primary"), null, JournalNames.STREAM_RECEIVED, JournalNames.CONSUMER_STORE);
        // head polling을 짧게 둔다. 시나리오가 배치 대기(50ms) 안에 끝나게 한다.
        return new ReaderConfig(
                base.primaryRoot(),
                base.spillRoot(),
                base.stream(),
                base.consumer(),
                base.start(),
                Duration.ofMillis(5),
                base.maxRecordBytes());
    }

    /** offset 파일의 committed_next_offset. 파일이 없으면 0이다. */
    static long committedOnDisk(Path root) throws IOException {
        Path file = consumersDir(root).resolve(JournalNames.CONSUMER_STORE + ".offset");
        if (!Files.exists(file)) {
            return 0;
        }
        return ConsumerOffset.read(Files.readAllBytes(file)).committedNextOffset();
    }

    private static Path consumersDir(Path root) {
        return root.resolve("primary").resolve(JournalNames.STREAM_RECEIVED).resolve("consumers");
    }
}
