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
        // 생성 Java는 :schema:model 모듈의 소스 경로에 있어야 한다. 다른 곳에 쓰면 그 모듈이
        // 낡은 코드를 컴파일하면서도 이 검사는 통과해 버린다 (작업 A2).
        Path modelSources = TestSchema.schemaDir().resolve("gen/java/src/main/java");
        assertTrue(generated.keySet().stream().anyMatch(f -> f.startsWith(modelSources)
                        && f.toString().endsWith(".java")),
                "생성 Java가 :schema:model 경로에 없다: " + modelSources);
        generated.forEach((file, expected) -> {
            assertTrue(Files.exists(file), "생성물이 커밋되지 않았다: " + file);
            assertEquals(expected, read(file),
                    "생성물이 콘텐츠와 다르다: " + file
                            + " — './gradlew :schema:generator:generate'로 다시 만들고 커밋한다");
        });
    }

    @Test
    @DisplayName("생성기를 두 번 돌려도 생성물이 바이트 단위로 같다 (레지스트리도 새로 읽는다)")
    void generationIsDeterministic() {
        Map<Path, String> first = new Generator(Registry.load(TestSchema.schemaDir())).files();
        Map<Path, String> second = new Generator(Registry.load(TestSchema.schemaDir())).files();
        assertEquals(first.keySet().stream().toList(), second.keySet().stream().toList(), "생성물 목록·순서");
        first.forEach((file, body) -> assertEquals(body, second.get(file), "두 번째 실행에서 달라졌다: " + file));
        // 작업 A3의 생성물도 목록에 있다.
        for (String path : java.util.List.of(Generator.DISPLAY_DICTIONARIES, Generator.SEARCH_PRESETS)) {
            assertTrue(first.containsKey(TestSchema.schemaDir().resolve(path)), "생성물에 없다: " + path);
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException("생성물 읽기 실패: " + file, e);
        }
    }
}
