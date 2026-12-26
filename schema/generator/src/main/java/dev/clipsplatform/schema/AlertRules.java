package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * 알람 룰 콘텐츠({@code schema/content/alerts/<id>.json}) 뜻 검사(spec/content/README.md §5 V33)와 묶음 생성물
 * {@code gen/json/alert-rules.json}(작업 A24).
 *
 * <p>모양(JSON Schema)은 Go {@code spec/verify} {@code TestContentFilesValidate}가 본다. 여기서는 스키마가 볼 수 없는 것 —
 * 필드가 {@code applies_to} 장비 유형에 실제로 있는가, 리터럴 타입이 맞는가, realtime 룰의 IR이 alerting.md §4.3.2 범위 안인가,
 * 장애 판정 이름·인자가 아는 것인가 — 를 본다. 생성기가 Go 테스트 없이 돌 수도 있으므로 종류별 칸 조합처럼 값싼 모양 규칙도
 * 한 번 더 본다(엔진이 이상한 룰을 싣지 않게 하는 마지막 관문이 빌드다).
 *
 * <p>장비 지식은 이 클래스에 없다(ADR-0009): 장비 유형 → 쓸 수 있는 필드는 레지스트리(모듈의 원천 {@code device}·카테고리)와
 * 필드 색인에서 계산한다. 새 장비 유형의 룰은 콘텐츠 파일만 더하면 이 검사를 그대로 거친다(AN-K3).
 */
public final class AlertRules {

    /** 콘텐츠 디렉터리 안의 자리. */
    static final String DIR = "alerts";

    /** 사용자 룰 ID 묶음(alerting.yaml AlertRuleId). 콘텐츠가 쓰면 사용자 룰과 ID가 겹칠 수 있다. */
    static final String USER_PREFIX = "user.";

    /** realtime 미끄럼 창 상한(alert-rule.schema.json Threshold, V33): 1초 칸 고리가 900칸을 넘지 않게. */
    static final long REALTIME_WINDOW_MAX_S = 15 * 60;

    /** periodic 평가 간격 하한(alerting.md §4.2.4 #6). 더 잦으면 ClickHouse 질의가 수신과 경쟁한다. */
    static final long PERIODIC_EVERY_MIN_S = 10;

    /** 실행 계층이 주입하는 필드(SC-N6). 룰이 걸면 테넌트 격리를 콘텐츠가 건드리게 된다. */
    static final Set<String> INJECTED_FIELDS = ContentPack.INJECTED_FIELDS;

    /** 주의 문구 틀의 자리표시 이름(spec/content alert-rule.schema.json {@code Caution.text}). */
    static final String CAUTION_PLACEHOLDER = "count";

    /**
     * realtime에서 쓰는 IR 연산(alerting.md §4.3.2). 집계·정규식이 없다 — 2만 eps에서 이벤트마다 정규식은 지연 예산(AL-N7)을
     * 깨고, 적대적 입력으로 역추적이 폭발할 수 있다(AL-D21). {@code wildcard}는 따로 모양을 본다.
     */
    static final Set<String> REALTIME_OPS = Set.of("and", "or", "not", "eq", "ne", "in", "lt", "lte", "gt", "gte",
            "range", "exists", "contains", "starts_with", "ends_with", "wildcard");

    /**
     * 장애 판정(README §4.33 표 + 전송 기본 알람 FW-D11). 판정 자체는 server 코드라 생성기는 이름·대상·인자 이름만 안다.
     * 인자 이름을 닫아 두는 이유: 철자가 틀린 인자는 server가 모르는 칸으로 무시해 기본 임계로 조용히 돌기 때문이다.
     *
     * <p>{@code forward.*}은 A24가 더했다(forwarding.md §4.12 — 판정 이름은 열린 값, spec/openapi/forwarding.yaml "기본 알람").
     * server가 아직 모르는 판정의 룰은 싣지 않고 룰 상태에 이유를 보인다(alert-rule.schema.json HealthCheckName).
     */
    static final Map<String, HealthCheck> HEALTH_CHECKS = Map.ofEntries(
            Map.entry("device.log_gap", new HealthCheck("device", Set.of("gap", "learned"), false)),
            Map.entry("disk.usage", new HealthCheck("process", Set.of(), true)),
            Map.entry("ingest.backlog", new HealthCheck("process", Set.of("store_lag_seconds", "drop_for"), false)),
            Map.entry("process.down", new HealthCheck("process", Set.of("consecutive_failures"), false)),
            Map.entry("realtime.lag", new HealthCheck("process", Set.of("lag_seconds", "for"), false)),
            Map.entry("notify.failure", new HealthCheck("channel", Set.of(), false)),
            Map.entry("forward.disconnected", new HealthCheck("process", Set.of("for", "exclude_udp"), false)),
            Map.entry("forward.hold", new HealthCheck("process", Set.of(), true)),
            Map.entry("forward.gap", new HealthCheck("process", Set.of(), false)),
            Map.entry("forward.process_stale", new HealthCheck("process", Set.of("stale_for"), false)),
            // P5(AC-R21): 감사 아웃박스 적체 — 건수 또는 가장 오래된 것의 나이. server 상태 평가기가 판정한다.
            Map.entry("audit.backlog", new HealthCheck("process", Set.of("max_pending", "max_age"), false)),
            // H39(PA-4): 롤업(MV) 오류 누적이 늘었다 — 원본은 저장됐고 롤업만 빠졌다. server 상태 평가기가 판정한다. 인자 없음.
            Map.entry("store.rollup_error", new HealthCheck("process", Set.of(), false)),
            // FX11(ST-G3): 디스크 상한이 보관 기간 안의 날을 지운 수가 늘었다. server 상태 평가기가 판정한다. 인자 없음.
            Map.entry("store.retention_early_delete", new HealthCheck("process", Set.of(), false)),
            // H38(RP-D10, README §4.33): 보고서 생성·발송 실패. 보고서 모듈이 발동·해소를 직접 낸다 — 인자 없음.
            Map.entry("report.failure", new HealthCheck("report", Set.of(), false)),
            Map.entry("report.delivery_failure", new HealthCheck("report", Set.of(), false)));

    /**
     * 장애 판정 하나가 받는 것.
     *
     * @param scope  알람 대상 종류(README §4.33 표의 대상)
     * @param params 받는 인자 이름
     * @param levels 단계별 심각도({@code levels})를 쓰는 판정인가 — 판정 값이 수(사용률)일 때만 뜻이 있다
     */
    record HealthCheck(String scope, Set<String> params, boolean levels) {
    }

    /** id 순으로 정렬된 룰 원천. */
    private final Map<String, JsonNode> rules;

    private AlertRules(Map<String, JsonNode> rules) {
        this.rules = rules;
    }

    /** 검사한 룰 수. */
    public int size() {
        return rules.size();
    }

    /** id → 원천(정렬, 불변). 골든 표본 테스트가 읽는다. */
    Map<String, JsonNode> rules() {
        return Content.ordered(rules);
    }

    /**
     * 묶음 생성물. server(H30 {@code BuiltinRules.parse})가 클래스패스 리소스로 읽어 기본 룰을 싣는다.
     *
     * <p>콘텐츠 팩 묶음(content-pack.json)에 넣지 않은 이유: 그 묶음의 멤버와 {@code pack_version} 정의는 spec(README §7)이
     * 정하고, server의 콘텐츠 API는 모르는 멤버를 거절한다. 알람 룰은 화면 콘텐츠와 읽는 쪽·바뀌는 주기가 달라 따로 둔다
     * (README §8 S24 "A가 server 적재 방식과 함께 정한다").
     *
     * @param schemaVersion 레지스트리 버전({@code registry.json})
     */
    public ObjectNode toJson(int schemaVersion) {
        ObjectNode out = Content.newObject();
        out.put("$comment", "기본 알람 룰 묶음 (작업 A24, spec/content/README.md §4.33). 생성물이다 — 손으로 고치지 않는다. "
                + "원천: content/alerts/*.json. 생성기 뜻 검사(V33)를 통과한 원천을 그대로 담는다(키 = id, 정렬). "
                + "applies_to의 장비 유형 이름 → 코드 풀이는 server가 싣을 때 한다(사용자 정의 장비 유형이 실행 중에 생긴다).");
        out.put("schema_version", schemaVersion);
        ObjectNode byId = Content.newObject();
        rules.forEach(byId::set);
        out.set("rules", byId);
        return out;
    }

    /**
     * {@code <contentDir>/alerts/*.json}을 읽어 검사한다. 디렉터리가 없으면 빈 묶음.
     *
     * @throws IllegalStateException 규칙 위반. 메시지에 파일과 자리를 담는다
     */
    public static AlertRules load(Path contentDir, Registry registry, FieldIndex index) {
        Path dir = contentDir.resolve(DIR);
        Map<String, JsonNode> files = new TreeMap<>();
        if (Files.isDirectory(dir)) {
            try (Stream<Path> list = Files.list(dir)) {
                list.filter(p -> Files.isRegularFile(p) && Content.fileNameOf(p).endsWith(".json"))
                        .forEach(p -> files.put(Content.fileNameOf(p), Content.read(p)));
            } catch (IOException e) {
                throw new UncheckedIOException("알람 룰 디렉터리 읽기 실패: " + dir, e);
            }
        }
        return build(files, registry, index);
    }

    /**
     * 트리로 받은 룰을 검사한다. 테스트가 파일 없이 가짜 룰을 넣을 수 있게 트리를 받는다.
     *
     * @param files 파일 이름 → 룰 트리
     */
    static AlertRules build(Map<String, JsonNode> files, Registry registry, FieldIndex index) {
        Checker checker = new Checker(registry, index);
        Map<String, JsonNode> byId = new TreeMap<>();
        files.forEach((file, rule) -> {
            String where = ContentPack.DIR + "/" + DIR + "/" + file;
            String id = checker.check(file, rule, where);
            if (byId.put(id, rule) != null) {
                throw new IllegalStateException(where + ": id '" + id + "'이 겹친다(V1)");
            }
        });
        return new AlertRules(byId);
    }

    /**
     * 장비 유형 하나에서 쓸 수 있는 필드(V33 "V3과 같은 방법"): 공통 필드 + 그 유형 모듈들의 카테고리 필드 + 그 모듈들의 장비 칸.
     * 별칭은 넣지 않는다 — 엔진의 룰 평가는 정규 이름만 본다.
     *
     * @return 이름 → 타입 목록. 유형에 모듈이 없으면 공통 필드만
     */
    static Map<String, List<String>> fieldsForDeviceType(String deviceTypeName, Registry registry, FieldIndex index) {
        int code = registry.deviceTypes().byName(deviceTypeName)
                .orElseThrow(() -> new IllegalStateException("dictionaries/device-type.json에 없는 장비 유형 '"
                        + deviceTypeName + "'"))
                .code();
        List<String> modules = new ArrayList<>();
        List<String> categories = new ArrayList<>();
        for (Registry.ResolvedModule m : registry.resolvedModules()) {
            String device = m.sourceModule().device();
            if (device == null || device.isBlank()) {
                continue;
            }
            if (registry.deviceTypes().codesForSourceDevice(device, "모듈 '" + m.moduleKey() + "'").contains(code)) {
                modules.add(m.moduleKey());
                categories.add(m.category());
            }
        }
        Map<String, List<String>> out = new LinkedHashMap<>();
        for (FieldIndex.Entry e : index.entries().values()) {
            boolean usable = switch (e.kind()) {
                case COMMON -> true;
                case CATEGORY -> e.categories().stream().anyMatch(categories::contains);
                case DEVICE -> e.modules().stream().anyMatch(modules::contains);
                case ALIAS -> false;
            };
            if (usable) {
                out.put(e.name(), e.types());
            }
        }
        return out;
    }

    /** 공통 필드만(별칭 아님). {@code applies_to: "*"}인 로그 룰이 쓸 수 있는 이름이다 — 모든 장비에 있는 것만. */
    static Map<String, List<String>> commonFields(FieldIndex index) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        index.entries().values().stream()
                .filter(e -> e.kind() == FieldIndex.Kind.COMMON)
                .forEach(e -> out.put(e.name(), e.types()));
        return out;
    }

    /** 길이({@code <양수><s|m|h|d>}, alert-rule.schema.json Duration)의 초. 모양이 틀리면 실패. */
    static long durationSeconds(String text, String where) {
        if (text.length() < 2 || text.length() > 5) {
            throw new IllegalStateException(where + ": 길이 '" + text + "'의 모양이 아니다(<양수><s|m|h|d>)");
        }
        long n;
        try {
            n = Long.parseLong(text.substring(0, text.length() - 1));
        } catch (NumberFormatException e) {
            throw new IllegalStateException(where + ": 길이 '" + text + "'의 수가 아니다", e);
        }
        if (n < 1) {
            throw new IllegalStateException(where + ": 길이 '" + text + "'는 양수여야 한다");
        }
        return switch (text.charAt(text.length() - 1)) {
            case 's' -> n;
            case 'm' -> n * 60;
            case 'h' -> n * 3600;
            case 'd' -> n * 86_400;
            default -> throw new IllegalStateException(where + ": 길이 '" + text + "'의 단위는 s·m·h·d다");
        };
    }

    /** 검사 상태. 장비 유형별 필드 집합을 한 번만 계산한다. */
    private static final class Checker {
        private final Registry registry;
        private final FieldIndex index;
        private final Map<String, Map<String, List<String>>> fieldsByType = new TreeMap<>();

        Checker(Registry registry, FieldIndex index) {
            this.registry = registry;
            this.index = index;
        }

        /** 룰 하나. id를 돌려준다. */
        String check(String file, JsonNode rule, String where) {
            String id = Content.requireText(rule, "id", where);
            if (!file.equals(id + ".json")) {
                throw new IllegalStateException(where + ": 파일 이름은 '" + id + ".json'이어야 한다(V33)");
            }
            if (id.startsWith(USER_PREFIX)) {
                throw new IllegalStateException(where + ": '" + USER_PREFIX + "' 묶음은 사용자 룰 자리다(V33)");
            }
            String kind = Content.requireText(rule, "kind", where);
            boolean autoResolve = rule.path("auto_resolve").asBoolean(false);
            durationSeconds(Content.requireText(rule, "suppress", where), where + " / suppress");
            List<String> types = appliesTo(rule.get("applies_to"), where + " / applies_to");
            switch (kind) {
                case "realtime" -> {
                    forbid(rule, where, kind, "aggregation", "condition", "evaluate_every", "health");
                    checkLogRule(rule, types, where);
                    long window = durationSeconds(Content.requireText(
                            Content.requireNode(rule, "threshold", where), "window", where + " / threshold"),
                            where + " / threshold / window");
                    if (window > REALTIME_WINDOW_MAX_S) {
                        throw new IllegalStateException(where + " / threshold / window: realtime 창은 15분까지다 — 더 길면 "
                                + "periodic으로 둔다(alerting.md §4.3.1, V33)");
                    }
                    if (rule.path("group_by").size() > 2) {
                        throw new IllegalStateException(where + " / group_by: realtime 묶음 키는 2개까지다(AL-D22, V33)");
                    }
                    realtimeFilter(Content.requireNode(rule, "filter", where), where + " / filter");
                    if (rule.has("clear_filter")) {
                        realtimeFilter(rule.get("clear_filter"), where + " / clear_filter");
                    }
                }
                case "periodic" -> {
                    forbid(rule, where, kind, "health", "clear_filter");
                    checkLogRule(rule, types, where);
                    if (rule.has("threshold") == rule.has("aggregation")) {
                        throw new IllegalStateException(where + ": periodic은 threshold 또는 aggregation+condition 하나다(V33)");
                    }
                    if (rule.has("evaluate_every") && durationSeconds(rule.get("evaluate_every").asText(),
                            where + " / evaluate_every") < PERIODIC_EVERY_MIN_S) {
                        throw new IllegalStateException(where + " / evaluate_every: 최소 10초다(alerting.md §4.2.4 #6, V33)");
                    }
                }
                case "health" -> {
                    forbid(rule, where, kind, "filter", "threshold", "group_by", "clear_filter", "aggregation",
                            "condition", "evaluate_every", "caution");
                    checkHealth(rule, where);
                }
                default -> throw new IllegalStateException(where + " / kind: 모르는 종류 '" + kind + "'(V33)");
            }
            if (autoResolve && !"health".equals(kind)) {
                throw new IllegalStateException(where + " / auto_resolve: 위협 룰은 자동 해결하지 않는다 — 공격이 멈춰도 "
                        + "처리가 남는다(AL-D20, V33)");
            }
            return id;
        }

        void forbid(JsonNode rule, String where, String kind, String... fields) {
            for (String f : fields) {
                if (rule.has(f)) {
                    throw new IllegalStateException(where + ": " + kind + " 룰에는 '" + f + "'을 두지 않는다(V33)");
                }
            }
        }

        /** {@code applies_to}: {@code "*"}면 빈 목록, 아니면 사전에 있는 장비 유형 이름들. */
        List<String> appliesTo(JsonNode node, String where) {
            if (node == null || node.isNull()) {
                throw new IllegalStateException(where + ": 칸이 없다");
            }
            if (node.isTextual() && "*".equals(node.asText())) {
                return List.of();
            }
            if (!node.isArray() || node.isEmpty()) {
                throw new IllegalStateException(where + ": \"*\" 또는 장비 유형 이름 목록이다");
            }
            List<String> out = new ArrayList<>();
            for (JsonNode n : node) {
                String name = n.asText();
                if (registry.deviceTypes().byName(name).isEmpty()) {
                    throw new IllegalStateException(where + ": dictionaries/device-type.json에 없는 장비 유형 '" + name + "'(V33)");
                }
                out.add(name);
            }
            return out;
        }

        /**
         * 로그 룰(realtime·periodic)의 필드: {@code filter}·{@code clear_filter}·{@code group_by}·집계 필드가 <b>목록의 모든</b>
         * 장비 유형에서 쓸 수 있어야 한다. 한 유형에라도 없으면 그 유형에서는 룰이 늘 조용하다 — 켜져 있는데 울리지 않는 룰이 된다.
         */
        void checkLogRule(JsonNode rule, List<String> types, String where) {
            List<Map<String, List<String>>> scopes = new ArrayList<>();
            List<String> labels = new ArrayList<>();
            if (types.isEmpty()) {
                scopes.add(commonFields(index));
                labels.add("*(공통 필드만)");
            } else {
                for (String t : types) {
                    scopes.add(fieldsByType.computeIfAbsent(t, k -> fieldsForDeviceType(k, registry, index)));
                    labels.add(t);
                }
            }
            filterFields(Content.requireNode(rule, "filter", where), where + " / filter", scopes, labels);
            if (rule.has("clear_filter")) {
                filterFields(rule.get("clear_filter"), where + " / clear_filter", scopes, labels);
            }
            int i = 0;
            for (JsonNode g : rule.path("group_by")) {
                field(g.asText(), where + " / group_by[" + i++ + "]", scopes, labels);
            }
            JsonNode caution = rule.get("caution");
            if (caution != null) {
                // 주의 질문은 server가 ClickHouse로 센다 — realtime 범위 제한(§4.3.2)은 걸지 않고 필드·리터럴 타입만 본다(S30).
                filterFields(Content.requireNode(caution, "filter", where + " / caution"), where + " / caution / filter",
                        scopes, labels);
                cautionText(Content.requireText(caution, "text", where + " / caution"), where + " / caution / text");
            }
            JsonNode agg = rule.get("aggregation");
            if (agg != null) {
                agg.findValues("field").forEach(f -> {
                    if (f.isTextual()) {
                        field(f.asText(), where + " / aggregation", scopes, labels);
                    }
                });
            }
        }

        /**
         * 주의 문구 틀(S30, alert-rule.schema.json {@code Caution.text}): 자리표시는 {@code {count}} 하나뿐이고 한 번 이상 쓴다.
         * 다른 {@code {…}}는 server가 채우지 않아 화면에 중괄호가 그대로 보이게 된다.
         */
        static void cautionText(String text, String where) {
            int at = 0;
            boolean hasCount = false;
            while (true) {
                int open = text.indexOf('{', at);
                int close = text.indexOf('}', at);
                if (open < 0 && close < 0) {
                    break;
                }
                if (open < 0 || close < open) {
                    throw new IllegalStateException(where + ": 짝이 없는 '}'이다(V33)");
                }
                int end = text.indexOf('}', open);
                if (end < 0) {
                    throw new IllegalStateException(where + ": 짝이 없는 '{'이다(V33)");
                }
                String name = text.substring(open + 1, end);
                if (!CAUTION_PLACEHOLDER.equals(name)) {
                    throw new IllegalStateException(where + ": 자리표시는 {" + CAUTION_PLACEHOLDER + "}뿐이다 — '{" + name
                            + "}'(V33)");
                }
                hasCount = true;
                at = end + 1;
            }
            if (!hasCount) {
                throw new IllegalStateException(where + ": {" + CAUTION_PLACEHOLDER + "}가 없다(V33)");
            }
        }

        /** 필드 하나가 모든 범위에 있다. 타입 목록(범위마다 합친 것)을 돌려준다. */
        List<String> field(String name, String where, List<Map<String, List<String>>> scopes, List<String> labels) {
            if (INJECTED_FIELDS.contains(name)) {
                throw new IllegalStateException(where + ": '" + name + "'은 실행 계층이 주입한다. 룰에 쓰지 않는다(SC-N6, V33)");
            }
            List<String> types = new ArrayList<>();
            for (int i = 0; i < scopes.size(); i++) {
                List<String> t = scopes.get(i).get(name);
                if (t == null) {
                    String why = index.entry(name).map(e -> e.kind() == FieldIndex.Kind.ALIAS
                            ? "별칭이다 — 원 필드 '" + e.aliasOf() + "'를 쓴다" : "그 장비 유형의 모듈에 없는 필드다")
                            .orElse("field-index.json에 없는 이름이다");
                    throw new IllegalStateException(where + ": '" + name + "'은 장비 유형 " + labels.get(i)
                            + "에서 쓸 수 없다. " + why + "(V33)");
                }
                t.stream().filter(x -> !types.contains(x)).forEach(types::add);
            }
            return types;
        }

        /** IR 필터를 따라가며 필드 이름과 리터럴 타입을 본다(IR README §4.3을 생성 단계에서 먼저). */
        void filterFields(JsonNode node, String where, List<Map<String, List<String>>> scopes, List<String> labels) {
            if (node.has("nodes")) {
                int i = 0;
                for (JsonNode child : node.get("nodes")) {
                    filterFields(child, where + " / nodes[" + i++ + "]", scopes, labels);
                }
                return;
            }
            if (node.has("node")) {
                filterFields(node.get("node"), where + " / node", scopes, labels);
                return;
            }
            String name = Content.requireText(node, "field", where);
            List<String> types = field(name, where, scopes, labels);
            List<JsonNode> literals = new ArrayList<>();
            for (String key : List.of("value", "from", "to")) {
                if (node.has(key) && node.get(key).isObject()) {
                    literals.add(node.get(key));
                }
            }
            node.path("values").forEach(literals::add);
            for (JsonNode literal : literals) {
                String type = Content.textOrEmpty(literal, "type");
                if (!ContentPack.literalFits(type, types)) {
                    throw new IllegalStateException(where + ": '" + name + "'(타입 " + types + ")에 " + type
                            + " 리터럴을 쓸 수 없다(IR README §4.3, V33)");
                }
            }
        }

        /** alerting.md §4.3.2: realtime에서 쓰는 IR 범위. 정규식 없음(AL-D21), 와일드카드는 앞 고정 + 끝 {@code *} 하나. */
        void realtimeFilter(JsonNode node, String where) {
            String op = Content.requireText(node, "op", where);
            if (!REALTIME_OPS.contains(op)) {
                throw new IllegalStateException(where + ": realtime 룰에 '" + op + "'을 쓰지 않는다 — 정규식·비싼 연산은 "
                        + "periodic 룰로 둔다(alerting.md §4.3.2, AL-D21, V33)");
            }
            if ("wildcard".equals(op)) {
                String pattern = Content.requireText(node, "pattern", where);
                String prefix = pattern.substring(0, pattern.length() - 1);
                if (!pattern.endsWith("*") || prefix.isEmpty() || prefix.indexOf('*') >= 0 || prefix.indexOf('?') >= 0
                        || prefix.indexOf('\\') >= 0) {
                    throw new IllegalStateException(where + ": realtime 와일드카드는 앞 고정 + 끝 '*' 하나만이다(예: 'abc*') — "
                            + "'" + pattern + "'(alerting.md §4.3.2, V33)");
                }
            }
            int i = 0;
            for (JsonNode child : node.path("nodes")) {
                realtimeFilter(child, where + " / nodes[" + i++ + "]");
            }
            if (node.has("node")) {
                realtimeFilter(node.get("node"), where + " / node");
            }
        }

        /** 장애 룰: 판정 이름·대상·인자 이름·단계. */
        void checkHealth(JsonNode rule, String where) {
            JsonNode health = Content.requireNode(rule, "health", where);
            String hWhere = where + " / health";
            String check = Content.requireText(health, "check", hWhere);
            HealthCheck known = HEALTH_CHECKS.get(check);
            if (known == null) {
                throw new IllegalStateException(hWhere + " / check: 모르는 판정 '" + check + "'. 아는 판정: "
                        + new TreeMap<>(HEALTH_CHECKS).keySet() + "(README §4.33, V33)");
            }
            String scope = Content.requireText(rule, "scope", where);
            if (!known.scope().equals(scope)) {
                throw new IllegalStateException(where + " / scope: 판정 '" + check + "'의 대상은 '" + known.scope()
                        + "'다(README §4.33, V33)");
            }
            for (Map.Entry<String, JsonNode> p : health.path("params").properties()) {
                if (!known.params().contains(p.getKey())) {
                    throw new IllegalStateException(hWhere + " / params: 판정 '" + check + "'이 모르는 인자 '" + p.getKey()
                            + "'. 받는 인자: " + new java.util.TreeSet<>(known.params()) + "(V33)");
                }
                if (p.getValue().isTextual() && isDurationParam(p.getKey())) {
                    durationSeconds(p.getValue().asText(), hWhere + " / params / " + p.getKey());
                }
            }
            if (health.has("levels") && !known.levels()) {
                throw new IllegalStateException(hWhere + " / levels: 판정 '" + check + "'은 단계별 심각도를 쓰지 않는다(V33)");
            }
            double prev = Double.NEGATIVE_INFINITY;
            for (JsonNode level : health.path("levels")) {
                double gte = level.path("gte").asDouble();
                if (gte <= prev) {
                    throw new IllegalStateException(hWhere + " / levels: gte는 오름차순이고 겹치지 않는다(V33)");
                }
                prev = gte;
            }
        }

        /** 길이 모양을 쓰는 인자 이름. 수 인자({@code lag_seconds} 등)와 구별한다. */
        static boolean isDurationParam(String name) {
            return Set.of("gap", "drop_for", "for", "stale_for").contains(name);
        }
    }
}
