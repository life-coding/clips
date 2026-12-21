package dev.clipsplatform.data.forwarding;

// 스냅샷의 이름 표 (forwarding.yaml ForwardingSnapshot devices·device_types·log_type_fields, forwarding.md §4.9 "스냅샷 내용").
//
// forwarder가 수신 스냅샷을 따로 읽지 않게 형식에 필요한 이름만 싣는다: syslog HOSTNAME = 장비 이름(없으면 출발지 IP),
// APP-NAME = 장비 유형 이름, 정규화 JSON 키 = OCSF 경로. 원천은 수신 설정(장비 대장·장비 유형)이다.
// log_type_fields(사용자 등록 로그 유형 필드의 OCSF 경로)는 싣는 형식을 A가 정한다(forwarding.md §5 T4) — 그때까지 빈 배열이다.
// TODO(H32-후속): T4가 서면 사용자 로그 유형 필드(field_id → 이름·OCSF 경로)를 싣는다.

import dev.clipsplatform.data.alerting.CanonicalJson;
import dev.clipsplatform.data.ingestconfig.DeviceType;
import dev.clipsplatform.data.ingestconfig.IngestConfig;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.device.registry.Device;
import dev.clipsplatform.device.registry.RegisteredDevice;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * 이름 표 한 벌. 불변이다.
 *
 * @param devices 삭제되지 않은 장비(모든 테넌트)
 * @param deviceTypes 장비 유형 코드 → 이름(내장 + 사용자 정의, 폐기 포함)
 * @param logTypeFields 사용자 등록 로그 유형 필드(아직 빈 배열 — 머리 주석)
 */
record NameTables(JsonArray devices, JsonArray deviceTypes, JsonArray logTypeFields) {

    /** forwarding.yaml device_types[].name 상한. */
    static final int MAX_TYPE_NAME = 32;

    /** 수신 설정에서 읽는다. 장비는 호출자의 트랜잭션에서, 장비 유형은 그 모듈의 읽기로. */
    static NameTables read(Connection tx, IngestConfig ingest) throws SQLException {
        List<Json> devices = new ArrayList<>();
        for (RegisteredDevice registered : ingest.registry().snapshot(tx)) {
            Device device = registered.device();
            Optional<String> sourceIp = device.match().sourceIps().stream().findFirst();
            devices.add(JsonObject.builder().put("id", device.id()).put("tenant_id", device.tenantId())
                    .put("name", device.name())
                    .put("source_ip", sourceIp.<Json>map(JsonString::new).orElse(JsonNull.INSTANCE)).build());
        }
        List<Json> types = new ArrayList<>();
        for (DeviceType type : ingest.deviceTypes().list(Optional.empty(), true)) {
            String name = type.name().length() <= MAX_TYPE_NAME ? type.name() : type.name().substring(0, MAX_TYPE_NAME);
            types.add(JsonObject.builder().put("code", type.code()).put("name", name).build());
        }
        return new NameTables(JsonArray.of(devices), JsonArray.of(types), JsonArray.of(List.of()));
    }

    /** 이름 표의 digest(RFC 8785 + SHA-256). 바뀌었는지 보는 데만 쓴다. */
    String digest() {
        return CanonicalJson.sha256(CanonicalJson.write(JsonObject.builder().put("devices", devices)
                .put("device_types", deviceTypes).put("log_type_fields", logTypeFields).build()));
    }
}
