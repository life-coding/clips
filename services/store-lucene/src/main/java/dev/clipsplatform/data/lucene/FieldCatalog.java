package dev.clipsplatform.data.lucene;

// field_id → (이름, 타입)과 이름 → 타입 집합. 전부 스키마 생성물(:schema:model)에서 만든다.
// 이 파일에는 필드 이름·장비 이름이 하나도 없다(ADR-0009). 스키마가 바뀌면 다시 빌드만 하면 따라간다.

import dev.clipsplatform.data.query.FieldUse;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 색인과 질의가 함께 보는 필드 표. 만든 뒤에는 불변이라 스레드 안전하다.
 *
 * <p>한 이름이 모듈마다 다른 타입일 수 있다(schema/README.md §7 "types가 둘 이상"). 그래서 이름마다 타입 <b>집합</b>을
 * 두고, Lucene 필드 이름에 타입을 붙여 같은 이름의 다른 타입 값이 섞이지 않게 한다({@link LuceneFields}).
 */
final class FieldCatalog {

    /**
     * 필드 하나.
     *
     * @param name 질의에 쓰는 이름
     * @param type 값 타입
     */
    record FieldSpec(String name, FieldValueType type) {
    }

    /** 변환에 실패한 원래 값을 담는 필드의 이름 접두어 (schema/README.md §4 "raw.&lt;칸 이름&gt;"). */
    private static final String RAW_PREFIX = "raw.";

    private final Map<Integer, FieldSpec> byId;
    private final Map<String, Set<FieldValueType>> typesByName;
    private final Map<String, FieldSpec> headerByName;
    /** 공통·카테고리 필드의 이름 → 타입 (FieldIds.MODEL_FIELDS). */
    private final Map<String, FieldValueType> modelTypes;
    /**
     * 문자열 같음 규칙(collation)의 출처. 기준 엔진(InMemoryQueryEngine)과 <b>같은 레지스트리</b>를 본다 — 규칙이 한
     * 곳에서 와야 두 엔진이 같은 결과를 낸다(H5). 불변·스레드 안전이다.
     */
    private final FieldRegistry rules = SchemaFieldRegistry.load();

    private FieldCatalog(Map<Integer, FieldSpec> byId, Map<String, Set<FieldValueType>> typesByName,
            Map<String, FieldSpec> headerByName) {
        this.byId = Map.copyOf(byId);
        Map<String, Set<FieldValueType>> frozen = new HashMap<>();
        typesByName.forEach((name, types) -> frozen.put(name, Collections.unmodifiableSet(EnumSet.copyOf(types))));
        this.typesByName = Map.copyOf(frozen);
        this.headerByName = Map.copyOf(headerByName);
        Map<String, FieldValueType> model = new HashMap<>();
        for (FieldIds.FieldMeta meta : FieldIds.MODEL_FIELDS) {
            model.put(meta.name(), valueType(meta.type()));
        }
        this.modelTypes = Map.copyOf(model);
    }

    /**
     * 스키마 생성물에서 만든다. 공통·카테고리 필드({@code FieldIds.MODEL_FIELDS}), PoC 모듈의 장비 고유 칸과
     * 그 {@code raw.} 칸({@code Parsers.columnsOf}).
     *
     * @throws IllegalStateException 생성물이 이 클래스가 모르는 타입을 쓰거나 같은 field_id가 다른 뜻으로 두 번 나온다
     */
    static FieldCatalog fromSchema() {
        Map<Integer, FieldSpec> byId = new HashMap<>();
        Map<String, Set<FieldValueType>> types = new HashMap<>();
        Map<String, FieldSpec> header = new HashMap<>();
        for (FieldIds.FieldMeta meta : FieldIds.MODEL_FIELDS) {
            FieldSpec spec = new FieldSpec(meta.name(), valueType(meta.type()));
            put(byId, types, meta.id(), spec);
            if (meta.inHeader()) {
                header.put(meta.name(), spec);
            }
        }
        for (Modules.Module module : Modules.MODULES) {
            for (Parsers.Column column : Parsers.columnsOf(module.id())) {
                // 저장·질의 이름은 queryName이다. 공통·카테고리·헤더와 겹치는 칸은 dev.<원래 이름>이 된다
                // (schema/README.md §4, A5). 원래 이름을 쓰면 같은 이름이 한 문서에 두 번 나와 레코드가 거절되고,
                // collation도 겹친 공통·카테고리 필드의 것을 잘못 쓰게 된다.
                // mapped 칸은 정규화 매핑이 공통·카테고리 필드로 옮기고 장비 칸으로는 저장하지 않는다(Parsers.Column
                // 계약). 표에 넣으면 오지 않는 값의 타입이 이름의 타입 집합에 섞여 다중 타입 칸으로 잘못 보인다
                // (field-index.json에도 없다). 그 번호로 값이 오면 모르는 field_id로 거절해 드러나게 한다.
                if (!column.mapped()) {
                    put(byId, types, column.fieldId(), new FieldSpec(column.queryName(), valueType(column.type())));
                }
                // 원래 문자열을 보존하는 칸이다. 타입은 언제나 문자열이다(schema/README.md §4).
                // raw.<원래 이름>은 접두어가 이미 갈라 주므로 바꾸지 않는다(같은 절).
                put(byId, types, column.rawFieldId(),
                        new FieldSpec(RAW_PREFIX + column.name(), FieldValueType.STRING));
            }
        }
        return new FieldCatalog(byId, types, header);
    }

    /** 테스트용: 주어진 필드만 아는 표. 헤더 필드는 스키마의 것을 그대로 쓴다. */
    static FieldCatalog of(Map<Integer, FieldSpec> fields) {
        FieldCatalog schema = fromSchema();
        Map<Integer, FieldSpec> byId = new HashMap<>();
        Map<String, Set<FieldValueType>> types = new HashMap<>();
        for (FieldSpec spec : schema.headerByName.values()) {
            types.computeIfAbsent(spec.name(), ignored -> EnumSet.noneOf(FieldValueType.class)).add(spec.type());
        }
        fields.forEach((id, spec) -> put(byId, types, id, spec));
        return new FieldCatalog(byId, types, schema.headerByName);
    }

    private static void put(Map<Integer, FieldSpec> byId, Map<String, Set<FieldValueType>> types, int id,
            FieldSpec spec) {
        FieldSpec previous = byId.putIfAbsent(id, spec);
        if (previous != null && !previous.equals(spec)) {
            throw new IllegalStateException("field_id " + id + "가 다른 뜻으로 두 번 나온다");
        }
        types.computeIfAbsent(spec.name(), ignored -> EnumSet.noneOf(FieldValueType.class)).add(spec.type());
    }

    /** 스키마 타입 → 결과 값 타입. 이름이 같은 열거끼리 대응한다. */
    private static FieldValueType valueType(FieldIds.FieldType type) {
        return switch (type) {
            case STRING -> FieldValueType.STRING;
            case INT32 -> FieldValueType.INT32;
            case INT64 -> FieldValueType.INT64;
            case DOUBLE -> FieldValueType.DOUBLE;
            case BOOL -> FieldValueType.BOOL;
            case IP -> FieldValueType.IP;
            case COUNTRY -> FieldValueType.COUNTRY;
            case TIMESTAMP -> FieldValueType.TIMESTAMP;
            case STRING_LIST -> FieldValueType.STRING_LIST;
            case INT64_LIST -> FieldValueType.INT64_LIST;
        };
    }

    /** Journal {@code Field}의 field_id로 찾는다. 빈 값이면 이 스키마가 모르는 번호다. */
    Optional<FieldSpec> byId(int fieldId) {
        return Optional.ofNullable(byId.get(fieldId));
    }

    /** 헤더에 있는 공통 필드({@code event_time}, {@code site_id} …). 이름으로 찾는다. */
    FieldSpec header(String name) {
        FieldSpec spec = headerByName.get(name);
        if (spec == null) {
            throw new IllegalStateException("스키마에 헤더 필드 " + name + "가 없다");
        }
        return spec;
    }

    /** 이름의 타입 집합. 모르는 이름이면 빈 집합이다(그 이름으로는 어떤 문서도 맞지 않는다). */
    Set<FieldValueType> types(String name) {
        return typesByName.getOrDefault(name, Set.of());
    }

    /**
     * 정렬·집계에서 그 이름이 뜻하는 타입.
     *
     * <p>공통·카테고리 필드 이름이면 그 필드의 타입이다 — 같은 이름의 장비 고유 칸이 다른 타입이어도 그렇다.
     * 이름 해석 순서가 "공통·카테고리 &gt; 별칭 &gt; 장비 고유"이기 때문이다(schema/README.md §7). 그때 다른 타입의 값은
     * 정렬·집계에서 값이 없는 것으로 본다(필터는 모든 타입을 본다). 그 밖의 이름은 타입이 하나일 때만 정해진다.
     *
     * @return 정해지지 않으면 빈 값(호출자가 미지원으로 거절한다)
     */
    Optional<FieldValueType> primaryType(String name) {
        FieldValueType model = modelTypes.get(name);
        if (model != null && types(name).contains(model)) {
            return Optional.of(model);
        }
        Set<FieldValueType> types = types(name);
        return types.size() == 1 ? Optional.of(types.iterator().next()) : Optional.empty();
    }

    /**
     * 이름의 문자열 같음 규칙. 색인(비교 키를 넣을 때)과 질의(리터럴의 키를 만들 때)가 같은 것을 써야 한다.
     * 레지스트리에 없는 이름은 값 타입의 기본 규칙이다({@link StringEquality#TYPE_DEFAULT}).
     */
    StringEquality equality(String name) {
        return StringEquality.of(rules, name);
    }

    /**
     * 정렬·차원·지표로 쓸 수 없는 이름 (query-engine.md §5.6, {@code Capabilities.unsupportedFieldUses}).
     *
     * <p>{@link #primaryType}이 정해지지 않는 이름(모듈마다 타입이 다른 칸)이다. 이 엔진은 그 이름을 정렬·집계할
     * 때 실행 시점에도 거절한다(LuceneEngine·Aggregator). 미리 알려 위 계층이 실행 전에 거절하게 한다. 다른 타입으로
     * 바꿔 실행하지 않는다(§5.7).
     *
     * <p>목록 칸({@code string[]}·{@code int64[]})은 넣지 않는다 — 차원·정렬·지표로 못 쓰는 것은 엔진 능력이 아니라 IR 규칙
     * 4.15이고, 검증기가 엔진과 무관하게 {@code field-type-mismatch}로 거절한다(spec/ir/README.md §4 "검사 순서", S13). 여기 적으면
     * 능력 검사가 먼저 걸려 이 엔진만 {@code unsupported-capability}를 돌려준다.
     *
     * @return 이름 → 못 하는 쓰임({@code FieldUse.irName()}). 매번 새로 만든다 — 호출자가 한 번 만들어 들고 있는다
     */
    Map<String, Set<String>> unsupportedFieldUses() {
        Set<String> all = new java.util.LinkedHashSet<>();
        for (FieldUse use : FieldUse.values()) {
            all.add(use.irName());
        }
        Map<String, Set<String>> out = new HashMap<>();
        for (String name : typesByName.keySet()) {
            Optional<FieldValueType> type = primaryType(name);
            if (type.isEmpty()) {
                out.put(name, all);
            }
        }
        return out;
    }

    /** 표의 모든 field_id. 테스트가 이름으로 번호를 찾을 때 쓴다. */
    Set<Integer> ids() {
        return byId.keySet();
    }
}
