package dev.clipsplatform.data.query.ir;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ProblemTypes;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.stream.Stream;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * S15 무늬(spec/ir/README.md §3.7). 받는·거절하는 예와 뜻 예는 spec/verify/s15_contract_test.go의 표를 그대로 옮겼다 —
 * 두 곳이 같은 문법을 말한다는 것을 시험이 지킨다.
 */
class TextPatternTest {

    static Stream<Arguments> regexCases() {
        return Stream.of(
                Arguments.of("ET (SCAN|POLICY) .*", ""),
                Arguments.of("(Trojan|Win32)/[A-Za-z0-9_.\\-]+", ""),
                Arguments.of("a{2}b{1,}c{0,100}", ""),
                Arguments.of("[^0-9]+", ""),
                Arguments.of("\\.\\*\\@\\&\\~\\<\\>\\#\\\"\\^\\$", ""),
                Arguments.of("[\\]\\[\\\\\\^\\-]", ""),
                Arguments.of("(((((((a)))))))", ""),
                Arguments.of("(".repeat(8) + "a" + ")".repeat(8), ""),
                Arguments.of("가.나", ""),
                Arguments.of("^abc", ProblemTypes.INVALID_PATTERN),
                Arguments.of("abc$", ProblemTypes.INVALID_PATTERN),
                Arguments.of("\\d+", ProblemTypes.INVALID_PATTERN),
                Arguments.of("\\w", ProblemTypes.INVALID_PATTERN),
                Arguments.of("(?i)abc", ProblemTypes.INVALID_PATTERN),
                Arguments.of("(?=a)", ProblemTypes.INVALID_PATTERN),
                Arguments.of("a*?", ProblemTypes.INVALID_PATTERN),
                Arguments.of("a**", ProblemTypes.INVALID_PATTERN),
                Arguments.of("a{,3}", ProblemTypes.INVALID_PATTERN),
                Arguments.of("a{3,2}", ProblemTypes.INVALID_PATTERN),
                Arguments.of("a|", ProblemTypes.INVALID_PATTERN),
                Arguments.of("|a", ProblemTypes.INVALID_PATTERN),
                Arguments.of("()", ProblemTypes.INVALID_PATTERN),
                Arguments.of("[]", ProblemTypes.INVALID_PATTERN),
                Arguments.of("[a-]", ProblemTypes.INVALID_PATTERN),
                Arguments.of("[z-a]", ProblemTypes.INVALID_PATTERN),
                Arguments.of("a@b", ProblemTypes.INVALID_PATTERN),
                Arguments.of("<1-5>", ProblemTypes.INVALID_PATTERN),
                Arguments.of("\"x\"", ProblemTypes.INVALID_PATTERN),
                Arguments.of("(a", ProblemTypes.INVALID_PATTERN),
                Arguments.of("a)", ProblemTypes.INVALID_PATTERN),
                Arguments.of("\\1", ProblemTypes.INVALID_PATTERN),
                Arguments.of("a{101}", ProblemTypes.QUERY_TOO_COMPLEX),
                Arguments.of("(".repeat(9) + "a" + ")".repeat(9), ProblemTypes.QUERY_TOO_COMPLEX),
                Arguments.of("a|".repeat(32) + "a", ProblemTypes.QUERY_TOO_COMPLEX),
                Arguments.of("a?".repeat(33), ProblemTypes.QUERY_TOO_COMPLEX));
    }

    @ParameterizedTest(name = "{0} → {1}")
    @MethodSource("regexCases")
    @DisplayName("정규식 부분 문법·상한 (3.45, 4.18·4.19) — Go 계약 시험과 같은 표")
    void regexGrammar(String pattern, String expected) {
        assertOutcome(PatternOp.REGEX, pattern, expected);
    }

    static Stream<Arguments> wildcardCases() {
        return Stream.of(
                Arguments.of("EXPLOIT*SMB*", ""),
                Arguments.of("a?c", ""),
                Arguments.of("\\*\\?\\\\", ""),
                Arguments.of("100%_x.[y]", ""),
                Arguments.of("a\\b", ProblemTypes.INVALID_PATTERN),
                Arguments.of("a\\", ProblemTypes.INVALID_PATTERN),
                Arguments.of("*a".repeat(16), ""),
                Arguments.of("*a".repeat(17), ProblemTypes.QUERY_TOO_COMPLEX));
    }

    @ParameterizedTest(name = "{0} → {1}")
    @MethodSource("wildcardCases")
    @DisplayName("와일드카드 이스케이프·`*` 상한 (3.44)")
    void wildcardGrammar(String pattern, String expected) {
        assertOutcome(PatternOp.WILDCARD, pattern, expected);
    }

    private static void assertOutcome(PatternOp op, String pattern, String expected) {
        if (expected.isEmpty()) {
            assertTrue(compileOk(op, pattern), pattern);
            return;
        }
        IrException e = assertThrows(IrException.class, () -> TextPattern.compile(op, pattern, "/filter"));
        assertEquals(expected, e.problemType());
        assertEquals("/filter/pattern", e.errors().get(0).pointer());
    }

    private static boolean compileOk(PatternOp op, String pattern) {
        try {
            TextPattern.compile(op, pattern, "/filter");
            return true;
        } catch (IrException e) {
            throw new AssertionError(pattern + ": " + e.getMessage(), e);
        }
    }

    static Stream<Arguments> semantics() {
        return Stream.of(
                Arguments.of(PatternOp.WILDCARD, "EXPLOIT*SMB*", "EXPLOIT SMB RCE", true, true),
                Arguments.of(PatternOp.WILDCARD, "EXPLOIT*SMB*", "ET EXPLOIT SMB", true, false),
                Arguments.of(PatternOp.WILDCARD, "exploit*", "EXPLOIT SMB", false, true),
                Arguments.of(PatternOp.WILDCARD, "a?c", "a가c", true, true),
                Arguments.of(PatternOp.WILDCARD, "a?c", "a가나c", true, false),
                Arguments.of(PatternOp.WILDCARD, "a?c", "a😀c", true, true),
                Arguments.of(PatternOp.WILDCARD, "100\\*", "100*", true, true),
                Arguments.of(PatternOp.WILDCARD, "100\\*", "1000", true, false),
                Arguments.of(PatternOp.WILDCARD, "a_c", "abc", true, false),
                Arguments.of(PatternOp.WILDCARD, "a*", "a\nb", true, true),
                Arguments.of(PatternOp.REGEX, "ET (SCAN|POLICY) .*", "ET SCAN Possible SSH Scan", true, true),
                Arguments.of(PatternOp.REGEX, "ET (SCAN|POLICY) .*", "x ET SCAN y", true, false),
                Arguments.of(PatternOp.REGEX, "et scan.*", "ET SCAN x", false, true),
                Arguments.of(PatternOp.REGEX, "et scan.*", "ET SCAN x", true, false),
                Arguments.of(PatternOp.REGEX, "a.c", "a\nc", true, true),
                Arguments.of(PatternOp.REGEX, "a.c", "a가c", true, true),
                Arguments.of(PatternOp.REGEX, "é", "É", false, false),
                Arguments.of(PatternOp.REGEX, "[a-c]+", "ABC", false, true),
                Arguments.of(PatternOp.REGEX, "[^a]", "A", false, false),
                Arguments.of(PatternOp.REGEX, "[^a]", "A", true, true),
                Arguments.of(PatternOp.REGEX, "(Trojan|Win32)/[A-Za-z0-9_.\\-]+", "Trojan/Win32.SmartFortress2012", true, true),
                Arguments.of(PatternOp.REGEX, "(Trojan|Win32)/[A-Za-z0-9_.\\-]+", "Win32/Bagz.worm.155140-zip-MIME-AHN", true, true),
                Arguments.of(PatternOp.REGEX, "(Trojan|Win32)/[A-Za-z0-9_.\\-]+", "Trojan/Win32 Fortress", true, false),
                Arguments.of(PatternOp.REGEX, "a{2,3}", "aaaa", true, false),
                Arguments.of(PatternOp.REGEX, "a{2,}", "aaaa", true, true),
                Arguments.of(PatternOp.REGEX, "(ab)*", "", true, true),
                Arguments.of(PatternOp.REGEX, "x(a|b)?y", "xy", true, true));
    }

    @ParameterizedTest(name = "{0} {1} ~ {2} (cs={3}) → {4}")
    @MethodSource("semantics")
    @DisplayName("뜻: 앞뒤 고정·코드 포인트 하나·줄바꿈·ASCII만 접기 (3.43·3.46·3.47)")
    void semantics(PatternOp op, String pattern, String value, boolean caseSensitive, boolean expected)
            throws IrException {
        assertEquals(expected, TextPattern.compile(op, pattern, "/filter").matches(value, caseSensitive));
    }

    @Test
    @DisplayName("RE2 번역(ClickHouse): 앞뒤 고정 + (?s), 대소문자 무시는 [aA] 펼치기, 구두점 이스케이프, 클래스 펼치기")
    void re2() throws IrException {
        assertEquals("(?s)^(?:\\.[aA](?:.)*)$", TextPattern.compile(PatternOp.REGEX, "\\.a(.)*", "/f").toRe2(false));
        assertEquals("(?s)^(?:\\.a(?:.)*)$", TextPattern.compile(PatternOp.REGEX, "\\.a(.)*", "/f").toRe2(true));
        assertEquals("(?s)^(?:[^a-cA-C])$", TextPattern.compile(PatternOp.REGEX, "[^a-c]", "/f").toRe2(false));
        assertEquals("(?s)^(?:(?:ET|x)\\@)$", TextPattern.compile(PatternOp.REGEX, "(ET|x)\\@", "/f").toRe2(true));
        assertEquals("(?s)^(?:100\\%\\_(?:.)*.)$", TextPattern.compile(PatternOp.WILDCARD, "100%_*?", "/f").toRe2(true));
        assertEquals("(?s)^(?:a\\x{a}b)$", TextPattern.compile(PatternOp.REGEX, "a\nb", "/f").toRe2(true));
    }

    @Test
    @DisplayName("적대적 무늬도 선형 시간: (a|a)*b·(a*)*b·(.*a){20}를 a 2만 개에 — 역추적이면 끝나지 않는다")
    void linearTime() {
        String value = "a".repeat(20_000);
        assertTimeoutPreemptively(Duration.ofSeconds(5), () -> {
            assertFalse(TextPattern.compile(PatternOp.REGEX, "(a|a)*b", "/f").matches(value, true));
            assertFalse(TextPattern.compile(PatternOp.REGEX, "(a*)*b", "/f").matches(value, true));
            assertTrue(TextPattern.compile(PatternOp.REGEX, "(.*a){20}", "/f").matches(value, true));
            assertFalse(TextPattern.compile(PatternOp.WILDCARD, "*a*a*a*a*a*a*a*a*b", "/f").matches(value, true));
        });
    }

    @Test
    @DisplayName("펼친 자동자 상한: (((a{100}){100}){100})은 상태 수 상한으로 query-too-complex (4.19)")
    void stateLimit() {
        IrException e = assertThrows(IrException.class,
                () -> TextPattern.compile(PatternOp.REGEX, "((a{100}){100}){100}", "/f"));
        assertEquals(ProblemTypes.QUERY_TOO_COMPLEX, e.problemType());
    }

    @Test
    @DisplayName("기준 구현은 역추적 실행기(java.util.regex)를 쓰지 않는다 (§3.7 상한)")
    void noBacktrackingEngine() throws Exception {
        for (String file : new String[] {"ir/TextPattern.java", "memory/MemoryFilter.java"}) {
            Path path = Path.of("src/main/java/dev/clipsplatform/data/query", file);
            String source = Files.readString(path, StandardCharsets.UTF_8);
            assertFalse(source.contains("import java.util.regex") || source.contains("java.util.regex.Pattern."), file);
        }
    }
}
