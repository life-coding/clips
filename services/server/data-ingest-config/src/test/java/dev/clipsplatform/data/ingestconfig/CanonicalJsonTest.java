package dev.clipsplatform.data.ingestconfig;

// RFC 8785(JCS): ingest가 같은 규칙으로 digest를 다시 계산하므로 한 글자도 어긋나면 안 된다. 예시는 RFC 8785 §3.2.2·부록 B.

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonNumber;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class CanonicalJsonTest {

    @Test
    void sortsMembersByUtf16AndEscapesMinimally() throws Exception {
        String input = "{\"b\": [1, true, null], \"a\": \"\\u00e9\\n\\u0001\\\"\", \"\\u20ac\": 1, \"\\ud83d\\ude00\": 2,"
                + " \"\\ufb33\": 3}";
        // U+1F600(서로게이트 D83D)이 U+FB33보다 앞선다 — 코드 포인트가 아니라 UTF-16 코드 단위 순(RFC 8785 §3.2.3).
        assertEquals("{\"a\":\"é\\n\\u0001\\\"\",\"b\":[1,true,null],\"€\":1,\"😀\":2,\"דּ\":3}",
                CanonicalJson.write(Json.parse(input)));
    }

    @ParameterizedTest
    @CsvSource({
        "0.0, 0",
        "-0.0, 0",
        "1E21, 1e+21",
        "1E20, 100000000000000000000",
        "123.456, 123.456",
        "0.000001, 0.000001",
        "0.0000001, 1e-7",
        "4.50, 4.5",
        "2e-3, 0.002",
        "1.7976931348623157e308, 1.7976931348623157e+308",
        "5e-324, 5e-324",
        "-1.5, -1.5"
    })
    void formatsNumbersLikeEcmaScript(String input, String expected) throws Exception {
        assertEquals(expected, CanonicalJson.number((JsonNumber) Json.parse(input)));
    }

    @Test
    void integersStayIntegers() {
        assertEquals("9007199254740991", CanonicalJson.number(JsonNumber.of(9_007_199_254_740_991L)));
        assertEquals("-42", CanonicalJson.number(JsonNumber.of(-42)));
    }

    @Test
    void digestIsLowerHexSha256OfUtf8() {
        assertEquals("44136fa355b3678a1146ad16f7e8649e94fb4fc21fe77e8310c060f61caaff8a", CanonicalJson.sha256("{}"));
    }
}
