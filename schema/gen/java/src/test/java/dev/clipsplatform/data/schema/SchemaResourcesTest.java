package dev.clipsplatform.data.schema;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * :schema:model의 클래스패스 리소스가 생성된 상수와 맞고 원본과 같은지 본다 (작업 A2).
 *
 * <p>리소스를 넣는 목록(build.gradle.kts)과 상수 목록(생성기의 JavaEmitter)이 두 곳이라, 어긋나면
 * 여기서 실패해야 한다. 원본과 바이트 단위로 비교해서 jar가 낡은 사본을 담지 않았음도 확인한다.
 */
class SchemaResourcesTest {

    private static final String ROOT = "schema/";

    @Test
    @DisplayName("모든 상수가 클래스패스에 있고 원본 파일과 바이트 단위로 같다")
    void everyResourceMatchesSource() throws IOException {
        Path schemaDir = Path.of(requiredProperty("clips.schemaDir"));
        assertEquals(6, SchemaResources.ALL.size(), "리소스 수가 바뀌었다 — build.gradle.kts 목록도 함께 고친다");
        for (String path : SchemaResources.ALL) {
            assertTrue(path.startsWith(ROOT), "리소스 경로는 schema/로 시작한다: " + path);
            Path source = schemaDir.resolve(path.substring(ROOT.length()));
            try (InputStream in = SchemaResources.open(path)) {
                assertArrayEquals(Files.readAllBytes(source), in.readAllBytes(),
                        "jar 속 리소스가 원본과 다르다: " + path);
            }
        }
    }

    @Test
    @DisplayName("상수가 아닌 경로는 열지 않는다")
    void rejectsUnknownPath() {
        assertThrows(IllegalArgumentException.class, () -> SchemaResources.open("schema/registry.json"));
        assertThrows(IllegalArgumentException.class, () -> SchemaResources.open("../secret"));
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isEmpty()) {
            throw new IllegalStateException("시스템 속성 '" + name + "'이 없다. schema/gen/java/build.gradle.kts를 본다");
        }
        return value;
    }
}
