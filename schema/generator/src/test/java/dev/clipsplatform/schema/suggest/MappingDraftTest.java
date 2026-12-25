package dev.clipsplatform.schema.suggest;

import dev.clipsplatform.data.schema.suggest.MappingSuggester;
import dev.clipsplatform.data.schema.suggest.ModuleInput;
import dev.clipsplatform.data.schema.suggest.SuggestionKnowledge;

import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 일괄 도구 전체를 실제 콘텐츠로 돌린다 (작업 A7 완료 기준: 결정성, 전체 보고서, PoC 일치율).
 */
class MappingDraftTest {

    private static final Path SCHEMA_DIR = Path.of(System.getProperty("clips.schemaDir"));

    /**
     * PoC 처음 10개 모듈 일치율의 하한. 지금 95.9%다(REPORT.md §2). 규칙을 고치다 크게 떨어지면 여기서 알린다.
     * 정확한 값을 박지 않는 이유: 확정 매핑이 늘거나 다듬어지면 값이 조금씩 움직이는 것이 정상이다.
     */
    private static final int MIN_POC_AGREE_PERMILLE = 900;

    @Test
    void 두_번_만들면_바이트_단위로_같다() {
        SortedMap<String, String> first = MappingDraftMain.render(SCHEMA_DIR);
        SortedMap<String, String> second = MappingDraftMain.render(SCHEMA_DIR);
        assertEquals(first.keySet(), second.keySet());
        for (Map.Entry<String, String> file : first.entrySet()) {
            assertEquals(file.getValue(), second.get(file.getKey()), file.getKey());
            assertTrue(file.getValue().indexOf('\r') < 0, "줄바꿈은 \\n만 쓴다: " + file.getKey());
        }
    }

    @Test
    void 원천의_모든_모듈에_초안을_만들고_보고서를_낸다() {
        List<ModuleInput> modules = SourceInputs.load(SCHEMA_DIR);
        SortedMap<String, String> files = MappingDraftMain.render(SCHEMA_DIR);
        assertEquals(modules.size() + 1, files.size(), "모듈마다 초안 하나 + REPORT.md");
        for (ModuleInput module : modules) {
            assertTrue(files.containsKey(module.key() + ".json"), module.key());
        }
        String report = files.get(MappingDraftMain.REPORT_FILE);
        for (String section : List.of("## 1. 요약", "## 2. 정답 대조", "## 3. 모듈별 매핑률", "## 4. 승격 후보",
                "## 5. 타입이 어긋나는 후보", "## 6. unmapped 목록")) {
            assertTrue(report.contains(section), section);
        }
    }

    @Test
    void PoC_10개_모듈의_일치율이_하한을_넘는다() {
        MappingSuggester suggester = new MappingSuggester(SuggestionKnowledge.load(SCHEMA_DIR));
        Map<String, ConfirmedMapping> confirmed = ConfirmedMapping.loadAll(SCHEMA_DIR.resolve("model/mappings"));
        List<String> pocTen = List.of("traffic_allow", "traffic_deny", "security_ips", "dpxIps", "Attack_Start",
                "Attack_End", "Aips_Event", "bridgePort", "physicalPort", "dpxStatus");
        Accuracy total = Accuracy.ZERO;
        for (ModuleInput module : SourceInputs.load(SCHEMA_DIR)) {
            Optional<ConfirmedMapping> truth = Optional.ofNullable(confirmed.get(module.key()));
            if (pocTen.contains(module.key()) && truth.isPresent()) {
                total = total.plus(Accuracy.of(suggester.suggest(module), truth.get()));
            }
        }
        assertEquals(10, total.modules(), "PoC 10개 모두 확정 매핑이 있다");
        assertTrue(total.agree() * 1000L >= (long) MIN_POC_AGREE_PERMILLE * total.columns(),
                "PoC 일치율 " + Accuracy.percent(total.agree(), total.columns()));
        assertEquals(10, total.categoryMatch());
        assertEquals(10, total.classMatch());
    }

    @Test
    void 백분율은_정수_연산으로_반올림한다() {
        assertEquals("95.9%", Accuracy.percent(518, 540));
        assertEquals("-", Accuracy.percent(1, 0));
        assertEquals("100.0%", Accuracy.percent(3, 3));
    }
}
