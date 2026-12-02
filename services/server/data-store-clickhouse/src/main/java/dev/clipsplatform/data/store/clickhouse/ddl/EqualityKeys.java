package dev.clipsplatform.data.store.clickhouse.ddl;

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.fields.StringEquality;

/**
 * 문자열 {@code eq}·{@code ne}·{@code in}의 비교 키(H5). 규칙은 data-query의 {@link StringEquality} 하나뿐이다 —
 * 여기서 다시 적지 않는다.
 *
 * <p><b>왜 키를 저장하는가:</b> ClickHouse의 {@code lowerUTF8}·{@code lower}는 Java {@code toLowerCase(Locale.ROOT)}와
 * ASCII 밖에서 다르다(İ → "i̇", Kelvin 기호 K → "k" 등). 질의에서 ClickHouse 함수로 접으면 기준 구현과 결과가 갈린다.
 * 그래서 writer가 {@link StringEquality#key}로 만든 키를 저장하고, 엔진은 리터럴도 같은 함수로 접어 비교한다.
 *
 * <p><b>키가 원래 값과 다를 때만 저장한다</b>({@code <컬럼>__key}는 Nullable, Map은 그 칸만). 비교 식은
 * {@code ifNull(<컬럼>__key, <컬럼>) = 키(리터럴)}이다. 대부분의 값(소문자 라벨, 숫자 식별자)은 키가 값과 같아 저장
 * 비용이 NULL 표지뿐이다.
 *
 * <p>불변이고 스레드 안전하다.
 */
public final class EqualityKeys {

    /** 비교 키 컬럼 이름 접미어. 필드 이름에는 {@code __}가 없다(StorageLayout이 검사한다). */
    public static final String KEY_SUFFIX = "__key";

    private static final FieldRegistry REGISTRY = SchemaFieldRegistry.load();

    /** 키를 만드는 방식. 값을 보지 않고 "바뀔 수 없음"을 빨리 가리려고 둔다(데이터 경로에서 문자열을 덜 만든다). */
    public enum Fold {
        /** 키가 언제나 값과 같다({@code cs}, 정규화 없음). 키를 저장하지 않는다. */
        NONE,
        /** 소문자로 접는다({@code ci}). */
        LOWER,
        /** ASCII 대문자로 올린다({@code cs} + {@code upper_ascii}). */
        UPPER_ASCII,
        /** 그 밖. 언제나 {@link StringEquality#key}를 부른다. */
        OTHER
    }

    private EqualityKeys() {
    }

    /** 질의 이름(별칭 포함)의 규칙. 레지스트리에 없으면 값 타입의 기본값이다. */
    public static StringEquality rule(String queryName) {
        return StringEquality.of(REGISTRY, queryName);
    }

    /** 규칙의 방식. 규칙에 표본을 넣어 본다 — 규칙을 여기 다시 적지 않기 위해서다. */
    public static Fold fold(StringEquality rule, FieldValueType type) {
        if (rule.identity(type)) {
            return Fold.NONE;
        }
        String probe = rule.key(type, "aA");
        if (probe.equals("aa")) {
            return Fold.LOWER;
        }
        if (probe.equals("AA")) {
            return Fold.UPPER_ASCII;
        }
        return Fold.OTHER;
    }

    /** 이 이름·타입의 값에 비교 키 저장이 필요한가. */
    public static boolean needsKey(String queryName, FieldValueType type) {
        return fold(rule(queryName), type) != Fold.NONE;
    }

    /**
     * 값의 비교 키. 값과 같으면 {@code null}(데이터 경로라 Optional을 만들지 않는다).
     *
     * <p>빠른 거르기는 "바뀔 수 없음"만 판단한다: {@code LOWER}는 모든 코드 포인트가 {@link Character#toLowerCase(int)}의
     * 고정점이면 {@code String.toLowerCase(Locale.ROOT)}도 바꾸지 않는다(특수 규칙이 있는 İ·Σ는 고정점이 아니다).
     * 바뀔 수 있으면 언제나 {@link StringEquality#key}로 만든다.
     */
    public static String keyIfDifferent(StringEquality rule, Fold fold, FieldValueType type, CharSequence value) {
        switch (fold) {
            case NONE -> {
                return null;
            }
            case LOWER -> {
                if (!lowerable(value)) {
                    return null;
                }
            }
            case UPPER_ASCII -> {
                if (!hasAsciiLower(value)) {
                    return null;
                }
            }
            case OTHER -> {
                // 아래에서 언제나 만든다.
            }
        }
        String text = value.toString();
        String key = rule.key(type, text);
        return key.equals(text) ? null : key;
    }

    private static boolean lowerable(CharSequence value) {
        for (int i = 0; i < value.length(); ) {
            int cp = Character.codePointAt(value, i);
            if (Character.toLowerCase(cp) != cp) {
                return true;
            }
            i += Character.charCount(cp);
        }
        return false;
    }

    private static boolean hasAsciiLower(CharSequence value) {
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 'a' && c <= 'z') {
                return true;
            }
        }
        return false;
    }

    /** 표준 타입 → 값 타입(규칙의 기본값을 고르는 데 쓴다). */
    public static FieldValueType valueType(dev.clipsplatform.data.schema.FieldIds.FieldType type) {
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
}
