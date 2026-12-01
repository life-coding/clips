package dev.clipsplatform.data.query.dsl;

// 검색 DSL → 필터 IR. 손으로 쓴 재귀 하강 파서다.
// 문법과 Lucene 호환 범위는 server/data-query/README.md에 적는다.
// 출력 형식은 spec/ir/filter.schema.json이다.

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.SafeText;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.FieldType;
import dev.clipsplatform.data.query.ir.CompareOp;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrSchema;
import dev.clipsplatform.data.query.ir.IpAddress;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.MatchOp;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 사용자가 입력한 DSL 문자열을 필터 IR로 바꾼다.
 *
 * <p><b>이 클래스가 신뢰 경계다.</b> 입력은 적대적이라고 가정한다(docs/coding-rules.md §3.1).
 * 그래서 세 가지 상한을 건다: 입력 길이({@link QueryLimits#maxDslLength()}), 트리 깊이
 * ({@link QueryLimits#maxFilterDepth()}), 노드 수({@link QueryLimits#maxFilterNodes()}).
 * 깊이 상한은 재귀 하강이 스택을 넘기지 않게 하는 장치이기도 하다.
 *
 * <p>파서는 <b>필드 타입을 안다.</b> IR의 리터럴은 타입을 생략할 수 없는데
 * ({@code spec/ir/common.schema.json}의 {@code Literal}), DSL에는 타입 표기가 없다. 그래서 좌변 필드의
 * 선언 타입({@link FieldRegistry})으로 우변을 해석한다. {@code src_country = CN}이
 * {@code country} 리터럴이 되고 {@code dst_port = 445}가 {@code int64}가 되는 이유다.
 *
 * <p>오류는 {@link DslParseException}이고 열 번호를 담는다. 메시지에는 입력에서 온 발췌만 넣는다.
 *
 * <p>불변이므로 스레드 안전하다.
 */
public final class DslParser {

    /** 국가 코드 리터럴 검사. 출처: spec/ir/common.schema.json {@code Literal} ({@code country}). */
    private static final Pattern COUNTRY = Pattern.compile(IrSchema.COUNTRY_PATTERN);

    private static final String KEYWORD_AND = "AND";
    private static final String KEYWORD_OR = "OR";
    private static final String KEYWORD_NOT = "NOT";
    private static final String KEYWORD_IN = "IN";
    private static final String KEYWORD_TO = "TO";
    private static final String KEYWORD_CONTAINS = "CONTAINS";
    private static final String KEYWORD_STARTS_WITH = "STARTS_WITH";

    /**
     * 필드 존재를 묻는 이름. Lucene·Kibana에서 쓰는 표기를 그대로 쓴다.
     *
     * <p>필드 이름 문자 규칙이 이 이름도 허용하므로, 같은 이름의 실제 필드가 생기면 그 필드는
     * {@code _exists_ : _exists_}로만 조건을 걸 수 있다. A1에 그런 이름이 없어 v0에서는 문제가 없다.
     */
    private static final String EXISTS_FUNCTION = "_exists_";

    /** 열린 경계 표기. 범위의 한쪽을 비울 때 쓴다. */
    private static final String UNBOUNDED = "*";

    private final FieldRegistry fields;
    private final QueryLimits limits;

    /**
     * @param fields 필드 이름과 타입의 출처 (A 흐름이 소유)
     * @param limits 입력 길이·깊이·노드 수 상한
     */
    public DslParser(FieldRegistry fields, QueryLimits limits) {
        this.fields = fields;
        this.limits = limits;
    }

    /**
     * DSL을 필터 IR로 바꾼다.
     *
     * @param dsl 필터 조건만 담긴 문자열. 빈 문자열(공백만 있는 것도)은 "조건 없음"이다
     * @return 필터. 조건이 없으면 빈 값
     * @throws DslParseException 해석할 수 없다. {@code errors[]}에 줄·열 번호가 있다
     */
    public Optional<FilterNode> parse(String dsl) throws DslParseException {
        if (dsl.length() > limits.maxDslLength()) {
            throw new DslParseException(ProblemTypes.DSL_PARSE_ERROR,
                    "DSL이 너무 길다",
                    List.of(new DslError(1, limits.maxDslLength(),
                            "DSL 길이 상한은 " + limits.maxDslLength() + "자다", "")));
        }
        List<DslToken> tokens = new DslLexer(dsl).tokenize();
        Cursor cursor = new Cursor(tokens);
        if (cursor.peek().type() == DslTokenType.END) {
            return Optional.empty();
        }
        FilterNode node = parseOr(cursor, 1);
        DslToken trailing = cursor.peek();
        if (trailing.type() != DslTokenType.END) {
            throw error(trailing, "조건이 끝난 뒤에 내용이 더 있다. AND 또는 OR가 와야 한다");
        }
        return Optional.of(node);
    }

    private FilterNode parseOr(Cursor cursor, int depth) throws DslParseException {
        requireDepth(cursor, depth);
        List<FilterNode> nodes = new ArrayList<>();
        nodes.add(parseAnd(cursor, depth));
        while (cursor.peekKeyword(KEYWORD_OR)) {
            cursor.next();
            nodes.add(parseAnd(cursor, depth));
        }
        if (nodes.size() == 1) {
            return nodes.get(0);
        }
        cursor.countNode(limits, cursor.peek());
        return new FilterNode.Or(nodes);
    }

    private FilterNode parseAnd(Cursor cursor, int depth) throws DslParseException {
        List<FilterNode> nodes = new ArrayList<>();
        nodes.add(parseUnary(cursor, depth));
        while (cursor.peekKeyword(KEYWORD_AND)) {
            cursor.next();
            nodes.add(parseUnary(cursor, depth));
        }
        if (nodes.size() == 1) {
            return nodes.get(0);
        }
        cursor.countNode(limits, cursor.peek());
        return new FilterNode.And(nodes);
    }

    private FilterNode parseUnary(Cursor cursor, int depth) throws DslParseException {
        // NOT이 이어지는 입력(NOT NOT NOT ...)도 재귀이므로 여기서도 깊이를 본다. 괄호만 막으면 모자란다.
        requireDepth(cursor, depth);
        if (cursor.peekKeyword(KEYWORD_NOT)) {
            cursor.next();
            cursor.countNode(limits, cursor.peek());
            return new FilterNode.Not(parseUnary(cursor, depth + 1));
        }
        if (cursor.peek().type() == DslTokenType.LEFT_PAREN) {
            DslToken open = cursor.next();
            FilterNode node = parseOr(cursor, depth + 1);
            if (cursor.peek().type() != DslTokenType.RIGHT_PAREN) {
                throw error(open, "괄호가 닫히지 않았다");
            }
            cursor.next();
            return node;
        }
        return parsePredicate(cursor);
    }

    private FilterNode parsePredicate(Cursor cursor) throws DslParseException {
        DslToken name = cursor.next();
        if (name.type() != DslTokenType.TERM) {
            throw error(name, name.type() == DslTokenType.END
                    ? "조건이 와야 한다"
                    : "필드 이름이 와야 한다");
        }
        cursor.countNode(limits, name);
        if (name.text().equals(EXISTS_FUNCTION)) {
            return parseExistsFunction(cursor, name);
        }
        FieldDefinition field = requireField(name);
        DslToken operator = cursor.next();
        return switch (operator.type()) {
            case COLON -> parseColonValue(cursor, field, operator);
            case EQUAL -> compare(field, CompareOp.EQ, cursor.next(), operator);
            case NOT_EQUAL -> compare(field, CompareOp.NE, cursor.next(), operator);
            case LESS -> compare(field, CompareOp.LT, cursor.next(), operator);
            case LESS_OR_EQUAL ->
                    compare(field, CompareOp.LTE, cursor.next(), operator);
            case GREATER -> compare(field, CompareOp.GT, cursor.next(), operator);
            case GREATER_OR_EQUAL ->
                    compare(field, CompareOp.GTE, cursor.next(), operator);
            case TERM -> parseWordOperator(cursor, field, operator);
            default -> throw error(operator,
                    "비교 연산자가 와야 한다 (=, !=, <, <=, >, >=, :, IN, contains, starts_with)");
        };
    }

    private FilterNode parseExistsFunction(Cursor cursor, DslToken name) throws DslParseException {
        if (cursor.next().type() != DslTokenType.COLON) {
            throw error(name, EXISTS_FUNCTION + " 뒤에는 ':'와 필드 이름이 와야 한다");
        }
        DslToken target = cursor.next();
        if (target.type() != DslTokenType.TERM) {
            throw error(target, "필드 이름이 와야 한다");
        }
        return new FilterNode.Exists(requireField(target).name());
    }

    private FilterNode parseWordOperator(Cursor cursor, FieldDefinition field, DslToken operator)
            throws DslParseException {
        String word = operator.text().toUpperCase(Locale.ROOT);
        return switch (word) {
            case KEYWORD_IN -> parseIn(cursor, field, operator);
            case KEYWORD_CONTAINS -> match(field, MatchOp.CONTAINS, cursor.next(), operator);
            case KEYWORD_STARTS_WITH -> match(field, MatchOp.STARTS_WITH, cursor.next(), operator);
            default -> throw error(operator,
                    "비교 연산자가 와야 한다 (=, !=, <, <=, >, >=, :, IN, contains, starts_with)");
        };
    }

    private FilterNode parseIn(Cursor cursor, FieldDefinition field, DslToken operator)
            throws DslParseException {
        if (cursor.next().type() != DslTokenType.LEFT_PAREN) {
            throw error(operator, "IN 뒤에는 '(' 가 와야 한다");
        }
        List<Literal> values = new ArrayList<>();
        while (true) {
            values.add(literal(field, cursor.next()));
            DslToken separator = cursor.next();
            if (separator.type() == DslTokenType.RIGHT_PAREN) {
                return new FilterNode.In(field.name(), values);
            }
            if (separator.type() != DslTokenType.COMMA) {
                throw error(separator, "',' 또는 ')'가 와야 한다");
            }
            if (values.size() >= IrSchema.IN_VALUES_MAX_ITEMS) {
                throw error(separator, "IN의 값은 " + IrSchema.IN_VALUES_MAX_ITEMS + "개까지다");
            }
        }
    }

    /** {@code field : ...} 뒤를 읽는다. Lucene 문법과 겹치는 부분이다. */
    private FilterNode parseColonValue(Cursor cursor, FieldDefinition field, DslToken colon)
            throws DslParseException {
        DslToken value = cursor.next();
        if (value.type() == DslTokenType.LEFT_BRACKET || value.type() == DslTokenType.LEFT_BRACE) {
            return parseRange(cursor, field, value);
        }
        if (value.type() == DslTokenType.TERM && value.text().indexOf('*') >= 0) {
            return parseWildcard(field, value);
        }
        if (value.type() != DslTokenType.TERM && value.type() != DslTokenType.QUOTED) {
            throw error(colon, "':' 뒤에는 값이 와야 한다");
        }
        return new FilterNode.Compare(CompareOp.EQ, field.name(),
                literal(field, value));
    }

    /**
     * 와일드카드를 IR로 바꾼다. IR에는 와일드카드가 없고 {@code contains}·{@code starts_with}만 있다
     * (spec/ir/README.md §3.5: 바꾸는 일은 DSL 파서가 한다).
     *
     * <p>선행 와일드카드만 있는 {@code *x}(접미 일치)는 받지 않는다. IR v0에 {@code ends_with}가 없고,
     * 접미 일치는 어떤 인덱스도 쓸 수 없어 항상 전체 스캔이 된다. 거절 이유를 오류 메시지에 적는다.
     */
    private FilterNode parseWildcard(FieldDefinition field, DslToken value) throws DslParseException {
        String text = value.text();
        if (text.equals(UNBOUNDED)) {
            return new FilterNode.Exists(field.name());
        }
        boolean leading = text.charAt(0) == '*';
        boolean trailing = text.charAt(text.length() - 1) == '*';
        String inner = text.substring(leading ? 1 : 0, text.length() - (trailing ? 1 : 0));
        if (inner.indexOf('*') >= 0) {
            throw error(value, "와일드카드는 값의 앞이나 뒤에만 쓴다. 가운데 '*'는 IR v0에 없다");
        }
        if (inner.isEmpty()) {
            throw error(value, "와일드카드만으로는 조건이 되지 않는다. 필드 존재는 '" + field.name() + " : *'다");
        }
        if (leading && !trailing) {
            throw error(value, "접미 일치('*" + inner + "')는 v0에 없다. IR에 ends_with가 없고 인덱스를 쓸 수 "
                    + "없어 전체 스캔이 된다. '*" + inner + "*' 또는 '" + inner + "*'를 쓴다");
        }
        requireTextual(field, value);
        return new FilterNode.Match(leading ? MatchOp.CONTAINS : MatchOp.STARTS_WITH, field.name(), inner, false);
    }

    /** {@code field : [a TO b]} / <code>{a TO b}</code>. 대괄호는 경계를 포함하고 중괄호는 제외한다. */
    private FilterNode parseRange(Cursor cursor, FieldDefinition field, DslToken open)
            throws DslParseException {
        Optional<Literal> from = parseBound(cursor, field);
        DslToken toKeyword = cursor.next();
        if (toKeyword.type() != DslTokenType.TERM || !toKeyword.text().equalsIgnoreCase(KEYWORD_TO)) {
            throw error(toKeyword, "범위의 두 경계 사이에는 TO가 와야 한다");
        }
        Optional<Literal> to = parseBound(cursor, field);
        DslToken close = cursor.next();
        boolean includeTo = switch (close.type()) {
            case RIGHT_BRACKET -> true;
            case RIGHT_BRACE -> false;
            default -> throw error(close, "범위는 ']' 또는 '}'로 닫는다");
        };
        if (from.isEmpty() && to.isEmpty()) {
            throw error(open, "범위의 두 경계가 모두 비어 있다. 한쪽은 값이어야 한다");
        }
        if (!field.ordered()) {
            throw typeError(open, field, "범위 비교를 쓸 수 없는 타입이다");
        }
        // 경계가 없는 쪽의 포함 여부는 뜻이 없다. 기본값으로 두어 IR에 쓰이지 않게 한다.
        return new FilterNode.Range(field.name(), from, to,
                from.isEmpty() || open.type() == DslTokenType.LEFT_BRACKET,
                to.isPresent() && includeTo);
    }

    private Optional<Literal> parseBound(Cursor cursor, FieldDefinition field) throws DslParseException {
        DslToken token = cursor.next();
        if (token.type() == DslTokenType.TERM && token.text().equals(UNBOUNDED)) {
            return Optional.empty();
        }
        return Optional.of(literal(field, token, true));
    }

    private FilterNode compare(FieldDefinition field, CompareOp op,
            DslToken value, DslToken operator) throws DslParseException {
        if (op.requiresOrdering() && !field.ordered()) {
            throw typeError(operator, field, "순서 비교를 쓸 수 없는 타입이다");
        }
        if (value.type() == DslTokenType.TERM && value.text().indexOf('*') >= 0) {
            throw error(value, "와일드카드는 ':' 또는 contains·starts_with에서만 쓴다");
        }
        return new FilterNode.Compare(op, field.name(), literal(field, value, op.requiresOrdering()));
    }

    private FilterNode match(FieldDefinition field, MatchOp op, DslToken value, DslToken operator)
            throws DslParseException {
        requireTextual(field, operator);
        if (value.type() != DslTokenType.TERM && value.type() != DslTokenType.QUOTED) {
            throw error(value, "부분 일치의 값이 와야 한다");
        }
        String text = value.text();
        if (text.isEmpty() || text.length() > IrSchema.MATCH_VALUE_MAX_LENGTH) {
            throw error(value, "부분 일치 값의 길이는 1~" + IrSchema.MATCH_VALUE_MAX_LENGTH + "자다");
        }
        return new FilterNode.Match(op, field.name(), text, false);
    }

    private Literal literal(FieldDefinition field, DslToken token) throws DslParseException {
        return literal(field, token, false);
    }

    /**
     * 토큰을 좌변 필드의 타입에 맞는 리터럴로 바꾼다.
     *
     * <p>타입이 맞지 않으면 {@code field-type-mismatch}로 거절한다. 비슷한 타입으로 바꿔 넘기지 않는다
     * (잘못된 결과를 조용히 내놓는 것보다 거절이 낫다).
     *
     * <p>타입이 여럿인 필드(모듈마다 타입이 다른 장비 고유 칸)는 {@code types} 순서로 시도해 처음 맞는 타입을 쓴다.
     * 모두 맞지 않으면 첫 타입의 이유로 거절한다. 타입 불일치가 아닌 오류(문자열 길이 초과 등)는 바로 던진다.
     *
     * @param orderedOnly 순서 비교·범위의 값이면 true. 순서 비교가 되는 타입만 시도한다
     */
    private Literal literal(FieldDefinition field, DslToken token, boolean orderedOnly)
            throws DslParseException {
        if (token.type() != DslTokenType.TERM && token.type() != DslTokenType.QUOTED) {
            throw error(token, "값이 와야 한다");
        }
        DslParseException firstMismatch = null;
        for (FieldType candidate : field.types()) {
            if (orderedOnly && !candidate.ordered()) {
                continue;
            }
            try {
                return literalOf(candidate, field, token);
            } catch (DslParseException e) {
                if (!ProblemTypes.FIELD_TYPE_MISMATCH.equals(e.problemType())) {
                    throw e;
                }
                if (firstMismatch == null) {
                    firstMismatch = e;
                }
            }
        }
        if (firstMismatch != null) {
            throw firstMismatch;
        }
        // orderedOnly인데 순서 비교가 되는 타입이 없다. 호출자가 먼저 field.ordered()를 보므로 오지 않지만
        // 조용히 다른 타입으로 넘기지 않는다.
        throw typeError(token, field, "순서 비교를 쓸 수 없는 타입이다");
    }

    private Literal literalOf(FieldType type, FieldDefinition field, DslToken token) throws DslParseException {
        String text = token.text();
        return switch (type) {
            case STRING, STRING_LIST -> {
                if (text.length() > IrSchema.STRING_LITERAL_MAX_LENGTH) {
                    throw error(token, "문자열 값은 " + IrSchema.STRING_LITERAL_MAX_LENGTH + "자 이하다");
                }
                yield Literal.ofString(text);
            }
            case INT32, INT64, INT64_LIST -> {
                try {
                    yield Literal.ofInt64(Long.parseLong(text));
                } catch (NumberFormatException e) {
                    throw typeError(token, field, "정수를 적어야 한다");
                }
            }
            case DOUBLE -> {
                try {
                    yield Literal.ofDouble(Double.parseDouble(text));
                } catch (NumberFormatException e) {
                    throw typeError(token, field, "수를 적어야 한다");
                }
            }
            case BOOL -> {
                if (text.equalsIgnoreCase("true")) {
                    yield Literal.ofBool(true);
                }
                if (text.equalsIgnoreCase("false")) {
                    yield Literal.ofBool(false);
                }
                throw typeError(token, field, "true 또는 false를 적어야 한다");
            }
            case IP -> {
                try {
                    yield Literal.ofIp(IpAddress.parse(text));
                } catch (IllegalArgumentException e) {
                    throw typeError(token, field, "IP 주소를 적어야 한다. IPv6는 따옴표로 감싼다");
                }
            }
            case COUNTRY -> {
                if (!COUNTRY.matcher(text).matches()) {
                    throw typeError(token, field, "국가 코드 2자리 대문자를 적어야 한다 (예: KR)");
                }
                yield Literal.ofCountry(text);
            }
            case TIMESTAMP -> {
                try {
                    yield Literal.ofTimestamp(
                            OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant());
                } catch (DateTimeParseException e) {
                    throw typeError(token, field,
                            "RFC 3339 시각을 따옴표로 감싸 적어야 한다 (예: \"2026-12-01T00:00:00Z\")");
                }
            }
        };
    }

    private void requireTextual(FieldDefinition field, DslToken at) throws DslParseException {
        if (!field.textual()) {
            throw typeError(at, field, "부분 일치는 문자열 필드에만 쓴다");
        }
    }

    private FieldDefinition requireField(DslToken name) throws DslParseException {
        Optional<FieldDefinition> field = fields.find(name.text());
        if (field.isEmpty()) {
            throw new DslParseException(ProblemTypes.UNKNOWN_FIELD, "모르는 필드 이름이다",
                    List.of(new DslError(name.line(), name.column(), "모르는 필드 이름이다",
                            SafeText.safe(name.text()))));
        }
        return field.get();
    }

    private void requireDepth(Cursor cursor, int depth) throws DslParseException {
        if (depth > limits.maxFilterDepth()) {
            throw tooComplex(cursor.peek(), "조건의 중첩 깊이 상한은 " + limits.maxFilterDepth() + "단이다");
        }
    }

    /**
     * 깊이·노드 수 상한 초과.
     *
     * <p>일반 파싱 오류와 유형을 나누는 이유: 문법은 맞고 <b>크기만 과한</b> 질의다. 등록부가
     * 그 둘에 다른 유형을 준다 (spec/openapi/common.yaml §1의 {@code query-too-complex}).
     */
    static DslParseException tooComplex(DslToken at, String reason) {
        return new DslParseException(ProblemTypes.QUERY_TOO_COMPLEX, reason,
                List.of(new DslError(at.line(), at.column(), reason, SafeText.safe(at.text()))));
    }

    private DslParseException typeError(DslToken at, FieldDefinition field, String reason) {
        String detail = field.name() + "은(는) " + field.typeLabel() + " 필드다. " + reason;
        return new DslParseException(ProblemTypes.FIELD_TYPE_MISMATCH, detail,
                List.of(new DslError(at.line(), at.column(), detail, SafeText.safe(at.text()))));
    }

    private static DslParseException error(DslToken at, String reason) {
        return new DslParseException(ProblemTypes.DSL_PARSE_ERROR, reason,
                List.of(new DslError(at.line(), at.column(), reason, SafeText.safe(at.text()))));
    }

    /**
     * 토큰 목록 위의 위치와 지금까지 만든 노드 수.
     *
     * <p>노드 수를 파서가 세는 이유: 상한을 넘는 트리를 <b>만들기 전에</b> 멈춰야 한다. 다 만들고 나서
     * 검증기가 세면 이미 메모리를 쓴 뒤다.
     */
    private static final class Cursor {

        private final List<DslToken> tokens;
        private int index;
        private int nodes;

        Cursor(List<DslToken> tokens) {
            this.tokens = tokens;
        }

        DslToken peek() {
            return tokens.get(index);
        }

        DslToken next() {
            DslToken token = tokens.get(index);
            if (token.type() != DslTokenType.END) {
                index++;
            }
            return token;
        }

        boolean peekKeyword(String keyword) {
            DslToken token = peek();
            return token.type() == DslTokenType.TERM && token.text().equalsIgnoreCase(keyword);
        }

        void countNode(QueryLimits limits, DslToken at) throws DslParseException {
            if (++nodes > limits.maxFilterNodes()) {
                throw DslParser.tooComplex(at, "조건의 노드 수 상한은 " + limits.maxFilterNodes() + "개다");
            }
        }
    }
}
