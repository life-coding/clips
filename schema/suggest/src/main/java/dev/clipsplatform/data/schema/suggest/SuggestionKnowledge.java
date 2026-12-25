package dev.clipsplatform.data.schema.suggest;

import com.fasterxml.jackson.databind.JsonNode;
import dev.clipsplatform.data.schema.suggest.content.Model;
import dev.clipsplatform.data.schema.suggest.content.ModelField;
import dev.clipsplatform.data.schema.suggest.content.OcsfSchema;
import dev.clipsplatform.data.schema.suggest.content.StandardType;
import dev.clipsplatform.data.schema.suggest.content.TypeTable;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 제안 엔진이 아는 것: 대상 필드(공통·카테고리), 별칭, 카테고리별 OCSF 클래스, OCSF 스냅샷, 제안 규칙.
 *
 * <p>일괄 도구는 {@link #load(Path)}로 저장소의 {@code schema/}에서 읽는다. server는 같은 콘텐츠를 다른 곳(클래스패스·
 * 메타데이터 저장소)에서 읽어 {@link #of}로 만들 수 있다 — 엔진은 파일 위치를 모른다.
 *
 * <p>스레드 안전: 생성 뒤 불변이다. 여러 스레드가 한 인스턴스를 함께 써도 된다.
 */
public final class SuggestionKnowledge {

    /**
     * 대상 필드 하나.
     *
     * @param layer      {@code common} | {@code category}
     * @param category   카테고리 필드면 카테고리 이름, 아니면 빈 문자열
     * @param dictionary 코드값 사전이 달린 필드인가(값이 라벨·코드라 장비 값을 사전으로 바꿔야 할 수 있다)
     */
    public record Target(String name, StandardType type, String layer, String category, String ocsfPath,
                         boolean dictionary) {
    }

    private final Map<String, Target> targets;
    private final Map<String, String> aliases;
    private final Map<String, List<Integer>> categoryClasses;
    private final OcsfSchema ocsf;
    private final SuggestRules rules;
    private final NameTokens tokens;

    private SuggestionKnowledge(Map<String, Target> targets, Map<String, String> aliases,
                                Map<String, List<Integer>> categoryClasses, OcsfSchema ocsf, SuggestRules rules) {
        // 순서를 지키는 불변 Map. 반복 순서가 제안의 동률 처리와 보고서 순서를 정한다(결정성).
        this.targets = Collections.unmodifiableMap(new LinkedHashMap<>(targets));
        this.aliases = Collections.unmodifiableMap(new LinkedHashMap<>(aliases));
        this.categoryClasses = Collections.unmodifiableMap(new LinkedHashMap<>(categoryClasses));
        this.ocsf = ocsf;
        this.rules = rules;
        this.tokens = new NameTokens(rules);
    }

    /**
     * 공통 모델·OCSF 스냅샷·규칙으로 만든다.
     *
     * <p>OCSF 클래스가 없는 카테고리(clips 자체 분석 로그용 {@code clips_event})는 장비 로그의 후보가 아니므로 뺀다.
     */
    public static SuggestionKnowledge of(Model model, OcsfSchema ocsf, SuggestRules rules) {
        Map<String, Target> targets = new LinkedHashMap<>();
        for (ModelField field : model.commonFields()) {
            targets.put(field.name(), new Target(field.name(), field.type(), "common", "", field.ocsfPath(),
                    !field.dictionary().isEmpty()));
        }
        Map<String, List<Integer>> categoryClasses = new LinkedHashMap<>();
        for (Model.CategoryDef category : model.categories()) {
            if (category.ocsfClasses().isEmpty()) {
                continue;
            }
            categoryClasses.put(category.name(), List.copyOf(category.ocsfClasses()));
            for (ModelField field : category.fields()) {
                targets.put(field.name(), new Target(field.name(), field.type(), "category", category.name(),
                        field.ocsfPath(), !field.dictionary().isEmpty()));
            }
        }
        return new SuggestionKnowledge(targets, model.aliases(), categoryClasses, ocsf, rules);
    }

    /**
     * 저장소의 {@code schema/} 디렉터리에서 읽는다. 경로는 모두 고정 이름으로 만든다(외부 입력으로 경로를 만들지 않는다).
     *
     * @throws IllegalStateException 콘텐츠가 없거나 깨졌을 때
     */
    public static SuggestionKnowledge load(Path schemaDir) {
        TypeTable typeTable = TypeTable.load(schemaDir.resolve("types.json"), schemaDir.resolve("type-overrides.json"));
        Model model = Model.load(schemaDir.resolve("model"), typeTable);
        OcsfSchema ocsf = OcsfSchema.load(schemaDir.resolve("ocsf"), ocsfVersion(schemaDir));
        return of(model, ocsf, SuggestRules.loadDefault());
    }

    /** {@code registry.json}의 {@code ocsf_version}. */
    public static String ocsfVersion(Path schemaDir) {
        JsonNode registry = BoundedJson.read(schemaDir.resolve("registry.json"), InputLimits.MAX_MAPPING_BYTES);
        String version = registry.path("ocsf_version").asText("");
        if (version.isEmpty()) {
            throw new IllegalStateException("registry.json에 ocsf_version이 없다");
        }
        return version;
    }

    /** {@code registry.json}의 {@code schema_version}. 보고서 머리에 적어 초안이 어느 콘텐츠 기준인지 알린다. */
    public static int schemaVersion(Path schemaDir) {
        return BoundedJson.read(schemaDir.resolve("registry.json"), InputLimits.MAX_MAPPING_BYTES)
                .path("schema_version").asInt(0);
    }

    public Optional<Target> target(String name) {
        return Optional.ofNullable(targets.get(name));
    }

    /** 대상 필드 전부. 공통 필드 먼저, 그다음 categories.json 순서. */
    public List<Target> targets() {
        return new ArrayList<>(targets.values());
    }

    /** 손으로 쓴 별칭 → 대상 필드 이름. */
    public Map<String, String> aliases() {
        return aliases;
    }

    /** 카테고리 이름 → OCSF class_uid 후보. categories.json 순서. */
    public Map<String, List<Integer>> categoryClasses() {
        return categoryClasses;
    }

    public OcsfSchema ocsf() {
        return ocsf;
    }

    SuggestRules rules() {
        return rules;
    }

    public NameTokens tokens() {
        return tokens;
    }
}
