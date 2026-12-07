package dev.clipsplatform.data.query.fields;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** 빌드 목록 + 실행 중 사용자 칸(H13). */
class LayeredFieldRegistryTest {

    private static final long MODULE = 1_000_000_001L;

    private static RuntimeFieldSource source(long version, List<RuntimeDeviceField> fields) {
        return new RuntimeFieldSource() {
            @Override
            public long version() {
                return version;
            }

            @Override
            public List<RuntimeDeviceField> deviceFields() {
                return fields;
            }
        };
    }

    @Test
    void addsUserDeviceFieldsAndKeepsBuildDefinitions() throws Exception {
        SchemaFieldRegistry model = SchemaFieldRegistry.load();
        LayeredFieldRegistry fields = new LayeredFieldRegistry(model, source(1, List.of(
                new RuntimeDeviceField("syslog.hostname", FieldType.STRING, "traffic", MODULE, "user_1000000001"),
                new RuntimeDeviceField("action", FieldType.STRING, "traffic", MODULE, "user_1000000001"))));
        FieldDefinition host = fields.find("syslog.hostname").orElseThrow();
        assertEquals(FieldTier.DEVICE, host.tier());
        assertEquals(List.of("user_1000000001"), host.modules());
        assertEquals(StringEquality.TYPE_DEFAULT.key(dev.clipsplatform.data.query.FieldValueType.STRING, "GW"),
                StringEquality.of(Optional.of(host)).key(dev.clipsplatform.data.query.FieldValueType.STRING, "GW"),
                "ingest가 저장한 비교 키(값 타입 기본 ci)와 같은 규칙");
        assertEquals(model.find("action"), fields.find("action"), "공통 필드 이름은 빌드 정의가 앞선다");
        assertTrue(fields.all().stream().anyMatch(f -> f.name().equals("syslog.hostname")));
        assertEquals(model.all().size() + 1, fields.all().size());

        FieldScope scope = fields.scope(Optional.empty(), Optional.empty(), Optional.of(MODULE));
        assertTrue(scope.contains(host), "사용자 모듈 범위에 그 칸이 들어간다");
    }

    @Test
    void emptySourceIsTheBuildRegistry() {
        SchemaFieldRegistry model = SchemaFieldRegistry.load();
        LayeredFieldRegistry fields = new LayeredFieldRegistry(model, RuntimeFieldSource.NONE);
        assertEquals(model.all(), fields.all());
        assertTrue(fields.find("syslog.hostname").isEmpty());
    }
}
