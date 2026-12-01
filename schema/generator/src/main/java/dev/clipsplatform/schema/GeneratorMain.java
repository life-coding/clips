package dev.clipsplatform.schema;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

/**
 * 생성기 실행 진입점. {@code ./gradlew :schema:generator:generate}가 부른다.
 *
 * <p>인자: {@code <schema 디렉터리> <write|check>}
 * <ul>
 *   <li>{@code write}: 생성물을 디스크에 쓴다.</li>
 *   <li>{@code check}: 쓰지 않고, 커밋된 파일과 다른 것이 있으면 목록을 찍고 1로 끝난다.</li>
 * </ul>
 */
public final class GeneratorMain {

    private GeneratorMain() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            System.err.println("사용법: GeneratorMain <schema 디렉터리> <write|check>");
            System.exit(2);
            return;
        }
        Path schemaDir = Path.of(args[0]);
        Registry registry = Registry.load(schemaDir);
        Generator generator = new Generator(registry);
        Map<Path, String> files = generator.files();

        if ("write".equals(args[1])) {
            generator.write();
            System.out.println("생성 완료: 파일 " + files.size() + "개, schema_version=" + registry.schemaVersion());
            return;
        }
        if (!"check".equals(args[1])) {
            System.err.println("모드는 write 또는 check다: " + args[1]);
            System.exit(2);
            return;
        }

        boolean stale = false;
        for (Map.Entry<Path, String> file : files.entrySet()) {
            String committed = Files.exists(file.getKey()) ? Files.readString(file.getKey()) : "";
            if (!committed.equals(file.getValue())) {
                System.err.println("생성물이 콘텐츠와 다르다: " + file.getKey());
                stale = true;
            }
        }
        if (stale) {
            System.err.println("'./gradlew :schema:generator:generate'로 다시 만들고 커밋한다");
            System.exit(1);
        }
        System.out.println("생성물 최신: 파일 " + files.size() + "개");
    }
}
