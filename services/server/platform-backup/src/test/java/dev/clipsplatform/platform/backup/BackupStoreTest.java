package dev.clipsplatform.platform.backup;

// 보관 디렉터리: ID 무늬 밖은 없는 것(경로 조작), 보관 개수 넘으면 오래된 것부터, 올리기 상한, 깨진 목록 칸은 건너뜀.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BackupStoreTest {

    @TempDir
    Path dir;

    private static BackupInfo info(String id, Instant at) {
        return new BackupInfo(id, BackupInfo.Origin.CREATED, at, at, Optional.of("u1"), "0.1.0-1", 1, "a", 3, true,
                List.of(new BackupInfo.SectionCount("device", 1, List.of(new BackupInfo.TableCount("device.device", 2)))));
    }

    @Test
    void idsAndTraversal() {
        BackupStore store = new BackupStore(dir);
        String id = store.newId(Instant.parse("2026-12-25T03:15:00Z"));
        assertTrue(BackupStore.ID.matcher(id).matches(), id);
        assertTrue(id.startsWith("bk-20261225T031500Z-"));
        store.write(info(id, Instant.parse("2026-12-25T03:15:00Z")), new byte[] {1, 2, 3});
        assertTrue(store.file(id).isPresent());
        assertEquals(info(id, Instant.parse("2026-12-25T03:15:00Z")), store.info(id).orElseThrow());
        for (String bad : List.of("../" + id, id + "/../x", "bk-1", "", "bk-20261225T031500Z-1A2B3C4D")) {
            assertTrue(store.file(bad).isEmpty(), bad);
            assertFalse(store.delete(bad), bad);
        }
    }

    @Test
    void rotationKeepsNewest() {
        BackupStore store = new BackupStore(dir);
        for (int i = 0; i < 5; i++) {
            Instant at = Instant.parse("2026-12-25T03:15:00Z").plusSeconds(i);
            store.write(info(store.newId(at), at), new byte[] {(byte) i});
        }
        List<String> removed = store.rotate(3);
        assertEquals(2, removed.size());
        List<BackupInfo> left = store.list();
        assertEquals(3, left.size());
        assertEquals(Instant.parse("2026-12-25T03:15:04Z"), left.get(0).storedAt());
    }

    @Test
    void brokenInfoIsSkipped() throws IOException {
        BackupStore store = new BackupStore(dir);
        String id = store.newId(Instant.parse("2026-12-25T03:15:00Z"));
        store.write(info(id, Instant.parse("2026-12-25T03:15:00Z")), new byte[] {1});
        Files.writeString(dir.resolve(id + BackupStore.INFO_SUFFIX), "{not json");
        assertEquals(List.of(), store.list());
    }

    @Test
    void uploadLimit() {
        byte[] big = new byte[BackupFormat.MAX_FILE_BYTES + 1];
        BackupException error = assertThrows(BackupException.class,
                () -> BackupStore.readUpload(new ByteArrayInputStream(big)));
        assertEquals(BackupException.Kind.TOO_LARGE, error.kind());
        assertEquals(3, BackupStore.readUpload(new ByteArrayInputStream(new byte[3])).length);
    }
}
