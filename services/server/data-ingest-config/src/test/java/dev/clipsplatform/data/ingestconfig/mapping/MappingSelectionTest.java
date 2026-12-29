package dev.clipsplatform.data.ingestconfig.mapping;

// 매핑 문서의 고르기 키 (S33 log-onboarding.yaml MappingDocument.selection·SelectionKey·ShapeCondition, ingest-config.md §4.12).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class MappingSelectionTest {

    private static String withSelection(String selection) {
        String kv = MappingFixtures.kv();
        return kv.replaceFirst("\"source\":", "\"selection\":" + selection + ",\n \"source\":");
    }

    @Test
    void readsFormatOfAndKindValue() {
        MappingDocument doc = MappingFixtures.read(withSelection(
                "{\"format_of\":\"xtg-syslog-csv-v1\",\"when\":null,\"kind_field\":null,\"kind_value\":\"9999\"}"));
        MappingDocument.Selection selection = doc.selection().orElseThrow();
        assertEquals(Optional.of("xtg-syslog-csv-v1"), selection.formatOf());
        assertEquals(Optional.of("9999"), selection.kindValue());
        assertEquals(List.of(), selection.when());
    }

    @Test
    void readsShapeConditions() {
        MappingDocument doc = MappingFixtures.read(withSelection(
                "{\"when\":[{\"starts_with\":\"<1\"},{\"contains\":\"LEEF:\",\"within\":512}],\"kind_field\":\"column:5\"}"));
        assertEquals(List.of(new MappingDocument.ShapeCondition("<1", 0), new MappingDocument.ShapeCondition("LEEF:", 512)),
                doc.selection().orElseThrow().when());
        assertEquals(Optional.of("column:5"), doc.selection().orElseThrow().kindField());
    }

    @Test
    void noSelectionMeansOwnFormatAndReceiver() {
        assertTrue(MappingFixtures.read(MappingFixtures.kv()).selection().isEmpty());
    }

    /** spec ShapeCondition: starts_with 하나, 또는 contains + within. 그 밖은 400. */
    @Test
    void rejectsBadShapes() {
        for (String bad : List.of("{\"when\":[{\"starts_with\":\"a\",\"contains\":\"b\",\"within\":4}]}",
                "{\"when\":[{\"within\":4}]}", "{\"when\":[{\"contains\":\"LEEF:\"}]}",
                "{\"when\":[{\"contains\":\"LEEF:\",\"within\":3}]}", "{\"when\":[{\"starts_with\":\"한\"}]}",
                "{\"kind_field\":\"const:x\"}", "{\"format_of\":\"../x\"}", "{\"unknown\":1}",
                "{\"when\":[{\"starts_with\":\"a\"},{\"starts_with\":\"b\"},{\"starts_with\":\"c\"},{\"starts_with\":\"d\"},{\"starts_with\":\"e\"}]}")) {
            assertThrows(MappingDocument.ShapeException.class,
                    () -> MappingDocument.read(Json.parse(withSelection(bad)), "/mapping"), bad);
        }
    }

    /** 자기 형식에 종류 값만 있고 종류 칸이 없으면 줄의 종류를 읽을 곳이 없다 — 적용을 막는 오류. */
    @Test
    void validatorNeedsKindFieldForOwnKindValue() {
        MappingValidator validator = new MappingValidator(MappingContent.load());
        List<MappingValidator.Issue> issues = validator.validate(MappingFixtures.read(withSelection("{\"kind_value\":\"x\"}")));
        assertTrue(issues.stream().anyMatch(i -> i.error() && i.pointer().equals("/selection/kind_value")), issues.toString());
        String csv7 = MappingFixtures.csv().replace("\"from\":[\"col_4\"]", "\"from\":[\"col_7\"]");
        String borrow = "{\"format_of\":\"xtg-syslog-csv-v1\",\"kind_value\":\"9999\"}";
        List<MappingValidator.Issue> ok = validator.validate(MappingFixtures.read(csv7.replaceFirst("\"source\":",
                "\"selection\":" + borrow + ", \"source\":")));
        assertTrue(ok.stream().noneMatch(i -> i.error() && (i.pointer().startsWith("/selection") || i.pointer().equals("/format"))),
                ok.toString());
        // 기본 제공 CSV 형식을 빌리면 칸 위치가 뜻이다: kv로 적거나 칸이 주인 규칙(6개)보다 적으면 적용 전에 막는다.
        assertTrue(validator.validate(MappingFixtures.read(withSelection(borrow))).stream()
                .anyMatch(i -> i.error() && i.pointer().equals("/format")));
        assertTrue(validator.validate(MappingFixtures.read(MappingFixtures.csv().replaceFirst("\"source\":",
                "\"selection\":" + borrow + ", \"source\":"))).stream()
                .anyMatch(i -> i.error() && i.pointer().equals("/selection/format_of")));
    }

    @Test
    void readSelectionIsLenient() throws Exception {
        assertTrue(MappingDocument.readSelection(Json.parse("{\"kind_field\":\"nope\"}")).isEmpty());
        assertEquals(Optional.of("v"), MappingDocument.readSelection(Json.parse("{\"kind_value\":\"v\"}")).orElseThrow()
                .kindValue());
    }
}
