package dev.clipsplatform.data.query.memory;

// eq·ne·in에서 문자열 두 개가 같은지 정하는 규칙 (spec/ir/README.md §3.6, schema/README.md §8 — 미결정 I3의 결정).
// 다른 엔진(F9·G1)이 같은 결과를 내려면 이 규칙을 따라야 한다. data-query/README.md §5.1에 요약이 있다.

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.fields.Collation;
import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.Normalization;
import java.util.Locale;
import java.util.Optional;

/**
 * 필드 하나의 문자열 같음 규칙. 불변이므로 스레드 안전하다.
 *
 * <p>규칙의 출처는 필드 레지스트리의 {@code collation}·{@code normalize}다. 레지스트리에 없는 이름이거나
 * {@code collation}이 {@code n/a}인데 문자열 값이 보이면(타입이 둘 이상인 칸 등) <b>값 타입의 기본값</b>을 쓴다 —
 * schema/types.json의 {@code default_collation}과 같다: {@code string}·{@code string[]}은 {@code ci},
 * {@code country}는 {@code cs} + {@code upper_ascii}.
 */
final class TextEquality {

    /** 레지스트리에 규칙이 없는 이름. 값 타입의 기본값을 쓴다. */
    static final TextEquality TYPE_DEFAULT = new TextEquality(Collation.NOT_APPLICABLE, Optional.empty());

    private final Collation collation;
    private final Optional<Normalization> normalize;

    private TextEquality(Collation collation, Optional<Normalization> normalize) {
        this.collation = collation;
        this.normalize = normalize;
    }

    static TextEquality of(Optional<FieldDefinition> field) {
        return field.map(definition -> new TextEquality(definition.collation(), definition.normalize()))
                .orElse(TYPE_DEFAULT);
    }

    /**
     * 저장된 값과 리터럴이 같은가.
     *
     * @param valueType 저장된 값의 타입. 규칙이 {@code n/a}일 때 기본값을 고르는 데 쓴다
     */
    boolean same(FieldValueType valueType, String stored, String literal) {
        Collation effective = collation;
        Optional<Normalization> normalization = normalize;
        if (effective == Collation.NOT_APPLICABLE) {
            boolean country = valueType == FieldValueType.COUNTRY;
            effective = country ? Collation.CASE_SENSITIVE : Collation.CASE_INSENSITIVE;
            normalization = country ? Optional.of(Normalization.UPPER_ASCII) : Optional.empty();
        }
        String left = stored;
        String right = literal;
        if (normalization.isPresent()) {
            // 저장 전에 정규화했어야 하지만(schema/README.md §8) 양쪽에 다시 적용한다. 저장 경로가 빠뜨린
            // 값이나 소문자로 적힌 리터럴도 같은 결과를 내게 한다. 정규화는 멱등이라 두 번 해도 같다.
            left = normalization.get().apply(left);
            right = normalization.get().apply(right);
        }
        if (effective == Collation.CASE_SENSITIVE) {
            return left.equals(right);
        }
        return lower(left).equals(lower(right));
    }

    /**
     * 대소문자 접기. 부분 일치({@code MemoryFilter})와 같은 함수다 — 로케일에 따라 결과가 달라지지 않게
     * {@link Locale#ROOT}로 고정한다(터키어 i 문제).
     */
    static String lower(String value) {
        return value.toLowerCase(Locale.ROOT);
    }
}
