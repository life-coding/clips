package dev.clipsplatform.bootstrap;

// 시스템 정보(system.yaml SystemInfo): 설치 파일에서 판·프로파일·Journal 모드·마지막 업그레이드, 시스템 시간대·UTC 차이(J40 요청 칸).
// 손으로 고친·깨진 파일은 그 칸만 null이다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.JsonObject;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SystemInfoReaderTest {

    private static final Instant NOW = Instant.parse("2026-12-25T03:00:00Z");

    @TempDir
    Path dir;

    private ServerConfig.SystemFiles files() {
        return new ServerConfig.SystemFiles(Optional.of(dir.resolve("VERSION")), Optional.of(dir.resolve("profile")),
                Optional.of(dir.resolve("journal.json")), Optional.of(dir.resolve("last-result.json")));
    }

    @Test
    void readsInstalledFiles() throws Exception {
        Files.writeString(dir.resolve("VERSION"), "0.2.0-1\n");
        Files.writeString(dir.resolve("profile"), "M\n");
        Files.writeString(dir.resolve("journal.json"), "{\"settings\":{\"data.journal.mode\":\"durable\"}}");
        Files.writeString(dir.resolve("last-result.json"), "{\"from_version\":\"0.1.0-1\",\"to_version\":\"0.2.0-1\","
                + "\"outcome\":\"rolled_back\",\"reason\":\"건강 확인 실패:\\nserver\",\"finished_at\":\"2026-12-25T02:00:00Z\"}");
        String json = new SystemInfoReader(files(), ZoneId.of("Asia/Seoul"), Optional::empty).read(NOW).toJson();
        assertTrue(json.contains("\"version\":\"0.2.0-1\""), json);
        assertTrue(json.contains("\"profile\":\"M\""), json);
        assertTrue(json.contains("\"journal_mode\":\"durable\""), json);
        assertTrue(json.contains("\"time_zone\":{\"id\":\"Asia/Seoul\",\"utc_offset\":\"+09:00\"}"), json);
        assertTrue(json.contains("\"server_time\":\"2026-12-25T03:00:00Z\""), json);
        assertTrue(json.contains("\"outcome\":\"rolled_back\""), json);
        assertTrue(json.contains("\"reason\":\"건강 확인 실패: server\""), "제어 문자는 공백으로: " + json);
        assertTrue(json.contains("\"last_backup\":null"), json);
    }

    @Test
    void brokenOrMissingFilesBecomeNull() throws Exception {
        Files.writeString(dir.resolve("profile"), "XL\n");
        Files.writeString(dir.resolve("journal.json"), "{not json");
        Files.writeString(dir.resolve("last-result.json"), "{\"from_version\":\"0.1.0\",\"to_version\":\"$(rm -rf)\","
                + "\"outcome\":\"succeeded\",\"finished_at\":\"2026-12-25T02:00:00Z\"}");
        JsonObject info = new SystemInfoReader(files(), ZoneId.of("UTC"), Optional::empty).read(NOW);
        String json = info.toJson();
        assertTrue(json.contains("\"profile\":null"), json);
        assertTrue(json.contains("\"journal_mode\":null"), json);
        assertTrue(json.contains("\"last_upgrade\":null"), "무늬 밖 판이면 통째로 버린다: " + json);
        assertTrue(json.contains("\"utc_offset\":\"+00:00\""), json);
        // 판 파일이 없으면 jar 판 또는 dev.
        assertTrue(json.contains("\"version\":\""), json);
    }

    @Test
    void offsetsFollowDaylightSaving() {
        assertEquals("-05:00", SystemInfoReader.offset(ZoneId.of("America/New_York"), Instant.parse("2026-01-15T00:00:00Z")));
        assertEquals("-04:00", SystemInfoReader.offset(ZoneId.of("America/New_York"), Instant.parse("2026-07-15T00:00:00Z")));
        assertEquals("+05:30", SystemInfoReader.offset(ZoneId.of("Asia/Kolkata"), NOW));
    }
}
