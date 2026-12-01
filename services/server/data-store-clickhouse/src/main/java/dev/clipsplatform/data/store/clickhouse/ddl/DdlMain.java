package dev.clipsplatform.data.store.clickhouse.ddl;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * DDL 생성물을 {@code schema/ddl/clickhouse/}에 쓴다. Gradle 작업 {@code generateDdl}이 부른다.
 *
 * <p>힌트는 클래스패스의 것({@link StorageHints#RESOURCE})을 쓴다. 빌드가 원본 파일에서 넣으므로 원본을 고친 뒤
 * 이 작업을 돌리면 새 힌트가 반영된다.
 */
public final class DdlMain {

    private DdlMain() {
    }

    /**
     * @param args 출력 디렉터리 하나
     */
    public static void main(String[] args) throws IOException {
        if (args.length != 1) {
            throw new IllegalArgumentException("사용법: DdlMain <출력 디렉터리>");
        }
        Path dir = Path.of(args[0]);
        if (!Files.isDirectory(dir)) {
            throw new IllegalArgumentException("디렉터리가 아니다: " + dir);
        }
        Map<String, String> files = new ClickHouseDdl(StorageLayout.load()).files();
        for (Map.Entry<String, String> file : files.entrySet()) {
            Files.writeString(dir.resolve(file.getKey()), file.getValue(), StandardCharsets.UTF_8);
        }
    }
}
