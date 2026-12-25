package dev.clipsplatform.data.schema.suggest;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 제안 규칙 ({@code suggest-rules.json}, 클래스패스 리소스). 이름·키워드·장비 표기에 대한 지식은 전부 이 파일에 있고
 * 엔진 코드에는 없다(ADR-0009: 장비 지식은 콘텐츠로만).
 *
 * <p>규칙 파일을 클래스패스에 두는 이유: server(Java)가 이 라이브러리를 의존성으로 가져가 등록 화면에서 같은
 * 엔진을 쓸 때(ADR-0011 §9, 작업 A7 "제안 엔진은 하나다") 저장소 디렉터리 없이도 같은 규칙이 따라간다.
 *
 * <p>스레드 안전: 생성 뒤 불변이다.
 */
public final class SuggestRules {

    /** 기본 규칙 리소스 경로. */
    public static final String RESOURCE = "/dev/clipsplatform/data/schema/suggest/suggest-rules.json";

    /** 규칙 파일 크기 상한. 사람이 쓰는 파일이라 지금 수십 KB다. */
    private static final int MAX_RULES_BYTES = 1024 * 1024;

    final Map<String, String> tokenSynonyms;
    final List<List<String>> phraseFrom;
    final List<List<String>> phraseTo;
    final Set<String> nonSourceTargets;
    final Set<String> headerSearchIndex;
    final Set<String> headerNames;
    final Set<String> headerSectionNames;
    final Set<String> eventTimeSingle;
    final Set<String> eventTimeFallback;
    final Set<String> eventTimeDate;
    final Set<String> eventTimeClock;
    final Set<String> eventTimeMillis;
    final Set<String> eventTimeSearchIndex;
    final Set<String> dictTargets;
    final List<NameRule> nameRules;
    final List<KeywordRule> keywordRules;
    final List<PathRule> pathRules;
    final List<CategoryRule> categoryRules;
    final int fieldVoteWeight;
    final List<ClassRule> classRules;
    final Map<Integer, Integer> activityDefaults;
    final List<ActivityRule> activityRules;

    /** 정규화 이름 → 대상. {@code category}가 비어 있으면 어느 카테고리에나 쓴다. */
    record NameRule(Set<String> names, String target, String category, Confidence confidence) {
        NameRule {
            names = Collections.unmodifiableSet(new LinkedHashSet<>(names));
        }
    }

    /** 설명 키워드 + example 모양 → 대상. {@code shape}은 ip|integer|country|mac. */
    record KeywordRule(List<String> any, String shape, String target) {
        KeywordRule {
            any = List.copyOf(any);
        }
    }

    /** 정규화 이름 → OCSF 경로(경로만 매핑). */
    record PathRule(Set<String> names, String ocsfPath) {
        PathRule {
            names = Collections.unmodifiableSet(new LinkedHashSet<>(names));
        }
    }

    record CategoryRule(String category, int weight, List<String> any) {
        CategoryRule {
            any = List.copyOf(any);
        }
    }

    record ClassRule(String category, List<String> any, int classUid) {
        ClassRule {
            any = List.copyOf(any);
        }
    }

    record ActivityRule(int classUid, List<String> any, int activityId) {
        ActivityRule {
            any = List.copyOf(any);
        }
    }

    private SuggestRules(JsonNode root) {
        Map<String, String> synonyms = new LinkedHashMap<>();
        root.path("token_synonyms").properties().forEach(e -> {
            if (!e.getKey().startsWith("$")) {
                synonyms.put(e.getKey(), e.getValue().asText());
            }
        });
        this.tokenSynonyms = Collections.unmodifiableMap(synonyms);
        List<List<String>> from = new ArrayList<>();
        List<List<String>> to = new ArrayList<>();
        for (JsonNode rewrite : root.path("phrase_rewrites")) {
            from.add(List.of(require(rewrite, "from").split("_")));
            to.add(List.of(require(rewrite, "to").split("_")));
        }
        this.phraseFrom = List.copyOf(from);
        this.phraseTo = List.copyOf(to);
        this.nonSourceTargets = texts(root.path("non_source_targets").path("names"));
        this.headerSearchIndex = texts(root.path("header_columns").path("search_index"));
        this.headerNames = texts(root.path("header_columns").path("names"));
        this.headerSectionNames = texts(root.path("header_columns").path("header_section_names"));
        JsonNode eventTime = root.path("event_time");
        this.eventTimeSingle = texts(eventTime.path("single_names"));
        this.eventTimeFallback = texts(eventTime.path("fallback_names"));
        this.eventTimeDate = texts(eventTime.path("date_names"));
        this.eventTimeClock = texts(eventTime.path("time_names"));
        this.eventTimeMillis = texts(eventTime.path("millis_names"));
        this.eventTimeSearchIndex = texts(eventTime.path("search_index"));
        this.dictTargets = texts(root.path("dict_targets").path("names"));

        List<NameRule> names = new ArrayList<>();
        for (JsonNode rule : root.path("name_rules")) {
            names.add(new NameRule(texts(rule.path("names")), require(rule, "target"),
                    rule.path("category").asText(""), Confidence.ofWireName(require(rule, "confidence"))));
        }
        this.nameRules = List.copyOf(names);

        List<KeywordRule> keywords = new ArrayList<>();
        for (JsonNode rule : root.path("keyword_rules")) {
            keywords.add(new KeywordRule(List.copyOf(texts(rule.path("any"))), require(rule, "shape"),
                    require(rule, "target")));
        }
        this.keywordRules = List.copyOf(keywords);

        List<PathRule> paths = new ArrayList<>();
        for (JsonNode rule : root.path("path_rules")) {
            paths.add(new PathRule(texts(rule.path("names")), require(rule, "ocsf_path")));
        }
        this.pathRules = List.copyOf(paths);

        List<CategoryRule> categories = new ArrayList<>();
        for (JsonNode rule : root.path("category_rules")) {
            categories.add(new CategoryRule(require(rule, "category"), rule.path("weight").asInt(1),
                    List.copyOf(texts(rule.path("any")))));
        }
        this.categoryRules = List.copyOf(categories);
        this.fieldVoteWeight = root.path("field_vote_weight").asInt(1);

        List<ClassRule> classes = new ArrayList<>();
        for (JsonNode rule : root.path("class_rules")) {
            classes.add(new ClassRule(require(rule, "category"), List.copyOf(texts(rule.path("any"))),
                    rule.path("class_uid").asInt()));
        }
        this.classRules = List.copyOf(classes);

        Map<Integer, Integer> activities = new LinkedHashMap<>();
        root.path("activity_defaults").properties().forEach(e -> {
            if (!e.getKey().startsWith("$")) {
                activities.put(Integer.parseInt(e.getKey()), e.getValue().asInt());
            }
        });
        this.activityDefaults = Collections.unmodifiableMap(activities);
        List<ActivityRule> activityRuleList = new ArrayList<>();
        for (JsonNode rule : root.path("activity_rules")) {
            activityRuleList.add(new ActivityRule(rule.path("class_uid").asInt(), List.copyOf(texts(rule.path("any"))),
                    rule.path("activity_id").asInt()));
        }
        this.activityRules = List.copyOf(activityRuleList);
    }

    /**
     * 클래스패스의 기본 규칙을 읽는다.
     *
     * @throws IllegalStateException 리소스가 없거나, 크기 상한을 넘거나, 필수 키가 빠졌을 때
     */
    public static SuggestRules loadDefault() {
        try (InputStream in = SuggestRules.class.getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("제안 규칙 리소스가 클래스패스에 없다: " + RESOURCE);
            }
            byte[] bytes = in.readNBytes(MAX_RULES_BYTES + 1);
            if (bytes.length > MAX_RULES_BYTES) {
                throw new IllegalStateException("제안 규칙 리소스가 상한 " + MAX_RULES_BYTES + "바이트를 넘는다");
            }
            return new SuggestRules(BoundedJson.parse(bytes, RESOURCE));
        } catch (IOException e) {
            throw new UncheckedIOException("제안 규칙 리소스 읽기 실패: " + RESOURCE, e);
        }
    }

    private static String require(JsonNode node, String field) {
        JsonNode value = node.get(field);
        if (value == null || !value.isValueNode() || value.asText().isEmpty()) {
            throw new IllegalStateException(RESOURCE + ": 규칙에 '" + field + "'가 없다: " + node);
        }
        return value.asText();
    }

    private static Set<String> texts(JsonNode array) {
        Set<String> out = new LinkedHashSet<>();
        for (JsonNode item : array) {
            out.add(item.asText());
        }
        return Collections.unmodifiableSet(out);
    }
}
