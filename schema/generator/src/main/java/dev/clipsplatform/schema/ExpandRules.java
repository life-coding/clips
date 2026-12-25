package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.Model;
import dev.clipsplatform.data.schema.suggest.content.ModelField;
import dev.clipsplatform.data.schema.suggest.content.SourceSchema;
import dev.clipsplatform.data.schema.suggest.content.StandardType;

import com.fasterxml.jackson.databind.JsonNode;

import java.math.BigDecimal;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 펼치기({@code expand}) 블록의 생성기 검사 E1~E8 (spec/journal/expand.md §2.3, 작업 A11).
 *
 * <p>하나라도 어기면 {@link IllegalStateException}을 던진다 — 생성기에서 이것이 곧 빌드 실패다.
 * 엔진(ingest)이 실행 중에 만날 일을 생성 시점으로 당긴다: 칸 이름 오타 하나가 조용히 줄 하나를 빼면
 * 합계가 틀리고 아무도 모른다.
 *
 * <p>장비별 분기는 없다. 장비 지식은 매핑 파일의 칸 목록에만 있다 (ADR-0009).
 */
final class ExpandRules {

    /** 차원·값으로 쓸 수 없는 공통 필드. 모듈이 정하는 값이라 줄마다 달라지면 안 된다(E1). */
    private static final String CATEGORY_FIELD = "category";

    /** metrics 카테고리 이름. 이 카테고리의 레코드는 모두 summary를 가진다(E8, expand.md §3.4). */
    static final String METRICS_CATEGORY = "metrics";
    static final String SUMMARY_FIELD = "summary";

    /**
     * 펼치기 상한 (expand.md §5). 원천은 {@code model/transforms.json}의 {@code transforms.expand.limits}다.
     *
     * @param rows       줄 하나에서 나오는 레코드 수 상한 = rows 수 상한
     * @param dimensions 차원 수 상한
     * @param values     값 수 상한
     */
    record Limits(int rows, int dimensions, int values) {

        static Limits load(Path transformsFile) {
            JsonNode limits = Content.requireNode(
                    Content.requireNode(Content.requireNode(Content.read(transformsFile), "transforms", "transforms.json"),
                            "expand", "transforms.json / transforms"),
                    "limits", "transforms.json / transforms / expand");
            return new Limits(positive(limits, "rows"), positive(limits, "dimensions"), positive(limits, "values"));
        }

        private static int positive(JsonNode limits, String name) {
            JsonNode node = Content.requireNode(limits, name, "transforms.json / expand / limits");
            if (!node.canConvertToInt() || node.asInt() <= 0) {
                throw new IllegalStateException("transforms.json expand.limits." + name + "는 양의 정수다: " + node);
            }
            return node.asInt();
        }
    }

    private ExpandRules() {
    }

    /**
     * 모듈 하나의 매핑을 검사한다. 펼치기가 없어도 부른다 — E8(metrics의 summary)은 펼치기와 무관하게 본다.
     *
     * @param model    공통 모델
     * @param category 모듈의 카테고리
     * @param source   모듈 원천(log-schema.json)
     * @throws IllegalStateException 검사 하나라도 실패하면. 메시지에 모듈·규칙 번호·원인을 적는다
     */
    static void check(String moduleKey,
                      ModuleMapping mapping,
                      Model model,
                      Model.CategoryDef category,
                      SourceSchema.SourceModule source,
                      Limits limits) {
        String where = "모듈 '" + moduleKey + "' 매핑 / expand";
        ModuleMapping.Expand expand = mapping.expand();
        checkSummary(moduleKey, mapping, category);
        if (expand == null) {
            return;
        }

        // E7 — 크기부터 본다. 상한을 넘는 콘텐츠는 뒤 검사를 할 필요도 없다.
        within(where + " / dimensions", expand.dimensions().size(), limits.dimensions(), "E7");
        within(where + " / values", expand.values().size(), limits.values(), "E7");
        within(where + " / rows", expand.rows().size(), limits.rows(), "E7");

        // E1·E3 — 이름이 그 모듈에서 쓸 수 있는 필드이고, 값은 수 타입이다.
        Map<String, ModelField> dims = new LinkedHashMap<>();
        for (String name : expand.dimensions()) {
            ModelField field = target(where + " / dimensions", name, model, category);
            if (!dimensionType(field.type())) {
                throw new IllegalStateException(where + " / dimensions: E4 차원 '" + name + "'의 타입 "
                        + field.type().wireName() + "은 고정값으로 담을 수 없다(string·int32·int64·bool만)");
            }
            if (dims.put(name, field) != null) {
                throw new IllegalStateException(where + " / dimensions: E2 '" + name + "'이 두 번 나온다");
            }
        }
        Map<String, ModelField> values = new LinkedHashMap<>();
        for (String name : expand.values()) {
            ModelField field = target(where + " / values", name, model, category);
            if (field.type() != StandardType.INT64 && field.type() != StandardType.DOUBLE) {
                throw new IllegalStateException(where + " / values: E3 '" + name + "'의 타입은 int64 또는 double이어야 한다("
                        + field.type().wireName() + ")");
            }
            if (values.put(name, field) != null || dims.containsKey(name)) {
                throw new IllegalStateException(where + " / values: E2 '" + name + "'이 두 번 나온다(dimensions·values)");
            }
        }

        // E2 — common·category_fields가 이미 채우는 필드를 펼치기가 또 채우면 한 레코드에 같은 field_id가 둘이 된다.
        Set<String> mapped = new LinkedHashSet<>();
        mapping.common().forEach(e -> mapped.add(e.target()));
        mapping.categoryFields().forEach(e -> mapped.add(e.target()));
        for (String name : expand.dimensions()) {
            if (mapped.contains(name)) {
                throw new IllegalStateException(where + ": E2 차원 '" + name + "'을 common·category_fields도 채운다");
            }
        }
        for (String name : expand.values()) {
            if (mapped.contains(name)) {
                throw new IllegalStateException(where + ": E2 값 '" + name + "'을 common·category_fields도 채운다");
            }
        }

        // E4·E5·E6 — 줄마다.
        Set<String> entryColumns = new LinkedHashSet<>(mapping.entryColumns());
        Map<String, Integer> columnRow = new LinkedHashMap<>();
        Map<List<String>, Integer> combos = new LinkedHashMap<>();
        for (int i = 0; i < expand.rows().size(); i++) {
            ModuleMapping.Row row = expand.rows().get(i);
            String rowWhere = where + " / rows[" + i + "]";
            if (!row.set().keySet().equals(dims.keySet())) {
                throw new IllegalStateException(rowWhere + ": E4 set의 키 " + row.set().keySet()
                        + "가 dimensions " + dims.keySet() + "와 다르다");
            }
            if (!row.from().keySet().equals(values.keySet())) {
                throw new IllegalStateException(rowWhere + ": E4 from의 키 " + row.from().keySet()
                        + "가 values " + values.keySet() + "와 다르다");
            }
            List<String> combo = new ArrayList<>();
            for (Map.Entry<String, ModelField> dim : dims.entrySet()) {
                ModuleMapping.SetValue value = row.set().get(dim.getKey());
                checkSetValue(rowWhere + " / set / " + dim.getKey(), dim.getValue(), value);
                combo.add(canonical(dim.getValue().type(), value));
            }
            Integer previous = combos.put(combo, i);
            if (previous != null) {
                throw new IllegalStateException(rowWhere + ": E6 set 조합 " + combo + "이 rows[" + previous
                        + "]와 같다(같은 양을 두 번 센다)");
            }
            for (Map.Entry<String, String> from : row.from().entrySet()) {
                String column = from.getValue();
                if (source.field(column).isEmpty()) {
                    throw new IllegalStateException(rowWhere + " / from / " + from.getKey() + ": E5 원천에 칸 '"
                            + column + "'이 없다(log-schema.json 모듈 '" + moduleKey + "')");
                }
                Integer usedBy = columnRow.put(column, i);
                if (usedBy != null) {
                    throw new IllegalStateException(rowWhere + " / from / " + from.getKey() + ": E5 칸 '" + column
                            + "'을 rows[" + usedBy + "]도 읽는다(두 번 센다)");
                }
                if (entryColumns.contains(column)) {
                    // 한 칸이 바탕 필드와 펼친 값 두 곳에 들어가면 같은 양이 두 필드로 저장된다.
                    throw new IllegalStateException(rowWhere + " / from / " + from.getKey() + ": E5 칸 '" + column
                            + "'을 common·category_fields도 읽는다");
                }
            }
        }
    }

    /** E8 — metrics 레코드는 모두 summary를 가진다. 펼치기 여부와 무관하다(expand.md §3.4: "metrics 레코드는 모두"). */
    private static void checkSummary(String moduleKey, ModuleMapping mapping, Model.CategoryDef category) {
        if (!METRICS_CATEGORY.equals(category.name())) {
            return;
        }
        boolean filled = mapping.common().stream().anyMatch(e -> e.target().equals(SUMMARY_FIELD))
                || mapping.categoryFields().stream().anyMatch(e -> e.target().equals(SUMMARY_FIELD))
                || (mapping.expand() != null && mapping.expand().dimensions().contains(SUMMARY_FIELD));
        if (!filled) {
            throw new IllegalStateException("모듈 '" + moduleKey + "' 매핑: E8 metrics 모듈은 summary를 채워야 한다"
                    + "(common·category_fields·expand.dimensions 중 한 곳). 합계 행 칸이 없으면 false를 담는다"
                    + " (spec/journal/expand.md §3.4)");
        }
    }

    private static void within(String where, int size, int max, String rule) {
        if (size < 1 || size > max) {
            throw new IllegalStateException(where + ": " + rule + " 1~" + max + "개여야 한다(" + size + "개)");
        }
    }

    /** E1 — 공통 필드이거나 그 모듈 카테고리의 필드. 헤더 칸과 category는 안 된다. */
    private static ModelField target(String where, String name, Model model, Model.CategoryDef category) {
        Optional<ModelField> field = model.commonFields().stream().filter(f -> f.name().equals(name)).findFirst();
        if (field.isEmpty()) {
            field = category.fields().stream().filter(f -> f.name().equals(name)).findFirst();
        }
        if (field.isEmpty()) {
            throw new IllegalStateException(where + ": E1 '" + name + "'은 공통 필드도 카테고리 '"
                    + category.name() + "'의 필드도 아니다");
        }
        if (!field.get().storedAsField() || CATEGORY_FIELD.equals(name)) {
            throw new IllegalStateException(where + ": E1 '" + name
                    + "'은 줄마다 같아야 하는 칸(JournalRecord 헤더·category)이라 펼치기에 쓸 수 없다");
        }
        return field.get();
    }

    private static boolean dimensionType(StandardType type) {
        return type == StandardType.STRING || type == StandardType.INT32 || type == StandardType.INT64
                || type == StandardType.BOOL;
    }

    /** E4 — set 값이 대상 타입에 맞는다(문자열 필드는 닫힌 목록 안, 정수는 범위 안). */
    private static void checkSetValue(String where, ModelField target, ModuleMapping.SetValue value) {
        switch (target.type()) {
            case STRING -> {
                if (value.kind() != ModuleMapping.SetValue.Kind.STRING) {
                    throw new IllegalStateException(where + ": E4 문자열 필드에 " + value.kind() + " 값 " + value.text());
                }
                if (!target.enumValues().isEmpty() && !target.enumValues().contains(value.text())) {
                    throw new IllegalStateException(where + ": E4 값 '" + value.text() + "'이 '" + target.name()
                            + "'의 닫힌 목록에 없다: " + target.enumValues());
                }
            }
            case INT32, INT64 -> {
                if (value.kind() != ModuleMapping.SetValue.Kind.INTEGER) {
                    throw new IllegalStateException(where + ": E4 정수 필드에 " + value.kind() + " 값 " + value.text());
                }
                BigDecimal n = new BigDecimal(value.text());
                long min = target.type() == StandardType.INT32 ? Integer.MIN_VALUE : Long.MIN_VALUE;
                long max = target.type() == StandardType.INT32 ? Integer.MAX_VALUE : Long.MAX_VALUE;
                if (n.compareTo(BigDecimal.valueOf(min)) < 0 || n.compareTo(BigDecimal.valueOf(max)) > 0) {
                    throw new IllegalStateException(where + ": E4 값 " + value.text() + "이 "
                            + target.type().wireName() + " 범위 밖이다");
                }
            }
            case BOOL -> {
                if (value.kind() != ModuleMapping.SetValue.Kind.BOOL) {
                    throw new IllegalStateException(where + ": E4 bool 필드에 " + value.kind() + " 값 " + value.text());
                }
            }
            default -> throw new IllegalStateException(where + ": E4 처리하지 않은 차원 타입 " + target.type());
        }
    }

    /** E6 비교용 표기. 정수는 원문 표기가 달라도(6, 6.0은 E4가 이미 막는다) 같은 값이면 같게 본다. */
    private static String canonical(StandardType type, ModuleMapping.SetValue value) {
        return switch (type) {
            case INT32, INT64 -> new BigDecimal(value.text()).toBigIntegerExact().toString();
            default -> value.text();
        };
    }
}
