package dev.clipsplatform.data.query.ir;

import java.util.List;
import java.util.Optional;

/**
 * 필터 트리 한 노드. 검색 DSL, 실시간 탐지 룰, 전송 필터가 같은 것을 쓴다.
 *
 * <p>의미 규칙은 spec/ir/README.md §3에 있다. 특히 <b>값이 없는 필드에 대한 비교는 모두 거짓</b>이고,
 * 그래서 "없거나 다르다"는 {@link Not} + {@link Compare}({@code eq})로, "있고 다르다"는
 * {@code ne}로 표현한다.
 */
public sealed interface FilterNode {

    /** IR의 {@code op} 값. */
    String op();

    /** 모두 참. */
    record And(List<FilterNode> nodes) implements FilterNode {

        public And {
            nodes = List.copyOf(nodes);
        }

        @Override
        public String op() {
            return "and";
        }
    }

    /** 하나라도 참. */
    record Or(List<FilterNode> nodes) implements FilterNode {

        public Or {
            nodes = List.copyOf(nodes);
        }

        @Override
        public String op() {
            return "or";
        }
    }

    /** 부정. */
    record Not(FilterNode node) implements FilterNode {

        @Override
        public String op() {
            return "not";
        }
    }

    /**
     * 스칼라 비교.
     *
     * @param compareOp 비교 연산
     * @param field 필드 이름
     * @param value 우변 리터럴
     */
    record Compare(CompareOp compareOp, String field, Literal value) implements FilterNode {

        @Override
        public String op() {
            return compareOp.wireName();
        }
    }

    /** 값 목록 중 하나. 모든 리터럴은 같은 타입이어야 한다(검증기가 본다). */
    record In(String field, List<Literal> values) implements FilterNode {

        public In {
            values = List.copyOf(values);
        }

        @Override
        public String op() {
            return "in";
        }
    }

    /**
     * 범위. {@code from}과 {@code to} 중 적어도 하나가 있다.
     *
     * @param field 필드 이름
     * @param from 아래 경계
     * @param to 위 경계
     * @param includeFrom 아래 경계를 포함하는가 (기본 true)
     * @param includeTo 위 경계를 포함하는가 (기본 false)
     */
    record Range(String field, Optional<Literal> from, Optional<Literal> to, boolean includeFrom, boolean includeTo)
            implements FilterNode {

        public Range {
            if (from.isEmpty() && to.isEmpty()) {
                throw new IllegalArgumentException("range는 from과 to 중 하나는 있어야 한다");
            }
        }

        /** 기본 경계(아래 포함, 위 제외)의 범위. */
        public static Range of(String field, Optional<Literal> from, Optional<Literal> to) {
            return new Range(field, from, to, true, false);
        }

        @Override
        public String op() {
            return "range";
        }
    }

    /**
     * 부분 일치. 문자열 타입 필드에만 쓴다.
     *
     * @param matchOp contains 또는 starts_with
     * @param field 필드 이름
     * @param value 찾는 값. 와일드카드를 해석하지 않는다
     * @param caseSensitive 대소문자를 구분하는가 (기본 false)
     */
    record Match(MatchOp matchOp, String field, String value, boolean caseSensitive) implements FilterNode {

        @Override
        public String op() {
            return matchOp.wireName();
        }
    }

    /**
     * 무늬 일치(S15, spec/ir/README.md §3.7). 문자열 필드의 <b>값 전체</b>가 무늬에 맞으면 참이다.
     *
     * @param patternOp wildcard 또는 regex
     * @param field 필드 이름
     * @param pattern 무늬 원문. 문법·상한은 {@link TextPattern}이 본다(검증기 4.18·4.19)
     * @param caseSensitive 대소문자를 구분하는가 (기본 false — ASCII 글자만 접는다, 3.47)
     */
    record Pattern(PatternOp patternOp, String field, String pattern, boolean caseSensitive) implements FilterNode {

        @Override
        public String op() {
            return patternOp.wireName();
        }
    }

    /** 필드 존재. 레코드에 그 필드의 값이 있으면 참이다. */
    record Exists(String field) implements FilterNode {

        @Override
        public String op() {
            return "exists";
        }
    }
}
