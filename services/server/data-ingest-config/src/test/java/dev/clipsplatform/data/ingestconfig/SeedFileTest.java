package dev.clipsplatform.data.ingestconfig;

// B8·H26: 씨앗 장비의 칸 이름 — 계약(device-registry.yaml DeviceSpec, ingest config.go Device)의 칸을 읽고, S4까지의 옛 칸
// device_id·addr도 같은 뜻으로 받는다. 식별 방법 셋(ip·hostname_first·header_id_first)을 모두 읽고, 버릴 때는 어느 칸이
// 없어서인지 남긴다. DB 없이 돈다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.device.registry.DeviceSpec;
import dev.clipsplatform.device.registry.IdentMode;
import dev.clipsplatform.device.registry.SeedDevice;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SeedFileTest {

    private final ContentPack content = ContentPack.load();

    /** 사전의 첫 장비 유형 이름 — 장비 이름을 시험에 적지 않는다. */
    private String typeName() {
        return content.deviceTypes().values().stream().filter(type -> !type.retired()).findFirst().orElseThrow().name();
    }

    @Test
    void readsTheContractNamesLikeIngest(@TempDir Path dir) throws Exception {
        Path file = dir.resolve("ingest.json");
        Files.writeString(file, """
                {"devices": [
                  {"id": 11, "name": "fw-hq", "device_type": "%1$s", "site_id": 1, "source_ips": ["127.0.0.11", "10.0.0.11"], "timezone": "Asia/Seoul"},
                  {"device_id": 12, "addr": "127.0.0.12", "device_type": "%1$s"},
                  {"id": 13, "addr": "127.0.0.13", "source_ips": ["127.0.0.13", "10.0.0.13"], "device_type": "%1$s"}
                ]}""".formatted(typeName()));
        List<SeedDevice> devices = SeedFile.read(file, content).devices();
        assertEquals(3, devices.size());
        assertEquals(11, devices.get(0).id());
        assertEquals(List.of("127.0.0.11", "10.0.0.11"), devices.get(0).spec().match().sourceIps());
        assertEquals("fw-hq", devices.get(0).spec().name());
        assertEquals(1, devices.get(0).spec().siteId());
        assertEquals(IdentMode.IP, devices.get(0).spec().identMode(), "ident_mode를 적지 않으면 ip");
        assertEquals(Optional.of("Asia/Seoul"), devices.get(0).spec().timezone(), "ingest 파일의 timezone도 넣는다");
        assertEquals(Optional.empty(), devices.get(1).spec().timezone());
        assertEquals(List.of("127.0.0.12"), devices.get(1).spec().match().sourceIps(), "옛 칸 addr·device_id");
        assertEquals("seed-device-12", devices.get(1).spec().name());
        assertEquals(List.of("127.0.0.13", "10.0.0.13"), devices.get(2).spec().match().sourceIps(),
                "둘 다 있으면 합치고 겹침은 하나");
    }

    @Test
    void readsAllThreeIdentModesAndTheirKeys() throws Exception {
        DeviceSpec hostname = read("""
                {"id": 21, "device_type": "%s", "ident_mode": "hostname_first", "hostnames": ["FW-01", "FW-02"],
                 "allowed_sources": ["127.0.0.1", "10.0.0.0/24"], "source_ips": [], "log_type_id": "custom.fw",
                 "tenant_id": 0, "site_id": 0, "enabled": false}""".formatted(typeName()));
        assertEquals(IdentMode.HOSTNAME_FIRST, hostname.identMode());
        assertEquals(List.of("FW-01", "FW-02"), hostname.match().hostnames());
        assertEquals(List.of("127.0.0.1", "10.0.0.0/24"), hostname.match().allowedSources());
        assertTrue(hostname.match().sourceIps().isEmpty(), "빈 source_ips로도 장비가 된다");
        assertEquals(Optional.of("custom.fw"), hostname.logTypes().legacyLogTypeId());
        assertEquals(false, hostname.enabled());

        DeviceSpec header = read("""
                {"id": 22, "device_type": "%s", "ident_mode": "header_id_first", "header_ids": ["dev-7"],
                 "allowed_sources": ["192.0.2.0/24"]}""".formatted(typeName()));
        assertEquals(IdentMode.HEADER_ID_FIRST, header.identMode());
        assertEquals(List.of("dev-7"), header.match().headerIds());
        assertTrue(header.enabled(), "enabled를 적지 않으면 켬");
    }

    @Test
    void skippedRowsSayWhichFieldIsMissing() throws Exception {
        String type = typeName();
        assertEquals("장비 번호 id(정수 ≥ 1)가 없다", reason("{\"source_ips\": [\"10.0.0.1\"], \"device_type\": \"" + type + "\"}"));
        assertEquals("식별 키가 없다(source_ips·hostnames·header_ids가 모두 비었다)",
                reason("{\"id\": 3, \"device_type\": \"" + type + "\"}"));
        assertEquals("장비 유형 device_type이 없다", reason("{\"id\": 3, \"source_ips\": [\"10.0.0.1\"]}"));
        assertTrue(reason("{\"id\": 3, \"source_ips\": [\"10.0.0.1\"], \"device_type\": \"NO_SUCH_TYPE\"}")
                .startsWith("모르는 장비 유형"));
        assertTrue(reason("{\"id\": 3, \"device_type\": \"" + type + "\", \"ident_mode\": \"guess\", \"source_ips\": [\"10.0.0.1\"]}")
                .startsWith("모르는 식별 방법 ident_mode"));
        assertEquals("식별 방법 hostname_first인데 호스트 이름 hostnames가 없다", reason("{\"id\": 3, \"device_type\": \"" + type
                + "\", \"ident_mode\": \"hostname_first\", \"source_ips\": [\"10.0.0.1\"], \"allowed_sources\": [\"10.0.0.1\"]}"));
        assertEquals("식별 방법 header_id_first인데 헤더 장비 ID header_ids가 없다", reason("{\"id\": 3, \"device_type\": \""
                + type + "\", \"ident_mode\": \"header_id_first\", \"hostnames\": [\"a\"], \"allowed_sources\": [\"10.0.0.1\"]}"));
        assertTrue(reason("{\"id\": 3, \"device_type\": \"" + type + "\", \"token_sha256\": [\"" + "a".repeat(64) + "\"]}")
                .contains("token_sha256은 씨앗으로 넣지 않는다"), "토큰만 있는 장비는 이유를 적고 버린다(H26 범위 조정 3)");
    }

    @Test
    void hostnameIdentWithoutAllowedSourcesIsRejected() throws Exception {
        // IC-N5: 호스트 이름은 보내는 쪽이 꾸밀 수 있다. 허용 출발지 없이 받으면 누구나 이 장비로 들어온다.
        String reason = reason("{\"id\": 4, \"device_type\": \"" + typeName()
                + "\", \"ident_mode\": \"hostname_first\", \"hostnames\": [\"FW-01\"], \"source_ips\": []}");
        assertTrue(reason.startsWith("식별 방법 hostname_first인데 허용 출발지 allowed_sources가 없다"), reason);
    }

    @Test
    void hostileFieldsAreBounded() throws Exception {
        String type = typeName();
        assertEquals("hostnames[0]가 255자를 넘는다", reason("{\"id\": 5, \"device_type\": \"" + type
                + "\", \"ident_mode\": \"hostname_first\", \"allowed_sources\": [\"10.0.0.1\"], \"hostnames\": [\""
                + "h".repeat(256) + "\"]}"));
        assertEquals("source_ips[1]가 문자열이 아니다", reason("{\"id\": 5, \"device_type\": \"" + type
                + "\", \"source_ips\": [\"10.0.0.1\", 7]}"));
        assertEquals("allowed_sources가 문자열 배열이 아니다", reason("{\"id\": 5, \"device_type\": \"" + type
                + "\", \"source_ips\": [\"10.0.0.1\"], \"allowed_sources\": \"10.0.0.0/8\"}"));
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 33; i++) {
            many.append(i == 0 ? "" : ",").append("\"10.0.1.").append(i).append('"');
        }
        assertEquals("source_ips가 32개를 넘는다(IC-N3)", reason("{\"id\": 5, \"device_type\": \"" + type
                + "\", \"source_ips\": [" + many + "]}"));
        assertEquals("테넌트 tenant_id가 0~4294967295 밖이다", reason("{\"id\": 5, \"device_type\": \"" + type
                + "\", \"source_ips\": [\"10.0.0.1\"], \"tenant_id\": -1}"));
    }

    private DeviceSpec read(String row) throws Exception {
        SeedFile.Result result = SeedFile.device((JsonObject) Json.parse(row), Optional.empty(), content);
        assertTrue(result.device().isPresent(), result.reason());
        return result.device().get().spec();
    }

    private String reason(String row) throws Exception {
        SeedFile.Result result = SeedFile.device((JsonObject) Json.parse(row), Optional.empty(), content);
        assertTrue(result.device().isEmpty(), row);
        return result.reason();
    }
}
