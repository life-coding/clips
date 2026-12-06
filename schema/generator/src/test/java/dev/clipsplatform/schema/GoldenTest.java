package dev.clipsplatform.schema;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 골든 테스트 (A1 산출물 §5): PoC 7개 모듈의 샘플 원문 → 파싱 결과 → 공통 모델 매핑 결과를
 * 커밋된 기대값과 비교한다.
 *
 * <p>샘플은 원천 {@code log-schema.json}의 {@code example} 값에서 만든다. 실제 고객 로그를
 * 쓰지 않는다 (AGENTS.md §6, docs/coding-rules.md §3.5).
 *
 * <p>기대값을 다시 만들려면 {@code ./gradlew :schema:generator:test -Dclips.writeGolden=true}로
 * 돌리고, **사람이 diff를 읽은 뒤** 커밋한다. 자동으로 덮어쓰게 두면 골든 테스트의 뜻이 없어진다.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GoldenTest {

    private final Registry registry = TestSchema.registry();
    private final SampleBuilder samples = new SampleBuilder(registry);
    private final ReferenceParser parser = new ReferenceParser(registry);
    private final ReferenceMapper mapper = new ReferenceMapper(registry);

    @Test
    @DisplayName("PoC 7개 모듈 전부에 골든 입력과 기대값이 있고 일치한다")
    void goldenMatchesForEveryPocModule() {
        boolean write = Boolean.getBoolean("clips.writeGolden");
        List<String> failures = new ArrayList<>();
        assertEquals(7, registry.pocModules().size(), "PoC 모듈 수가 7개에서 바뀌었다(A8에서 TG 3개를 지웠다)");

        for (String moduleKey : registry.pocModules()) {
            Path moduleDir = TestSchema.schemaDir().resolve("golden").resolve(moduleKey);
            Path inputFile = moduleDir.resolve("input.txt");
            Path expectedFile = moduleDir.resolve("expected.json");

            String line = samples.buildLine(moduleKey);
            ReferenceParser.Outcome outcome = parser.parse(line.getBytes(StandardCharsets.UTF_8),
                    registry.resolvedModule(moduleKey).parser());
            assertFalse(outcome.isRejected(),
                    "샘플이 거절됐다: " + moduleKey + " 이유=" + outcome.rejectReason());
            assertEquals(moduleKey, outcome.module().moduleKey(),
                    "모듈 칸으로 고른 모듈이 다르다: " + moduleKey);
            String expectedJson = Content.toJsonText(mapper.map(outcome));

            if (write) {
                Content.writeText(inputFile, line + "\n");
                Content.writeText(expectedFile, expectedJson);
                continue;
            }
            assertTrue(Files.exists(inputFile), "골든 입력이 없다: " + inputFile);
            assertTrue(Files.exists(expectedFile), "골든 기대값이 없다: " + expectedFile);

            String committedInput = read(inputFile);
            if (!committedInput.equals(line + "\n")) {
                failures.add(moduleKey + ": 입력이 원천 example과 다르다 (" + inputFile + ")");
            }
            String committedExpected = read(expectedFile);
            if (!committedExpected.equals(expectedJson)) {
                failures.add(moduleKey + ": 기대값이 다르다 (" + expectedFile + ")");
            }
        }

        if (write) {
            throw new IllegalStateException("골든 파일을 다시 썼다. diff를 확인하고 "
                    + "-Dclips.writeGolden 없이 다시 돌린다");
        }
        assertTrue(failures.isEmpty(), "골든이 맞지 않는다: " + failures);
    }

    @Test
    @DisplayName("골든 기대값에 공통 필드와 카테고리 필드가 실제로 담긴다")
    void goldenCoversAllThreeLayers() {
        for (String moduleKey : registry.pocModules()) {
            String line = samples.buildLine(moduleKey);
            ReferenceParser.Outcome outcome =
                    parser.parse(line.getBytes(StandardCharsets.UTF_8), registry.resolvedModule(moduleKey).parser());
            var json = mapper.map(outcome);
            long common = countLayer(json, "common");
            long device = countLayer(json, "device");
            // Attack_Start·Attack_End는 14칸짜리 상태 로그라서 공통 필드가 category 하나뿐일 수 있다.
            assertTrue(common >= 1, moduleKey + ": 공통 필드가 하나도 안 담겼다");
            assertTrue(device >= 1, moduleKey + ": 장비 고유 필드가 하나도 없다. 3계층이 성립하지 않는다");
            assertTrue(json.path("journal_header").path("event_time_us").asLong() > 0,
                    moduleKey + ": event_time이 비었다");
            assertEquals(registry.resolvedModule(moduleKey).moduleId(),
                    json.path("journal_header").path("module_id").asInt(), moduleKey + ": module_id가 다르다");
        }
    }

    private static long countLayer(com.fasterxml.jackson.databind.JsonNode json, String layerPrefix) {
        long count = 0;
        for (var field : json.path("fields")) {
            if (field.path("layer").asText().startsWith(layerPrefix)) {
                count++;
            }
        }
        return count;
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException("골든 파일 읽기 실패: " + file, e);
        }
    }
}
