package dev.clipsplatform.data.store.clickhouse.query;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.fields.FieldType;
import dev.clipsplatform.data.query.fields.RuntimeDeviceField;
import dev.clipsplatform.data.query.fields.RuntimeFieldSource;
import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 실행 중 등록한 사용자 로그 유형의 장비 칸을 위치표가 찾는다(H13). ClickHouse 없이 SQL 문자열로 본다. */
class RuntimeFieldsTest {

    /** 버전과 칸을 시험이 바꾸는 공급원. */
    private static final class Source implements RuntimeFieldSource {
        long version = 1;
        List<RuntimeDeviceField> fields = new ArrayList<>();

        @Override
        public long version() {
            return version;
        }

        @Override
        public List<RuntimeDeviceField> deviceFields() {
            return fields;
        }
    }

    @Test
    void userDeviceFieldIsLocatedInItsCategoryTableWithModuleGuard() throws Exception {
        FieldLocator locator = new FieldLocator(StorageLayout.load());
        Source source = new Source();
        locator.useRuntime(source);
        assertTrue(locator.locate("log_traffic", "syslog.hostname").isEmpty(), "등록 전에는 모른다");

        source.fields = List.of(new RuntimeDeviceField("syslog.hostname", FieldType.STRING, "traffic", 1_000_000_001L,
                "user_1000000001"));
        source.version = 2;
        assertTrue(locator.locate("log_threat", "syslog.hostname").isEmpty(), "다른 카테고리 테이블에는 없다");
        FilterNode node = IrReader.readFilter(Json.parse(
                "{\"op\":\"eq\",\"field\":\"syslog.hostname\",\"value\":{\"type\":\"string\",\"value\":\"GW-01\"}}"),
                "/filter");
        SqlParams params = new SqlParams();
        String sql = new FilterCompiler(name -> locator.locate("log_traffic", name), params).compile(node);
        // 장비 Map(dev_str)과 비교 키 Map(dev_str_key, ci라 접은 값), 그리고 사용자 모듈 조건.
        assertEquals("(ifNull((mapContains(`dev_str`, {p2:String}) AND `module_id` IN {p3:Array(UInt32)}) AND "
                + "if(mapContains(`dev_str_key`, {p0:String}), `dev_str_key`[{p0:String}], `dev_str`[{p0:String}])"
                + " = {p1:String}, 0))", sql);
        assertEquals(Map.of("p0", "syslog.hostname", "p1", "gw-01", "p2", "syslog.hostname", "p3", "[1000000001]"),
                params.values());
        assertEquals(Optional.of(FieldValueType.STRING), locator.deviceType(1_000_000_001, "syslog.hostname"));

        // 되돌려 판에서 빠지면 다시 모른다.
        source.fields = List.of();
        source.version = 3;
        assertTrue(locator.locate("log_traffic", "syslog.hostname").isEmpty());
    }
}
