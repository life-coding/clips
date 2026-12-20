package dev.clipsplatform.data.journal;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 세대 파일 규칙(segment-format.md §8.1, C7b). Go {@code TestGeneration}과 같은 경우를 본다. */
class GenerationTest {

    @TempDir
    Path base;

    @Test
    void rules() throws Exception {
        StreamLayout layout = new StreamLayout(base.resolve("primary"), base.resolve("spill"), JournalNames.STREAM_RECEIVED);
        Files.createDirectories(layout.streamDir(StreamLayout.Location.PRIMARY));
        Files.createDirectories(layout.streamDir(StreamLayout.Location.SPILL));
        Path primary = layout.streamDir(StreamLayout.Location.PRIMARY).resolve(Generation.FILE_NAME);
        Path spill = layout.streamDir(StreamLayout.Location.SPILL).resolve(Generation.FILE_NAME);
        List<String> warns = new ArrayList<>();

        Generation g1 = Generation.ensure(layout, false, null, warns::add);
        assertEquals(32, g1.toString().length());
        assertEquals(g1, Generation.ensure(layout, true, null, warns::add), "다시 열어도 같다");
        assertArrayEquals(Files.readAllBytes(primary), Files.readAllBytes(spill), "두 자리가 같다");
        assertEquals(g1, Generation.read(layout).orElseThrow());

        Files.delete(primary); // tmpfs가 비었다
        assertEquals(g1, Generation.ensure(layout, true, null, warns::add), "디스크 값이 남는다");

        Files.write(primary, Generation.random(null).toBytes()); // 두 자리가 다르다
        assertEquals(g1, Generation.ensure(layout, true, null, warns::add), "디스크(spill) 값");

        Files.write(primary, new byte[32]);
        Files.write(spill, new byte[32]); // 둘 다 깨졌다
        warns.clear();
        Generation g2 = Generation.ensure(layout, true, null, warns::add);
        assertNotEquals(g1, g2);
        assertTrue(warns.stream().anyMatch(w -> w.contains("새 세대를 만들었다")), warns::toString);

        Files.delete(primary);
        Files.delete(spill);
        assertTrue(Generation.read(layout).isEmpty(), "없으면 reader는 모른다");
    }

    @Test
    void sameBytesAsGo() throws Exception {
        // Go format/generation.go와 같은 바이트: magic, version 1, id, CRC.
        byte[] id = new byte[16];
        for (int i = 0; i < 16; i++) {
            id[i] = (byte) i;
        }
        Generation g = Generation.random(() -> id);
        assertEquals("000102030405060708090a0b0c0d0e0f", g.toString());
        assertEquals(g, Generation.read(g.toBytes()));
    }
}
