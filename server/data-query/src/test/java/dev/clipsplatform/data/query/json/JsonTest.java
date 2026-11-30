package dev.clipsplatform.data.query.json;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 최소 JSON 구현. IR 검증이 이 위에 서 있으므로 깨진 입력을 확실히 거절해야 한다. */
class JsonTest {

    @Test
    @DisplayName("읽고 쓰면 같은 값이 된다")
    void roundTrip() throws JsonParseException {
        String text = "{\"a\":[1,2.5,true,null,\"x\"],\"b\":{\"c\":-3}}";
        Json value = Json.parse(text);
        assertEquals(text, value.toJson());
    }

    @Test
    @DisplayName("정수와 소수를 구분한다 (int64 리터럴 검증에 필요하다)")
    void integerAndDecimalDiffer() throws JsonParseException {
        assertTrue(((JsonNumber) Json.parse("445")).integral());
        assertTrue(!((JsonNumber) Json.parse("445.0")).integral());
        assertEquals(445L, ((JsonNumber) Json.parse("445")).longValue());
    }

    @Test
    @DisplayName("같은 속성 이름이 두 번 나오면 거절한다")
    void duplicateMemberRejected() {
        JsonParseException e = assertThrows(JsonParseException.class,
                () -> Json.parse("{\"a\":1,\"a\":2}"));
        assertTrue(e.getMessage().contains("두 번"), e.getMessage());
    }

    @Test
    @DisplayName("깊은 중첩을 거절한다 (역직렬화 폭탄)")
    void deepNestingRejected() {
        String deep = "[".repeat(5000) + "]".repeat(5000);
        JsonParseException e = assertThrows(JsonParseException.class, () -> Json.parse(deep));
        assertTrue(e.getMessage().contains("중첩"), e.getMessage());
    }

    @Test
    @DisplayName("오류에 줄·열 번호가 있다")
    void errorHasPosition() {
        JsonParseException e = assertThrows(JsonParseException.class, () -> Json.parse("{\n  \"a\" 1}"));
        assertEquals(2, e.line());
        assertTrue(e.column() > 1);
    }

    @Test
    @DisplayName("문서 끝 뒤의 내용을 거절한다")
    void trailingContentRejected() {
        assertThrows(JsonParseException.class, () -> Json.parse("{} {}"));
    }

    @Test
    @DisplayName("제어문자와 따옴표를 이스케이프해서 쓴다")
    void writesEscapes() {
        assertEquals("\"a\\nb\\\"c\"", Json.of("a\nb\"c").toJson());
    }
}
