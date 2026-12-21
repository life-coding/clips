package dev.clipsplatform.data.lucene;

// IR 필터 → Lucene 질의. 뜻의 기준은 spec/ir/README.md §3과 기준 구현(data-query의 MemoryFilter·MemoryValue)이다.
// 여기 결과가 기준 구현과 다르면 이 파일이 틀린 것이다(query-engine.md §6.1). 대조는 InMemoryParityTest가 한다.
//
// 핵심 규칙:
// - 값이 없는 필드에 대한 비교는 모두 거짓(§3.1). 그래서 ne = "있고 다르다" = exists AND NOT eq.
// - 타입이 맞지 않는 비교는 거짓이다(예외가 아니다). 리터럴 타입과 비교할 수 있는 저장 타입만 골라 묻는다.

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.MatchOp;
import dev.clipsplatform.data.query.ir.TextPattern;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.apache.lucene.document.DoubleField;
import org.apache.lucene.document.KeywordField;
import org.apache.lucene.document.LongField;
import org.apache.lucene.document.LongPoint;
import org.apache.lucene.index.Term;
import org.apache.lucene.search.BooleanClause;
import org.apache.lucene.search.BooleanQuery;
import org.apache.lucene.search.MatchAllDocsQuery;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.PrefixQuery;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.RegexpQuery;
import org.apache.lucene.search.TermInSetQuery;
import org.apache.lucene.search.TermQuery;
import org.apache.lucene.search.TermRangeQuery;
import org.apache.lucene.search.WildcardQuery;
import org.apache.lucene.util.BytesRef;
import org.apache.lucene.util.automaton.Operations;
import org.apache.lucene.util.automaton.RegExp;
import org.apache.lucene.util.automaton.TooComplexToDeterminizeException;

/** 필터 번역기. 상태가 없고 스레드 안전하다. */
final class FilterTranslator {

    /** long으로 나타낼 수 있는 double 경계. 이보다 크거나 같으면 long 범위 밖이다(2^63). */
    private static final double LONG_RANGE_END = 0x1p63;

    private final FieldCatalog catalog;

    FilterTranslator(FieldCatalog catalog) {
        this.catalog = catalog;
    }

    Query translate(FilterNode node) {
        return switch (node) {
            case FilterNode.And and -> all(and.nodes());
            case FilterNode.Or or -> any(or.nodes());
            case FilterNode.Not not -> not(translate(not.node()));
            case FilterNode.Exists exists -> exists(exists.field());
            case FilterNode.Compare compare -> compare(compare);
            case FilterNode.In in -> in(in.field(), in.values());
            case FilterNode.Range range -> range(range.field(), range.from(), range.includeFrom(), range.to(),
                    range.includeTo());
            case FilterNode.Match match -> match(match);
            case FilterNode.Pattern pattern -> pattern(pattern);
        };
    }

    /** 필터에 {@code contains}가 있는가. 용어 사전 전체를 훑으므로 경고를 남긴다(query-engine.md §5.2). */
    static boolean hasContains(FilterNode node) {
        return switch (node) {
            case FilterNode.Match match -> match.matchOp() == MatchOp.CONTAINS || match.matchOp() == MatchOp.ENDS_WITH;
            case FilterNode.Pattern ignored -> true;
            case FilterNode.And and -> and.nodes().stream().anyMatch(FilterTranslator::hasContains);
            case FilterNode.Or or -> or.nodes().stream().anyMatch(FilterTranslator::hasContains);
            case FilterNode.Not not -> hasContains(not.node());
            case FilterNode.Compare ignored -> false;
            case FilterNode.In ignored -> false;
            case FilterNode.Range ignored -> false;
            case FilterNode.Exists ignored -> false;
        };
    }

    private Query all(List<FilterNode> nodes) {
        BooleanQuery.Builder builder = new BooleanQuery.Builder();
        for (FilterNode child : nodes) {
            builder.add(translate(child), BooleanClause.Occur.FILTER);
        }
        return builder.build();
    }

    private Query any(List<FilterNode> nodes) {
        List<Query> options = new ArrayList<>(nodes.size());
        for (FilterNode child : nodes) {
            options.add(translate(child));
        }
        return anyOf(options);
    }

    /** 2값 논리의 부정: 값이 없어 거짓이던 문서도 참이 된다(§3.2). */
    private static Query not(Query query) {
        return new BooleanQuery.Builder()
                .add(MatchAllDocsQuery.INSTANCE, BooleanClause.Occur.FILTER)
                .add(query, BooleanClause.Occur.MUST_NOT)
                .build();
    }

    private static Query exists(String field) {
        return new TermQuery(new Term(LuceneFields.PRESENT, field));
    }

    private Query compare(FilterNode.Compare compare) {
        String field = compare.field();
        Literal value = compare.value();
        return switch (compare.compareOp()) {
            case EQ -> equal(field, value);
            // ne는 "값이 있고 같지 않다". 타입이 맞지 않는 값도 "같지 않다"이므로 참이다(MemoryFilter와 같다).
            case NE -> new BooleanQuery.Builder()
                    .add(exists(field), BooleanClause.Occur.FILTER)
                    .add(equal(field, value), BooleanClause.Occur.MUST_NOT)
                    .build();
            case LT -> range(field, Optional.empty(), false, Optional.of(value), false);
            case LTE -> range(field, Optional.empty(), false, Optional.of(value), true);
            case GT -> range(field, Optional.of(value), false, Optional.empty(), false);
            case GTE -> range(field, Optional.of(value), true, Optional.empty(), false);
        };
    }

    // --- 같음 ----------------------------------------------------------------

    /**
     * 리터럴과 같은 값을 가진 문서. 비교할 수 있는 저장 타입마다 묻고 합친다(MemoryValue.equalsLiteral).
     *
     * <p>문자열·국가는 필드의 collation을 따른다(H5, {@link StringEquality}). 색인이 넣어 둔 비교 키
     * ({@code eq.} 필드, DocumentBuilder)를 리터럴의 키로 찾는다. 키가 원래 값과 같은 규칙이면 원래 값 필드를 본다.
     */
    private Query equal(String name, Literal literal) {
        StringEquality rule = catalog.equality(name);
        List<Query> options = new ArrayList<>();
        for (FieldValueType stored : catalog.types(name)) {
            equalFor(name, stored, literal, rule).ifPresent(options::add);
        }
        return anyOf(options);
    }

    private static Optional<Query> equalFor(String name, FieldValueType stored, Literal literal,
            StringEquality rule) {
        String field = LuceneFields.typed(stored, name);
        return switch (literal.type()) {
            case STRING -> switch (stored) {
                case STRING, STRING_LIST -> Optional.of(textEquals(name, stored, literal.stringValue(), rule));
                default -> Optional.empty();
            };
            case INT64 -> switch (stored) {
                case INT32, INT64 -> Optional.of(LongField.newExactQuery(field, literal.longValue()));
                case INT64_LIST -> Optional.of(LongPoint.newExactQuery(field, literal.longValue()));
                case DOUBLE -> Optional.of(doubleEquals(field, (double) literal.longValue()));
                default -> Optional.empty();
            };
            case DOUBLE -> switch (stored) {
                case DOUBLE -> Optional.of(doubleEquals(field, literal.doubleValue()));
                case INT32, INT64 -> Optional.of(longEqualsDouble(field, literal.doubleValue()));
                default -> Optional.empty();
            };
            case BOOL -> stored == FieldValueType.BOOL
                    ? Optional.of(LongField.newExactQuery(field, literal.boolValue() ? 1 : 0)) : Optional.empty();
            case IP -> stored == FieldValueType.IP
                    ? Optional.of(KeywordField.newExactQuery(field, LuceneFields.ipKey(literal.ipValue().bytes())))
                    : Optional.empty();
            case COUNTRY -> stored == FieldValueType.COUNTRY
                    ? Optional.of(textEquals(name, stored, literal.stringValue(), rule)) : Optional.empty();
            case TIMESTAMP -> stored == FieldValueType.TIMESTAMP
                    ? Optional.of(LongField.newExactQuery(field, LuceneQueries.micros(literal.timestampValue())))
                    : Optional.empty();
            case CIDR -> Optional.empty(); // IrReader가 cidr를 받지 않는다(S28 계약만, 엔진 미지원)
        };
    }

    /** 문자열 같음 하나. 목록({@code STRING_LIST})은 원소 용어마다 색인돼 있어 같은 질의가 "원소 중 하나"가 된다. */
    private static Query textEquals(String name, FieldValueType stored, String literal, StringEquality rule) {
        if (rule.identity(stored)) {
            return new TermQuery(new Term(LuceneFields.typed(stored, name), literal));
        }
        return new TermQuery(new Term(LuceneFields.equalityKey(stored, name), rule.key(stored, literal)));
    }

    /** 문자열 {@code in}. 키가 겹치는 리터럴({@code Allow}·{@code allow})은 한 용어로 모은다. */
    private static Query textIn(String name, FieldValueType stored, List<Literal> values, StringEquality rule) {
        if (rule.identity(stored)) {
            return new TermInSetQuery(LuceneFields.typed(stored, name), bytes(values, Literal::stringValue));
        }
        Set<String> keys = new LinkedHashSet<>();
        for (Literal value : values) {
            keys.add(rule.key(stored, value.stringValue()));
        }
        return new TermInSetQuery(LuceneFields.equalityKey(stored, name),
                keys.stream().map(BytesRef::new).toList());
    }

    /** double의 같음은 {@code ==}다: 0.0과 -0.0은 같다(MemoryValue). 색인은 둘을 다른 값으로 두므로 둘 다 찾는다. */
    private static Query doubleEquals(String field, double value) {
        if (value == 0.0) {
            return DoubleField.newRangeQuery(field, -0.0, 0.0);
        }
        return DoubleField.newExactQuery(field, value);
    }

    /** 정수 필드와 double 리터럴의 같음: 리터럴이 정수 값이고 long 범위일 때만 맞는 값이 있다. */
    private static Query longEqualsDouble(String field, double value) {
        if (value != Math.rint(value) || value >= LONG_RANGE_END || value < -LONG_RANGE_END) {
            return new MatchNoDocsQuery("정수 필드는 정수가 아닌 double과 같을 수 없다");
        }
        return LongField.newExactQuery(field, (long) value);
    }

    /**
     * {@code in}: 값 목록 중 하나와 같다. 값마다 절을 만들지 않고 집합 질의 하나로 묻는다 — 목록이 4096개까지 올 수
     * 있어(IrSchema.IN_VALUES_MAX_ITEMS) 절을 늘어놓으면 Lucene의 절 수 상한에 걸린다. 리터럴은 모두 같은 타입이다
     * (검증기가 본다, spec/ir/README.md §4.2).
     */
    private Query in(String name, List<Literal> values) {
        StringEquality rule = catalog.equality(name);
        List<Query> options = new ArrayList<>();
        for (FieldValueType stored : catalog.types(name)) {
            inFor(name, stored, values, rule).ifPresent(options::add);
        }
        return anyOf(options);
    }

    private static Optional<Query> inFor(String name, FieldValueType stored, List<Literal> values,
            StringEquality rule) {
        String field = LuceneFields.typed(stored, name);
        return switch (values.get(0).type()) {
            case STRING -> switch (stored) {
                case STRING, STRING_LIST -> Optional.of(textIn(name, stored, values, rule));
                default -> Optional.empty();
            };
            case COUNTRY -> stored == FieldValueType.COUNTRY
                    ? Optional.of(textIn(name, stored, values, rule))
                    : Optional.empty();
            case IP -> stored == FieldValueType.IP
                    ? Optional.of(KeywordField.newSetQuery(field,
                            values.stream().map(l -> LuceneFields.ipKey(l.ipValue().bytes())).toList()))
                    : Optional.empty();
            case TIMESTAMP -> stored == FieldValueType.TIMESTAMP
                    ? Optional.of(LongField.newSetQuery(field, longs(values,
                            l -> LuceneQueries.micros(l.timestampValue()))))
                    : Optional.empty();
            case BOOL -> stored == FieldValueType.BOOL
                    ? Optional.of(LongField.newSetQuery(field, longs(values, l -> l.boolValue() ? 1L : 0L)))
                    : Optional.empty();
            case INT64 -> switch (stored) {
                case INT32, INT64 -> Optional.of(LongField.newSetQuery(field, longs(values, Literal::longValue)));
                case INT64_LIST -> Optional.of(LongPoint.newSetQuery(field, longs(values, Literal::longValue)));
                case DOUBLE -> Optional.of(DoubleField.newSetQuery(field,
                        doubles(values.stream().map(l -> (double) l.longValue()).toList())));
                default -> Optional.empty();
            };
            case DOUBLE -> switch (stored) {
                case DOUBLE -> Optional.of(DoubleField.newSetQuery(field,
                        doubles(values.stream().map(Literal::doubleValue).toList())));
                case INT32, INT64 -> {
                    // 정수 값인 리터럴만 정수 필드와 같을 수 있다.
                    long[] integral = values.stream().mapToDouble(Literal::doubleValue)
                            .filter(v -> v == Math.rint(v) && v < LONG_RANGE_END && v >= -LONG_RANGE_END)
                            .mapToLong(v -> (long) v).toArray();
                    yield Optional.of(integral.length == 0
                            ? new MatchNoDocsQuery("정수 값인 리터럴이 없다")
                            : LongField.newSetQuery(field, integral));
                }
                default -> Optional.empty();
            };
            case CIDR -> Optional.empty(); // IrReader가 cidr를 받지 않는다(S28 계약만, 엔진 미지원)
        };
    }

    private static List<BytesRef> bytes(List<Literal> values, java.util.function.Function<Literal, String> text) {
        return values.stream().map(l -> new BytesRef(text.apply(l))).toList();
    }

    private static long[] longs(List<Literal> values, java.util.function.ToLongFunction<Literal> value) {
        return values.stream().mapToLong(value).toArray();
    }

    /** double 집합. 0.0이 있으면 -0.0도 넣는다 — 같음이 {@code ==}이기 때문이다(doubleEquals와 같은 이유). */
    private static double[] doubles(List<Double> values) {
        java.util.stream.DoubleStream.Builder out = java.util.stream.DoubleStream.builder();
        for (double value : values) {
            out.add(value);
            if (value == 0.0) {
                out.add(-0.0).add(0.0);
            }
        }
        return out.build().distinct().toArray();
    }

    // --- 순서 비교 ------------------------------------------------------------

    /**
     * 범위. 경계가 없는 쪽은 열려 있다. 순서를 비교할 수 있는 저장 타입만 묻는다(MemoryValue.compareToLiteral) —
     * 목록과 bool은 순서 비교에서 언제나 거짓이다.
     */
    private Query range(String name, Optional<Literal> from, boolean includeFrom, Optional<Literal> to,
            boolean includeTo) {
        Literal sample = from.orElseGet(to::orElseThrow);
        StringEquality rule = catalog.equality(name);
        List<Query> options = new ArrayList<>();
        for (FieldValueType stored : catalog.types(name)) {
            rangeFor(name, stored, sample, from, includeFrom, to, includeTo, rule).ifPresent(options::add);
        }
        return anyOf(options);
    }

    private static Optional<Query> rangeFor(String name, FieldValueType stored, Literal sample,
            Optional<Literal> from, boolean includeFrom, Optional<Literal> to, boolean includeTo,
            StringEquality rule) {
        String field = LuceneFields.typed(stored, name);
        return switch (sample.type()) {
            case STRING -> stored == FieldValueType.STRING
                    ? Optional.of(textRange(name, stored, from, includeFrom, to, includeTo, rule))
                    : Optional.empty();
            case COUNTRY -> stored == FieldValueType.COUNTRY
                    ? Optional.of(textRange(name, stored, from, includeFrom, to, includeTo, rule))
                    : Optional.empty();
            case IP -> stored == FieldValueType.IP
                    ? Optional.of(termRange(field, from.map(l -> LuceneFields.ipKey(l.ipValue().bytes())),
                            includeFrom, to.map(l -> LuceneFields.ipKey(l.ipValue().bytes())), includeTo))
                    : Optional.empty();
            case TIMESTAMP -> stored == FieldValueType.TIMESTAMP
                    ? Optional.of(LuceneQueries.longRange(field,
                            from.map(l -> LuceneQueries.micros(l.timestampValue())), includeFrom,
                            to.map(l -> LuceneQueries.micros(l.timestampValue())), includeTo))
                    : Optional.empty();
            case INT64 -> switch (stored) {
                case INT32, INT64 -> Optional.of(LuceneQueries.longRange(field, from.map(Literal::longValue),
                        includeFrom, to.map(Literal::longValue), includeTo));
                case DOUBLE -> Optional.of(doubleRange(field, from.map(l -> (double) l.longValue()), includeFrom,
                        to.map(l -> (double) l.longValue()), includeTo));
                default -> Optional.empty();
            };
            case DOUBLE -> switch (stored) {
                case DOUBLE -> Optional.of(doubleRange(field, from.map(Literal::doubleValue), includeFrom,
                        to.map(Literal::doubleValue), includeTo));
                case INT32, INT64 -> Optional.of(longRangeFromDouble(field, from.map(Literal::doubleValue),
                        includeFrom, to.map(Literal::doubleValue), includeTo));
                default -> Optional.empty();
            };
            case BOOL -> Optional.empty();
            case CIDR -> Optional.empty(); // IrReader가 cidr를 받지 않는다(S28 계약만, 엔진 미지원)
        };
    }

    /**
     * 문자열 순서 비교(spec/ir §3.15): 저장 값의 비교 키와 리터럴의 비교 키를 코드 포인트 순서로 비교한다. 색인의
     * {@code eq.} 키 필드에 용어 범위를 건다 — {@code BytesRef}(UTF-8 바이트) 순서가 곧 코드 포인트 순서다. 키가 원래
     * 값과 같은 규칙({@code cs}, 정규화 없음)이면 키 필드가 없으므로 원래 값 필드를 본다(같음과 같은 선택, textEquals).
     */
    private static Query textRange(String name, FieldValueType stored, Optional<Literal> from, boolean includeFrom,
            Optional<Literal> to, boolean includeTo, StringEquality rule) {
        boolean identity = rule.identity(stored);
        String field = identity ? LuceneFields.typed(stored, name) : LuceneFields.equalityKey(stored, name);
        java.util.function.Function<Literal, BytesRef> key = literal -> new BytesRef(identity
                ? literal.stringValue() : rule.key(stored, literal.stringValue()));
        return termRange(field, from.map(key), includeFrom, to.map(key), includeTo);
    }

    private static Query termRange(String field, Optional<BytesRef> from, boolean includeFrom,
            Optional<BytesRef> to, boolean includeTo) {
        // 경계가 없으면 null이 Lucene의 "열린 끝"이다.
        return new TermRangeQuery(field, from.orElse(null), to.orElse(null), from.isEmpty() || includeFrom,
                to.isEmpty() || includeTo);
    }

    /** double 범위. 열린 경계는 바로 다음 표현 가능한 값으로 바꾼다. 순서는 Double.compare와 같다. */
    private static Query doubleRange(String field, Optional<Double> from, boolean includeFrom,
            Optional<Double> to, boolean includeTo) {
        double lower = from.map(v -> includeFrom ? v : Math.nextUp(v)).orElse(Double.NEGATIVE_INFINITY);
        double upper = to.map(v -> includeTo ? v : Math.nextDown(v)).orElse(Double.POSITIVE_INFINITY);
        return DoubleField.newRangeQuery(field, lower, upper);
    }

    /** 정수 필드와 double 경계: x ≥ b ⇔ x ≥ ceil(b), x &gt; b ⇔ x ≥ floor(b)+1, x ≤ b ⇔ x ≤ floor(b), x &lt; b ⇔ x ≤ ceil(b)-1. */
    private static Query longRangeFromDouble(String field, Optional<Double> from, boolean includeFrom,
            Optional<Double> to, boolean includeTo) {
        long lower = Long.MIN_VALUE;
        if (from.isPresent()) {
            double bound = includeFrom ? Math.ceil(from.get()) : Math.floor(from.get()) + 1;
            if (bound >= LONG_RANGE_END) {
                return new MatchNoDocsQuery("아래 경계가 long 범위보다 크다");
            }
            lower = bound < -LONG_RANGE_END ? Long.MIN_VALUE : (long) bound;
        }
        long upper = Long.MAX_VALUE;
        if (to.isPresent()) {
            double bound = includeTo ? Math.floor(to.get()) : Math.ceil(to.get()) - 1;
            if (bound < -LONG_RANGE_END) {
                return new MatchNoDocsQuery("위 경계가 long 범위보다 작다");
            }
            upper = bound >= LONG_RANGE_END ? Long.MAX_VALUE : (long) bound;
        }
        return lower > upper ? new MatchNoDocsQuery("빈 범위") : LongField.newRangeQuery(field, lower, upper);
    }

    // --- 부분 일치 ------------------------------------------------------------

    /**
     * 부분 일치. 와일드카드를 해석하지 않는다(§3.5) — 찾는 값의 {@code *}·{@code ?}·{@code \}는 이스케이프해서 글자
     * 그대로 찾는다. 대상은 문자열·국가·문자열 목록의 원소다(MemoryValue.textValues). 기본은 대소문자 무시(§3.6).
     */
    private Query match(FilterNode.Match match) {
        Set<FieldValueType> types = catalog.types(match.field());
        boolean textual = types.contains(FieldValueType.STRING) || types.contains(FieldValueType.COUNTRY)
                || types.contains(FieldValueType.STRING_LIST);
        if (!textual) {
            return new MatchNoDocsQuery("문자열 필드가 아니다");
        }
        if (!match.caseSensitive()) {
            return textMatch(LuceneFields.lower(match.field()), match.matchOp(),
                    LuceneFields.lowerCase(match.value()));
        }
        List<Query> options = new ArrayList<>();
        for (FieldValueType type : List.of(FieldValueType.STRING, FieldValueType.COUNTRY,
                FieldValueType.STRING_LIST)) {
            if (types.contains(type)) {
                options.add(textMatch(LuceneFields.typed(type, match.field()), match.matchOp(), match.value()));
            }
        }
        return anyOf(options);
    }

    private static Query textMatch(String field, MatchOp op, String needle) {
        return switch (op) {
            case STARTS_WITH -> new PrefixQuery(new Term(field, needle));
            case CONTAINS -> new WildcardQuery(new Term(field, "*" + escapeWildcard(needle) + "*"));
            // S15. 앞이 *라 말 사전 전체를 훑는다 — 경고(hasContains). 역순 말 필드는 측정 뒤(S15 G 목록).
            case ENDS_WITH -> new WildcardQuery(new Term(field, "*" + escapeWildcard(needle)));
        };
    }

    /**
     * 무늬 일치(S15, spec/ir/README.md §3.7, G22). wildcard·regex 모두 기준 구현과 같은 구문 트리({@link TextPattern})에서 만든 Lucene
     * {@code RegExp}(확장 연산 끔)로 원래 값 필드의 말 전체에 맞춘다(3.43). 대소문자 무시는 ASCII 글자 펼치기(3.47) — 접은 키 필드
     * ({@code lower})는 유니코드 소문자라 3.47과 뜻이 다르다. 자동자가 결정화 한도를 넘으면 {@link PatternTooComplexException}(4.19).
     */
    private Query pattern(FilterNode.Pattern node) {
        Set<FieldValueType> types = catalog.types(node.field());
        String regexp;
        try {
            regexp = TextPattern.compile(node.patternOp(), node.pattern(), "/filter").toLuceneRegExp(node.caseSensitive());
        } catch (IrException e) {
            // 검증기(4.18·4.19)를 거친 무늬만 온다.
            throw new IllegalArgumentException("검증하지 않은 무늬: " + e.getMessage(), e);
        }
        List<Query> options = new ArrayList<>();
        for (FieldValueType type : List.of(FieldValueType.STRING, FieldValueType.COUNTRY, FieldValueType.STRING_LIST)) {
            if (types.contains(type)) {
                try {
                    options.add(new RegexpQuery(new Term(LuceneFields.typed(type, node.field()), regexp), RegExp.NONE, 0,
                            Operations.DEFAULT_DETERMINIZE_WORK_LIMIT));
                } catch (TooComplexToDeterminizeException e) {
                    throw new PatternTooComplexException(e);
                }
            }
        }
        return options.isEmpty() ? new MatchNoDocsQuery("문자열 필드가 아니다") : anyOf(options);
    }

    /** 무늬 자동자가 Lucene 결정화 한도를 넘었다(spec/ir 4.19 "엔진 자동자 한도") — 엔진이 {@code query-too-complex}로 바꾼다. */
    static final class PatternTooComplexException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        PatternTooComplexException(Throwable cause) {
            super("무늬 자동자가 Lucene 결정화 한도를 넘는다", cause);
        }
    }

    private static String escapeWildcard(String value) {
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == WildcardQuery.WILDCARD_STRING || c == WildcardQuery.WILDCARD_CHAR
                    || c == WildcardQuery.WILDCARD_ESCAPE) {
                out.append(WildcardQuery.WILDCARD_ESCAPE);
            }
            out.append(c);
        }
        return out.toString();
    }

    // --- 도우미 --------------------------------------------------------------

    /** 하나라도 맞는 문서. 선택지가 없으면 아무 문서도 맞지 않는다. */
    private static Query anyOf(List<Query> options) {
        if (options.isEmpty()) {
            return new MatchNoDocsQuery("비교할 수 있는 저장 타입이 없다");
        }
        if (options.size() == 1) {
            return options.get(0);
        }
        BooleanQuery.Builder builder = new BooleanQuery.Builder().setMinimumNumberShouldMatch(1);
        for (Query option : options) {
            builder.add(option, BooleanClause.Occur.SHOULD);
        }
        return builder.build();
    }
}
