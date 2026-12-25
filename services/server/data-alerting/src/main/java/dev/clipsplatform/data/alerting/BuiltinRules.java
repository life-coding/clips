package dev.clipsplatform.data.alerting;

// 기본 알람 룰(콘텐츠, spec/content/alert-rule.schema.json). 룰은 콘텐츠이고 발생·상태는 PostgreSQL이다(AL-D2).
//
// 콘텐츠 원본(schema/content/alerts, alerting.md §5.2 #3 — 흐름 A)은 아직 없다. 그래서 이 클래스는 "콘텐츠 JSON 목록 →
// 적용 값"만 하고, 어디서 읽을지는 조립하는 쪽이 정한다(지금 bootstrap은 빈 목록). 콘텐츠의 전체 검증(JSON Schema)은
// 생성기(schema/generator)가 한다 — 여기서는 server가 쓰는 칸만 확인한다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/** 기본 룰 목록. 불변이고 스레드 안전하다. */
public final class BuiltinRules {

    /** alerting.yaml AlertRuleId. */
    static final Pattern RULE_ID = Pattern.compile("^[a-z][a-z0-9_]{0,31}(\\.[a-z0-9][a-z0-9_]{0,47}){1,3}$");

    private static final BuiltinRules NONE = new BuiltinRules(Map.of());

    private final Map<String, RuleDefinition> rules;

    private BuiltinRules(Map<String, RuleDefinition> rules) {
        this.rules = Map.copyOf(rules);
    }

    /** 기본 룰 없음. */
    public static BuiltinRules none() {
        return NONE;
    }

    /**
     * 콘텐츠 JSON 문서들을 읽는다.
     *
     * @param documents 룰 하나씩(alert-rule.schema.json 모양)
     * @throws IllegalArgumentException 문서가 JSON이 아니거나 server가 쓰는 칸이 틀렸다. 콘텐츠는 빌드 산출물이라 기동을 멈춘다
     */
    public static BuiltinRules parse(List<String> documents) {
        Map<String, RuleDefinition> parsed = new LinkedHashMap<>();
        for (String document : documents) {
            RuleDefinition rule;
            try {
                if (!(Json.parse(document) instanceof JsonObject object)) {
                    throw new IllegalArgumentException("기본 룰 문서가 JSON 객체가 아니다");
                }
                rule = read(object);
            } catch (JsonParseException e) {
                throw new IllegalArgumentException("기본 룰 문서가 JSON이 아니다", e);
            }
            if (parsed.putIfAbsent(rule.id(), rule) != null) {
                throw new IllegalArgumentException("기본 룰 ID가 겹친다: " + rule.id());
            }
        }
        return new BuiltinRules(parsed);
    }

    /**
     * 생성기의 묶음({@code schema/gen/json/alert-rules.json}, spec/content/README.md §4.33 — {@code rules}의 키 = 룰 id,
     * 값 = 원천 그대로)을 읽는다. 원천 파일 디렉터리를 읽지 않고 생성물 하나를 클래스패스에서 읽는다(검색 프리셋과 같은 방식).
     *
     * @throws IllegalArgumentException 묶음이 JSON이 아니거나 {@code rules}가 없거나 룰 하나가 틀렸다. 빌드 산출물이라 기동을 멈춘다
     */
    public static BuiltinRules fromBundle(String bundle) {
        JsonObject root;
        try {
            if (!(Json.parse(bundle) instanceof JsonObject object)) {
                throw new IllegalArgumentException("기본 룰 묶음이 JSON 객체가 아니다");
            }
            root = object;
        } catch (JsonParseException e) {
            throw new IllegalArgumentException("기본 룰 묶음이 JSON이 아니다", e);
        }
        JsonObject rules = Fields.object(root, "rules")
                .orElseThrow(() -> new IllegalArgumentException("기본 룰 묶음에 rules 객체가 없다"));
        List<String> documents = new ArrayList<>();
        for (Json rule : rules.members().values()) {
            documents.add(rule.toJson());
        }
        return parse(documents);
    }

    Optional<RuleDefinition> find(String id) {
        return Optional.ofNullable(rules.get(id));
    }

    /** ID 순. */
    List<RuleDefinition> all() {
        return rules.values().stream().sorted((a, b) -> a.id().compareTo(b.id())).toList();
    }

    private static RuleDefinition read(JsonObject object) {
        String id = Fields.text(object, "id").filter(text -> RULE_ID.matcher(text).matches())
                .orElseThrow(() -> invalid("id", "?"));
        Wire.RuleKind kind = Fields.text(object, "kind").flatMap(Wire.RuleKind::of).orElseThrow(() -> invalid("kind", id));
        int version = Fields.integer(object, "rule_version").filter(value -> value >= 1 && value <= Integer.MAX_VALUE)
                .map(Long::intValue).orElseThrow(() -> invalid("rule_version", id));
        String title = Fields.text(object, "title").orElseThrow(() -> invalid("title", id));
        Json appliesTo = Fields.member(object, "applies_to").orElseThrow(() -> invalid("applies_to", id));
        String scope = Fields.text(object, "scope").filter(Wire.SCOPE_TYPES::contains)
                .orElseThrow(() -> invalid("scope", id));
        Wire.Severity severity = Fields.text(object, "severity").flatMap(Wire.Severity::of)
                .orElseThrow(() -> invalid("severity", id));
        String suppress = Fields.text(object, "suppress").orElse(Durations.DEFAULT_SUPPRESS);
        if (Durations.parse(suppress).isEmpty()) {
            throw invalid("suppress", id);
        }
        Optional<RuleDefinition.Threshold> threshold = Fields.object(object, "threshold").map(value -> threshold(value, id));
        boolean enabled = Fields.bool(object, "default_enabled").orElse(true);
        Optional<JsonObject> health = Fields.object(object, "health");
        return new RuleDefinition(id, true, kind, List.of(), version, title, Fields.text(object, "help"),
                Optional.empty(), appliesTo, scope, Fields.object(object, "filter"), threshold,
                Fields.texts(object, "group_by").orElse(List.of()), Fields.object(object, "clear_filter"),
                Fields.object(object, "aggregation"), Fields.object(object, "condition"),
                Fields.text(object, "evaluate_every"), health, caution(object, id), suppress,
                severity,
                Fields.bool(object, "auto_resolve").orElse(false), List.of(), enabled, Optional.empty(),
                Optional.of(defaults(enabled, threshold, suppress, health)), RuleDefinition.AuditStamp.NONE);
    }

    /**
     * 콘텐츠 값(alerting.yaml AlertRuleDefaults — 덮어쓸 수 있는 칸마다, FC1). 콘텐츠에는 채널 칸이 없어 늘 빈 배열(화면 알림만)이다.
     * 덮어쓰기를 적용한 뒤에도 이 값을 그대로 넘긴다({@link #applyOverride}) — 화면이 칸 하나만 기본값으로 되돌릴 수 있게.
     */
    private static JsonObject defaults(boolean enabled, Optional<RuleDefinition.Threshold> threshold, String suppress,
            Optional<JsonObject> health) {
        return JsonObject.builder()
                .put("enabled", enabled)
                .put("threshold", Fields.nullable(threshold.map(RuleDefinition.Threshold::toJson)))
                .put("suppress", suppress)
                .put("channels", Fields.textArray(List.of()))
                .put("health_params", Fields.nullable(health.flatMap(value -> Fields.object(value, "params"))))
                .put("health_levels", Fields.nullable(health.flatMap(value -> Fields.array(value, "levels"))))
                .build();
    }

    /** 주의 질문(S30). 칸이 있는데 server가 쓰는 칸이 틀리면 기동을 멈춘다 — 조용히 빼면 주의 상자가 이유 없이 비어 보인다. */
    private static Optional<RuleDefinition.Caution> caution(JsonObject object, String id) {
        Optional<JsonObject> caution = Fields.object(object, "caution");
        if (caution.isEmpty()) {
            return Optional.empty();
        }
        JsonObject filter = Fields.object(caution.get(), "filter").orElseThrow(() -> invalid("caution.filter", id));
        String text = Fields.text(caution.get(), "text").filter(value -> value.contains(AlertCautions.COUNT_PLACEHOLDER))
                .orElseThrow(() -> invalid("caution.text", id));
        long countGte = Fields.integer(caution.get(), "count_gte").orElse(1L);
        if (countGte < 1) {
            throw invalid("caution.count_gte", id);
        }
        return Optional.of(new RuleDefinition.Caution(filter, text, countGte));
    }

    private static RuleDefinition.Threshold threshold(JsonObject value, String id) {
        String window = Fields.text(value, "window").filter(text -> Durations.parse(text).isPresent())
                .orElseThrow(() -> invalid("threshold.window", id));
        long count = Fields.integer(value, "count_gte").filter(number -> number >= 1)
                .orElseThrow(() -> invalid("threshold.count_gte", id));
        return new RuleDefinition.Threshold(window, count);
    }

    private static IllegalArgumentException invalid(String field, String id) {
        return new IllegalArgumentException("기본 룰 " + id + "의 " + field + " 칸이 틀렸다");
    }

    /**
     * 덮어쓰기를 적용한 값(§4.4.2 "사용자 조정": 켜기·끄기, 임계, 채널, 억제 창, 장애 판정 값).
     *
     * @param base 콘텐츠 룰
     * @param override 저장한 덮어쓰기(이미 검증했다)
     */
    static RuleDefinition applyOverride(RuleDefinition base, JsonObject override, RuleDefinition.AuditStamp stamp) {
        Optional<RuleDefinition.Threshold> threshold = Fields.object(override, "threshold")
                .map(value -> threshold(value, base.id())).or(base::threshold);
        Optional<JsonObject> health = base.health();
        if (health.isPresent()) {
            JsonObject.Builder merged = JsonObject.builder();
            health.get().members().forEach(merged::put);
            Fields.object(override, "health_params").ifPresent(params -> merged.put("params", params));
            Fields.array(override, "health_levels").ifPresent(levels -> merged.put("levels", levels));
            health = Optional.of(merged.build());
        }
        List<String> channels = new ArrayList<>(Fields.texts(override, "channels").orElse(base.channels()));
        return new RuleDefinition(base.id(), true, base.kind(), base.kindReasons(), base.ruleVersion(), base.title(),
                base.help(), base.description(), base.appliesTo(), base.scope(), base.filter(), threshold,
                base.groupBy(), base.clearFilter(), base.aggregation(), base.condition(), base.evaluateEvery(),
                health, base.caution(), Fields.text(override, "suppress").orElse(base.suppress()), base.severity(),
                base.autoResolve(), channels, Fields.bool(override, "enabled").orElse(base.enabled()),
                Optional.of(override), base.defaults(), stamp);
    }
}
