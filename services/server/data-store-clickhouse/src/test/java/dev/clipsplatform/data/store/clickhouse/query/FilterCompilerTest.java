package dev.clipsplatform.data.store.clickhouse.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * SQL 생성 골든. ClickHouse 없이 돈다. 값이 SQL에 이어 붙지 않고 매개변수로 가는지, 값이 없는 필드의 비교가 거짓이
 * 되도록 감싸는지, 자리(컬럼·타입별 Map)를 스키마에서 고르는지를 문자열로 못박는다.
 */
class FilterCompilerTest {

    private static final FieldLocator LOCATOR = new FieldLocator(StorageLayout.load());

    private record Compiled(String sql, Map<String, String> params) {
    }

    private static Compiled compile(String table, String filterJson) throws Exception {
        FilterNode node = IrReader.readFilter(Json.parse(filterJson), "/filter");
        SqlParams params = new SqlParams();
        String sql = new FilterCompiler(name -> LOCATOR.locate(table, name), params).compile(node);
        return new Compiled(sql, params.values());
    }

    @Test
    void stringEqualityIsParameterizedAndNullSafe() throws Exception {
        Compiled c = compile("log_traffic",
                "{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\",\"value\":\"x' OR 1=1 --\"}}");
        // action은 ci: 저장된 비교 키(없으면 값)와 접은 리터럴을 비교한다(H5, EqualityKeys).
        assertEquals("(ifNull(isNotNull(`action`) AND ifNull(`action__key`, `action`) = {p0:String}, 0))", c.sql());
        assertEquals(Map.of("p0", "x\\' or 1=1 --"), c.params());
    }

    @Test
    void caseSensitiveIdentifierComparesTheValueSoBloomApplies() throws Exception {
        Compiled c = compile("log_traffic",
                "{\"op\":\"eq\",\"field\":\"session_id\",\"value\":{\"type\":\"string\",\"value\":\"Sess-A\"}}");
        assertEquals("(ifNull(isNotNull(`session_id`) AND `session_id` = {p0:String}, 0))", c.sql());
        assertEquals(Map.of("p0", "Sess-A"), c.params());
    }

    @Test
    void countryUsesItsKeyColumn() throws Exception {
        Compiled c = compile("log_traffic",
                "{\"op\":\"eq\",\"field\":\"src_country\",\"value\":{\"type\":\"country\",\"value\":\"CN\"}}");
        assertEquals("(ifNull(isNotNull(`src_country`) AND ifNull(`src_country__key`, `src_country`) = {p0:String}, 0))",
                c.sql());
    }

    @Test
    void orderedStringComparisonUsesTheKey() throws Exception {
        // S4 §3.15: 순서 비교도 비교 키로 한다(ci는 접은 값, 리터럴도 같은 함수로 접는다).
        Compiled c = compile("log_traffic",
                "{\"op\":\"lt\",\"field\":\"action\",\"value\":{\"type\":\"string\",\"value\":\"B\"}}");
        assertEquals("(ifNull(isNotNull(`action`) AND ifNull(`action__key`, `action`) < {p0:String}, 0))", c.sql());
        assertEquals(Map.of("p0", "b"), c.params());
        // cs 식별자는 키가 없어 값 그대로 비교한다(인덱스·정렬 키를 그대로 쓴다).
        Compiled cs = compile("log_traffic",
                "{\"op\":\"gte\",\"field\":\"session_id\",\"value\":{\"type\":\"string\",\"value\":\"A\"}}");
        assertEquals("(ifNull(isNotNull(`session_id`) AND `session_id` >= {p0:String}, 0))", cs.sql());
    }

    @Test
    void ciDeviceStringUsesTheKeyMap() throws Exception {
        // ci 문자열 장비 칸. A12에서 dev.attack_id(dpxIps)가 매핑되어 사라져 AIPS dev.device_id로 본다.
        Compiled c = compile("log_threat",
                "{\"op\":\"eq\",\"field\":\"dev.device_id\",\"value\":{\"type\":\"string\",\"value\":\"UUID-X\"}}");
        assertEquals("(ifNull(mapContains(`dev_str`, {p2:String}) AND if(mapContains(`dev_str_key`, {p0:String}), "
                + "`dev_str_key`[{p0:String}], `dev_str`[{p0:String}]) = {p1:String}, 0))", c.sql());
        assertEquals(Map.of("p0", "dev.device_id", "p1", "uuid-x", "p2", "dev.device_id"), c.params());
    }

    @Test
    void aliasResolvesToTheModelColumn() throws Exception {
        Compiled c = compile("log_traffic",
                "{\"op\":\"eq\",\"field\":\"sip\",\"value\":{\"type\":\"ip\",\"value\":\"192.0.2.1\"}}");
        assertEquals("(ifNull(isNotNull(`src_ip`) AND `src_ip` = {p0:IPv6}, 0))", c.sql());
        assertEquals(Map.of("p0", "::ffff:192.0.2.1"), c.params());
    }

    @Test
    void notEqualMeansPresentAndDifferent() throws Exception {
        Compiled c = compile("log_traffic",
                "{\"op\":\"ne\",\"field\":\"dst_port\",\"value\":{\"type\":\"int64\",\"value\":445}}");
        assertEquals("(ifNull(isNotNull(`dst_port`) AND NOT (`dst_port` = {p0:Int64}), 0))", c.sql());
    }

    @Test
    void literalOfAnotherTypeNeverMatchesButNeStillNeedsPresence() throws Exception {
        assertEquals("0", compile("log_traffic",
                "{\"op\":\"eq\",\"field\":\"dst_port\",\"value\":{\"type\":\"string\",\"value\":\"445\"}}").sql());
        assertEquals("(ifNull(isNotNull(`dst_port`), 0))", compile("log_traffic",
                "{\"op\":\"ne\",\"field\":\"dst_port\",\"value\":{\"type\":\"string\",\"value\":\"445\"}}").sql());
    }

    @Test
    void deviceFieldWithTwoTypesLooksInEachTypedMap() throws Exception {
        // reason은 threat 모듈에 따라 숫자이기도 문자열이기도 하다(H2 남은 문제 3). A8에서 TG traffic 모듈이
        // 빠져 traffic의 reason은 한 타입이 됐으므로 threat로 본다. 숫자 리터럴은 숫자 Map만 본다.
        Compiled c = compile("log_threat",
                "{\"op\":\"eq\",\"field\":\"reason\",\"value\":{\"type\":\"int64\",\"value\":5}}");
        assertEquals("(ifNull(mapContains(`dev_i64`, {p2:String}) AND `dev_i64`[{p0:String}] = {p1:Int64}, 0))",
                c.sql());
        Compiled exists = compile("log_threat", "{\"op\":\"exists\",\"field\":\"reason\"}");
        assertEquals(2, exists.sql().split(" OR ").length, exists.sql());
    }

    @Test
    void unknownFieldIsAbsentEverywhere() throws Exception {
        assertEquals("0", compile("log_threat", "{\"op\":\"exists\",\"field\":\"no_such_field\"}").sql());
        assertEquals("(NOT 0)", compile("log_threat",
                "{\"op\":\"not\",\"node\":{\"op\":\"exists\",\"field\":\"no_such_field\"}}").sql());
    }

    @Test
    void asciiCaseInsensitiveContainsUsesTheIndexExpression() throws Exception {
        Compiled c = compile("log_threat",
                "{\"op\":\"contains\",\"field\":\"url\",\"value\":\"Lo%gin\",\"case_sensitive\":false}");
        assertEquals("(ifNull(isNotNull(`url`) AND lower(assumeNotNull(`url`)) LIKE {p0:String}, 0))", c.sql());
        assertEquals(Map.of("p0", "%lo\\\\%gin%"), c.params());
    }

    @Test
    void endsWithUsesTheIndexExpressionOrEndsWith() throws Exception {
        // S15: 대소문자 무시 + ASCII 바늘은 contains와 같은 색인 식(앞 %만), 그 밖은 endsWith(UTF-8 바이트 끝 = 코드 포인트 끝).
        Compiled ci = compile("log_threat", "{\"op\":\"ends_with\",\"field\":\"url\",\"value\":\"RCE\"}");
        assertEquals("(ifNull(isNotNull(`url`) AND lower(assumeNotNull(`url`)) LIKE {p0:String}, 0))", ci.sql());
        assertEquals(Map.of("p0", "%rce"), ci.params());
        Compiled cs = compile("log_threat",
                "{\"op\":\"ends_with\",\"field\":\"url\",\"value\":\"가c\",\"case_sensitive\":true}");
        assertEquals("(ifNull(isNotNull(`url`) AND endsWith(`url`, {p0:String}), 0))", cs.sql());
    }

    @Test
    void patternIsOneRe2MatchAnchoredWithAsciiFolding() throws Exception {
        // S15: wildcard·regex 모두 RE2 match 하나(LIKE 아님), 앞뒤 고정 + (?s), 대소문자 무시는 [aA] 펼치기(3.47).
        Compiled w = compile("log_threat", "{\"op\":\"wildcard\",\"field\":\"url\",\"pattern\":\"a?c*\"}");
        assertEquals("(ifNull(isNotNull(`url`) AND match(`url`, {p0:String}), 0))", w.sql());
        assertEquals(Map.of("p0", "(?s)^(?:[aA].[cC](?:.)*)$"), w.params());
        Compiled r = compile("log_threat",
                "{\"op\":\"regex\",\"field\":\"url\",\"pattern\":\"(x|y)+\",\"case_sensitive\":true}");
        assertEquals(Map.of("p0", "(?s)^(?:(?:(?:x|y))+)$"), r.params());
    }

    @Test
    void nonAsciiMatchLowersBothSidesInUtf8() throws Exception {
        Compiled c = compile("log_threat",
                "{\"op\":\"starts_with\",\"field\":\"url\",\"value\":\"Ü\",\"case_sensitive\":false}");
        assertEquals("(ifNull(isNotNull(`url`) AND startsWith(lowerUTF8(`url`), {p0:String}), 0))", c.sql());
        assertEquals(Map.of("p0", "ü"), c.params());
    }

    @Test
    void ipOrderingPutsIpv4BeforeIpv6() throws Exception {
        Compiled c = compile("log_traffic",
                "{\"op\":\"lt\",\"field\":\"src_ip\",\"value\":{\"type\":\"ip\",\"value\":\"2001:db8::1\"}}");
        assertEquals("(ifNull(isNotNull(`src_ip`) AND ((`src_ip` >= toIPv6('::ffff:0.0.0.0') AND `src_ip` <= "
                + "toIPv6('::ffff:255.255.255.255')) OR `src_ip` < {p0:IPv6}), 0))", c.sql());
    }

    @Test
    void categoryIsATableConstant() throws Exception {
        assertEquals("(ifNull(1 AND `category` = {p0:String}, 0))", compile("log_ddos",
                "{\"op\":\"eq\",\"field\":\"category\",\"value\":{\"type\":\"string\",\"value\":\"traffic\"}}").sql());
    }

    @Test
    void inListIsOneArrayParameterWhateverItsLength() throws Exception {
        // H20: 값마다 매개변수 하나면 URL 칸이 값 수만큼 늘어 ClickHouse HTTP가 "Too many form fields"로 거절했다.
        StringBuilder values = new StringBuilder();
        for (int i = 0; i < 1000; i++) {
            values.append(i == 0 ? "" : ",").append("{\"type\":\"ip\",\"value\":\"10.0.").append(i / 256).append('.')
                    .append(i % 256).append("\"}");
        }
        values.append(",{\"type\":\"ip\",\"value\":\"2001:DB8::1\"}");
        Compiled c = compile("log_traffic", "{\"op\":\"in\",\"field\":\"src_ip\",\"values\":[" + values + "]}");
        assertEquals("(ifNull(isNotNull(`src_ip`) AND `src_ip` IN {p0:Array(IPv6)}, 0))", c.sql());
        assertEquals(1, c.params().size());
        String array = c.params().get("p0");
        assertTrue(array.startsWith("['::ffff:10.0.0.0','::ffff:10.0.0.1',") && array.endsWith(",'2001:db8:0:0:0:0:0:1']"),
                array.substring(0, 60));
    }

    @Test
    void longListIsSplitIntoArraysUnderTheFieldValueLimit() throws Exception {
        // IR 상한 4,096개의 IPv6면 배열 하나가 ClickHouse 칸 값 상한(128 KiB)을 넘는다 — 잘라서 OR로 잇는다.
        StringBuilder values = new StringBuilder();
        for (int i = 0; i < 4096; i++) {
            values.append(i == 0 ? "" : ",").append("{\"type\":\"ip\",\"value\":\"2001:db8:ffff:ffff:ffff:ffff:ffff:")
                    .append(Integer.toHexString(i)).append("\"}");
        }
        Compiled c = compile("log_traffic", "{\"op\":\"in\",\"field\":\"src_ip\",\"values\":[" + values + "]}");
        assertTrue(c.params().size() >= 3, c.params().keySet().toString());
        int elements = 0;
        for (String array : c.params().values()) {
            int encoded = URLEncoder.encode(array, StandardCharsets.UTF_8).length();
            assertTrue(encoded <= FilterCompiler.ARRAY_PARAM_ENCODED, Integer.toString(encoded));
            elements += array.split(",").length;
        }
        assertEquals(4096, elements);
        assertTrue(c.sql().contains("`src_ip` IN {p0:Array(IPv6)} OR `src_ip` IN {p1:Array(IPv6)}"), c.sql());
    }

    @Test
    void inListOfStringsUsesTheKeyAndEscapesEachElement() throws Exception {
        Compiled c = compile("log_traffic", "{\"op\":\"in\",\"field\":\"action\",\"values\":["
                + "{\"type\":\"string\",\"value\":\"Deny\"},{\"type\":\"string\",\"value\":\"a'],1=1 OR ['\"},"
                + "{\"type\":\"string\",\"value\":\"b\\\\c\\td\"}]}");
        // 비교 키(ci)로 접고, 원소는 작은따옴표 안에 — 따옴표·역슬래시·탭이 배열 경계를 깨지 못한다.
        assertEquals("(ifNull(isNotNull(`action`) AND ifNull(`action__key`, `action`) IN {p0:Array(String)}, 0))", c.sql());
        assertEquals(Map.of("p0", "['deny','a\\'],1=1 or [\\'','b\\\\c\\td']"), c.params());
    }

    @Test
    void inListOnAListFieldUsesHasAny() throws Exception {
        Compiled c = compile("log_threat", "{\"op\":\"in\",\"field\":\"cwe\",\"values\":[{\"type\":\"int64\",\"value\":89},"
                + "{\"type\":\"int64\",\"value\":79}]}");
        // cwe는 장비 칸(숫자 목록 Map)이다 — 목록 칸끼리는 하나라도 겹치면 맞다.
        assertEquals("(ifNull(mapContains(`dev_i64_list`, {p2:String}) AND hasAny(`dev_i64_list`[{p0:String}], "
                + "{p1:Array(Int64)}), 0))", c.sql());
        assertEquals("[89,79]", c.params().get("p1"));
    }

    @Test
    void sameListInSeveralTablesIsSentOnce() {
        // 원천 records는 카테고리 테이블마다 같은 필터를 다시 컴파일한다 — 큰 배열은 한 번만 싣는다(URL 상한).
        SqlParams params = new SqlParams();
        String first = params.add("Array(IPv6)", "['::1']");
        assertEquals(first, params.add("Array(IPv6)", "['::1']"));
        assertEquals("{p1:Array(IPv6)}", params.add("Array(IPv6)", "['::2']"));
        assertEquals("{p2:Array(String)}", params.add("Array(String)", "['::1']"));
        assertEquals(3, params.values().size());
        // 스칼라는 전처럼 매번 새 자리표.
        assertEquals("{p3:String}", params.add("String", "x"));
        assertEquals("{p4:String}", params.copy().add("String", "x"));
        assertEquals(first, params.copy().add("Array(IPv6)", "['::1']"));
    }

    @Test
    void quoteEscapesEverythingThatCouldEndTheElement() {
        assertEquals("'a\\'b\\\\c\\td\\ne\\rf\\0g'", FilterCompiler.quote("a'b\\c\td\ne\rf\0g"));
    }
}
