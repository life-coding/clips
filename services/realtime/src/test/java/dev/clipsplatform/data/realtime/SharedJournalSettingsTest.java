package dev.clipsplatform.data.realtime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 공유 Journal 설정 파일(operations.md §4.4): Go 쪽(journal/go/shared.go)과 같은 규칙. */
class SharedJournalSettingsTest {

    @TempDir
    Path dir;

    @Test
    void journalLocationComesFromSharedFile() throws Exception {
        Path shared = write("journal.json", "{\"settings\": {\"data.journal.mode\": \"performance\","
                + " \"data.journal.root\": \"/run/clips/journal\", \"data.journal.spill_root\": \"/var/lib/clips/journal\"}}");
        Path own = write("realtime.properties", "data.realtime.state_dir=/var/lib/clips/realtime\n");

        RealtimeSettings settings = RealtimeSettings.from(RealtimeMain.settingsValues(
                new String[] {"--journal-config", shared.toString(), own.toString()}, Map.of()));

        assertEquals(Path.of("/run/clips/journal"), settings.journalRoot());
        assertEquals(Optional.of(Path.of("/var/lib/clips/journal")), settings.journalSpillRoot());
        assertEquals(Path.of("/var/lib/clips/realtime"), settings.stateDir());
    }

    @Test
    void sameKeyInOwnSettingsIsRejected() throws Exception {
        Path shared = write("journal.json", "{\"settings\": {\"data.journal.root\": \"/run/clips/journal\"}}");
        Path own = write("realtime.properties", "data.journal.root=/dev/shm/ingest/journal\n");

        IllegalArgumentException fromFile = assertThrows(IllegalArgumentException.class, () -> RealtimeMain
                .settingsValues(new String[] {"--journal-config", shared.toString(), own.toString()}, Map.of()));
        assertTrue(fromFile.getMessage().contains("data.journal.root"));
        assertFalse(fromFile.getMessage().contains("/dev/shm"), "메시지에 값을 넣지 않는다");

        // 시스템 속성(-D)도 자기 설정이다.
        assertThrows(IllegalArgumentException.class, () -> RealtimeMain.settingsValues(
                new String[] {"--journal-config", shared.toString()}, Map.of("data.journal.root", "/tmp/j")));
    }

    @Test
    void malformedSharedFilesAreRejected() {
        for (String body : new String[] {"{\"settings\": {\"data.realtime.instance\": \"a\"}}",
                "{\"settings\": {\"data.journal.root\": 1}}", "{\"settings\": {}, \"listeners\": []}", "[]",
                "data.journal.root=/x"}) {
            assertThrows(IllegalArgumentException.class, () -> SharedJournalSettings.parse(body), body);
        }
    }

    @Test
    void oversizedFileAndBadArgumentsAreRejected() throws Exception {
        Path big = write("big.json", "{\"settings\": {\"data.journal.root\": \""
                + "a".repeat(SharedJournalSettings.MAX_FILE_BYTES) + "\"}}");
        assertThrows(IllegalArgumentException.class, () -> SharedJournalSettings.load(big));
        assertThrows(IllegalArgumentException.class,
                () -> RealtimeMain.settingsValues(new String[] {"--journal-config"}, Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> RealtimeMain.settingsValues(new String[] {"a.properties", "b.properties"}, Map.of()));
    }

    private Path write(String name, String body) throws Exception {
        Path file = dir.resolve(name);
        Files.writeString(file, body, StandardCharsets.UTF_8);
        return file;
    }
}
