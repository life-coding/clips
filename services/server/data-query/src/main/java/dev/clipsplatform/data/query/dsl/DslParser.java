package dev.clipsplatform.data.query.dsl;

// 검색 DSL → 필터 IR. 손으로 쓴 재귀 하강 파서다.
// 문법·오류 위치·Lucene 호환 범위는 spec/dsl/README.md(v1, S17)가 정한다.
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
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.MatchOp;
import dev.clipsplatform.data.query.ir.PatternOp;
import dev.clipsplatform.data.query.ir.TextPattern;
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
 * <p>필드 없이 값만 넣은 자리(맨 값, spec/dsl/README.md §11 — J42)는 값 모양으로 후보 필드를 골라 or 묶음으로 바꾼다({@link BareValueRules}).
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
    private static final String KEYWORD_ENDS_WITH = "ENDS_WITH";
    private static final String KEYWORD_WILDCARD = "WILDCARD";
    private static final String KEYWORD_REGEX = "REGEX";

    /** 연산자 자리 오류에 적는 목록. */
    private static final String OPERATORS =
            "=, !=, <, <=, >, >=, :, IN, contains, starts_with, ends_with, wildcard, regex, ~";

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
        return parseDetailed(dsl).filter();
    }

    /**
     * 해석 결과와 맨 값(spec/dsl/README.md §11)의 해석. {@code POST /api/v1/query/parse}가 쓴다.
     *
     * @param filter 필터. 조건이 없으면 빈 값
     * @param bareValues 맨 값마다 어느 필드에서 찾았는지(입력 순서). 없으면 빈 목록
     */
    public record Parsed(Optional<FilterNode> filter, List<BareValue> bareValues) {
        public Parsed {
            bareValues = List.copyOf(bareValues);
        }
    }

    /**
     * 맨 값 하나 (data-query.yaml {@code BareValue}).
     *
     * @param value 따옴표를 푼 값 글
     * @param shape 모양
     * @param line 줄(1부터)
     * @param column 원문 첫 글자의 열(UTF-16, 1부터, 따옴표 포함)
     * @param length 원문 길이(UTF-16, 따옴표 포함)
     * @param fields 실제로 찾은 필드(표 순서)
     */
    public record BareValue(String value, BareValueRules.Shape shape, int line, int column, int length,
            List<String> fields) {
        public BareValue {
            fields = List.copyOf(fields);
        }
    }

    /**
     * {@link #parse(String)}와 같고 맨 값의 해석을 함께 돌려준다.
     *
     * @throws DslParseException 해석할 수 없다
     */
    public Parsed parseDetailed(String dsl) throws DslParseException {
        if (dsl.length() > limits.maxDslLength()) {
            throw new DslParseException(ProblemTypes.DSL_PARSE_ERROR,
                    "DSL이 너무 길다",
                    List.of(new DslError(1, limits.maxDslLength(),
                            "DSL 길이 상한은 " + limits.maxDslLength() + "자다", "")));
        }
        List<DslToken> tokens = new DslLexer(dsl).tokenize();
        Cursor cursor = new Cursor(tokens);
        if (cursor.peek().type() == DslTokenType.END) {
            return new Parsed(Optional.empty(), List.of());
        }
        FilterNode node = parseOr(cursor, 1);
        DslToken trailing = cursor.peek();
        if (trailing.type() != DslTokenType.END) {
            // 맨 값 바로 뒤라면 사용자는 필드 조건을 쓰려다 연산자를 틀렸을 수도 있다(`action like deny`). 두 갈래를 다 알린다.
            throw error(trailing, cursor.endedWithBare()
                    ? "조건이 끝난 뒤에 내용이 더 있다. AND 또는 OR가 와야 한다 — 필드 조건이면 비교 연산자가 와야 한다 (" + OPERATORS + ")"
                    : "조건이 끝난 뒤에 내용이 더 있다. AND 또는 OR가 와야 한다");
        }
        return new Parsed(Optional.of(node), cursor.bareValues());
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
        if (isBare(cursor)) {
            return parseBare(cursor);
        }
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
            case TILDE -> parseRegexLiteral(cursor, field, operator);
            default -> throw error(operator, "비교 연산자가 와야 한다 (" + OPERATORS + ")");
        };
    }

    /**
     * 지금 자리가 맨 값인가(§11.1): 따옴표 글이거나, 낱말 뒤에 연산자가 오지 않는다. {@code _exists_}와 묶음 키워드는 맨 값이 아니다.
     */
    private static boolean isBare(Cursor cursor) {
        DslToken token = cursor.peek();
        if (token.type() == DslTokenType.QUOTED) {
            return true;
        }
        if (token.type() != DslTokenType.TERM || token.text().equals(EXISTS_FUNCTION)
                || token.text().equalsIgnoreCase(KEYWORD_AND) || token.text().equalsIgnoreCase(KEYWORD_OR)
                || token.text().equalsIgnoreCase(KEYWORD_NOT)) {
            return false;
        }
        return !startsOperator(cursor.peekAhead(1));
    }

    private static boolean startsOperator(DslToken token) {
        return switch (token.type()) {
            case COLON, EQUAL, NOT_EQUAL, LESS, LESS_OR_EQUAL, GREATER, GREATER_OR_EQUAL, TILDE -> true;
            case TERM -> {
                String word = token.text().toUpperCase(Locale.ROOT);
                yield word.equals(KEYWORD_IN) || word.equals(KEYWORD_CONTAINS) || word.equals(KEYWORD_STARTS_WITH)
                        || word.equals(KEYWORD_ENDS_WITH) || word.equals(KEYWORD_WILDCARD) || word.equals(KEYWORD_REGEX);
            }
            default -> false;
        };
    }

    /**
     * 맨 값 하나를 후보 필드의 or 묶음으로 바꾼다(§11.3). 모양은 하나만 쓰고, 지금 필드 목록에 없는 후보는 건너뛴다.
     */
    private FilterNode parseBare(Cursor cursor) throws DslParseException {
        DslToken token = cursor.next();
        String value = token.text();
        if (token.type() == DslTokenType.TERM && (value.indexOf('*') >= 0 || value.indexOf('?') >= 0)) {
            throw error(token, "필드 없는 값에는 무늬(*, ?)를 쓸 수 없다. 'url : login*'처럼 필드를 적거나, 글자 그대로면 따옴표로 감싼다");
        }
        if (value.isEmpty() || value.length() > BareValueRules.MAX_VALUE_LENGTH) {
            throw error(token, "필드 없는 값의 길이는 1~" + BareValueRules.MAX_VALUE_LENGTH + "자다");
        }
        BareValueRules.Shape shape = BareValueRules.classify(value);
        if (shape.candidates().isEmpty()) {
            throw error(token, shape.reason());
        }
        List<FilterNode> nodes = new ArrayList<>();
        List<String> used = new ArrayList<>();
        for (BareValueRules.Candidate candidate : shape.candidates()) {
            Optional<FieldDefinition> field = fields.find(candidate.field());
            if (field.isEmpty()) {
                continue;
            }
            cursor.countNode(limits, token);
            nodes.add(bareNode(field.get(), candidate.match(), token));
            used.add(field.get().name());
        }
        if (nodes.isEmpty()) {
            throw error(token, "이 값(" + shape.label() + ")을 찾을 필드가 지금 필드 목록에 없다. 필드를 적는다");
        }
        cursor.addBare(new BareValue(value, shape, token.line(), token.column(), token.sourceLength(), used));
        if (nodes.size() == 1) {
            return nodes.get(0);
        }
        cursor.countNode(limits, token);
        return new FilterNode.Or(nodes);
    }

    private FilterNode bareNode(FieldDefinition field, BareValueRules.Match match, DslToken token)
            throws DslParseException {
        return switch (match) {
            case EQ -> new FilterNode.Compare(CompareOp.EQ, field.name(), literal(field, token));
            case CONTAINS -> match(field, MatchOp.CONTAINS, token, token);
            case CIDR_RANGE -> {
                IpAddress[] bounds = BareValueRules.cidrBounds(token.text());
                yield new FilterNode.Range(field.name(), Optional.of(Literal.ofIp(bounds[0])),
                        Optional.of(Literal.ofIp(bounds[1])), true, true);
            }
        };
    }

    /** {@code field ~ /…/}. 렉서가 {@code ~} 바로 뒤의 {@code /…/}를 {@code REGEX} 토큰으로 읽어 둔다. */
    private FilterNode parseRegexLiteral(Cursor cursor, FieldDefinition field, DslToken tilde)
            throws DslParseException {
        DslToken value = cursor.next();
        if (value.type() != DslTokenType.REGEX) {
            throw error(value.type() == DslTokenType.END ? tilde : value, "'~' 뒤에는 정규식 글 /…/가 와야 한다");
        }
        return pattern(cursor, field, PatternOp.REGEX, value, tilde);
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
            case KEYWORD_ENDS_WITH -> match(field, MatchOp.ENDS_WITH, cursor.next(), operator);
            case KEYWORD_WILDCARD -> patternOperand(cursor, field, PatternOp.WILDCARD, operator);
            case KEYWORD_REGEX -> patternOperand(cursor, field, PatternOp.REGEX, operator);
            default -> throw error(operator, "비교 연산자가 와야 한다 (" + OPERATORS + ")");
        };
    }

    /** {@code field wildcard …} / {@code field regex …}. 우변(맨 낱말·따옴표)을 푼 글이 IR 무늬다(spec/dsl §3.2). */
    private FilterNode patternOperand(Cursor cursor, FieldDefinition field, PatternOp op, DslToken operator)
            throws DslParseException {
        DslToken value = cursor.next();
        if (value.type() != DslTokenType.TERM && value.type() != DslTokenType.QUOTED) {
            throw error(value.type() == DslTokenType.END ? operator : value, "무늬가 와야 한다");
        }
        return pattern(cursor, field, op, value, operator);
    }

    /**
     * 무늬 노드를 만든다. 무늬 문법·상한은 IR 검사기와 같은 {@link TextPattern}이 보고(spec/ir 4.18·4.19), 오류 위치(무늬 안 코드
     * 포인트 번호)를 DSL 글의 열로 되짚는다 — 검색창이 그 글자를 가리킨다(spec/dsl §6).
     */
    private FilterNode pattern(Cursor cursor, FieldDefinition field, PatternOp op, DslToken value, DslToken operator)
            throws DslParseException {
        requireTextual(field, operator);
        cursor.countPattern(value);
        String text = value.text();
        try {
            TextPattern.compile(op, text, "");
        } catch (IrException e) {
            int position = TextPattern.errorPosition(e);
            if (position < 0) {
                // 길이처럼 위치가 없는 오류는 토큰을 가리킨다.
                throw error(value, TextPattern.errorReason(e));
            }
            int length = text.codePointCount(0, text.length());
            int column;
            String reason;
            if (position >= length) {
                // 무늬 끝에서 알게 된 오류(닫히지 않은 '(' 등): 마지막 글자 바로 뒤를 가리킨다.
                column = value.columnOf(text.offsetByCodePoints(0, length - 1)) + 1;
                reason = "무늬 끝: " + TextPattern.errorReason(e);
            } else {
                column = value.columnOf(text.offsetByCodePoints(0, position));
                reason = "무늬 " + (position + 1) + "번째 글자: " + TextPattern.errorReason(e);
            }
            String type = ProblemTypes.QUERY_TOO_COMPLEX.equals(e.problemType())
                    ? ProblemTypes.QUERY_TOO_COMPLEX : ProblemTypes.INVALID_PATTERN;
            throw new DslParseException(type, reason,
                    List.of(new DslError(value.line(), column, reason, SafeText.safe(text))));
        }
        return new FilterNode.Pattern(op, field.name(), text, false);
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
        if (value.type() == DslTokenType.TERM && (value.text().indexOf('*') >= 0 || value.text().indexOf('?') >= 0)) {
            return parseWildcard(cursor, field, value, colon);
        }
        if (value.type() != DslTokenType.TERM && value.type() != DslTokenType.QUOTED) {
            throw error(colon, "':' 뒤에는 값이 와야 한다");
        }
        return new FilterNode.Compare(CompareOp.EQ, field.name(),
                literal(field, value));
    }

    /**
     * {@code :} 뒤 따옴표 없는 낱말의 짧은 표기(spec/dsl/README.md §3.1 분류표). 앞의 셋은 v0 그대로다.
     *
     * <ul>
     *   <li>{@code *} 하나 → {@code exists}, {@code *}만 둘 이상 → 오류</li>
     *   <li>{@code ?} 없이 {@code *}가 끝에만 → {@code starts_with}, 앞뒤에만 → {@code contains}, 앞에만 → {@code ends_with}</li>
     *   <li>그 밖({@code *}가 가운데, {@code ?}가 하나라도) → {@code wildcard} — 무늬는 낱말 그대로, 값 전체에 맞춘다</li>
     * </ul>
     *
     * <p>{@code *suf}를 {@code wildcard}가 아닌 {@code ends_with}로 두는 이유: {@code contains}·{@code starts_with}와 같은 계열이고 엔진이
     * 자동자 없이 돈다(S17 결정 2).
     */
    private FilterNode parseWildcard(Cursor cursor, FieldDefinition field, DslToken value, DslToken colon)
            throws DslParseException {
        String text = value.text();
        if (text.equals(UNBOUNDED)) {
            return new FilterNode.Exists(field.name());
        }
        if (text.chars().allMatch(c -> c == '*')) {
            throw error(value, "와일드카드만으로는 조건이 되지 않는다. 필드 존재는 '" + field.name() + " : *'다");
        }
        if (text.indexOf('?') < 0) {
            boolean leading = text.charAt(0) == '*';
            boolean trailing = text.charAt(text.length() - 1) == '*';
            String inner = text.substring(leading ? 1 : 0, text.length() - (trailing ? 1 : 0));
            if (!inner.isEmpty() && inner.indexOf('*') < 0) {
                requireTextual(field, value);
                if (inner.length() > IrSchema.MATCH_VALUE_MAX_LENGTH) {
                    throw error(value, "부분 일치 값의 길이는 1~" + IrSchema.MATCH_VALUE_MAX_LENGTH + "자다");
                }
                MatchOp op = leading && trailing ? MatchOp.CONTAINS : leading ? MatchOp.ENDS_WITH : MatchOp.STARTS_WITH;
                return new FilterNode.Match(op, field.name(), inner, false);
            }
        }
        return pattern(cursor, field, PatternOp.WILDCARD, value, colon);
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
            throw error(value, "와일드카드는 ':' 뒤 맨 낱말이나 wildcard 연산자에서만 쓴다. 글자 '*'는 따옴표로 감싼다");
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
        private int patterns;
        /** 맨 값 해석(§11.5). 노드 수 상한이 개수를 막는다(맨 값 하나가 노드 하나 이상). */
        private final List<BareValue> bare = new ArrayList<>();
        /** 마지막으로 읽은 조건이 맨 값이었던 토큰 위치. 뒤따른 군더더기 오류의 안내에 쓴다. */
        private int lastBareEnd = -1;

        Cursor(List<DslToken> tokens) {
            this.tokens = tokens;
        }

        DslToken peekAhead(int offset) {
            return tokens.get(Math.min(index + offset, tokens.size() - 1));
        }

        void addBare(BareValue value) {
            bare.add(value);
            lastBareEnd = index;
        }

        List<BareValue> bareValues() {
            return bare;
        }

        boolean endedWithBare() {
            return lastBareEnd == index;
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

        /** 질의 하나의 무늬 노드(wildcard·regex — 짧은 표기에서 나온 것 포함) 수 상한(spec/ir 4.19, spec/dsl §5). */
        void countPattern(DslToken at) throws DslParseException {
            if (++patterns > TextPattern.MAX_PATTERN_NODES) {
                throw DslParser.tooComplex(at,
                        "질의 하나의 무늬(wildcard·regex) 조건은 " + TextPattern.MAX_PATTERN_NODES + "개까지다");
            }
        }

        void countNode(QueryLimits limits, DslToken at) throws DslParseException {
            if (++nodes > limits.maxFilterNodes()) {
                throw DslParser.tooComplex(at, "조건의 노드 수 상한은 " + limits.maxFilterNodes() + "개다");
            }
        }
    }
}
