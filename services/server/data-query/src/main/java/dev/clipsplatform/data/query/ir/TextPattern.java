package dev.clipsplatform.data.query.ir;

import dev.clipsplatform.data.query.ProblemTypes;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 무늬 일치 연산의 무늬(S15, spec/ir/README.md §3.7). 문법·상한 검사, 구문 트리, 기준 구현의 맞추기, ClickHouse용 RE2 번역을 한곳에 둔다 —
 * 세 일이 같은 트리를 써야 뜻이 갈리지 않는다.
 *
 * <ul>
 *   <li>문법: 와일드카드(3.44 — 이스케이프 {@code \*} {@code \?} {@code \\}만), 정규식 부분 문법(3.45). 어기면
 *       {@code invalid-pattern}(4.18), 상한(4.19)을 넘으면 {@code query-too-complex}. 오류 위치는 코드 포인트 번호다.
 *       같은 규칙의 Go 판이 spec/verify/s15_contract_test.go에 있고, 그 받는·거절 예를 Java 시험이 그대로 쓴다.</li>
 *   <li>맞추기: 톰프슨 NFA를 코드 포인트 위에서 상태 집합으로 돌린다 — 시간은 (값 길이 × 상태 수)에 비례한다(선형).
 *       역추적 실행기({@code java.util.regex})를 쓰지 않는다: 같은 입력에 지수 시간이 걸리는 무늬가 있다(적대적 입력).
 *       반복 {@code {n,m}}을 펼친 상태 수가 {@link #MAX_STATES}를 넘으면 {@code query-too-complex}다(4.19 "엔진 자동자 한도").</li>
 *   <li>값 전체에 맞춘다(앞뒤 고정, 3.43). {@code .}·{@code ?}·클래스는 코드 포인트 하나, {@code .}은 줄바꿈 포함(3.46).
 *       대소문자 무시는 ASCII 글자만 접는다(3.47).</li>
 * </ul>
 *
 * <p>불변이며 스레드 안전하다.
 */
public final class TextPattern {

    /** 무늬 길이 상한(코드 포인트, 스키마). */
    public static final int MAX_LENGTH = 256;
    /** {@code {n,m}}의 상한. */
    public static final int MAX_REPEAT = 100;
    /** 묶음 깊이 상한. */
    public static final int MAX_DEPTH = 8;
    /** {@code |} 수 상한(가지 32개). */
    public static final int MAX_BARS = 31;
    /** 수량자 수 상한. */
    public static final int MAX_QUANTIFIERS = 32;
    /** 와일드카드 {@code *} 수 상한. */
    public static final int MAX_STARS = 16;
    /** 질의 하나의 무늬 노드 수 상한. */
    public static final int MAX_PATTERN_NODES = 8;
    /** 펼친 NFA 상태 수 상한 — 기준 구현의 자동자 한도(4.19). 무늬 256자·반복 100에서 흔한 무늬는 수백 상태다. */
    public static final int MAX_STATES = 20_000;

    /** 정규식 메타 글자(3.45). 글자 그대로 쓰려면 앞에 {@code \}. */
    private static final String REGEX_META = ".*+?()[]{}|\\^$@&~<>#\"";

    private final PatternOp op;
    private final Node root;
    private final Nfa nfa;

    private TextPattern(PatternOp op, Node root, Nfa nfa) {
        this.op = op;
        this.root = root;
        this.nfa = nfa;
    }

    /**
     * 무늬를 검사하고 만든다.
     *
     * @param op wildcard 또는 regex
     * @param pattern 무늬 원문
     * @param pointer 오류에 적을 JSON Pointer(노드)
     * @throws IrException 문법 오류({@code invalid-pattern}), 상한 초과({@code query-too-complex})
     */
    public static TextPattern compile(PatternOp op, String pattern, String pointer) throws IrException {
        int[] cps = pattern.codePoints().toArray();
        if (cps.length == 0 || cps.length > MAX_LENGTH) {
            throw new IrException(ProblemTypes.BAD_REQUEST, pointer + "/pattern", "무늬의 길이는 1~" + MAX_LENGTH + " 코드 포인트다");
        }
        Node root = op == PatternOp.WILDCARD ? new WildcardParser(cps, pointer).parse() : new RegexParser(cps, pointer).parse();
        Nfa nfa = Nfa.build(root, pointer);
        return new TextPattern(op, root, nfa);
    }

    public PatternOp op() {
        return op;
    }

    /**
     * 값 전체가 무늬에 맞는가(3.43). 시간은 값 길이 × 상태 수에 비례한다.
     *
     * @param value 값(코드 포인트로 읽는다)
     * @param caseSensitive 거짓이면 ASCII 글자만 접는다(3.47)
     */
    public boolean matches(String value, boolean caseSensitive) {
        return nfa.matches(value, caseSensitive);
    }

    /**
     * ClickHouse {@code match()}(RE2)에 줄 무늬: {@code (?s)^(?:…)$}. 대소문자 무시는 {@code (?i)}(유니코드 접기)가 아니라
     * ASCII 글자를 {@code [aA]}로 펼친다(3.47). 글자는 RE2 이스케이프로 적는다.
     */
    public String toRe2(boolean caseSensitive) {
        StringBuilder out = new StringBuilder("(?s)^(?:");
        render(root, caseSensitive, out);
        return out.append(")$").toString();
    }

    /**
     * Lucene {@code RegExp}(구문 플래그 {@code NONE} — 확장 연산 끔)에 줄 무늬(G22). Lucene 정규식은 원래 말 전체에 맞추므로(3.43)
     * 앞뒤 고정 표시가 없다. {@code .}은 줄바꿈을 포함한 코드 포인트 하나다(3.46). 글자는 영숫자가 아니면 모두 {@code \}로
     * 이스케이프한다(Lucene은 {@code \} 뒤의 아무 글자를 글자 그대로 읽는다 — {@code @}·{@code "}·{@code <} 같은 연산 글자 포함).
     * 대소문자 무시는 Lucene의 ASCII 플래그 대신 ASCII 글자를 {@code [aA]}로 펼친다(3.47) — 클래스 범위·부정 클래스까지 RE2 번역과
     * 같은 뜻이 되게.
     */
    public String toLuceneRegExp(boolean caseSensitive) {
        StringBuilder out = new StringBuilder();
        renderLucene(root, caseSensitive, out);
        return out.toString();
    }

    private static void renderLucene(Node node, boolean caseSensitive, StringBuilder out) {
        switch (node) {
            case Lit lit -> {
                if (!caseSensitive && isAsciiLetter(lit.cp())) {
                    out.append('[').appendCodePoint(lit.cp()).appendCodePoint(swapCase(lit.cp())).append(']');
                } else {
                    luceneChar(lit.cp(), out);
                }
            }
            case Any any -> out.append('.');
            case CharClass cls -> {
                out.append('[');
                if (cls.negated()) {
                    out.append('^');
                }
                int[] r = cls.ranges();
                for (int k = 0; k < r.length; k += 2) {
                    luceneRange(r[k], r[k + 1], out);
                    if (!caseSensitive) {
                        int a = Math.max(r[k], 'a');
                        int b = Math.min(r[k + 1], 'z');
                        if (a <= b) {
                            luceneRange(a - 32, b - 32, out);
                        }
                        a = Math.max(r[k], 'A');
                        b = Math.min(r[k + 1], 'Z');
                        if (a <= b) {
                            luceneRange(a + 32, b + 32, out);
                        }
                    }
                }
                out.append(']');
            }
            case Concat concat -> {
                for (Node part : concat.parts()) {
                    renderLucene(part, caseSensitive, out);
                }
            }
            case Alt alt -> {
                out.append('(');
                for (int k = 0; k < alt.branches().size(); k++) {
                    if (k > 0) {
                        out.append('|');
                    }
                    renderLucene(alt.branches().get(k), caseSensitive, out);
                }
                out.append(')');
            }
            case Repeat repeat -> {
                out.append('(');
                renderLucene(repeat.node(), caseSensitive, out);
                out.append(')');
                if (repeat.max() < 0) {
                    out.append(repeat.min() == 0 ? "*" : repeat.min() == 1 ? "+" : "{" + repeat.min() + ",}");
                } else if (repeat.min() == 0 && repeat.max() == 1) {
                    out.append('?');
                } else if (repeat.min() == repeat.max()) {
                    out.append('{').append(repeat.min()).append('}');
                } else {
                    out.append('{').append(repeat.min()).append(',').append(repeat.max()).append('}');
                }
            }
        }
    }

    private static void luceneRange(int lo, int hi, StringBuilder out) {
        luceneChar(lo, out);
        if (hi != lo) {
            out.append('-');
            luceneChar(hi, out);
        }
    }

    /** 영숫자가 아닌 글자는 모두 {@code \}로(클래스 안·밖 같다). 한글 등 비ASCII 영숫자는 그대로. */
    private static void luceneChar(int cp, StringBuilder out) {
        if (!Character.isLetterOrDigit(cp)) {
            out.append('\\');
        }
        out.appendCodePoint(cp);
    }

    // --- 구문 트리 -------------------------------------------------------------------------------------------------

    private sealed interface Node permits Lit, Any, CharClass, Concat, Alt, Repeat {
    }

    /** 글자 하나. */
    private record Lit(int cp) implements Node {
    }

    /** 아무 코드 포인트 하나(줄바꿈 포함). */
    private record Any() implements Node {
    }

    /** 클래스. {@code ranges}는 [lo, hi] 쌍. */
    private record CharClass(boolean negated, int[] ranges) implements Node {

        boolean contains(int cp) {
            for (int i = 0; i < ranges.length; i += 2) {
                if (cp >= ranges[i] && cp <= ranges[i + 1]) {
                    return true;
                }
            }
            return false;
        }

        boolean test(int cp, boolean caseSensitive) {
            boolean in = contains(cp) || (!caseSensitive && isAsciiLetter(cp) && contains(swapCase(cp)));
            return in != negated;
        }
    }

    private record Concat(List<Node> parts) implements Node {
    }

    private record Alt(List<Node> branches) implements Node {
    }

    /** {@code max < 0}이면 끝이 없다. */
    private record Repeat(Node node, int min, int max) implements Node {
    }

    // --- 와일드카드 ------------------------------------------------------------------------------------------------

    private static final class WildcardParser {
        private final int[] cps;
        private final String pointer;

        WildcardParser(int[] cps, String pointer) {
            this.cps = cps;
            this.pointer = pointer;
        }

        Node parse() throws IrException {
            List<Node> parts = new ArrayList<>();
            int stars = 0;
            for (int i = 0; i < cps.length; i++) {
                int c = cps[i];
                if (c == '\\') {
                    if (i + 1 >= cps.length || (cps[i + 1] != '*' && cps[i + 1] != '?' && cps[i + 1] != '\\')) {
                        throw syntax(pointer, i, "와일드카드 이스케이프는 \\* \\? \\\\ 뿐이다");
                    }
                    parts.add(new Lit(cps[++i]));
                } else if (c == '*') {
                    if (++stars > MAX_STARS) {
                        throw tooComplex(pointer, i, "`*`가 " + MAX_STARS + "개를 넘는다");
                    }
                    parts.add(new Repeat(new Any(), 0, -1));
                } else if (c == '?') {
                    parts.add(new Any());
                } else {
                    parts.add(new Lit(c));
                }
            }
            return new Concat(parts);
        }
    }

    // --- 정규식 부분 문법 (3.45) -------------------------------------------------------------------------------------

    private static final class RegexParser {
        private final int[] cps;
        private final String pointer;
        private int i;
        private int depth;
        private int bars;
        private int quantifiers;

        RegexParser(int[] cps, String pointer) {
            this.cps = cps;
            this.pointer = pointer;
        }

        Node parse() throws IrException {
            Node node = alt();
            if (i != cps.length) {
                throw syntax(pointer, i, "짝 없는 `)`");
            }
            return node;
        }

        private boolean more() {
            return i < cps.length;
        }

        private Node alt() throws IrException {
            List<Node> branches = new ArrayList<>();
            while (true) {
                branches.add(concat());
                if (!more() || cps[i] != '|') {
                    return branches.size() == 1 ? branches.get(0) : new Alt(branches);
                }
                if (++bars > MAX_BARS) {
                    throw tooComplex(pointer, i, "가지가 " + (MAX_BARS + 1) + "개를 넘는다");
                }
                i++;
            }
        }

        private Node concat() throws IrException {
            List<Node> parts = new ArrayList<>();
            while (more() && cps[i] != '|' && cps[i] != ')') {
                Node atom = atom();
                parts.add(quantifier(atom));
            }
            if (parts.isEmpty()) {
                throw syntax(pointer, i, "빈 가지");
            }
            return parts.size() == 1 ? parts.get(0) : new Concat(parts);
        }

        private Node atom() throws IrException {
            int start = i;
            int c = cps[i];
            if (c == '(') {
                if (i + 1 < cps.length && cps[i + 1] == '?') {
                    throw syntax(pointer, start, "`(?` 묶음(플래그·이름·둘러보기)은 받지 않는다");
                }
                if (++depth > MAX_DEPTH) {
                    throw tooComplex(pointer, start, "묶음 깊이가 " + MAX_DEPTH + "을 넘는다");
                }
                i++;
                Node inner = alt();
                if (!more() || cps[i] != ')') {
                    throw syntax(pointer, i, "닫히지 않은 `(`");
                }
                i++;
                depth--;
                return inner;
            }
            if (c == '[') {
                return charClass();
            }
            if (c == '.') {
                i++;
                return new Any();
            }
            if (c == '\\') {
                if (i + 1 >= cps.length || REGEX_META.indexOf(cps[i + 1]) < 0) {
                    throw syntax(pointer, start, "\\ 뒤에는 메타 글자만 온다(줄임 클래스 \\d \\w \\s \\b·역참조는 받지 않는다)");
                }
                i += 2;
                return new Lit(cps[i - 1]);
            }
            if (c < 0x10000 && REGEX_META.indexOf(c) >= 0) {
                throw syntax(pointer, start, "이스케이프하지 않은 메타 글자 '" + new String(Character.toChars(c)) + "'");
            }
            i++;
            return new Lit(c);
        }

        private int classChar() throws IrException {
            int c = cps[i];
            if (c == '\\') {
                if (i + 1 >= cps.length || "\\][^-".indexOf(cps[i + 1]) < 0) {
                    throw syntax(pointer, i, "클래스 안 이스케이프는 \\\\ \\] \\[ \\^ \\- 뿐이다");
                }
                i += 2;
                return cps[i - 1];
            }
            if (c == '[' || c == ']' || c == '-') {
                throw syntax(pointer, i, "클래스 안의 '" + (char) c + "'는 이스케이프한다");
            }
            i++;
            return c;
        }

        private Node charClass() throws IrException {
            int start = i;
            i++;
            boolean negated = false;
            if (more() && cps[i] == '^') {
                negated = true;
                i++;
            }
            List<Integer> ranges = new ArrayList<>();
            while (true) {
                if (!more()) {
                    throw syntax(pointer, start, "닫히지 않은 `[`");
                }
                if (cps[i] == ']') {
                    if (ranges.isEmpty()) {
                        throw syntax(pointer, start, "빈 클래스");
                    }
                    i++;
                    int[] out = new int[ranges.size()];
                    for (int k = 0; k < out.length; k++) {
                        out[k] = ranges.get(k);
                    }
                    return new CharClass(negated, out);
                }
                int lo = classChar();
                int hi = lo;
                if (more() && cps[i] == '-') {
                    i++;
                    if (!more()) {
                        throw syntax(pointer, start, "닫히지 않은 `[`");
                    }
                    hi = classChar();
                    if (lo > hi) {
                        throw syntax(pointer, i, "범위의 앞이 뒤보다 크다");
                    }
                }
                ranges.add(lo);
                ranges.add(hi);
            }
        }

        private Node quantifier(Node atom) throws IrException {
            if (!more()) {
                return atom;
            }
            int start = i;
            int c = cps[i];
            int min;
            int max;
            switch (c) {
                case '*' -> {
                    min = 0;
                    max = -1;
                    i++;
                }
                case '+' -> {
                    min = 1;
                    max = -1;
                    i++;
                }
                case '?' -> {
                    min = 0;
                    max = 1;
                    i++;
                }
                case '{' -> {
                    i++;
                    int n = number();
                    if (n < 0) {
                        throw syntax(pointer, start, "`{` 뒤에 수가 없다(`{,m}`은 받지 않는다)");
                    }
                    int m = n;
                    if (more() && cps[i] == ',') {
                        i++;
                        if (more() && cps[i] == '}') {
                            m = -1;
                        } else {
                            m = number();
                            if (m < 0) {
                                throw syntax(pointer, i, "`{n,m}`의 m이 수가 아니다");
                            }
                        }
                    }
                    if (!more() || cps[i] != '}') {
                        throw syntax(pointer, i, "닫히지 않은 `{`");
                    }
                    i++;
                    if (m >= 0 && n > m) {
                        throw syntax(pointer, start, "`{n,m}`에서 n > m");
                    }
                    if (n > MAX_REPEAT || m > MAX_REPEAT) {
                        throw tooComplex(pointer, start, "반복 상한 " + MAX_REPEAT + "을 넘는다");
                    }
                    min = n;
                    max = m;
                }
                default -> {
                    return atom;
                }
            }
            if (++quantifiers > MAX_QUANTIFIERS) {
                throw tooComplex(pointer, start, "수량자가 " + MAX_QUANTIFIERS + "개를 넘는다");
            }
            if (more() && "*+?{".indexOf(cps[i]) >= 0) {
                throw syntax(pointer, i, "겹친 수량자(게으른·소유 수량자 포함)는 받지 않는다");
            }
            return new Repeat(atom, min, max);
        }

        /** 10진 수. 없으면 -1. 너무 크면 상한 검사가 걸리도록 잘라 둔다. */
        private int number() {
            int start = i;
            int value = 0;
            while (more() && cps[i] >= '0' && cps[i] <= '9') {
                value = Math.min(value * 10 + (cps[i] - '0'), 1_000_000);
                i++;
            }
            return i > start ? value : -1;
        }
    }

    // --- NFA (톰프슨) ------------------------------------------------------------------------------------------------

    /**
     * 상태: 글자 시험 하나와 다음 상태, 또는 빈 전이(분기 둘까지). 맞춤 = 값 끝에서 끝 상태에 닿는다.
     * 값 하나를 맞출 때 상태 수만큼의 배열 넷을 한 번 만들고, 코드 포인트마다 세대 표시로 다시 쓴다.
     */
    private static final class Nfa {
        private static final int SPLIT = -1;
        private static final int MATCH = -2;

        /** 상태마다: 시험(SPLIT·MATCH 또는 글자 시험 번호), 다음 1, 다음 2. */
        private int[] kind = new int[64];
        private int[] out1 = new int[64];
        private int[] out2 = new int[64];
        private final List<Node> tests = new ArrayList<>();
        private int size;
        private int start;
        private final String pointer;

        private Nfa(String pointer) {
            this.pointer = pointer;
        }

        static Nfa build(Node root, String pointer) throws IrException {
            Nfa nfa = new Nfa(pointer);
            int match = nfa.state(MATCH, -1, -1);
            nfa.start = nfa.compile(root, match);
            return nfa;
        }

        private int state(int k, int o1, int o2) throws IrException {
            if (size >= MAX_STATES) {
                throw tooComplex(pointer, 0, "무늬를 펼친 자동자가 " + MAX_STATES + " 상태를 넘는다");
            }
            if (size == kind.length) {
                kind = Arrays.copyOf(kind, size * 2);
                out1 = Arrays.copyOf(out1, size * 2);
                out2 = Arrays.copyOf(out2, size * 2);
            }
            kind[size] = k;
            out1[size] = o1;
            out2[size] = o2;
            return size++;
        }

        /** {@code node}를 맞춘 뒤 {@code next}로 가는 조각의 시작 상태. 뒤에서 앞으로 만든다. */
        private int compile(Node node, int next) throws IrException {
            return switch (node) {
                case Lit lit -> test(lit, next);
                case Any any -> test(any, next);
                case CharClass cls -> test(cls, next);
                case Concat concat -> {
                    int at = next;
                    for (int k = concat.parts().size() - 1; k >= 0; k--) {
                        at = compile(concat.parts().get(k), at);
                    }
                    yield at;
                }
                case Alt alt -> {
                    int at = compile(alt.branches().get(alt.branches().size() - 1), next);
                    for (int k = alt.branches().size() - 2; k >= 0; k--) {
                        at = state(SPLIT, compile(alt.branches().get(k), next), at);
                    }
                    yield at;
                }
                case Repeat repeat -> repeat(repeat, next);
            };
        }

        private int test(Node node, int next) throws IrException {
            tests.add(node);
            return state(tests.size() - 1, next, -1);
        }

        private int repeat(Repeat repeat, int next) throws IrException {
            int at = next;
            if (repeat.max() < 0) {
                // x* : 고리 하나. 뒤로 가는 빈 전이는 고리 상태로 돌아간다.
                int loop = state(SPLIT, -1, next);
                int body = compile(repeat.node(), loop);
                out1[loop] = body;
                at = loop;
            } else {
                // 선택 복사본 (max - min)개: x? x? …
                for (int k = 0; k < repeat.max() - repeat.min(); k++) {
                    int body = compile(repeat.node(), at);
                    at = state(SPLIT, body, at);
                }
            }
            for (int k = 0; k < repeat.min(); k++) {
                at = compile(repeat.node(), at);
            }
            return at;
        }

        boolean matches(String value, boolean caseSensitive) {
            int[] current = new int[size];
            int[] next = new int[size];
            int[] mark = new int[size];
            int[] stack = new int[2 * size + 2];
            int generation = 1;
            int[] count = {0};
            add(current, count, start, mark, generation, stack);
            int currentCount = count[0];
            int index = 0;
            while (index < value.length()) {
                int cp = value.codePointAt(index);
                index += Character.charCount(cp);
                generation++;
                count[0] = 0;
                for (int k = 0; k < currentCount; k++) {
                    int s = current[k];
                    int t = kind[s];
                    if (t >= 0 && accepts(tests.get(t), cp, caseSensitive)) {
                        add(next, count, out1[s], mark, generation, stack);
                    }
                }
                if (count[0] == 0) {
                    return false;
                }
                int[] swap = current;
                current = next;
                next = swap;
                currentCount = count[0];
            }
            for (int k = 0; k < currentCount; k++) {
                if (kind[current[k]] == MATCH) {
                    return true;
                }
            }
            return false;
        }

        /** 빈 전이를 따라 상태를 더한다(같은 세대에 한 번). 스택으로 — 재귀 깊이가 무늬에 따라 커지지 않게. */
        private void add(int[] list, int[] count, int s, int[] mark, int generation, int[] stack) {
            int top = 0;
            stack[top++] = s;
            while (top > 0) {
                int at = stack[--top];
                if (at < 0 || mark[at] == generation) {
                    continue;
                }
                mark[at] = generation;
                if (kind[at] == SPLIT) {
                    stack[top++] = out2[at];
                    stack[top++] = out1[at];
                } else {
                    list[count[0]++] = at;
                }
            }
        }

        private static boolean accepts(Node test, int cp, boolean caseSensitive) {
            return switch (test) {
                case Any any -> true;
                case Lit lit -> lit.cp() == cp || (!caseSensitive && isAsciiLetter(cp) && swapCase(cp) == lit.cp());
                case CharClass cls -> cls.test(cp, caseSensitive);
                default -> false;
            };
        }
    }

    // --- RE2 번역 ----------------------------------------------------------------------------------------------------

    private static void render(Node node, boolean caseSensitive, StringBuilder out) {
        switch (node) {
            case Lit lit -> {
                if (!caseSensitive && isAsciiLetter(lit.cp())) {
                    out.append('[').appendCodePoint(lit.cp()).appendCodePoint(swapCase(lit.cp())).append(']');
                } else {
                    literal(lit.cp(), out);
                }
            }
            case Any any -> out.append('.');
            case CharClass cls -> {
                out.append('[');
                if (cls.negated()) {
                    out.append('^');
                }
                int[] r = cls.ranges();
                for (int k = 0; k < r.length; k += 2) {
                    classRange(r[k], r[k + 1], out);
                    if (!caseSensitive) {
                        foldRange(r[k], r[k + 1], 'a', 'z', -32, out);
                        foldRange(r[k], r[k + 1], 'A', 'Z', 32, out);
                    }
                }
                out.append(']');
            }
            case Concat concat -> {
                for (Node part : concat.parts()) {
                    render(part, caseSensitive, out);
                }
            }
            case Alt alt -> {
                out.append("(?:");
                for (int k = 0; k < alt.branches().size(); k++) {
                    if (k > 0) {
                        out.append('|');
                    }
                    render(alt.branches().get(k), caseSensitive, out);
                }
                out.append(')');
            }
            case Repeat repeat -> {
                out.append("(?:");
                render(repeat.node(), caseSensitive, out);
                out.append(')');
                if (repeat.max() < 0) {
                    out.append(repeat.min() == 0 ? "*" : repeat.min() == 1 ? "+" : "{" + repeat.min() + ",}");
                } else if (repeat.min() == 0 && repeat.max() == 1) {
                    out.append('?');
                } else if (repeat.min() == repeat.max()) {
                    out.append('{').append(repeat.min()).append('}');
                } else {
                    out.append('{').append(repeat.min()).append(',').append(repeat.max()).append('}');
                }
            }
        }
    }

    /** [lo, hi] ∩ [from, to]가 있으면 그 부분을 shift만큼 옮겨 더한다(ASCII 대소문자 펼치기). */
    private static void foldRange(int lo, int hi, int from, int to, int shift, StringBuilder out) {
        int a = Math.max(lo, from);
        int b = Math.min(hi, to);
        if (a <= b) {
            classRange(a + shift, b + shift, out);
        }
    }

    private static void classRange(int lo, int hi, StringBuilder out) {
        classChar(lo, out);
        if (hi != lo) {
            out.append('-');
            classChar(hi, out);
        }
    }

    /** 클래스 안 글자: ASCII 구두점은 모두 이스케이프한다(RE2는 구두점 이스케이프를 받는다). */
    private static void classChar(int cp, StringBuilder out) {
        if (cp < 0x80 && !Character.isLetterOrDigit(cp) && cp > 0x20) {
            out.append('\\');
        }
        appendRaw(cp, out);
    }

    /** 클래스 밖 글자: ASCII 구두점은 이스케이프한다. */
    private static void literal(int cp, StringBuilder out) {
        if (cp < 0x80 && !Character.isLetterOrDigit(cp) && cp > 0x20 && cp != ' ') {
            out.append('\\');
        }
        appendRaw(cp, out);
    }

    /** 제어 문자·줄바꿈은 RE2 16진 이스케이프로(무늬 문자열에 날 글자를 두지 않는다). */
    private static void appendRaw(int cp, StringBuilder out) {
        if (cp < 0x20 || cp == 0x7F) {
            out.append(String.format("\\x{%x}", cp));
        } else {
            out.appendCodePoint(cp);
        }
    }

    // --- 도우미 -----------------------------------------------------------------------------------------------------

    static boolean isAsciiLetter(int cp) {
        return (cp >= 'a' && cp <= 'z') || (cp >= 'A' && cp <= 'Z');
    }

    static int swapCase(int cp) {
        return cp >= 'a' && cp <= 'z' ? cp - 32 : cp >= 'A' && cp <= 'Z' ? cp + 32 : cp;
    }

    /** {@link #syntax}·{@link #tooComplex}가 이유 앞에 붙이는 위치 머리. */
    private static final String POSITION_PREFIX = "위치 ";

    /**
     * {@link #compile}이 던진 무늬 오류의 위치 — 무늬 안 코드 포인트 번호(0부터). DSL 파서가 검색창의 열로 되짚는 데 쓴다(spec/dsl §6).
     *
     * @return 위치. 위치가 없는 오류(길이 등)면 -1
     */
    public static int errorPosition(IrException e) {
        String reason = e.errors().isEmpty() ? "" : e.errors().get(0).reason();
        int colon = reason.indexOf(':');
        if (!reason.startsWith(POSITION_PREFIX) || colon < 0) {
            return -1;
        }
        try {
            return Integer.parseInt(reason.substring(POSITION_PREFIX.length(), colon));
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /** 무늬 오류의 이유에서 위치 머리를 뗀 글. */
    public static String errorReason(IrException e) {
        String reason = e.errors().isEmpty() ? e.getMessage() : e.errors().get(0).reason();
        int colon = reason.indexOf(": ");
        return reason.startsWith(POSITION_PREFIX) && colon >= 0 ? reason.substring(colon + 2) : reason;
    }

    private static IrException syntax(String pointer, int position, String reason) {
        return new IrException(ProblemTypes.INVALID_PATTERN, pointer + "/pattern", POSITION_PREFIX + position + ": " + reason);
    }

    private static IrException tooComplex(String pointer, int position, String reason) {
        return new IrException(ProblemTypes.QUERY_TOO_COMPLEX, pointer + "/pattern", POSITION_PREFIX + position + ": " + reason);
    }
}
