package dev.clipsplatform.data.realtime;

// 컴파일된 IR 필터 노드 (spec/ir/README.md §3 의미 규칙, alerting.md §4.3.2 realtime 범위).
// FilterNode(트리 값)를 룰 적재 때 한 번 이 모양으로 바꾸고, 레코드마다 test만 부른다. test는 객체를 만들지 않는다 —
// 리터럴은 바이트·long으로 미리 풀어 두고, 문자열 값은 TextView 하나를 재사용한다(TextView 주석의 드문 길 제외).
//
// 공통 규칙: 값이 없는 필드에 대한 비교는 모두 거짓(§3.1). 목록 필드는 원소 하나라도 맞으면 참(§3.14·§3.42).

import dev.clipsplatform.data.journal.FieldView;
import dev.clipsplatform.data.journal.JournalRecordView;
import java.util.Arrays;

/** 필터 노드 하나. 불변이다. {@link #test}는 평가 스레드 하나에서만 부른다({@link TextView}를 쓴다). */
abstract class Condition {

    /**
     * @param record 지금 레코드(재사용 뷰)
     * @param text 문자열 비교에 쓰는 평가 스레드의 창
     * @return 참이면 true
     */
    abstract boolean test(JournalRecordView record, TextView text);

    // ---------------------------------------------------------------- 논리

    static final class And extends Condition {
        private final Condition[] nodes;

        And(Condition[] nodes) {
            this.nodes = nodes.clone();
        }

        @Override
        boolean test(JournalRecordView record, TextView text) {
            for (Condition node : nodes) {
                if (!node.test(record, text)) {
                    return false;
                }
            }
            return true;
        }
    }

    static final class Or extends Condition {
        private final Condition[] nodes;

        Or(Condition[] nodes) {
            this.nodes = nodes.clone();
        }

        @Override
        boolean test(JournalRecordView record, TextView text) {
            for (Condition node : nodes) {
                if (node.test(record, text)) {
                    return true;
                }
            }
            return false;
        }
    }

    static final class Not extends Condition {
        private final Condition node;

        Not(Condition node) {
            this.node = node;
        }

        @Override
        boolean test(JournalRecordView record, TextView text) {
            return !node.test(record, text);
        }
    }

    /** 필드 존재(§3.3). 헤더 칸은 늘 있다. */
    static final class Exists extends Condition {
        private final FieldRef field;

        Exists(FieldRef field) {
            this.field = field;
        }

        @Override
        boolean test(JournalRecordView record, TextView text) {
            return field.header() || record.findField(field.id()) != null;
        }
    }

    // ---------------------------------------------------------------- 정수·시각(마이크로초)

    /** 정수 값 판정. 시각은 epoch 마이크로초로 같은 길을 탄다. */
    abstract static class LongTest extends Condition {
        private final FieldRef field;

        LongTest(FieldRef field) {
            this.field = field;
        }

        abstract boolean accepts(long value);

        @Override
        final boolean test(JournalRecordView record, TextView text) {
            if (field.header()) {
                return accepts(field.headerValue(record));
            }
            FieldView value = record.findField(field.id());
            if (value == null) {
                return false;
            }
            switch (value.kind()) {
                case I64, TS_US -> {
                    return accepts(value.longValue());
                }
                case I64_LIST -> {
                    int size = value.int64ListSize();
                    for (int i = 0; i < size; i++) {
                        if (accepts(value.int64ListValue(i))) {
                            return true;
                        }
                    }
                    return false;
                }
                default -> {
                    // 스키마와 다른 종류로 담겼다(깨진 레코드). 값이 없는 것으로 본다.
                    return false;
                }
            }
        }
    }

    static final class LongCompare extends LongTest {
        private final Comparison op;
        private final long literal;

        LongCompare(FieldRef field, Comparison op, long literal) {
            super(field);
            this.op = op;
            this.literal = literal;
        }

        @Override
        boolean accepts(long value) {
            return op.holds(Long.compare(value, literal));
        }
    }

    static final class LongIn extends LongTest {
        private final long[] sorted;

        LongIn(FieldRef field, long[] values) {
            super(field);
            this.sorted = values.clone();
            Arrays.sort(this.sorted);
        }

        @Override
        boolean accepts(long value) {
            return Arrays.binarySearch(sorted, value) >= 0;
        }
    }

    /** 범위. 경계는 원시 값으로 둔다 — 평가 때 상자 값(Long)을 풀거나 만들지 않게. */
    static final class LongRange extends LongTest {
        private final boolean hasFrom;
        private final long from;
        private final boolean includeFrom;
        private final boolean hasTo;
        private final long to;
        private final boolean includeTo;

        LongRange(FieldRef field, Bound<Long> from, Bound<Long> to) {
            super(field);
            this.hasFrom = from.value() != null;
            this.from = hasFrom ? from.value() : 0;
            this.includeFrom = from.inclusive();
            this.hasTo = to.value() != null;
            this.to = hasTo ? to.value() : 0;
            this.includeTo = to.inclusive();
        }

        @Override
        boolean accepts(long value) {
            return (!hasFrom || (includeFrom ? value >= from : value > from))
                    && (!hasTo || (includeTo ? value <= to : value < to));
        }
    }

    // ---------------------------------------------------------------- 실수

    abstract static class DoubleTest extends Condition {
        private final FieldRef field;

        DoubleTest(FieldRef field) {
            this.field = field;
        }

        abstract boolean accepts(double value);

        @Override
        final boolean test(JournalRecordView record, TextView text) {
            FieldView value = record.findField(field.id());
            return value != null && value.kind() == FieldView.Kind.F64 && accepts(value.doubleValue());
        }
    }

    static final class DoubleCompare extends DoubleTest {
        private final Comparison op;
        private final double literal;

        DoubleCompare(FieldRef field, Comparison op, double literal) {
            super(field);
            this.op = op;
            this.literal = literal;
        }

        @Override
        boolean accepts(double value) {
            // NaN은 어떤 비교도 참이 아니다(IEEE 754). ne만 참이 되지 않게 따로 막는다.
            return !Double.isNaN(value) && op.holds(Double.compare(value, literal));
        }
    }

    static final class DoubleIn extends DoubleTest {
        private final double[] sorted;

        DoubleIn(FieldRef field, double[] values) {
            super(field);
            this.sorted = values.clone();
            Arrays.sort(this.sorted);
        }

        @Override
        boolean accepts(double value) {
            return !Double.isNaN(value) && Arrays.binarySearch(sorted, value) >= 0;
        }
    }

    static final class DoubleRange extends DoubleTest {
        private final boolean hasFrom;
        private final double from;
        private final boolean includeFrom;
        private final boolean hasTo;
        private final double to;
        private final boolean includeTo;

        DoubleRange(FieldRef field, Bound<Double> from, Bound<Double> to) {
            super(field);
            this.hasFrom = from.value() != null;
            this.from = hasFrom ? from.value() : 0;
            this.includeFrom = from.inclusive();
            this.hasTo = to.value() != null;
            this.to = hasTo ? to.value() : 0;
            this.includeTo = to.inclusive();
        }

        @Override
        boolean accepts(double value) {
            return !Double.isNaN(value) && (!hasFrom || (includeFrom ? value >= from : value > from))
                    && (!hasTo || (includeTo ? value <= to : value < to));
        }
    }

    // ---------------------------------------------------------------- 참·거짓

    static final class BoolEquals extends Condition {
        private final FieldRef field;
        private final boolean literal;
        private final boolean negate;

        BoolEquals(FieldRef field, boolean literal, boolean negate) {
            this.field = field;
            this.literal = literal;
            this.negate = negate;
        }

        @Override
        boolean test(JournalRecordView record, TextView text) {
            FieldView value = record.findField(field.id());
            if (value == null || value.kind() != FieldView.Kind.BOOL) {
                return false;
            }
            return (value.booleanValue() == literal) != negate;
        }
    }

    // ---------------------------------------------------------------- IP

    /** IP 판정(§3.7 주소 완전 일치. 주소군이 다르면 IPv4가 앞 — data-query IpAddress.compareTo와 같다). */
    abstract static class IpTest extends Condition {
        private final FieldRef field;

        IpTest(FieldRef field) {
            this.field = field;
        }

        abstract boolean accepts(byte[] buffer, int offset, int length);

        @Override
        final boolean test(JournalRecordView record, TextView text) {
            FieldView value = record.findField(field.id());
            return value != null && value.kind() == FieldView.Kind.IP
                    && accepts(value.bytesArray(), value.bytesOffset(), value.bytesLength());
        }

        static int compare(byte[] buffer, int offset, int length, byte[] literal) {
            if (length != literal.length) {
                return Integer.compare(length, literal.length);
            }
            return Arrays.compareUnsigned(buffer, offset, offset + length, literal, 0, literal.length);
        }
    }

    static final class IpCompare extends IpTest {
        private final Comparison op;
        private final byte[] literal;

        IpCompare(FieldRef field, Comparison op, byte[] literal) {
            super(field);
            this.op = op;
            this.literal = literal.clone();
        }

        @Override
        boolean accepts(byte[] buffer, int offset, int length) {
            return op.holds(compare(buffer, offset, length, literal));
        }
    }

    static final class IpIn extends IpTest {
        private final byte[][] literals;

        IpIn(FieldRef field, byte[][] literals) {
            super(field);
            this.literals = literals.clone();
        }

        @Override
        boolean accepts(byte[] buffer, int offset, int length) {
            for (byte[] literal : literals) {
                if (compare(buffer, offset, length, literal) == 0) {
                    return true;
                }
            }
            return false;
        }
    }

    static final class IpRange extends IpTest {
        private final Bound<byte[]> from;
        private final Bound<byte[]> to;

        IpRange(FieldRef field, Bound<byte[]> from, Bound<byte[]> to) {
            super(field);
            this.from = from;
            this.to = to;
        }

        @Override
        boolean accepts(byte[] buffer, int offset, int length) {
            return (from.value() == null || from.belowOk(compare(buffer, offset, length, from.value())))
                    && (to.value() == null || to.aboveOk(compare(buffer, offset, length, to.value())));
        }
    }

    // ---------------------------------------------------------------- 문자열

    /** 문자열 판정. 값을 {@code fold}대로 접어 {@link TextView}에 두고 {@link #accepts}에 넘긴다. */
    abstract static class TextTest extends Condition {
        private final FieldRef field;
        private final TextView.Fold fold;

        TextTest(FieldRef field, TextView.Fold fold) {
            this.field = field;
            this.fold = fold;
        }

        abstract boolean accepts(TextView value);

        @Override
        final boolean test(JournalRecordView record, TextView text) {
            FieldView value = record.findField(field.id());
            if (value == null) {
                return false;
            }
            switch (value.kind()) {
                case STR -> {
                    text.set(value.bytesArray(), value.bytesOffset(), value.bytesLength(), fold);
                    return accepts(text);
                }
                case STR_LIST -> {
                    int size = value.stringListSize();
                    for (int i = 0; i < size; i++) {
                        text.set(value.bytesArray(), value.stringListOffset(i), value.stringListLength(i), fold);
                        if (accepts(text)) {
                            return true;
                        }
                    }
                    return false;
                }
                default -> {
                    // 스키마와 다른 종류로 담겼다(깨진 레코드). 값이 없는 것으로 본다.
                    return false;
                }
            }
        }
    }

    static final class TextCompare extends TextTest {
        private final Comparison op;
        private final byte[] key;

        TextCompare(FieldRef field, TextView.Fold fold, Comparison op, byte[] key) {
            super(field, fold);
            this.op = op;
            this.key = key.clone();
        }

        @Override
        boolean accepts(TextView value) {
            return switch (op) {
                case EQ -> value.equalsKey(key);
                case NE -> !value.equalsKey(key);
                default -> op.holds(value.compareKey(key));
            };
        }
    }

    /** 값 목록. 해시로 후보를 좁힌 뒤 바이트로 확인한다(목록 4,096개까지 — IrSchema.IN_VALUES_MAX_ITEMS). */
    static final class TextIn extends TextTest {
        private final long[] hashes;
        private final byte[][] keys;

        TextIn(FieldRef field, TextView.Fold fold, byte[][] keys) {
            super(field, fold);
            byte[][] copy = keys.clone();
            Arrays.sort(copy, (a, b) -> Long.compare(TextView.hash(a, 0, a.length), TextView.hash(b, 0, b.length)));
            this.keys = copy;
            this.hashes = new long[copy.length];
            for (int i = 0; i < copy.length; i++) {
                hashes[i] = TextView.hash(copy[i], 0, copy[i].length);
            }
        }

        @Override
        boolean accepts(TextView value) {
            long hash = value.hash();
            int at = Arrays.binarySearch(hashes, hash);
            if (at < 0) {
                return false;
            }
            while (at > 0 && hashes[at - 1] == hash) {
                at--;
            }
            for (int i = at; i < hashes.length && hashes[i] == hash; i++) {
                if (value.equalsKey(keys[i])) {
                    return true;
                }
            }
            return false;
        }
    }

    static final class TextRange extends TextTest {
        private final Bound<byte[]> from;
        private final Bound<byte[]> to;

        TextRange(FieldRef field, TextView.Fold fold, Bound<byte[]> from, Bound<byte[]> to) {
            super(field, fold);
            this.from = from;
            this.to = to;
        }

        @Override
        boolean accepts(TextView value) {
            return (from.value() == null || from.belowOk(value.compareKey(from.value())))
                    && (to.value() == null || to.aboveOk(value.compareKey(to.value())));
        }
    }

    /** 부분 일치(§3.5·§3.7 {@code ends_with}) — 와일드카드를 해석하지 않는다. 앞 고정 와일드카드(§4.3.2)도 {@code PREFIX}로 온다. */
    static final class TextMatch extends TextTest {

        enum Kind { CONTAINS, PREFIX, SUFFIX }

        private final Kind kind;
        private final byte[] key;
        private final int[] failure;

        TextMatch(FieldRef field, TextView.Fold fold, Kind kind, byte[] key) {
            super(field, fold);
            this.kind = kind;
            this.key = key.clone();
            this.failure = TextView.failure(this.key);
        }

        @Override
        boolean accepts(TextView value) {
            return switch (kind) {
                case CONTAINS -> value.contains(key, failure);
                case PREFIX -> value.startsWith(key);
                case SUFFIX -> value.endsWith(key);
            };
        }
    }

    // ---------------------------------------------------------------- 도우미

    /** 비교 연산. 값 비교 결과(음수·0·양수)를 참·거짓으로. */
    enum Comparison {
        EQ, NE, LT, LTE, GT, GTE;

        boolean holds(int compared) {
            return switch (this) {
                case EQ -> compared == 0;
                case NE -> compared != 0;
                case LT -> compared < 0;
                case LTE -> compared <= 0;
                case GT -> compared > 0;
                case GTE -> compared >= 0;
            };
        }
    }

    /**
     * 범위 경계 하나. {@code value}가 null이면 경계가 없다(룰을 읽을 때만 만든다).
     *
     * @param inclusive 경계를 포함하는가
     */
    record Bound<T>(T value, boolean inclusive) {

        static <T> Bound<T> none() {
            return new Bound<>(null, true);
        }

        /** 아래 경계: 값 − 경계 비교 결과가 이 경계를 지키는가. */
        boolean belowOk(int compared) {
            return value == null || (inclusive ? compared >= 0 : compared > 0);
        }

        /** 위 경계. */
        boolean aboveOk(int compared) {
            return value == null || (inclusive ? compared <= 0 : compared < 0);
        }
    }
}
