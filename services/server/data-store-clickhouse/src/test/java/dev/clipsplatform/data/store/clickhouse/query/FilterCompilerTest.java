package dev.clipsplatform.data.store.clickhouse.query;

import static org.junit.jupiter.api.Assertions.assertEquals;

import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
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
        assertEquals("(ifNull(isNotNull(`action`) AND `action` = {p0:String}, 0))", c.sql());
        assertEquals(Map.of("p0", "x\\' OR 1=1 --"), c.params());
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
        // reason은 traffic 모듈에 따라 숫자이기도 문자열이기도 하다(H2 남은 문제 3). 숫자 리터럴은 숫자 Map만 본다.
        Compiled c = compile("log_traffic",
                "{\"op\":\"eq\",\"field\":\"reason\",\"value\":{\"type\":\"int64\",\"value\":5}}");
        assertEquals("(ifNull(mapContains(`dev_i64`, {p2:String}) AND `dev_i64`[{p0:String}] = {p1:Int64}, 0))",
                c.sql());
        Compiled exists = compile("log_traffic", "{\"op\":\"exists\",\"field\":\"reason\"}");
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
}
