package dev.clipsplatform.data.query.fields;

import dev.clipsplatform.data.query.ir.LiteralType;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.StringJoiner;

/**
 * 필드 하나의 설명. spec/openapi/data-query.yaml의 {@code FieldDescriptor}에 범위 정보({@code modules})를 더한 것이다.
 *
 * <p><b>타입이 둘 이상일 수 있다.</b> 같은 이름의 장비 고유 칸이 모듈마다 다른 타입으로 선언된 경우다
 * (schema/model/field-index.json의 {@code types}). 규칙(H2에서 정함):
 * <ul>
 *   <li>응답의 {@code type}은 {@link #type()} — {@code types}의 첫 값이다. 공통·카테고리 필드면 모델이 선언한 타입이다</li>
 *   <li>질의 검증은 그중 <b>하나라도</b> 맞으면 통과한다({@link #accepts}, {@link #ordered()} 등)</li>
 *   <li>DSL은 적힌 값을 {@code types} 순서로 해석해 처음 맞는 타입의 리터럴을 만든다</li>
 * </ul>
 *
 * @param name 필드 이름
 * @param types 값 타입. 비어 있지 않고 순서가 뜻을 가진다(첫 값이 대표 타입)
 * @param tier 공통 모델 3계층
 * @param categories {@code tier}가 {@code category}일 때 속한 카테고리. 그 밖에는 비어 있다
 * @param fieldId Journal 레코드의 {@code field_id}. 장비 고유 필드에는 없다(모듈마다 번호가 다르다)
 * @param aliases 같은 필드를 가리키는 장비 고유 이름들. 검색 조건에 그대로 쓸 수 있다
 * @param modules 이 이름의 장비 고유 칸이 실제로 있는 모듈 키. 범위 필터({@code module_id}·{@code device_type})가 쓴다.
 *     장비 고유 필드에만 있다 — 공통·카테고리 이름과 겹치던 장비 칸은 A5부터 {@code dev.<원래 이름>}이라는
 *     별도 장비 고유 필드다(schema/README.md §4)
 * @param collation {@code eq}·{@code ne}·{@code in}의 문자열 비교 규칙 (schema/README.md §8, spec/ir/README.md §3.6).
 *     응답({@code FieldDescriptor})에는 자리가 없어 내놓지 않는다
 * @param normalize 비교 전에 양쪽 값에 적용할 정규화. 없으면 빈 값
 * @param searchable 조건으로 쓸 수 있는가. false면 결과 표시 전용이다
 * @param aggregatable 집계의 차원·지표로 쓸 수 있는가
 * @param description 사람이 읽는 설명
 * @param labelDictionary 코드값 → 라벨 사전의 이름
 */
public record FieldDefinition(
        String name,
        List<FieldType> types,
        FieldTier tier,
        List<String> categories,
        Optional<Integer> fieldId,
        List<String> aliases,
        List<String> modules,
        Collation collation,
        Optional<Normalization> normalize,
        boolean searchable,
        boolean aggregatable,
        Optional<String> description,
        Optional<String> labelDictionary) {

    public FieldDefinition {
        types = List.copyOf(types);
        if (types.isEmpty()) {
            throw new IllegalArgumentException("필드 타입이 없다: " + name);
        }
        categories = List.copyOf(categories);
        aliases = List.copyOf(aliases);
        modules = List.copyOf(modules);
        if (tier != FieldTier.DEVICE && !modules.isEmpty()) {
            // A5 이전에는 같은 이름의 장비 칸 모듈이 공통·카테고리 항목에 합쳐져, 범위 필터가 카테고리 필드에
            // 장비 모듈을 섞었다. 지금은 dev.<이름>으로 갈라져 있으므로 이 조합은 생성물이 낡았다는 뜻이다.
            throw new IllegalArgumentException("장비 고유 필드가 아닌데 모듈이 있다: " + name);
        }
        Objects.requireNonNull(collation, "collation");
        Objects.requireNonNull(normalize, "normalize");
    }

    /** 대표 타입. {@code types}의 첫 값이고 응답의 {@code type}이다. */
    public FieldType type() {
        return types.get(0);
    }

    /** 응답의 {@code category}. 카테고리 필드가 아니면 빈 값이다. */
    public Optional<String> category() {
        return categories.isEmpty() ? Optional.empty() : Optional.of(categories.get(0));
    }

    /** 오류 메시지용 타입 표기. 하나면 그 이름, 여럿이면 {@code int64|string}. */
    public String typeLabel() {
        StringJoiner joiner = new StringJoiner("|");
        for (FieldType candidate : types) {
            joiner.add(candidate.wireName());
        }
        return joiner.toString();
    }

    /** 이 리터럴을 받는 타입이 하나라도 있는가. */
    public boolean accepts(LiteralType literal) {
        return types.stream().anyMatch(candidate -> candidate.accepts(literal));
    }

    /** 이 리터럴을 받으면서 순서 비교도 되는 타입이 하나라도 있는가. */
    public boolean acceptsOrdered(LiteralType literal) {
        return types.stream().anyMatch(candidate -> candidate.ordered() && candidate.accepts(literal));
    }

    /** 순서 비교를 쓸 수 있는 타입이 하나라도 있는가. */
    public boolean ordered() {
        return types.stream().anyMatch(FieldType::ordered);
    }

    /** 부분 일치를 쓸 수 있는 타입이 하나라도 있는가. */
    public boolean textual() {
        return types.stream().anyMatch(FieldType::textual);
    }

    /** {@code sum}을 쓸 수 있는 타입이 하나라도 있는가. */
    public boolean numeric() {
        return types.stream().anyMatch(FieldType::numeric);
    }

    /**
     * {@code min}·{@code max}를 쓸 수 있는가 (spec/ir/README.md 3.20·4.11). {@code sum}과 달리 <b>모든</b> 타입이 맞아야
     * 한다: 결과 타입이 필드의 선언 타입 그대로라(3.23) 수와 시각이 섞인 필드는 결과 칸 타입을 하나로 정할 수 없다.
     */
    public boolean extremable() {
        boolean allNumeric = types.stream().allMatch(FieldType::numeric);
        boolean allTimestamp = types.stream().allMatch(type -> type == FieldType.TIMESTAMP);
        return allNumeric || allTimestamp;
    }

    /**
     * 목록 타입이 하나라도 있는가 (spec/ir/README.md §4 4.15). 다중 타입 칸에 목록이 섞였으면 목록으로 본다 — 차원·정렬로
     * 쓰면 그 타입의 행에서 뜻이 갈리기 때문이다.
     */
    public boolean list() {
        return types.stream().anyMatch(FieldType::list);
    }

    /** {@code avg}를 쓸 수 있는가 (3.20). 모든 타입이 수여야 한다 — 수가 아닌 값을 조용히 빼면 평균이 달라진다. */
    public boolean averageable() {
        return types.stream().allMatch(FieldType::numeric);
    }
}
