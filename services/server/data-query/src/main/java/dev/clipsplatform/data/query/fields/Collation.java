package dev.clipsplatform.data.query.fields;

// 필드의 문자열 같음 규칙. schema/README.md §8(미결정 I3의 결정)과 field-index.json의 collation 값을 옮긴 것이다.
// 어떤 필드가 어떤 규칙인지는 스키마 레지스트리(A 흐름)가 소유한다. 여기는 값 집합만 안다.

import java.util.Optional;

/**
 * {@code eq}·{@code ne}·{@code in}의 문자열 비교 규칙 (spec/ir/README.md §3.6).
 *
 * <p>부분 일치({@code contains}·{@code starts_with})는 이 값을 따르지 않는다. 그쪽은 노드의
 * {@code case_sensitive}(기본 false)가 정한다.
 */
public enum Collation {

    /** 대소문자 구분 안 함. {@code string}·{@code string[]}의 기본이다. */
    CASE_INSENSITIVE("ci"),
    /** 대소문자 구분. 식별자({@code session_id}·{@code attack_id})와 {@code country}. */
    CASE_SENSITIVE("cs"),
    /** 문자열이 아닌 타입(숫자·ip·timestamp·bool). */
    NOT_APPLICABLE("n/a");

    private final String wireName;

    Collation(String wireName) {
        this.wireName = wireName;
    }

    /** field-index.json의 값으로 찾는다. 모르는 값이면 빈 값이다. */
    public static Optional<Collation> fromWireName(String wireName) {
        for (Collation collation : values()) {
            if (collation.wireName.equals(wireName)) {
                return Optional.of(collation);
            }
        }
        return Optional.empty();
    }

    public String wireName() {
        return wireName;
    }
}
