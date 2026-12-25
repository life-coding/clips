package dev.clipsplatform.data.ingestconfig.mapping;

// 매핑 제안 엔진(:schema:suggest dev.clipsplatform.data.schema.suggest, 작업 A7)을 server 안에서 띄운다 (작업 J44, log-onboarding-ops.md LO-R7·LO-D18).
//
// 엔진은 SuggestionKnowledge.load(schemaDir)로 schema/ 배치(registry·types·model·ocsf)를 읽는다. server에는 저장소가 없으므로
// 같은 배치를 클래스패스(suggest-content/, build.gradle.kts processResources)에 넣고 그 자리를 Path로 연다. 테스트·IDE에서는
// 디렉터리(file:), 배포(application 플러그인의 jar 묶음)에서는 jar 안(jar:)이다 — jar면 zip 파일 시스템으로 연다.
// 경로는 모두 고정 이름이다(외부 입력으로 경로를 만들지 않는다, docs/coding-rules.md §3.1).

import dev.clipsplatform.data.schema.suggest.ModuleInput;
import dev.clipsplatform.data.schema.suggest.ModuleSuggestion;
import dev.clipsplatform.data.schema.suggest.SuggestionKnowledge;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.FileSystem;
import java.nio.file.FileSystemAlreadyExistsException;
import java.nio.file.FileSystems;
import java.nio.file.Path;
import java.util.Map;

/**
 * 제안 엔진 하나. 생성 뒤 불변이고 스레드 안전하다(엔진·지식이 불변이다, schema/suggest/README.md).
 */
public final class SuggestEngine {

    /** 클래스패스 안의 콘텐츠 자리(build.gradle.kts의 processResources {@code into("suggest-content")}). */
    static final String RESOURCE_ROOT = "suggest-content";
    /** 자리를 찾는 표지 파일. SuggestionKnowledge.load가 읽는 파일 중 하나다. */
    private static final String MARKER = RESOURCE_ROOT + "/registry.json";

    // 이름이 같은 server의 MappingSuggester(응답 조립)와 헷갈리지 않게 엔진 쪽은 전체 이름으로 쓴다.
    private final dev.clipsplatform.data.schema.suggest.MappingSuggester engine;

    private SuggestEngine(dev.clipsplatform.data.schema.suggest.MappingSuggester engine) {
        this.engine = engine;
    }

    /**
     * 칸마다 제안한다(엔진 그대로, 결정적).
     *
     * @param module 상한을 통과한 입력(생성자가 검사한다)
     */
    public ModuleSuggestion suggest(ModuleInput module) {
        return engine.suggest(module);
    }

    /**
     * 클래스패스의 콘텐츠로 엔진을 만든다. 시작할 때 한 번 부른다(OCSF 스냅샷 약 450 KB를 읽는다).
     *
     * @throws IllegalStateException 콘텐츠가 클래스패스에 없거나 깨졌다(빌드 잘못 — 서버를 띄우지 않는다)
     */
    public static SuggestEngine load() {
        URL marker = SuggestEngine.class.getClassLoader().getResource(MARKER);
        if (marker == null) {
            throw new IllegalStateException("제안 엔진 콘텐츠가 클래스패스에 없다: " + MARKER);
        }
        URI uri;
        try {
            uri = marker.toURI();
        } catch (URISyntaxException e) {
            throw new IllegalStateException("제안 엔진 콘텐츠 위치를 읽지 못했다: " + MARKER, e);
        }
        if ("file".equals(uri.getScheme())) {
            return of(Path.of(uri).getParent());
        }
        if (!"jar".equals(uri.getScheme())) {
            throw new IllegalStateException("제안 엔진 콘텐츠를 열 수 없는 위치다(file·jar만): " + uri.getScheme());
        }
        String text = uri.toString();
        URI archive = URI.create(text.substring(0, text.indexOf("!/")));
        FileSystem opened = null;
        FileSystem zip;
        try {
            try {
                opened = FileSystems.newFileSystem(archive, Map.of());
                zip = opened;
            } catch (FileSystemAlreadyExistsException e) {
                // 같은 jar를 다른 곳이 이미 열었다. 그것을 빌려 쓰고 닫지 않는다(연 쪽이 닫는다).
                zip = FileSystems.getFileSystem(archive);
            }
            return of(zip.getPath("/" + RESOURCE_ROOT));
        } catch (IOException e) {
            throw new UncheckedIOException("제안 엔진 콘텐츠 jar 열기 실패", e);
        } finally {
            closeQuietly(opened);
        }
    }

    /** 이 자리({@code schema/}와 같은 배치)의 콘텐츠로 만든다. 테스트가 저장소의 {@code schema/}를 직접 줄 때도 쓴다. */
    static SuggestEngine of(Path schemaLayout) {
        return new SuggestEngine(new dev.clipsplatform.data.schema.suggest.MappingSuggester(SuggestionKnowledge.load(schemaLayout)));
    }

    private static void closeQuietly(FileSystem fileSystem) {
        if (fileSystem == null) {
            return;
        }
        try {
            fileSystem.close();
        } catch (IOException e) {
            // 읽기 전용으로 연 zip이다. 다 읽은 뒤라 닫기 실패가 결과를 바꾸지 않는다 — 시작을 막지 않는다.
            return;
        }
    }
}
