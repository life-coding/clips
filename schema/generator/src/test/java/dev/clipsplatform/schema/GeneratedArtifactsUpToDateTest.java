package dev.clipsplatform.schema;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 생성물을 커밋하기로 했으므로(schema/README.md '생성물을 커밋하는 이유'),
 * 커밋된 파일이 콘텐츠와 어긋나지 않는지 검사한다. 이 검사가 없으면 생성물이 조용히 낡는다.
 */
class GeneratedArtifactsUpToDateTest {

    @Test
    @DisplayName("커밋된 생성물이 콘텐츠에서 다시 만든 것과 같다")
    void committedArtifactsMatchContent() {
        Map<Path, String> generated = new Generator(Registry.load(TestSchema.schemaDir())).files();
        assertTrue(generated.size() >= 10, "생성물 수가 줄었다: " + generated.size());
        generated.forEach((file, expected) -> {
            assertTrue(Files.exists(file), "생성물이 커밋되지 않았다: " + file);
            assertEquals(expected, read(file),
                    "생성물이 콘텐츠와 다르다: " + file
                            + " — './gradlew :schema:generator:generate'로 다시 만들고 커밋한다");
        });
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException("생성물 읽기 실패: " + file, e);
        }
    }
}
