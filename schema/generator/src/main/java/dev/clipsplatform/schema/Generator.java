package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 생성물을 만든다. 파일에 바로 쓰지 않고 '경로 → 내용'으로 먼저 만들어서,
 * 최신성 검사(테스트)가 같은 결과를 커밋된 파일과 비교할 수 있게 한다.
 *
 * <p>생성물의 목록과 쓰는 방법은 schema/README.md에 있다.
 */
public final class Generator {

    /** 생성물·콘텐츠의 schema/ 기준 경로. JavaEmitter의 클래스패스 리소스 목록도 이 값을 쓴다. */
    static final String FIELD_INDEX = "model/field-index.json";
    static final String DISPLAY_DICTIONARIES = "gen/json/dictionaries.json";
    static final String SEARCH_PRESETS = "gen/json/search-presets.json";
    static final String PRESETS_SOURCE = "presets/search-presets.json";
    static final String CONTENT_PACK = "gen/json/content-pack.json";
    static final String ALERT_RULES = "gen/json/alert-rules.json";

    private final Registry registry;

    public Generator(Registry registry) {
        this.registry = registry;
    }

    /**
     * 생성물 전체. 키는 절대 경로다.
     *
     * <p>순서는 결정적이다. 같은 콘텐츠로 두 번 돌리면 같은 내용이 나온다
     * (A1 완료 기준: field_id 할당이 결정적이다).
     */
    public Map<Path, String> files() {
        Path schemaDir = registry.schemaDir();
        Map<Path, String> files = new LinkedHashMap<>();

        // 할당 대장은 생성물이면서 다음 실행의 입력이다. 그래서 커밋한다.
        files.put(schemaDir.resolve("model/field-ids.json"),
                Content.toJsonText(registry.fieldIds().toJson()));
        files.put(schemaDir.resolve("dictionaries/module-id.json"),
                Content.toJsonText(registry.moduleIds().toJson(registry.source())));
        FieldIndex fieldIndex = FieldIndex.build(registry);
        DisplayDictionaries dictionaries = DisplayDictionaries.build(registry);
        checkLabelDictionaries(fieldIndex, dictionaries);
        files.put(schemaDir.resolve(FIELD_INDEX),
                Content.toJsonText(fieldIndex.toJson(registry.schemaVersion())));

        // 표시용 사전과 검색 프리셋 (작업 A3). server(H3)가 그대로 내보내는 생성물이다.
        files.put(schemaDir.resolve(DISPLAY_DICTIONARIES),
                Content.toJsonText(dictionaries.toJson(registry.schemaVersion())));
        Path presetsFile = schemaDir.resolve(PRESETS_SOURCE);
        files.put(schemaDir.resolve(SEARCH_PRESETS), Content.toJsonText(
                SearchPresets.build(Content.read(presetsFile), presetsFile.toString(), registry, fieldIndex).toJson()));

        // 콘텐츠 팩 뜻 검사 (작업 S6, spec/content/README.md §5)와 묶음 생성물 (작업 A13, §7). server(H14)는 원천
        // 디렉터리가 아니라 이 생성물을 클래스패스 리소스로 읽는다. 디렉터리가 없으면 건너뛴다. 어기면 생성·빌드가 멈춘다.
        Path contentDir = schemaDir.resolve(ContentPack.DIR);
        if (Files.isDirectory(contentDir)) {
            ContentPack pack = ContentPack.load(contentDir, registry, fieldIndex);
            files.put(schemaDir.resolve(CONTENT_PACK), Content.toJsonText(pack.toJson(registry.schemaVersion())));
            // 기본 알람 룰 뜻 검사(V33)와 묶음 (작업 A24). server(H30 BuiltinRules)가 클래스패스 리소스로 읽는다.
            AlertRules alerts = AlertRules.load(contentDir, registry, fieldIndex);
            files.put(schemaDir.resolve(ALERT_RULES), Content.toJsonText(alerts.toJson(registry.schemaVersion())));
        }

        Path goDir = schemaDir.resolve("gen/go");
        new GoEmitter(registry).emit().forEach((name, body) -> files.put(goDir.resolve(name), body));

        // 생성 Java는 별도 모듈(:schema:model)의 소스다. 생성기 의존성(Jackson)을 쓰는 쪽에
        // 끌고 가지 않기 위해서다 (schema/gen/java/build.gradle.kts).
        Path javaDir = schemaDir.resolve("gen/java/src/main/java");
        new JavaEmitter(registry).emit().forEach((name, body) -> files.put(javaDir.resolve(name), body));

        return files;
    }

    /** 생성물을 디스크에 쓴다. */
    public void write() {
        files().forEach(Content::writeText);
    }

    /**
     * 필드가 가리키는 사전(공통 모델의 dictionary·scale)이 표시용 사전 목록에 있는지 본다.
     * 없으면 화면이 label_dictionary로 사전을 찾다가 404를 받는다.
     */
    private static void checkLabelDictionaries(FieldIndex fieldIndex, DisplayDictionaries dictionaries) {
        for (FieldIndex.Entry entry : fieldIndex.entries().values()) {
            if (!entry.labelDictionary().isEmpty() && !dictionaries.names().contains(entry.labelDictionary())) {
                throw new IllegalStateException("필드 '" + entry.name() + "'의 사전 '" + entry.labelDictionary()
                        + "'이 dictionaries/display.json에 없다. 표시용 사전 목록에 더한다");
            }
        }
    }
}
