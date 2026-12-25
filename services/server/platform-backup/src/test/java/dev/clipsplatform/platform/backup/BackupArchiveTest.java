package dev.clipsplatform.platform.backup;

// 본문 zip(operations.md §4.6.2): 왕복, 경로 조작·형식 밖 항목·체크섬 불일치·풀어서 상한 거절, JSON 상한.

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Test;

class BackupArchiveTest {

    private static final byte[] ROWS = "{\"id\":\"a\",\"note\":null}\n{\"id\":\"b\",\"note\":\"줄\\n바꿈\"}\n"
            .getBytes(StandardCharsets.UTF_8);

    private static BackupArchive.Manifest manifest(String sha) {
        return new BackupArchive.Manifest(1, "0.1.0-1", Instant.parse("2026-12-25T00:00:00Z"), "a",
                List.of(new BackupArchive.SectionEntry("device", 1,
                        List.of(new BackupArchive.TableEntry("device.device", 2, sha)),
                        List.of(new BackupArchive.SequenceValue("device.device_id_seq", 7, true)))),
                List.of("server.properties"), 0);
    }

    @Test
    void roundTrip() {
        Map<String, byte[]> tables = Map.of("device.device", ROWS);
        Map<String, byte[]> files = Map.of("server.properties", "a=b\n".getBytes(StandardCharsets.UTF_8));
        byte[] zip = BackupArchive.write(manifest(Digests.sha256Hex(ROWS)), tables, files);
        BackupArchive archive = BackupArchive.read(zip);
        assertArrayEquals(ROWS, archive.table("device.device"));
        assertEquals(List.of("server.properties"), archive.fileNames());
        assertEquals(7, archive.manifest().sections().get(0).sequences().get(0).lastValue());
        List<String> lines = TableCopier.lines(archive.table("device.device"));
        assertEquals(2, lines.size());
        assertEquals("줄\n바꿈", Json.parseObject(lines.get(1)).get("note"));
        assertEquals(Json.NULL, Json.parseObject(lines.get(0)).get("note"));
    }

    @Test
    void checksumMismatchIsRejected() {
        byte[] zip = BackupArchive.write(manifest("0".repeat(64)), Map.of("device.device", ROWS), Map.of());
        assertEquals(BackupException.Kind.INVALID_FILE, assertThrows(BackupException.class, () -> BackupArchive.read(zip))
                .kind());
    }

    @Test
    void pathTraversalAndUnknownEntriesAreRejected() throws IOException {
        for (String name : List.of("../etc/passwd", "/abs", "files/../x", "tables/x.jsonl", "other.txt", "files/")) {
            Map<String, byte[]> entries = new LinkedHashMap<>();
            entries.put(BackupArchive.MANIFEST, BackupArchive.manifestJson(manifest(Digests.sha256Hex(ROWS)))
                    .getBytes(StandardCharsets.UTF_8));
            entries.put("tables/device.device.jsonl", ROWS);
            entries.put(name, new byte[] {1});
            BackupException error = assertThrows(BackupException.class, () -> BackupArchive.read(rawZip(entries)), name);
            assertEquals(BackupException.Kind.INVALID_FILE, error.kind());
        }
    }

    @Test
    void decompressionBombIsStoppedByActualBytes() throws IOException {
        // 0으로 채운 큰 표 — 압축하면 작지만 풀면 상한을 넘는다. zip 머리의 크기를 믿지 않고 읽은 바이트로 센다.
        Map<String, byte[]> entries = new LinkedHashMap<>();
        // 상한 1 MiB로 같은 길을 본다(256 MiB를 시험 메모리에 만들지 않는다).
        long limit = 1024 * 1024;
        entries.put("tables/device.device.jsonl", new byte[(int) (limit / 2)]);
        entries.put("tables/device.other.jsonl", new byte[(int) (limit / 2) + 1]);
        byte[] zip = rawZip(entries);
        assertTrue(zip.length < limit / 100, "압축하면 작다: " + zip.length);
        BackupException error = assertThrows(BackupException.class, () -> BackupArchive.read(zip, limit));
        assertEquals(BackupException.Kind.INVALID_FILE, error.kind());
        assertTrue(error.getMessage().contains("상한"), error.getMessage());
    }

    @Test
    void missingManifestIsRejected() throws IOException {
        Map<String, byte[]> entries = Map.of("tables/device.device.jsonl", ROWS);
        assertThrows(BackupException.class, () -> BackupArchive.read(rawZip(entries)));
    }

    @Test
    void jsonLimits() {
        assertThrows(IllegalArgumentException.class, () -> Json.parse("[".repeat(Json.MAX_DEPTH + 2)));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("{\"a\":1,\"a\":2}"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("1.5"));
        assertThrows(IllegalArgumentException.class, () -> Json.parse("\"a\" x"));
        assertEquals(List.of(1L, "x", Boolean.TRUE), Json.parse("[1, \"x\", true]"));
        String tricky = "따옴표\" 역슬래시\\ 제어\u0001 줄 ";
        assertEquals(tricky, Json.parse(Json.write(tricky)));
    }

    private static byte[] rawZip(Map<String, byte[]> entries) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
                zip.putNextEntry(new ZipEntry(entry.getKey()));
                zip.write(entry.getValue());
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }
}
