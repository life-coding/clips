package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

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
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 골든 테스트 (A1 산출물 §5): PoC 모듈의 샘플 원문 → 파싱 결과 → 공통 모델 매핑 결과를
 * 커밋된 기대값과 비교한다. 펼치기가 있는 모듈은 펼친 레코드 N개({@code expanded.json}, 작업 A11)도 비교한다.
 *
 * <p>샘플은 원천 {@code log-schema.json}의 {@code example} 값에서 만든다. 실제 고객 로그를
 * 쓰지 않는다 (AGENTS.md §6, docs/coding-rules.md §3.5).
 *
 * <p>기대값을 다시 만들려면 {@code ./gradlew :schema:generator:test -Dclips.writeGolden=true}로
 * 돌리고, **사람이 diff를 읽은 뒤** 커밋한다. 자동으로 덮어쓰게 두면 골든 테스트의 뜻이 없어진다.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class GoldenTest {

    /**
     * 원천 log-schema.json에 시각 칸이 없는 모듈(D6: MDS vm_callback — LEEF 속성에 시각이 없다). event_time은 ingest가 수신 시각으로 채우므로
     * 골든의 event_time_us는 0이다. 새 모듈을 여기 더하려면 원천에 정말 시각 칸이 없는지 확인한다.
     */
    private static final java.util.Set<String> NO_TIME_COLUMN = java.util.Set.of("vmCallback");

    private final Registry registry = TestSchema.registry();
    private final SampleBuilder samples = new SampleBuilder(registry);
    private final ReferenceParser parser = new ReferenceParser(registry);
    private final ReferenceMapper mapper = new ReferenceMapper(registry);

    /** 펼친 레코드 기대값 파일 이름 (작업 A11). 펼치기 엔진(D5)이 대조한다. */
    static final String EXPANDED = "expanded.json";

    @Test
    @DisplayName("펼치기 골든: 예시값 한 줄이 모듈마다 정한 수의 레코드로 펼쳐지고, 머리만 원문·장비 고유 필드를 가진다")
    void expandedGoldenShape() {
        Map<String, Integer> expectedCounts = Map.ofEntries(
                Map.entry("bridgePort", 30), Map.entry("physicalPort", 2), Map.entry("stat_interface", 8),
                Map.entry("stat_allow_deny_traffic", 2), Map.entry("Aips_Interface", 5), Map.entry("Aips_Securityzone", 4),
                // A18: HA 링크 2 × 결과 2, DDoS 방어 기능 상태(결과 × 원천에 있는 프로토콜)
                Map.entry("stat_ha_traffic", 4), Map.entry("GeoIP_Filter_Status", 10),
                Map.entry("Anti-Spoofing_Protection_DNS_Status", 4), Map.entry("Anti-Spoofing_Protection_DNS_NXDomain_Status", 4),
                Map.entry("Anti-Spoofing_Protection_UDP_Status", 2), Map.entry("TCP_Session_Limit", 2),
                Map.entry("Threshold-based_Protection_DDoS_Status", 5), Map.entry("Threshold-based_Protection_DoS_Status", 10),
                Map.entry("Threshold-based_Protection_Anomaly_Status", 10), Map.entry("Threshold-based_Protection_Scan_Status", 10),
                Map.entry("Signature-based_Protection_Status", 5), Map.entry("Threshold-based_Protection_DrDoS_Status", 10));
        Map<String, Integer> actual = new java.util.TreeMap<>();
        for (String moduleKey : registry.pocModules()) {
            if (registry.resolvedModule(moduleKey).mapping().expand() == null) {
                continue;
            }
            String line = samples.buildLine(moduleKey);
            var json = mapper.expand(parser.parse(line.getBytes(StandardCharsets.UTF_8),
                    registry.resolvedModule(moduleKey).parser()));
            var records = json.path("records");
            actual.put(moduleKey, records.size());
            for (int k = 0; k < records.size(); k++) {
                var record = records.get(k);
                assertEquals(k, record.path("journal_header").path("expand_index").asInt(), moduleKey);
                assertEquals(records.size(), record.path("journal_header").path("expand_count").asInt(), moduleKey);
                assertEquals(k == 0, record.path("has_raw").asBoolean(), moduleKey + " 원문은 머리만");
                boolean device = false;
                for (var field : record.path("fields")) {
                    device |= field.path("layer").asText().startsWith("device");
                }
                assertEquals(k == 0, device, moduleKey + "[" + k + "] 장비 고유 필드는 머리만");
                assertTrue(hasField(record, "summary"), moduleKey + "[" + k + "] summary(E8)");
                // 값 칸은 모듈이 정한다(expand.values) — Anti-Spoofing 상태 로그는 패킷 수만 준다(A18).
                for (String value : registry.resolvedModule(moduleKey).mapping().expand().values()) {
                    assertTrue(hasField(record, value), moduleKey + "[" + k + "] 값 " + value);
                }
            }
        }
        assertEquals(new java.util.TreeMap<>(expectedCounts), actual);
    }

    private static boolean hasField(com.fasterxml.jackson.databind.JsonNode record, String name) {
        for (var field : record.path("fields")) {
            if (field.path("name").asText().equals(name)) {
                return true;
            }
        }
        return false;
    }

    @Test
    @DisplayName("PoC 47개 모듈 전부에 골든 입력과 기대값이 있고 일치한다(펼치기 모듈은 expanded.json만)")
    void goldenMatchesForEveryPocModule() {
        boolean write = Boolean.getBoolean("clips.writeGolden");
        List<String> failures = new ArrayList<>();
        assertEquals(47, registry.pocModules().size(),
                "PoC 모듈 수가 47개에서 바뀌었다(A8에서 TG 3개를 지웠고, A11에서 카운터·상태 10개, A18에서 위협 정보·건강·정책·방어 기능 22개, A23에서 VPN·관리자 감사 6개·ATP 탐지 1개, D6에서 ATP 콜백 1개를 더했다)");

        for (String moduleKey : registry.pocModules()) {
            Path moduleDir = TestSchema.schemaDir().resolve("golden").resolve(moduleKey);
            Path inputFile = moduleDir.resolve("input.txt");
            Path expectedFile = moduleDir.resolve("expected.json");
            Path expandedFile = moduleDir.resolve(EXPANDED);

            String line = samples.buildLine(moduleKey);
            ReferenceParser.Outcome outcome = parser.parse(line.getBytes(StandardCharsets.UTF_8),
                    registry.resolvedModule(moduleKey).parser());
            assertFalse(outcome.isRejected(),
                    "샘플이 거절됐다: " + moduleKey + " 이유=" + outcome.rejectReason());
            assertEquals(moduleKey, outcome.module().moduleKey(),
                    "모듈 칸으로 고른 모듈이 다르다: " + moduleKey);
            String expectedJson = Content.toJsonText(mapper.map(outcome));
            boolean expands = registry.resolvedModule(moduleKey).mapping().expand() != null;
            String expandedJson = expands ? Content.toJsonText(mapper.expand(outcome)) : null;

            // 펼치기 모듈의 기대값은 expanded.json 하나다. 펼치기 칸이 매핑된 칸(Column.Mapped)이 된 뒤로(D5) 펼치지 않은
            // 결과(expected.json)는 값이 빠진 레코드라 어느 엔진의 목표도 아니다 — 남겨 두면 그것에 맞추는 엔진이 생긴다.
            if (write) {
                Content.writeText(inputFile, line + "\n");
                if (expands) {
                    Content.writeText(expandedFile, expandedJson);
                    delete(expectedFile);
                } else {
                    Content.writeText(expectedFile, expectedJson);
                }
                continue;
            }
            assertTrue(Files.exists(inputFile), "골든 입력이 없다: " + inputFile);
            if (!expands) {
                if (Files.exists(expandedFile)) {
                    failures.add(moduleKey + ": 펼치기가 없는 모듈에 " + EXPANDED + "가 있다");
                }
                if (!Files.exists(expectedFile)) {
                    failures.add(moduleKey + ": 골든 기대값이 없다 (" + expectedFile + ")");
                } else if (!read(expectedFile).equals(expectedJson)) {
                    failures.add(moduleKey + ": 기대값이 다르다 (" + expectedFile + ")");
                }
            } else {
                if (Files.exists(expectedFile)) {
                    failures.add(moduleKey + ": 펼치기 모듈에 expected.json이 있다 — 기대값은 " + EXPANDED + "뿐이다");
                }
                if (!Files.exists(expandedFile)) {
                    failures.add(moduleKey + ": 펼치기 골든이 없다 (" + expandedFile + ")");
                } else if (!read(expandedFile).equals(expandedJson)) {
                    failures.add(moduleKey + ": 펼치기 기대값이 다르다 (" + expandedFile + ")");
                }
            }

            String committedInput = read(inputFile);
            if (!committedInput.equals(line + "\n")) {
                failures.add(moduleKey + ": 입력이 원천 example과 다르다 (" + inputFile + ")");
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
        assertTrue(registry.pocModules().containsAll(NO_TIME_COLUMN), "시각 칸 없는 모듈 목록이 PoC 모듈이 아니다");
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
            // 원천에 시각 칸이 아예 없는 모듈은 event_time을 줄에서 정할 수 없다 — ingest가 수신 시각으로 채운다(parse 규칙).
            if (!NO_TIME_COLUMN.contains(moduleKey)) {
                assertTrue(json.path("journal_header").path("event_time_us").asLong() > 0,
                        moduleKey + ": event_time이 비었다");
            }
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

    private static void delete(Path file) {
        try {
            Files.deleteIfExists(file);
        } catch (IOException e) {
            throw new UncheckedIOException("골든 파일 지우기 실패: " + file, e);
        }
    }

    private static String read(Path file) {
        try {
            return Files.readString(file);
        } catch (IOException e) {
            throw new UncheckedIOException("골든 파일 읽기 실패: " + file, e);
        }
    }
}
