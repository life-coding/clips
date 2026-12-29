package dev.clipsplatform.data.ingestconfig;

// 겹침 검사 표 (docs/spec/ingest-config.md v3 §4.12 R5 (a)~(f), IC-R31·IC-D35).
//
// 사례는 D9 완료 기준(혼재 목록 TestSelectorMixedList, 새 장비 종류 셋, ATP 묶음 하나)과 D9 TestSelectorRejects(mapcompile/selector_test.go:
// (a) 둘·(b)·(c) 둘·(d)·(e)·(f) 목록 33·형식 칸 9·R4·사슬)를 모두 담았다 —
// server가 받은 저장을 ingest가 스냅샷 검증에서 거절하지 않게, 두 쪽 표를 하나를 바꾸면 다른 하나도 바꾼다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.ingestconfig.mapping.MappingDocument;
import dev.clipsplatform.device.registry.SelectionIssue;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

class SelectionRulesTest {

    private static final ContentPack CONTENT = ContentPack.load();

    private static final MappingDocument.ShapeCondition LEEF = new MappingDocument.ShapeCondition("LEEF:", 512);
    private static final MappingDocument.ShapeCondition CEF = new MappingDocument.ShapeCondition("CEF:", 512);

    /** 고르기 키 하나. */
    private static Optional<MappingDocument.Selection> key(String formatOf, List<MappingDocument.ShapeCondition> when,
            String kindField, String kindValue) {
        return Optional.of(new MappingDocument.Selection(Optional.ofNullable(formatOf), when,
                Optional.ofNullable(kindField), Optional.ofNullable(kindValue)));
    }

    /** 사례: 이름, 목록, 사용자 유형 키, 기대(빈 글자 = 통과, 아니면 규칙 글자). */
    static Stream<Arguments> cases() {
        return Stream.of(
                // --- 통과 -----------------------------------------------------------------------------------
                Arguments.of("NGFW 기본 제공 묶음 하나(지금과 같다)", List.of("xtg-syslog-csv-v1"), Map.of(), ""),
                Arguments.of("ATP 묶음 하나(형식 칸 둘 — LEEF 조건 + 조건 없는 CSV)", List.of("mds-csv-v3"), Map.of(), ""),
                Arguments.of("혼재: xtg + A(format_of xtg, 9999) + B(LEEF within 512) — D9 TestSelectorMixedList",
                        List.of("xtg-syslog-csv-v1", "A", "B"),
                        Map.of("A", key("xtg-syslog-csv-v1", List.of(), null, "9999"), "B", key(null, List.of(LEEF), null, null)),
                        ""),
                Arguments.of("새 장비: 첫 유형이 형식·종류 칸, 둘은 format_of",
                        List.of("P", "Q", "R"),
                        Map.of("P", key(null, List.of(), "column:3", "login"), "Q", key("P", List.of(), null, "logout"),
                                "R", key("P", List.of(), null, null)),
                        ""),
                Arguments.of("받는 쪽 하나(종류 칸 없는 사용자 유형)", List.of("C"), Map.of("C", Optional.empty()), ""),
                // --- 거절 -----------------------------------------------------------------------------------
                Arguments.of("(a) 조건 없는 형식 칸 둘 — xtg + 조건 없는 사용자 유형",
                        List.of("xtg-syslog-csv-v1", "C"), Map.of("C", Optional.empty()), "a"),
                Arguments.of("(a) 조건 없는 형식 칸 둘 — 기본 제공 묶음 둘(NGFW + DDOS)",
                        List.of("xtg-syslog-csv-v1", "dpx-csv-v3"), Map.of(), "a"),
                Arguments.of("(b) 줄 모양 조건이 똑같은 형식 칸 둘", List.of("B", "B2"),
                        Map.of("B", key(null, List.of(LEEF), null, null), "B2", key(null, List.of(LEEF), null, null)), "b"),
                Arguments.of("(b) ATP 묶음의 LEEF 칸과 같은 조건", List.of("mds-csv-v3", "B"),
                        Map.of("B", key(null, List.of(LEEF), null, null)), "b"),
                Arguments.of("(c) 한 형식 칸에서 같은 종류 칸 값을 두 유형이", List.of("xtg-syslog-csv-v1", "A", "A2"),
                        Map.of("A", key("xtg-syslog-csv-v1", List.of(), null, "9999"),
                                "A2", key("xtg-syslog-csv-v1", List.of(), null, "9999")), "c"),
                Arguments.of("(c) 기본 제공 종류와 같은 값(IC-D35 — 덮어쓰지 않는다)", List.of("xtg-syslog-csv-v1", "A"),
                        Map.of("A", key("xtg-syslog-csv-v1", List.of(), null, "2101")), "c"),
                Arguments.of("R4 종류 칸이 없는(const) 주인에 종류 값 — D9 RuleNoKindColumn", List.of("mds-csv-v3", "A"),
                        Map.of("A", key("mds-csv-v3", List.of(), null, "7777")), "4"),
                Arguments.of("(d) 한 형식 칸에 받는 쪽 둘", List.of("xtg-syslog-csv-v1", "R1", "R2"),
                        Map.of("R1", key("xtg-syslog-csv-v1", List.of(), null, null),
                                "R2", key("xtg-syslog-csv-v1", List.of(), null, null)), "d"),
                Arguments.of("(d) const 주인(그 칸을 모두 받는다)에 받는 쪽", List.of("mds-csv-v3", "R1"),
                        Map.of("R1", key("mds-csv-v3", List.of(), null, null)), "d"),
                Arguments.of("(e) format_of 주인이 목록에 없다", List.of("A"),
                        Map.of("A", key("xtg-syslog-csv-v1", List.of(), null, "9999")), "e"),
                Arguments.of("(e) 다른 형식 칸은 있고 그 주인만 없다 — D9 [leef-a, k9999]", List.of("B", "A"),
                        Map.of("B", key(null, List.of(LEEF), null, null), "A", key("xtg-syslog-csv-v1", List.of(), null, "9999")),
                        "e"),
                Arguments.of("(e) format_of가 주인이 아닌 유형을 가리킨다", List.of("P", "Q", "S"),
                        Map.of("P", key(null, List.of(), "column:3", "login"), "Q", key("P", List.of(), null, "logout"),
                                "S", key("Q", List.of(), null, "x")), "e"),
                Arguments.of("(f) 형식 칸 9개", nine(), nineKeys(), "f"),
                Arguments.of("(f) 유효 목록 33개", thirtyThree(), thirtyThreeKeys(), "f"));
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void rules(String name, List<String> ids, Map<String, Optional<MappingDocument.Selection>> users, String expected) {
        List<SelectionIssue> issues = SelectionRules.check(ids, CONTENT, new LinkedHashMap<>(users));
        if (expected.isEmpty()) {
            assertEquals(List.of(), issues, name);
            return;
        }
        char rule = expected.charAt(0);
        assertTrue(issues.stream().anyMatch(issue -> issue.rule() == rule), name + " → " + issues);
        SelectionIssue.Kind kind = rule == 'f' ? SelectionIssue.Kind.LIMIT : SelectionIssue.Kind.OVERLAP;
        assertTrue(issues.stream().filter(issue -> issue.rule() == rule).allMatch(issue -> issue.kind() == kind), name);
    }

    /** 이유 글자에 든 값(장비가 보낸 줄에서 왔을 수 있다)의 제어 문자는 지운다. */
    @org.junit.jupiter.api.Test
    void reasonDoesNotCarryControlCharacters() {
        List<SelectionIssue> issues = SelectionRules.check(List.of("xtg-syslog-csv-v1", "A", "A2"), CONTENT,
                Map.of("A", key("xtg-syslog-csv-v1", List.of(), null, "9\n99"),
                        "A2", key("xtg-syslog-csv-v1", List.of(), null, "9\n99")));
        assertEquals(1, issues.size());
        assertTrue(!issues.get(0).reason().contains("\n") && issues.get(0).reason().contains("9?99"), issues.toString());
    }

    /** 조건이 서로 다른 사용자 형식 칸 9개(조건 없는 칸이 없다). */
    private static List<String> nine() {
        List<String> ids = new ArrayList<>();
        for (int i = 0; i < 9; i++) {
            ids.add("F" + i);
        }
        return ids;
    }

    private static Map<String, Optional<MappingDocument.Selection>> nineKeys() {
        Map<String, Optional<MappingDocument.Selection>> keys = new LinkedHashMap<>();
        for (String id : nine()) {
            keys.put(id, key(null, List.of(new MappingDocument.ShapeCondition("<" + id + ">", 0)), null, null));
        }
        return keys;
    }

    /** 기본 제공 xtg + 같은 형식에 종류 하나씩 32개 = 33개(형식 칸은 하나라 (f)는 목록 길이만). */
    private static List<String> thirtyThree() {
        List<String> ids = new ArrayList<>(List.of("xtg-syslog-csv-v1"));
        for (int i = 0; i < 32; i++) {
            ids.add("K" + i);
        }
        return ids;
    }

    private static Map<String, Optional<MappingDocument.Selection>> thirtyThreeKeys() {
        Map<String, Optional<MappingDocument.Selection>> keys = new LinkedHashMap<>();
        for (int i = 0; i < 32; i++) {
            keys.put("K" + i, key("xtg-syslog-csv-v1", List.of(), null, "9" + (100 + i)));
        }
        keys.put("unused", key(null, List.of(CEF), null, null));
        return keys;
    }
}
