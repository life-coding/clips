package dev.clipsplatform.data.ingest.config;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;

/** 설정 파일 검증. Go 구현의 config_test.go와 같은 규칙(모르는 칸 거절, tls 거절, 겹치는 id·주소 거절). */
class IngestConfigTest {

    private static String withListeners(String listeners) {
        return "{\"listeners\": [" + listeners + "]}";
    }

    @Test
    void exampleFileParses() throws Exception {
        Path root = Path.of(System.getProperty("clips.repoRoot"));
        String text = Files.readString(root.resolve("services/ingest/java/ingest.example.json"))
                .replace("\"data.store.clickhouse.password_env\": \"CLIPS_CH_PASSWORD\"",
                        "\"data.store.clickhouse.password\": \"not-a-real-password\"");
        IngestConfig c = IngestConfig.parse(text);
        assertEquals(3, c.listeners().size());
        assertEquals(Duration.ofMinutes(5), c.ingest().tcpIdleTimeout());
        assertEquals(8L << 20, c.ingest().httpMaxRequestBytes());
        assertEquals("192.0.2.10", c.devices().get(0).addr());
        assertEquals("127.0.0.1:9102", c.ingest().metricsAddr());
        assertEquals(32, c.ingest().listenersMax());
    }

    @Test
    void defaultsForSideBySideSpike() {
        // ingest-go(9101)와 함께 띄울 때 겹치지 않는 권고값 (ops-metrics.yaml "프로세스 구분과 지표 포트").
        IngestSettings d = IngestConfig.parse("{}").ingest();
        assertEquals("127.0.0.1:9102", d.metricsAddr());
        assertEquals(32, d.listenersMax());
    }

    @Test
    void listenerCountLimit() {
        String two = "{\"id\": \"a\", \"protocol\": \"udp\", \"port\": 5514, \"device_type\": \"NGFW\"},"
                + "{\"id\": \"b\", \"protocol\": \"tcp\", \"port\": 5514, \"device_type\": \"NGFW\"}";
        assertThrows(IllegalArgumentException.class, () -> IngestConfig.parse(
                "{\"settings\": {\"data.ingest.listeners.max\": \"1\"}, \"listeners\": [" + two + "]}"));
        assertEquals(2, IngestConfig.parse(
                "{\"settings\": {\"data.ingest.listeners.max\": \"2\"}, \"listeners\": [" + two + "]}").listeners().size());
        assertThrows(IllegalArgumentException.class, () -> IngestConfig.parse(
                "{\"settings\": {\"data.ingest.listeners.max\": \"0\"}}"));
    }

    @Test
    void rejectsBadInput() {
        assertThrows(IllegalArgumentException.class, () -> IngestConfig.parse("{\"typo\": 1}"));
        assertThrows(IllegalArgumentException.class, () -> IngestConfig.parse(withListeners(
                "{\"id\": \"a\", \"protocol\": \"tls\", \"port\": 1, \"device_type\": \"NGFW\"}")));
        assertThrows(IllegalArgumentException.class, () -> IngestConfig.parse(withListeners(
                "{\"id\": \"a\", \"protocol\": \"udp\", \"port\": 1, \"device_type\": \"NGFW\", \"extra\": 1}")));
        assertThrows(IllegalArgumentException.class, () -> IngestConfig.parse(withListeners(
                "{\"id\": \"a\", \"protocol\": \"udp\", \"port\": 1, \"device_type\": \"NGFW\"},"
                        + "{\"id\": \"a\", \"protocol\": \"tcp\", \"port\": 2, \"device_type\": \"NGFW\"}")));
        assertThrows(IllegalArgumentException.class, () -> IngestConfig.parse(
                "{\"devices\": [{\"addr\": \"example.com\", \"device_id\": 1}]}"), "이름은 조회하지 않고 거절");
        assertThrows(IllegalArgumentException.class, () -> IngestConfig.parse(
                "{\"devices\": [{\"addr\": \"10.0.0.1\", \"device_id\": 0}]}"), "device_id 0은 미등록 값");
        assertThrows(IllegalArgumentException.class, () -> IngestConfig.parse(
                "{\"settings\": {\"data.ingest.syslog.max_message_bytes\": \"100\"}}"), "RFC 5426: 480 이상");
    }

    @Test
    void secretsNotInToString() {
        IngestConfig c = IngestConfig.parse("{\"settings\": {\"data.store.clickhouse.password\": \"s3cr3t-fake\"}}");
        assertEquals(-1, c.toString().indexOf("s3cr3t-fake"));
    }
}
