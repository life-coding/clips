package dev.clipsplatform.data.query.fields;

// 비교 전 정규화. field-index.json의 normalize 값을 옮긴 것이다 (schema/README.md §8: country는 cs + upper_ascii).

import java.util.Optional;

/** 저장 전·비교 전에 값에 적용하는 정규화. 상태가 없고 스레드 안전하다. */
public enum Normalization {

    /**
     * ASCII 소문자 {@code a}~{@code z}만 대문자로 올린다. 그 밖의 글자는 그대로 둔다.
     *
     * <p>{@link String#toUpperCase}를 쓰지 않는 이유: 로케일·유니코드 규칙에 따라 글자 수가 바뀌거나
     * (독일어 ß → SS) ASCII 밖 글자가 바뀌어, 저장소마다 결과가 갈라질 수 있다. 이름 그대로 ASCII만 바꾼다.
     */
    UPPER_ASCII("upper_ascii");

    private final String wireName;

    Normalization(String wireName) {
        this.wireName = wireName;
    }

    /** field-index.json의 값으로 찾는다. 모르는 값이면 빈 값이다. */
    public static Optional<Normalization> fromWireName(String wireName) {
        for (Normalization normalization : values()) {
            if (normalization.wireName.equals(wireName)) {
                return Optional.of(normalization);
            }
        }
        return Optional.empty();
    }

    public String wireName() {
        return wireName;
    }

    /** 값을 정규화한다. 바꿀 글자가 없으면 같은 객체를 돌려준다. */
    public String apply(String value) {
        return switch (this) {
            case UPPER_ASCII -> upperAscii(value);
        };
    }

    private static String upperAscii(String value) {
        char[] chars = null;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c >= 'a' && c <= 'z') {
                if (chars == null) {
                    chars = value.toCharArray();
                }
                chars[i] = (char) (c - ('a' - 'A'));
            }
        }
        return chars == null ? value : new String(chars);
    }
}
