package dev.clipsplatform.schema;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 펼치기 검사 E1~E8 (spec/journal/expand.md §2.3, 작업 A11). 실제 bridgePort 매핑을 하나씩 깨뜨려
 * 생성기가 그 규칙 번호로 실패하는지 본다.
 */
class ExpandRulesTest {

    private final Registry registry = TestSchema.registry();
    private final Registry.ResolvedModule bridge = registry.resolvedModule("bridgePort");
    private final ModuleMapping mapping = bridge.mapping();

    private void check(ModuleMapping m) {
        ExpandRules.check(bridge.moduleKey(), m, registry.model(), registry.model().category(bridge.category()),
                bridge.sourceModule(), registry.expandLimits());
    }

    private void assertRule(String rule, ModuleMapping broken) {
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> check(broken));
        assertTrue(e.getMessage().contains(rule), "규칙 " + rule + "이 아니다: " + e.getMessage());
    }

    private ModuleMapping withExpand(ModuleMapping.Expand expand) {
        return new ModuleMapping(mapping.moduleKey(), mapping.moduleLabel(), mapping.parserId(), mapping.category(),
                mapping.common(), mapping.categoryFields(), mapping.ocsf(), expand);
    }

    private ModuleMapping withRows(UnaryOperator<List<ModuleMapping.Row>> edit) {
        ModuleMapping.Expand e = mapping.expand();
        return withExpand(new ModuleMapping.Expand(e.dimensions(), e.values(), edit.apply(new ArrayList<>(e.rows()))));
    }

    private static ModuleMapping.Row row(ModuleMapping.Row base, String dim, ModuleMapping.SetValue value) {
        Map<String, ModuleMapping.SetValue> set = new LinkedHashMap<>(base.set());
        set.put(dim, value);
        return new ModuleMapping.Row(set, base.from());
    }

    private static ModuleMapping.Row from(ModuleMapping.Row base, String value, String column) {
        Map<String, String> from = new LinkedHashMap<>(base.from());
        from.put(value, column);
        return new ModuleMapping.Row(base.set(), from);
    }

    @Test
    @DisplayName("커밋된 매핑은 모두 통과한다")
    void committedMappingsPass() {
        for (Registry.ResolvedModule module : registry.resolvedModules()) {
            assertDoesNotThrow(() -> ExpandRules.check(module.moduleKey(), module.mapping(), registry.model(),
                    registry.model().category(module.category()), module.sourceModule(), registry.expandLimits()),
                    module.moduleKey());
        }
    }

    @Test
    @DisplayName("E1: 없는 필드, 다른 카테고리 필드, 헤더 칸, category")
    void e1() {
        ModuleMapping.Expand e = mapping.expand();
        for (String bad : List.of("no_such_field", "signature", "event_time", "category")) {
            List<String> dims = new ArrayList<>(e.dimensions());
            dims.set(0, bad);
            assertRule("E1", withExpand(new ModuleMapping.Expand(dims, e.values(), e.rows())));
        }
    }

    @Test
    @DisplayName("E2: 차원을 category_fields도 채운다 / 같은 이름 두 번")
    void e2() {
        ModuleMapping.Expand e = mapping.expand();
        List<String> dims = new ArrayList<>(e.dimensions());
        dims.set(0, "interface_name");
        assertRule("E2", withExpand(new ModuleMapping.Expand(dims, e.values(), e.rows())));
        assertRule("E2", withExpand(new ModuleMapping.Expand(e.dimensions(), List.of("bytes", "bytes"), e.rows())));
    }

    @Test
    @DisplayName("E3: 값 필드가 수 타입이 아니다")
    void e3() {
        ModuleMapping.Expand e = mapping.expand();
        assertRule("E3", withExpand(new ModuleMapping.Expand(e.dimensions(), List.of("bytes", "stat_zone"), e.rows())));
    }

    @Test
    @DisplayName("E4: set 키 빠짐, 닫힌 목록 밖, 정수 자리에 문자열, int32 범위 밖")
    void e4() {
        assertRule("E4", withRows(rows -> {
            Map<String, ModuleMapping.SetValue> set = new LinkedHashMap<>(rows.get(0).set());
            set.remove("proto");
            rows.set(0, new ModuleMapping.Row(set, rows.get(0).from()));
            return rows;
        }));
        assertRule("E4", withRows(rows -> {
            rows.set(0, row(rows.get(0), "stat_direction",
                    new ModuleMapping.SetValue(ModuleMapping.SetValue.Kind.STRING, "sideways")));
            return rows;
        }));
        assertRule("E4", withRows(rows -> {
            rows.set(0, row(rows.get(0), "proto", new ModuleMapping.SetValue(ModuleMapping.SetValue.Kind.STRING, "6")));
            return rows;
        }));
        assertRule("E4", withRows(rows -> {
            rows.set(0, row(rows.get(0), "proto",
                    new ModuleMapping.SetValue(ModuleMapping.SetValue.Kind.INTEGER, "4294967296")));
            return rows;
        }));
    }

    @Test
    @DisplayName("E5: 원천에 없는 칸(icmpv6 오타), 두 줄이 같은 칸, common이 읽는 칸")
    void e5() {
        assertRule("E5", withRows(rows -> {
            int last = rows.size() - 2; // out_drop_icmpv6 줄
            rows.set(last, from(rows.get(last), "pkts", "out_drop_icmpv6_pkts"));
            return rows;
        }));
        assertRule("E5", withRows(rows -> {
            rows.set(1, from(rows.get(1), "bytes", rows.get(0).from().get("bytes")));
            return rows;
        }));
        assertRule("E5", withRows(rows -> {
            rows.set(0, from(rows.get(0), "bytes", "zone_name"));
            return rows;
        }));
    }

    @Test
    @DisplayName("E6: 같은 set 조합 두 줄")
    void e6() {
        assertRule("E6", withRows(rows -> {
            rows.set(1, new ModuleMapping.Row(rows.get(0).set(), rows.get(1).from()));
            return rows;
        }));
    }

    @Test
    @DisplayName("E7: rows 0개·65개, 차원 5개")
    void e7() {
        assertRule("E7", withRows(rows -> List.of()));
        assertRule("E7", withRows(rows -> {
            List<ModuleMapping.Row> many = new ArrayList<>();
            for (int i = 0; i < 65; i++) {
                many.add(rows.get(i % rows.size()));
            }
            return many;
        }));
        ModuleMapping.Expand e = mapping.expand();
        assertRule("E7", withExpand(new ModuleMapping.Expand(
                List.of("stat_direction", "outcome", "proto", "stat_zone", "interface_name"), e.values(), e.rows())));
    }

    @Test
    @DisplayName("E8: metrics 모듈이 summary를 채우지 않는다(펼치기가 없어도)")
    void e8() {
        List<ModuleMapping.Entry> categoryFields = mapping.categoryFields().stream()
                .filter(f -> !f.target().equals("summary")).toList();
        ModuleMapping noSummary = new ModuleMapping(mapping.moduleKey(), mapping.moduleLabel(), mapping.parserId(),
                mapping.category(), mapping.common(), categoryFields, mapping.ocsf(), mapping.expand());
        assertRule("E8", noSummary);
        ModuleMapping noSummaryNoExpand = new ModuleMapping(mapping.moduleKey(), mapping.moduleLabel(),
                mapping.parserId(), mapping.category(), mapping.common(), categoryFields, mapping.ocsf(), null);
        assertRule("E8", noSummaryNoExpand);
    }
}
