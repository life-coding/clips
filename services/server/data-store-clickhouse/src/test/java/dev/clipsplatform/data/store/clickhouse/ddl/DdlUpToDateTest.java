package dev.clipsplatform.data.store.clickhouse.ddl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 커밋된 DDL 생성물이 지금 스키마·힌트로 다시 만든 것과 바이트 단위로 같은가.
 *
 * <p>스키마(공통·카테고리 필드, 장비 칸 타입)나 storage.properties가 바뀌었는데 generateDdl을 돌리지 않으면
 * 여기서 실패한다. D1·E1이 낡은 DDL로 테이블을 만들지 않게 하는 장치다.
 */
class DdlUpToDateTest {

    static Path ddlDir() {
        String dir = System.getProperty("clips.ddlDir");
        if (dir == null) {
            throw new IllegalStateException("시스템 속성 clips.ddlDir이 없다 (build.gradle.kts)");
        }
        return Path.of(dir);
    }

    @Test
    void generatedFilesAreCurrent() throws IOException {
        Map<String, String> files = new ClickHouseDdl(StorageLayout.load()).files();
        for (Map.Entry<String, String> file : files.entrySet()) {
            Path committed = ddlDir().resolve(file.getKey());
            assertEquals(file.getValue(), Files.readString(committed, StandardCharsets.UTF_8),
                    file.getKey() + "가 낡았다. ./gradlew :services:server:data-store-clickhouse:generateDdl 후 "
                            + "diff를 읽고 커밋한다");
        }
    }

    @Test
    void classpathHintsAreTheCommittedFile() throws IOException {
        // 클래스패스의 힌트는 빌드가 원본에서 넣는다. 다르면 빌드 설정이 어긋난 것이다.
        byte[] committed = Files.readAllBytes(ddlDir().resolve("storage.properties"));
        try (InputStream in = StorageHints.class.getClassLoader().getResourceAsStream(StorageHints.RESOURCE)) {
            assertNotNull(in, StorageHints.RESOURCE);
            assertEquals(new String(committed, StandardCharsets.UTF_8),
                    new String(in.readAllBytes(), StandardCharsets.UTF_8));
        }
    }
}
