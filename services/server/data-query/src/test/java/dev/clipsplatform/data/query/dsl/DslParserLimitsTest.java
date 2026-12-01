package dev.clipsplatform.data.query.dsl;

// 파서가 신뢰 경계로서 지켜야 하는 것들: 길이·깊이·노드 수 상한, 그리고 상한을 끌 수 없음.
// 근거: docs/coding-rules.md §3.1, spec/ir/README.md 미결정 I6.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.fields.StaticFieldRegistry;
import dev.clipsplatform.data.query.ir.FilterNode;
import java.time.Duration;
import java.util.Collections;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class DslParserLimitsTest {

    /** 응답에 그대로 나가면 안 되는 제어문자(BEL). 문자 코드로 적어 소스에 제어문자를 넣지 않는다. */
    private static final char BELL = 7;

    private final DslParser parser =
            new DslParser(StaticFieldRegistry.provisional(), QueryLimits.defaults());

    @Test
    @DisplayName("입력 길이 상한을 넘으면 거절한다")
    void inputLengthLimited() {
        String tooLong = "action = deny OR ".repeat(600) + "action = deny";
        assertTrue(tooLong.length() > QueryLimits.DEFAULT_MAX_DSL_LENGTH);
        DslParseException e = assertThrows(DslParseException.class, () -> parser.parse(tooLong));
        assertEquals(ProblemTypes.DSL_PARSE_ERROR, e.problemType());
        assertTrue(e.errors().get(0).reason().contains("길이 상한"), e.getMessage());
    }

    @Test
    @DisplayName("괄호를 깊게 중첩해도 스택이 터지지 않고 거절된다")
    void deepParenthesesRejected() {
        int depth = 2000;
        String deep = "(".repeat(depth) + "action = deny" + ")".repeat(depth);
        DslParseException e = assertThrows(DslParseException.class, () -> parser.parse(deep));
        assertEquals(ProblemTypes.QUERY_TOO_COMPLEX, e.problemType());
        assertTrue(e.errors().get(0).reason().contains("중첩 깊이"), e.getMessage());
    }

    @Test
    @DisplayName("NOT을 길게 이어도 거절된다")
    void deepNotChainRejected() {
        String deep = "NOT ".repeat(1000) + "action = deny";
        DslParseException e = assertThrows(DslParseException.class, () -> parser.parse(deep));
        assertTrue(e.errors().get(0).reason().contains("중첩 깊이"), e.getMessage());
    }

    @Test
    @DisplayName("노드 수 상한을 넘으면 거절한다")
    void nodeCountLimited() {
        // 길이 상한에 먼저 걸리지 않도록 노드 상한만 낮춘 설정으로 본다.
        QueryLimits tightNodes = new QueryLimits(QueryLimits.DEFAULT_MAX_ROWS,
                QueryLimits.DEFAULT_MAX_SCANNED_ROWS, QueryLimits.DEFAULT_MAX_BYTES,
                QueryLimits.DEFAULT_TIMEOUT, QueryLimits.DEFAULT_MAX_FILTER_DEPTH, 8,
                QueryLimits.DEFAULT_MAX_DSL_LENGTH);
        DslParser tight = new DslParser(StaticFieldRegistry.provisional(), tightNodes);
        String many = String.join(" OR ", Collections.nCopies(20, "action = deny"));
        DslParseException e = assertThrows(DslParseException.class, () -> tight.parse(many));
        assertEquals(ProblemTypes.QUERY_TOO_COMPLEX, e.problemType());
        assertTrue(e.errors().get(0).reason().contains("노드 수"), e.getMessage());
    }

    @Test
    @DisplayName("깊이 상한 안의 질의는 통과한다 (사람이 쓰는 조건은 걸리지 않는다)")
    void reasonableDepthAccepted() throws DslParseException {
        String nested = "(".repeat(10) + "action = deny" + ")".repeat(10);
        assertTrue(parser.parse(nested).isPresent());
    }

    @Test
    @DisplayName("상한을 0이나 음수로 끌 수 없다")
    void limitsCannotBeDisabled() {
        assertThrows(IllegalArgumentException.class, () -> QueryLimits.defaults().withMaxRows(0));
        assertThrows(IllegalArgumentException.class, () -> QueryLimits.defaults().withMaxScannedRows(0));
        assertThrows(IllegalArgumentException.class,
                () -> new QueryLimits(1, 1, 1, Duration.ZERO, 1, 1, 1));
        assertThrows(IllegalArgumentException.class,
                () -> new QueryLimits(1, 1, 1, Duration.ofSeconds(-1), 1, 1, 1));
    }

    @Test
    @DisplayName("오류 메시지에 내부 정보를 담지 않는다")
    void errorMessagesStayOutsideTheServer() {
        DslParseException e = assertThrows(DslParseException.class, () -> parser.parse("nope = 1"));
        String message = e.getMessage() + e.errors().get(0).reason() + e.errors().get(0).snippet();
        assertFalse(message.contains("dev.clipsplatform"), message);
        assertFalse(message.contains("Exception"), message);
    }

    @Test
    @DisplayName("제어문자가 섞인 발췌를 그대로 돌려주지 않는다")
    void snippetIsSanitised() {
        String withControlCharacter = "nope" + BELL + " = 1";
        DslParseException e = assertThrows(DslParseException.class, () -> parser.parse(withControlCharacter));
        for (DslError error : e.errors()) {
            assertFalse(error.snippet().indexOf(BELL) >= 0, error.snippet());
        }
    }

    @Test
    @DisplayName("같은 입력은 같은 IR이 된다")
    void deterministic() throws DslParseException {
        Optional<FilterNode> first = parser.parse("action = deny AND dst_port = 445");
        Optional<FilterNode> second = parser.parse("action = deny AND dst_port = 445");
        assertEquals(first, second);
    }
}
