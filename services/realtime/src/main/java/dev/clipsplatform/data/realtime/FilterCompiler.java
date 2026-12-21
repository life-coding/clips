package dev.clipsplatform.data.realtime;

// IR 필터(FilterNode) → Condition (alerting.md §4.3.2 "realtime에서 쓰는 IR 범위", realtime-alerting.md §2 "적용": 룰마다 IR 검사).
// 범위 밖이면 RuleRejected로 그 룰만 싣지 않는다 — 정규식(AL-D21), 앞 고정 + `*` 하나가 아닌 와일드카드, 모르는 필드, 필드 타입과
// 맞지 않는 리터럴. server가 이미 검사했지만(RuleKindClassifier) realtime이 다시 본다(계약: "realtime은 다시 검사").

import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.Literal;
import dev.clipsplatform.data.query.ir.LiteralType;
import dev.clipsplatform.data.query.ir.PatternOp;
import dev.clipsplatform.data.schema.FieldIds;
import java.time.Instant;
import java.util.List;
import java.util.Optional;

/** 필터 컴파일. 상태가 없다. 룰 적재 때만 부른다(할당을 아끼지 않는다). */
final class FilterCompiler {

    /**
     * 룰 하나의 노드 수 상한. 레코드마다 모든 노드를 볼 수 있어 평가 시간(묶음 512줄당 50ms, §6)을 지키려고 둔다.
     * IR 자체 상한(노드 목록 256개)으로는 트리 전체 크기가 묶이지 않는다.
     */
    static final int MAX_NODES = 512;

    /** 룰을 실을 수 없는 이유. 메시지는 상태 API의 {@code error}(512자)에 그대로 간다 — 고정 문장 + 필드 이름만 담는다. */
    static final class RuleRejected extends Exception {

        private static final long serialVersionUID = 1L;

        RuleRejected(String reason) {
            super(reason);
        }
    }

    private int nodes;

    private FilterCompiler() {
    }

    /**
     * @throws RuleRejected §4.3.2 범위 밖이거나 이 realtime이 모르는 필드다
     */
    static Condition compile(FilterNode filter) throws RuleRejected {
        return new FilterCompiler().node(filter);
    }

    private Condition node(FilterNode filter) throws RuleRejected {
        if (++nodes > MAX_NODES) {
            throw new RuleRejected("필터 노드가 " + MAX_NODES + "개를 넘는다");
        }
        return switch (filter) {
            case FilterNode.And and -> new Condition.And(children(and.nodes()));
            case FilterNode.Or or -> new Condition.Or(children(or.nodes()));
            case FilterNode.Not not -> new Condition.Not(node(not.node()));
            case FilterNode.Exists exists -> new Condition.Exists(field(exists.field()));
            case FilterNode.Compare compare -> compare(compare);
            case FilterNode.In in -> in(in);
            case FilterNode.Range range -> range(range);
            case FilterNode.Match match -> match(match);
            case FilterNode.Pattern pattern -> pattern(pattern);
        };
    }

    private Condition[] children(List<FilterNode> list) throws RuleRejected {
        Condition[] out = new Condition[list.size()];
        for (int i = 0; i < out.length; i++) {
            out[i] = node(list.get(i));
        }
        return out;
    }

    private static FieldRef field(String name) throws RuleRejected {
        return FieldRef.resolve(name).orElseThrow(() -> new RuleRejected(
                "realtime이 모르는 필드다(공통·카테고리 필드만): " + SafeText.clip(name)));
    }

    private static Condition compare(FilterNode.Compare compare) throws RuleRejected {
        FieldRef field = field(compare.field());
        Condition.Comparison op = Condition.Comparison.valueOf(compare.compareOp().name());
        Literal literal = compare.value();
        if (field.isText()) {
            requireTextLiteral(field, literal);
            return new Condition.TextCompare(field, field.keyFold(), op, key(field, literal));
        }
        if (field.type() == FieldIds.FieldType.BOOL) {
            if (literal.type() != LiteralType.BOOL || (op != Condition.Comparison.EQ && op != Condition.Comparison.NE)) {
                throw mismatch(field);
            }
            return new Condition.BoolEquals(field, literal.boolValue(), op == Condition.Comparison.NE);
        }
        if (field.type() == FieldIds.FieldType.IP) {
            requireType(field, literal, LiteralType.IP);
            return new Condition.IpCompare(field, op, literal.ipValue().bytes());
        }
        if (field.type() == FieldIds.FieldType.DOUBLE) {
            return new Condition.DoubleCompare(field, op, doubleOf(field, literal));
        }
        return new Condition.LongCompare(field, op, longOf(field, literal));
    }

    private static Condition in(FilterNode.In in) throws RuleRejected {
        FieldRef field = field(in.field());
        List<Literal> values = in.values();
        if (field.isText()) {
            byte[][] keys = new byte[values.size()][];
            for (int i = 0; i < keys.length; i++) {
                requireTextLiteral(field, values.get(i));
                keys[i] = key(field, values.get(i));
            }
            return new Condition.TextIn(field, field.keyFold(), keys);
        }
        if (field.type() == FieldIds.FieldType.BOOL) {
            boolean anyTrue = false;
            boolean anyFalse = false;
            for (Literal value : values) {
                requireType(field, value, LiteralType.BOOL);
                anyTrue |= value.boolValue();
                anyFalse |= !value.boolValue();
            }
            if (anyTrue && anyFalse) {
                return new Condition.Exists(field);
            }
            return new Condition.BoolEquals(field, anyTrue, false);
        }
        if (field.type() == FieldIds.FieldType.IP) {
            byte[][] literals = new byte[values.size()][];
            for (int i = 0; i < literals.length; i++) {
                requireType(field, values.get(i), LiteralType.IP);
                literals[i] = values.get(i).ipValue().bytes();
            }
            return new Condition.IpIn(field, literals);
        }
        if (field.type() == FieldIds.FieldType.DOUBLE) {
            double[] literals = new double[values.size()];
            for (int i = 0; i < literals.length; i++) {
                literals[i] = doubleOf(field, values.get(i));
            }
            return new Condition.DoubleIn(field, literals);
        }
        long[] literals = new long[values.size()];
        for (int i = 0; i < literals.length; i++) {
            literals[i] = longOf(field, values.get(i));
        }
        return new Condition.LongIn(field, literals);
    }

    private static Condition range(FilterNode.Range range) throws RuleRejected {
        FieldRef field = field(range.field());
        Optional<Literal> from = range.from();
        Optional<Literal> to = range.to();
        if (field.isText()) {
            return new Condition.TextRange(field, field.keyFold(), textBound(field, from, range.includeFrom()),
                    textBound(field, to, range.includeTo()));
        }
        if (field.type() == FieldIds.FieldType.IP) {
            return new Condition.IpRange(field, ipBound(field, from, range.includeFrom()),
                    ipBound(field, to, range.includeTo()));
        }
        if (field.type() == FieldIds.FieldType.DOUBLE) {
            Condition.Bound<Double> lower = from.isPresent()
                    ? new Condition.Bound<>(doubleOf(field, from.get()), range.includeFrom()) : Condition.Bound.none();
            Condition.Bound<Double> upper = to.isPresent()
                    ? new Condition.Bound<>(doubleOf(field, to.get()), range.includeTo()) : Condition.Bound.none();
            return new Condition.DoubleRange(field, lower, upper);
        }
        if (field.type() == FieldIds.FieldType.BOOL) {
            throw mismatch(field);
        }
        Condition.Bound<Long> lower = from.isPresent()
                ? new Condition.Bound<>(longOf(field, from.get()), range.includeFrom()) : Condition.Bound.none();
        Condition.Bound<Long> upper = to.isPresent()
                ? new Condition.Bound<>(longOf(field, to.get()), range.includeTo()) : Condition.Bound.none();
        return new Condition.LongRange(field, lower, upper);
    }

    /** {@code contains}·{@code starts_with}·{@code ends_with}: 대소문자는 노드의 {@code case_sensitive}(§3.6, 기본 구분 없음). */
    private static Condition match(FilterNode.Match match) throws RuleRejected {
        FieldRef field = field(match.field());
        if (!field.isText()) {
            throw mismatch(field);
        }
        TextView.Fold fold = match.caseSensitive() ? TextView.Fold.NONE : TextView.Fold.LOWER;
        Condition.TextMatch.Kind kind = switch (match.matchOp()) {
            case CONTAINS -> Condition.TextMatch.Kind.CONTAINS;
            case STARTS_WITH -> Condition.TextMatch.Kind.PREFIX;
            case ENDS_WITH -> Condition.TextMatch.Kind.SUFFIX;
        };
        return new Condition.TextMatch(field, fold, kind, TextView.literalKey(match.value(), fold, false));
    }

    /**
     * 무늬: 정규식은 받지 않는다(AL-D21). 와일드카드는 앞 고정 + 끝 {@code *} 하나(§4.3.2)만 — 그 뜻은 앞부분 일치이고, 대소문자는
     * ASCII만 접는다(§3.47). server RuleKindClassifier.prefixWildcard와 같은 판정이다.
     */
    private static Condition pattern(FilterNode.Pattern pattern) throws RuleRejected {
        if (pattern.patternOp() == PatternOp.REGEX) {
            throw new RuleRejected("실시간 룰은 정규식을 쓰지 않는다(AL-D21)");
        }
        String text = pattern.pattern();
        int star = text.indexOf('*');
        if (star != text.length() - 1 || star == 0 || text.indexOf('?') >= 0 || text.indexOf('\\') >= 0) {
            throw new RuleRejected("실시간 룰의 와일드카드는 앞 고정 + 끝 * 하나만 쓴다(§4.3.2)");
        }
        FieldRef field = field(pattern.field());
        if (!field.isText()) {
            throw mismatch(field);
        }
        TextView.Fold fold = pattern.caseSensitive() ? TextView.Fold.NONE : TextView.Fold.ASCII_ONLY;
        return new Condition.TextMatch(field, fold, Condition.TextMatch.Kind.PREFIX,
                TextView.literalKey(text.substring(0, star), fold, false));
    }

    // ---------------------------------------------------------------- 리터럴

    private static void requireTextLiteral(FieldRef field, Literal literal) throws RuleRejected {
        boolean country = field.type() == FieldIds.FieldType.COUNTRY;
        if (literal.type() != LiteralType.STRING && !(country && literal.type() == LiteralType.COUNTRY)) {
            throw mismatch(field);
        }
    }

    private static byte[] key(FieldRef field, Literal literal) {
        return TextView.literalKey(literal.stringValue(), field.keyFold(), field.upperAscii());
    }

    private static Condition.Bound<byte[]> textBound(FieldRef field, Optional<Literal> literal, boolean inclusive)
            throws RuleRejected {
        if (literal.isEmpty()) {
            return Condition.Bound.none();
        }
        requireTextLiteral(field, literal.get());
        return new Condition.Bound<>(key(field, literal.get()), inclusive);
    }

    private static Condition.Bound<byte[]> ipBound(FieldRef field, Optional<Literal> literal, boolean inclusive)
            throws RuleRejected {
        if (literal.isEmpty()) {
            return Condition.Bound.none();
        }
        requireType(field, literal.get(), LiteralType.IP);
        return new Condition.Bound<>(literal.get().ipValue().bytes(), inclusive);
    }

    /** 정수·시각 필드의 값. 시각은 epoch 마이크로초로 바꾼다(레코드 {@code ts_us}와 같은 단위). */
    private static long longOf(FieldRef field, Literal literal) throws RuleRejected {
        if (field.type() == FieldIds.FieldType.TIMESTAMP) {
            requireType(field, literal, LiteralType.TIMESTAMP);
            Instant at = literal.timestampValue();
            try {
                return Math.addExact(Math.multiplyExact(at.getEpochSecond(), 1_000_000L), at.getNano() / 1_000L);
            } catch (ArithmeticException e) {
                throw new RuleRejected("시각 리터럴이 마이크로초 범위를 벗어난다: " + SafeText.clip(field.name()));
            }
        }
        if (!field.isInteger()) {
            throw mismatch(field);
        }
        requireType(field, literal, LiteralType.INT64);
        return literal.longValue();
    }

    private static double doubleOf(FieldRef field, Literal literal) throws RuleRejected {
        return switch (literal.type()) {
            case DOUBLE -> literal.doubleValue();
            case INT64 -> literal.longValue();
            default -> throw mismatch(field);
        };
    }

    private static void requireType(FieldRef field, Literal literal, LiteralType expected) throws RuleRejected {
        if (literal.type() != expected) {
            throw mismatch(field);
        }
    }

    private static RuleRejected mismatch(FieldRef field) {
        return new RuleRejected("필드 타입과 맞지 않는 연산·리터럴이다: " + SafeText.clip(field.name()));
    }
}
