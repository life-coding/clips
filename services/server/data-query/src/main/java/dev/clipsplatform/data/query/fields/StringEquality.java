package dev.clipsplatform.data.query.fields;

// eq·ne·in에서 문자열 두 개가 같은지 정하는 규칙 (spec/ir/README.md §3.6, schema/README.md §8 — 미결정 I3의 결정).
// 기준 엔진(MemoryFilter)과 저장소 엔진(store-lucene 색인·질의)이 이 클래스 하나를 같이 쓴다. 규칙을 엔진마다
// 따로 옮겨 적으면 반드시 어긋난다. 요약은 data-query/README.md §5.1.

import dev.clipsplatform.data.query.FieldValueType;
import java.util.Locale;
import java.util.Optional;

/**
 * 필드 하나의 문자열 같음 규칙. 불변이므로 스레드 안전하다.
 *
 * <p>두 값은 {@link #key 비교 키}가 같을 때 같다. 키는 정규화({@code normalize}) 뒤 {@code ci}면 소문자로 접은 값이다.
 * 저장소 엔진은 색인할 때 키를 따로 넣고 질의 리터럴도 같은 함수로 키를 만들면, 원래 값을 바꾸지 않고 같은 결과를
 * 낸다.
 *
 * <p>규칙의 출처는 필드 레지스트리의 {@code collation}·{@code normalize}다. 레지스트리에 없는 이름이거나
 * {@code collation}이 {@code n/a}인데 문자열 값이 보이면(타입이 둘 이상인 칸 등) <b>값 타입의 기본값</b>을 쓴다 —
 * schema/types.json의 {@code default_collation}과 같다: {@code string}·{@code string[]}은 {@code ci},
 * {@code country}는 {@code cs} + {@code upper_ascii}.
 */
public final class StringEquality {

    /** 레지스트리에 규칙이 없는 이름. 값 타입의 기본값을 쓴다. */
    public static final StringEquality TYPE_DEFAULT =
            new StringEquality(Collation.NOT_APPLICABLE, Optional.empty());

    private final Collation collation;
    private final Optional<Normalization> normalize;

    private StringEquality(Collation collation, Optional<Normalization> normalize) {
        this.collation = collation;
        this.normalize = normalize;
    }

    /** 필드 정의의 규칙. 정의가 없으면 {@link #TYPE_DEFAULT}. */
    public static StringEquality of(Optional<FieldDefinition> field) {
        return field.map(definition -> new StringEquality(definition.collation(), definition.normalize()))
                .orElse(TYPE_DEFAULT);
    }

    /** 레지스트리에서 이름(별칭 포함)으로 찾은 규칙. */
    public static StringEquality of(FieldRegistry fields, String name) {
        return of(fields.find(name));
    }

    /**
     * 비교 키. 두 값은 키가 같을 때만 같다.
     *
     * @param valueType 값의 타입({@code STRING}·{@code STRING_LIST}의 원소·{@code COUNTRY}). 규칙이 {@code n/a}일 때
     *     기본값을 고르는 데 쓴다
     */
    public String key(FieldValueType valueType, String value) {
        String normalized = value;
        Optional<Normalization> normalization = effectiveNormalize(valueType);
        if (normalization.isPresent()) {
            // 저장 전에 정규화했어야 하지만(schema/README.md §8) 비교할 때 다시 적용한다. 저장 경로가 빠뜨린
            // 값도 같은 결과를 내게 한다. 정규화는 멱등이다.
            normalized = normalization.get().apply(normalized);
        }
        return effectiveCollation(valueType) == Collation.CASE_SENSITIVE ? normalized : lower(normalized);
    }

    /**
     * 키가 언제나 원래 값과 같은가({@code cs}이고 정규화가 없다). 그러면 저장소 엔진은 키를 따로 색인하지 않고
     * 원래 값으로 비교해도 된다.
     */
    public boolean identity(FieldValueType valueType) {
        return effectiveCollation(valueType) == Collation.CASE_SENSITIVE && effectiveNormalize(valueType).isEmpty();
    }

    /** 저장된 값과 리터럴이 같은가. */
    public boolean same(FieldValueType valueType, String stored, String literal) {
        return key(valueType, stored).equals(key(valueType, literal));
    }

    private Collation effectiveCollation(FieldValueType valueType) {
        if (collation != Collation.NOT_APPLICABLE) {
            return collation;
        }
        return valueType == FieldValueType.COUNTRY ? Collation.CASE_SENSITIVE : Collation.CASE_INSENSITIVE;
    }

    private Optional<Normalization> effectiveNormalize(FieldValueType valueType) {
        if (collation != Collation.NOT_APPLICABLE) {
            return normalize;
        }
        return valueType == FieldValueType.COUNTRY ? Optional.of(Normalization.UPPER_ASCII) : Optional.empty();
    }

    /**
     * 대소문자 접기. 부분 일치와 같은 함수다 — 로케일에 따라 결과가 달라지지 않게 {@link Locale#ROOT}로 고정한다
     * (터키어 i 문제).
     */
    public static String lower(String value) {
        return value.toLowerCase(Locale.ROOT);
    }
}
