package dev.clipsplatform.data.ingestconfig;

// B8: 씨앗 장비의 칸 이름 — 계약(device-registry.yaml DeviceSpec, ingest config.go Device)의 id·source_ips를 읽고, S4까지의 옛 칸
// device_id·addr도 같은 뜻으로 받는다. 맞지 않는 행은 건너뛰되 이유가 남는다. DB 없이 돈다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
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
        assertEquals(List.of("127.0.0.11", "10.0.0.11"), devices.get(0).sourceIps());
        assertEquals("fw-hq", devices.get(0).name());
        assertEquals(Optional.of("Asia/Seoul"), devices.get(0).timezone(), "ingest 파일의 timezone도 넣는다");
        assertEquals(Optional.empty(), devices.get(1).timezone());
        assertEquals(List.of("127.0.0.12"), devices.get(1).sourceIps(), "옛 칸 addr·device_id");
        assertEquals("seed-device-12", devices.get(1).name());
        assertEquals(List.of("127.0.0.13", "10.0.0.13"), devices.get(2).sourceIps(), "둘 다 있으면 합치고 겹침은 하나");
    }

    @Test
    void skippedRowsSayWhatIsMissing() throws Exception {
        assertEquals("장비 번호 id(정수 ≥ 1)가 없다", reason("{\"source_ips\": [\"10.0.0.1\"], \"device_type\": \"" + typeName() + "\"}"));
        assertEquals("출발지 IP source_ips가 없다", reason("{\"id\": 3, \"device_type\": \"" + typeName() + "\"}"));
        assertEquals("장비 유형 device_type이 없다", reason("{\"id\": 3, \"source_ips\": [\"10.0.0.1\"]}"));
        assertTrue(reason("{\"id\": 3, \"source_ips\": [\"10.0.0.1\"], \"device_type\": \"NO_SUCH_TYPE\"}")
                .startsWith("모르는 장비 유형"));
    }

    private String reason(String row) throws Exception {
        SeedFile.Result result = SeedFile.device((JsonObject) Json.parse(row), Optional.empty(), content);
        assertTrue(result.device().isEmpty(), row);
        return result.reason();
    }
}
