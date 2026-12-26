package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Stream;

/**
 * 콘텐츠 팩(위젯·화면·상수, {@code schema/content/})의 **뜻** 검사 (작업 S6).
 *
 * <p>모양(JSON Schema, IR 포함)은 {@code spec/verify}의 Go 테스트가 본다. 여기서는 스키마 레지스트리를
 * 알아야 하는 규칙만 본다 — spec/content/README.md §5의 V1~V28: 파일 이름 = id, 범위의 이름이 사전에 있다,
 * 쓰는 필드가 그 범위에서 쓸 수 있는 이름이다, 그리는 법·드릴다운이 가리키는 결과 칸이 있다,
 * 드릴다운 대상 화면과 인자가 있다, 배치가 격자 안에서 겹치지 않는다, 보기·갈래·누르기 동작·개체 사전(S11-IA, A17),
 * 보조 질의·기준선·위험 점수·단계 잇기·전중후·겹치기·히트맵·행 추이·카드 칩·질의 예산(S11, A17b) 등.
 *
 * <p>검사를 통과한 원천은 묶음 생성물 {@code gen/json/content-pack.json} 하나로 낸다(작업 A13, README §7) — server는
 * 원천 디렉터리를 읽지 않고 이 생성물을 클래스패스 리소스로 읽는다.
 * 검사가 실패하면 {@link IllegalStateException}을 던져 생성·빌드를 멈춘다 — 매핑·프리셋과 같은 방식이다.
 */
public final class ContentPack {

    /** {@code schema/} 기준 콘텐츠 디렉터리. */
    static final String DIR = "content";

    /** spec/content/board.schema.json {@code layout.columns}. */
    static final int GRID_COLUMNS = 12;

    /**
     * 위젯 {@code requires}에 쓸 수 있는 기능(README §4.5). {@code store.category.<카테고리>}는 따로 받는다.
     * S7의 지표 이름은 S7이 IR에 넣는 이름을 그대로 따른다 — 여기서는 기능 이름만 둔다.
     */
    static final Set<String> KNOWN_CAPABILITIES = Set.of("ir.metric.min", "ir.metric.max", "ir.metric.avg");
    static final String STORE_CATEGORY_PREFIX = "store.category.";

    /** 실행 계층이 주입하는 필드(SC-N6, ADR-0002). 콘텐츠 어디에도 쓰지 않는다. */
    static final Set<String> INJECTED_FIELDS = Set.of("tenant_id", "site_id");

    /** spec/ir/README.md §5: 기본 이름이 정해진 v0 지표. 그 밖의 지표(S7 등)는 alias를 적어야 한다(README §5 V6). */
    private static final Set<String> V0_METRIC_OPS = Set.of("count", "sum", "distinct_count");

    /** device-registry.yaml {@code DeviceReceiveStatus}의 속성. 장비 상태 원천의 결과 칸이다. */
    static final List<String> DEVICE_STATUS_COLUMNS = List.of(
            "device_id", "name", "device_type_code", "state", "eps", "last_received_at", "last_received_date");

    /** device-registry.yaml {@code DeviceOutage}. 장비 끊긴 시간 원천의 결과 칸이다(H39, README 원천 표). */
    static final List<String> DEVICE_OUTAGE_COLUMNS = List.of(
            "device_id", "name", "device_type_code", "outage_seconds", "outages", "open");

    /**
     * alerting.yaml {@code Alert}의 홑값 속성. 알람 원천의 결과 칸이다(spec/content/README.md §4.35, CC1). 배열·객체 칸
     * ({@code group_values}·{@code assignee}·{@code resolution})은 그리지 않는다.
     */
    static final List<String> ALERT_COLUMNS = List.of(
            "id", "rule_id", "rule_title", "kind", "severity", "scope_type", "scope_id", "scope_name", "handling_state",
            "condition_state", "count", "fire_count", "reopen_count", "first_at", "last_at", "in_maintenance",
            "late_evaluated", "updated_at");

    /** 알람 원천을 그릴 수 있는 부품(README §4.35 V10). */
    private static final Set<String> ALERT_VIZ = Set.of("list", "stat", "bar");
    /** 기간 알람 요약 원천의 결과 칸(alerting.yaml AlertPeriodSummary, README §4.36 — FX12). 한 행이다. */
    static final List<String> ALERT_SUMMARY_COLUMNS = List.of("raised", "resolved", "open_at_end", "mean_resolve_seconds");

    /** 알람 룰 {@code applies_to}의 "모든 유형"(alert-rule.schema.json). */
    static final String APPLIES_TO_ANY = "*";

    /**
     * 시간 축 부품. S11의 히트맵·전중후 비교·겹쳐 그리기도 시계열 원천만 받는다(spec/content/README.md §4.25·§4.26).
     * S11 칸의 뜻 검사(V21~V28)는 {@code Checker.queries}·{@code checkComputed}·{@code checkPlacedComputed}가 한다.
     */
    private static final Set<String> TIME_VIZ = Set.of("line", "stacked_bar", "mirror_area",
            "heatmap_week", "phase_compare", "layers", "event_strip");

    /** 위젯 원천 자신의 질의 이름(README §4.21). 보조 질의 ID로 쓸 수 없다. */
    static final String MAIN = "main";

    /** 위젯 하나의 질의 수 상한(SC2-N2, README §4.28 V28). */
    static final int QUERY_BUDGET = 3;

    /** 보조 질의 의존 깊이 상한(README §4.21 V21). */
    static final int MAX_QUERY_DEPTH = 2;

    /** 기준선 계열 × 점 상한(SC2-N1, README §4.28 V22). */
    static final int BASELINE_POINT_LIMIT = 20_000;

    /** 화면 {@code time.max_range}가 없을 때 기준선 점 계산에 쓰는 기간(README §4.28). */
    static final String DEFAULT_MAX_RANGE = "30d";

    /** 단계 잇기 {@code window} 상한(README §4.24 V24). */
    static final long CHAIN_WINDOW_MAX_S = 7L * 24 * 3600;

    /** 기준선을 그릴 수 있는 그림(README §4.22 V22). */
    private static final Set<String> BASELINE_VIZ = Set.of("stat", "line", "mirror_area");

    /** 장비 상태 원천을 숫자 타일로 그릴 때의 칸 = 받은 행 수(spec/content/README.md §4.13, S10). */
    static final String ROW_COUNT = "row_count";

    /** 상수 파일 트리. 없으면 null. */
    private final JsonNode constants;
    /** id 순(TreeMap)으로 정렬된 위젯·화면 트리. 생성물의 키 순서가 실행마다 같도록 정렬해 둔다. */
    private final Map<String, JsonNode> widgets;
    private final Map<String, JsonNode> boards;

    private ContentPack(JsonNode constants, Map<String, JsonNode> widgets, Map<String, JsonNode> boards) {
        this.constants = constants;
        this.widgets = widgets;
        this.boards = boards;
    }

    /** 검사한 위젯 수. */
    public int widgetCount() {
        return widgets.size();
    }

    /** 검사한 화면 수. */
    public int boardCount() {
        return boards.size();
    }

    /**
     * 묶음 생성물(README §7). 원천을 그대로 담는다 — 이름 → 코드 풀이는 넣지 않는다(사용자 정의 장비 유형이 실행 중에
     * 생기므로 server가 요청 때 푼다).
     *
     * <p>{@code pack_version}은 {@link #packVersion()}이다.
     *
     * @param schemaVersion 레지스트리 버전({@code registry.json})
     */
    public ObjectNode toJson(int schemaVersion) {
        ObjectNode out = Content.newObject();
        out.put("$comment", "콘텐츠 팩 묶음 (작업 A13, spec/content/README.md §7). 생성물이다 — 손으로 고치지 않는다. "
                + "원천: content/constants.json, content/widgets/*.json, content/boards/*.json. 생성기 뜻 검사(V1~V28)를 통과한 원천을 "
                + "그대로 담는다(키 = id, 정렬). entities = constants.json의 개체 사전(README §4.19), "
                + "scores = constants.json의 위험 점수 모델(README §4.23 — server가 위젯 viz.score를 펼칠 때 푼다). "
                + "장비 유형·모듈 이름 → 코드 풀이는 server가 요청 때 한다. "
                + "pack_version = 원천 전체({\"boards\",\"constants\",\"widgets\"} 객체)의 RFC 8785 정규화 바이트의 SHA-256.");
        out.put("schema_version", schemaVersion);
        out.put("pack_version", packVersion());
        out.set("constants", constantsMap().deepCopy());
        // H16 server가 묶음의 최상위 entities를 개체 사전으로 읽는다(README §7). 상수 파일의 entities 그대로, 종류 순.
        out.set("entities", entitiesMap().deepCopy());
        // S11 위험 점수 모델(README §4.23): server(H17)가 viz.score.model을 풀어 항목마다 라벨·점수 규칙을 넣는다. 모델 이름 순.
        out.set("scores", sortedMember("scores").deepCopy());
        out.set("widgets", asObject(widgets).deepCopy());
        out.set("boards", asObject(boards).deepCopy());
        return out;
    }

    /**
     * 원천 전체의 다이제스트 {@code sha256:<16진수>}(README §7, content.yaml {@code pack_version}·{@code ETag}의 원천).
     *
     * <p>대상은 {@code {"boards": {id: 원천}, "constants": constants.json 전체, "widgets": {id: 원천}}} 객체다.
     * {@code $comment}도 넣는다 — 설명만 바뀌어도 판이 바뀌지만, 무엇을 뺄지 규칙을 두는 것보다 단순하고 틀릴 일이 없다.
     */
    public String packVersion() {
        ObjectNode all = Content.newObject();
        all.set("boards", asObject(boards));
        all.set("constants", constants == null ? Content.newObject() : constants);
        all.set("widgets", asObject(widgets));
        return "sha256:" + CanonicalJson.sha256(CanonicalJson.write(all));
    }

    /** 생성물의 {@code constants} 칸: 상수 이름 → 정의(이름 순). 상수 파일이 없으면 빈 객체. */
    private ObjectNode constantsMap() {
        ObjectNode out = Content.newObject();
        if (constants == null) {
            return out;
        }
        Map<String, JsonNode> sorted = new TreeMap<>();
        constants.path("constants").properties().forEach(e -> sorted.put(e.getKey(), e.getValue()));
        sorted.forEach(out::set);
        return out;
    }

    /** 생성물의 {@code entities} 칸: 개체 종류 → 정의(종류 순, README §4.19). 상수 파일이나 사전이 없으면 빈 객체. */
    private ObjectNode entitiesMap() {
        return sortedMember("entities");
    }

    /** 상수 파일의 객체 칸 하나를 키 순으로. 상수 파일이나 그 칸이 없으면 빈 객체. */
    private ObjectNode sortedMember(String name) {
        ObjectNode out = Content.newObject();
        if (constants == null) {
            return out;
        }
        Map<String, JsonNode> sorted = new TreeMap<>();
        constants.path(name).properties().forEach(e -> sorted.put(e.getKey(), e.getValue()));
        sorted.forEach(out::set);
        return out;
    }

    private static ObjectNode asObject(Map<String, JsonNode> byId) {
        ObjectNode out = Content.newObject();
        byId.forEach(out::set);
        return out;
    }

    /**
     * 콘텐츠 디렉터리를 읽어 검사한다. {@code constants.json}은 없어도 된다(그러면 상수 참조가 모두 오류다).
     *
     * @param contentDir {@code schema/content} 또는 같은 배치의 디렉터리(테스트는 spec/content/examples)
     * @throws IllegalStateException 규칙 위반. 메시지에 파일과 자리를 담는다
     */
    public static ContentPack load(Path contentDir, Registry registry, FieldIndex index) {
        Path constantsFile = contentDir.resolve("constants.json");
        JsonNode constants = Files.isRegularFile(constantsFile) ? Content.read(constantsFile) : null;
        return build(constants, readDir(contentDir.resolve("widgets")), readDir(contentDir.resolve("boards")),
                alertRuleTypes(readDir(contentDir.resolve(AlertRules.DIR))), registry, index);
    }

    /**
     * 알람 룰 파일 → 룰 ID → {@code applies_to}(V35). {@code "*"}이면 {@value #APPLIES_TO_ANY} 하나. 룰 자체의 뜻 검사(V33)는
     * {@link AlertRules}가 따로 한다 — 여기서는 알람 위젯이 가리키는 룰이 있는지, 어느 유형의 룰인지만 쓴다.
     */
    static Map<String, List<String>> alertRuleTypes(Map<String, JsonNode> files) {
        Map<String, List<String>> out = new TreeMap<>();
        files.forEach((file, rule) -> {
            JsonNode applies = rule.path("applies_to");
            List<String> types = new ArrayList<>();
            if (applies.isArray()) {
                applies.forEach(t -> types.add(t.asText()));
            } else {
                types.add(applies.asText(APPLIES_TO_ANY));
            }
            out.put(rule.path("id").asText(file.replaceFirst("\\.json$", "")), List.copyOf(types));
        });
        return out;
    }

    /** 디렉터리의 {@code *.json}을 파일 이름 순으로 읽는다. 없으면 빈 맵. */
    private static Map<String, JsonNode> readDir(Path dir) {
        Map<String, JsonNode> out = new TreeMap<>();
        if (!Files.isDirectory(dir)) {
            return out;
        }
        try (Stream<Path> files = Files.list(dir)) {
            files.filter(p -> Content.fileNameOf(p).endsWith(".json"))
                    .forEach(p -> out.put(Content.fileNameOf(p), Content.read(p)));
        } catch (IOException e) {
            throw new UncheckedIOException("콘텐츠 디렉터리 읽기 실패: " + dir, e);
        }
        return out;
    }

    /**
     * 트리로 받은 콘텐츠를 검사한다. 테스트가 파일 없이 가짜 콘텐츠를 넣을 수 있게 트리를 받는다.
     *
     * @param constants 상수 파일 트리. 없으면 null
     * @param widgets   파일 이름 → 위젯 트리
     * @param boards    파일 이름 → 화면 트리
     */
    static ContentPack build(JsonNode constants, Map<String, JsonNode> widgets, Map<String, JsonNode> boards,
                             Registry registry, FieldIndex index) {
        return build(constants, widgets, boards, Map.of(), registry, index);
    }

    /**
     * {@link #build(JsonNode, Map, Map, Registry, FieldIndex)}에 알람 룰(ID → {@code applies_to}, V35)을 더한 것.
     *
     * @param alertRules 알람 위젯 {@code rule_ids}가 가리킬 수 있는 기본 룰. 비면 {@code rule_ids}를 쓴 위젯이 모두 오류다
     */
    static ContentPack build(JsonNode constants, Map<String, JsonNode> widgets, Map<String, JsonNode> boards,
                             Map<String, List<String>> alertRules, Registry registry, FieldIndex index) {
        Checker checker = new Checker(registry, index, constants, IrSources.forSchemaDir(registry.schemaDir()),
                alertRules);
        Map<String, JsonNode> widgetById = checker.byId(widgets, "widgets");
        Map<String, JsonNode> boardById = checker.byId(boards, "boards");
        checker.checkConstants();
        widgetById.forEach((id, widget) -> checker.checkWidget(id, widget, boardById));
        Map<String, String> menuSlots = new HashMap<>();
        boardById.forEach((id, board) -> checker.checkBoard(id, board, widgetById, menuSlots));
        checker.checkTabSections(boardById);
        checker.checkEntityBoards(boardById);
        return new ContentPack(constants, widgetById, boardById);
    }

    /**
     * 위젯 하나가 쓸 수 있는 필드(V3)와 그 타입.
     *
     * @param source           IR 원천 이름({@code records} 또는 spec/ir/sources.json의 원천)
     * @param fields           이름 → 타입 목록(원래 순서). 검색의 {@code fields}를 생략하면 결과 칸이 이 순서다
     * @param aggregationKinds 쓸 수 있는 집계 종류. {@code records}면 null(제한 없음 — IR 스키마가 본다)
     */
    record Allowed(String source, Map<String, List<String>> fields, Set<String> aggregationKinds) {
        boolean contains(String name) {
            return fields.containsKey(name);
        }

        boolean records() {
            return IrSources.RECORDS.equals(source);
        }
    }

    /** 배치의 자리 하나. {@code allowed}는 장비 상태 원천이면 null(조건을 받지 않는다, README §4.2). */
    record Placement(String where, JsonNode item, Allowed allowed) {
    }

    /**
     * 위젯 안 질의 하나(README §4.21): 원천({@value #MAIN}) 또는 보조 질의.
     *
     * @param kind    {@code stats}·{@code search}·{@code device_status}
     * @param allowed 그 질의 범위에서 쓸 수 있는 필드(보조 질의는 자기 {@code scope}, 없으면 위젯 {@code scope})
     * @param columns 결과 칸
     */
    record Query(String id, JsonNode node, String kind, Allowed allowed, List<String> columns) {
        boolean timeSeries() {
            return "stats".equals(kind) && "time_series".equals(node.path("aggregation").path("kind").asText());
        }
    }

    /** 개체 종류 하나(README §4.19). {@code page}가 없으면 빈 문자열. {@code where}는 오류 문구용 자리. */
    record Entity(String kind, String type, List<String> fields, String drawer, String page, String where) {
    }

    /** IR 리터럴 타입이 필드 타입과 맞는가(위젯과 같은 규칙). 알람 룰 검사({@link AlertRules})가 함께 쓴다. */
    static boolean literalFits(String literalType, List<String> fieldTypes) {
        return Checker.compatible(literalType, fieldTypes);
    }

    /** 화면 모양(README §4.16). 없으면 {@code page}. */
    static String presentationOf(JsonNode board) {
        return board.path("presentation").asText("page");
    }

    /** 통합 탭의 탭 키(README §4.34). */
    static final String TAB_OVERVIEW = "overview";

    /** 탭 보드(README §4.34)의 탭 키. 탭 보드가 아니면 빈 문자열. */
    static String tabOf(JsonNode board) {
        return board.path("menu").path("tab").asText("");
    }

    /** 보기가 있는 화면 모양(README §4.16): 화면 {@code layout} 대신 보기마다 배치를 둔다. */
    static boolean hasViews(String presentation) {
        return "tabs".equals(presentation) || "selector".equals(presentation);
    }

    /** 위젯 갈래(README §4.17). 없으면 {@code scope.device_type}이 있을 때 {@code device_type}, 없을 때 {@code any}. */
    static String groupOf(JsonNode widget) {
        String explicit = widget.path("group").asText("");
        if (!explicit.isEmpty()) {
            return explicit;
        }
        return widget.path("scope").path("device_type").asText("").isEmpty() ? "any" : "device_type";
    }

    /** 누르기 동작 종류(spec/content/widget.schema.json {@code ActionKind}, README §4.18). */
    static final Set<String> ACTION_KINDS = Set.of("filter", "exclude", "peek", "search", "open", "time_zoom", "expand");

    /** 화면 모양(board.schema.json {@code presentation}). */
    static final Set<String> PRESENTATIONS = Set.of("page", "tabs", "selector", "drawer");

    /** 검사 상태. 레지스트리에서 만든 이름 집합을 한 번만 만든다. */
    private static final class Checker {
        private final Registry registry;
        private final FieldIndex index;
        private final JsonNode constants;
        private final IrSources sources;
        private final Set<String> categories = new LinkedHashSet<>();
        /** 레코드의 별칭이 아닌 모든 필드. 상수와 "레코드를 검색하는 대상"(공격 행 위젯의 검색 드릴다운)에 쓴다. */
        private final Allowed anyRecordField;
        /** 개체 사전(README §4.19): 종류 → 정의, 필드 → 종류. {@link #checkConstants()}가 채운다. */
        private final Map<String, Entity> entities = new LinkedHashMap<>();
        private final Map<String, String> entityOfField = new HashMap<>();

        /** 기본 알람 룰 ID → {@code applies_to}(V35). */
        private final Map<String, List<String>> alertRules;

        Checker(Registry registry, FieldIndex index, JsonNode constants, IrSources sources,
                Map<String, List<String>> alertRules) {
            this.alertRules = alertRules;
            this.registry = registry;
            this.index = index;
            this.constants = constants;
            this.sources = sources;
            registry.model().categories().forEach(c -> categories.add(c.name()));
            Map<String, List<String>> any = new LinkedHashMap<>();
            index.entries().values().stream()
                    .filter(entry -> entry.kind() != FieldIndex.Kind.ALIAS)
                    .forEach(entry -> any.put(entry.name(), entry.types()));
            this.anyRecordField = new Allowed(IrSources.RECORDS, any, null);
        }

        /** V1: 파일 이름 = {@code <id>.json}, id가 겹치지 않는다. */
        Map<String, JsonNode> byId(Map<String, JsonNode> files, String dir) {
            Map<String, JsonNode> out = new TreeMap<>();
            files.forEach((file, node) -> {
                String where = DIR + "/" + dir + "/" + file;
                String id = Content.requireText(node, "id", where);
                if (!file.equals(id + ".json")) {
                    throw new IllegalStateException(where + ": 파일 이름은 '" + id + ".json'이어야 한다(V1)");
                }
                out.put(id, node);
            });
            return out;
        }

        /** V12: 상수의 필드가 색인에 있고 주입 필드가 아니다. 범위 검사는 쓰는 위젯에서 한다. */
        void checkConstants() {
            if (constants == null) {
                return;
            }
            JsonNode all = Content.requireNode(constants, "constants", DIR + "/constants.json");
            for (Map.Entry<String, JsonNode> e : all.properties()) {
                String where = DIR + "/constants.json / " + e.getKey();
                checkFilterNode(Content.requireNode(e.getValue(), "filter", where), where + " / filter", anyRecordField);
            }
            for (Map.Entry<String, JsonNode> e : constants.path("entities").properties()) {
                checkEntity(e.getKey(), e.getValue(), DIR + "/constants.json / entities." + e.getKey());
            }
        }

        /**
         * V19 필드 쪽(README §4.19): 필드 하나는 종류 하나에만 속하고, 레코드 필드(별칭 아님) 또는 원천 칸(spec/ir/sources.json)이며,
         * 타입이 종류의 {@code type}과 맞는다. 필드가 두 종류에 있으면 화면이 그 값을 어느 옆 패널로 열지 정할 수 없다.
         * 화면 쪽(옆 패널·전체 화면의 모양과 인자)은 화면을 모두 읽은 뒤 {@link #checkEntityBoards}가 본다.
         */
        void checkEntity(String kind, JsonNode node, String where) {
            String type = Content.requireText(node, "type", where);
            List<String> fields = Content.textList(node, "fields");
            if (fields.isEmpty()) {
                throw new IllegalStateException(where + ": fields가 비었다(V19)");
            }
            for (String f : fields) {
                if (INJECTED_FIELDS.contains(f)) {
                    throw new IllegalStateException(where + " / fields: '" + f + "'은 실행 계층이 주입한다(SC-N6, V19)");
                }
                String other = entityOfField.putIfAbsent(f, kind);
                if (other != null) {
                    throw new IllegalStateException(where + " / fields: '" + f + "'이 종류 '" + other
                            + "'에도 있다 — 필드 하나는 종류 하나에만 둔다(V19)");
                }
                List<String> types = entityFieldTypes(f);
                if (types == null) {
                    throw new IllegalStateException(where + " / fields: '" + f
                            + "'은 field-index.json(별칭 아님)에도 spec/ir/sources.json에도 없다(V19)");
                }
                if (!compatible(type, types)) {
                    throw new IllegalStateException(where + " / fields: '" + f + "'(타입 " + types + ")이 종류의 타입 "
                            + type + "과 맞지 않다(V19)");
                }
            }
            entities.put(kind, new Entity(kind, type, fields, Content.requireText(node, "drawer", where),
                    Content.textOrEmpty(node, "page"), where));
        }

        /** 개체 필드의 타입: 레코드 필드(별칭 아님)가 먼저, 없으면 원천 칸. 둘 다 없으면 null. */
        List<String> entityFieldTypes(String field) {
            if (anyRecordField.contains(field)) {
                return anyRecordField.fields().get(field);
            }
            for (IrSources.Source s : sources.all()) {
                if (s.fields().containsKey(field)) {
                    return s.types(field);
                }
            }
            return null;
        }

        /**
         * V19 화면 쪽·V20: 종류마다 옆 패널 화면이 있고 {@code presentation: drawer}, 전체 화면(있으면)이 {@code page}이며,
         * 둘 다 필수 인자 하나를 종류의 타입으로 받는다 — 화면은 누른 값 하나를 그 인자로 넘긴다(README §4.19).
         */
        void checkEntityBoards(Map<String, JsonNode> boards) {
            for (Entity e : entities.values()) {
                entityBoard(e, e.drawer(), "drawer", boards);
                if (!e.page().isEmpty()) {
                    entityBoard(e, e.page(), "page", boards);
                }
            }
        }

        void entityBoard(Entity e, String boardId, String role, Map<String, JsonNode> boards) {
            String where = e.where() + " / " + role;
            JsonNode board = boards.get(boardId);
            if (board == null) {
                throw new IllegalStateException(where + ": 없는 화면 '" + boardId + "'(V19)");
            }
            String presentation = presentationOf(board);
            if (!role.equals(presentation)) {
                throw new IllegalStateException(where + ": 화면 '" + boardId + "'의 presentation이 " + presentation
                        + "다 — " + role + "여야 한다(V19)");
            }
            JsonNode params = board.path("params");
            if (params.size() != 1 || !params.get(0).path("required").asBoolean(false)) {
                throw new IllegalStateException(where + ": 화면 '" + boardId + "'은 필수 인자 하나만 받아야 한다(V19)");
            }
            String type = params.get(0).path("type").asText();
            if (!e.type().equals(type)) {
                throw new IllegalStateException(where + ": 화면 '" + boardId + "'의 인자 타입 " + type + "이 종류의 타입 "
                        + e.type() + "과 다르다(V19)");
            }
        }

        // ------------------------------------------------------------------ 위젯

        void checkWidget(String id, JsonNode widget, Map<String, JsonNode> boards) {
            String where = DIR + "/widgets/" + id + ".json";
            JsonNode source = Content.requireNode(widget, "source", where);
            String kind = Content.requireText(source, "kind", where + " / source");
            if ("alerts".equals(kind)) {
                checkAlertsWidget(widget, source, where);
                return;
            }
            if ("alert_summary".equals(kind)) {
                checkAlertSummaryWidget(widget, where);
                return;
            }
            Allowed allowed = allowedFor(widget, where);
            List<String> columns = switch (kind) {
                case "stats" -> statsColumns(source, where + " / source", allowed);
                case "search" -> searchColumns(source, where + " / source", allowed);
                case "device_status" -> DEVICE_STATUS_COLUMNS;
                case "device_outages" -> DEVICE_OUTAGE_COLUMNS;
                default -> throw new IllegalStateException(where + ": 모르는 원천 종류 '" + kind + "'");
            };
            checkRequires(widget.get("requires"), where);
            JsonNode viz = Content.requireNode(widget, "viz", where);
            // 그리는 법·드릴다운이 가리키는 칸은 화면이 계산한 뒤의 표다(S10: derive, row_count).
            List<String> drawn = drawnColumns(viz, source, kind, columns, where + " / viz");
            checkViz(viz, source, kind, drawn, where + " / viz");
            checkRefLines(viz, columns, where + " / viz");
            // S11(README §4.21~§4.28): 보조 질의와 화면 계산 칸. 원천 결과 칸은 위에서 본 그대로다.
            Map<String, Query> queries = queries(widget, source, kind, allowed, columns, where);
            checkComputed(widget, viz, queries, where);
            checkGroup(widget, where);
            JsonNode drill = widget.get("drilldown");
            if (drill != null && !drill.isNull()) {
                checkDrilldown(drill, source, kind, drawn, allowed, boards, where + " / drilldown");
                checkActions(drill, source, kind, viz, allowed, where + " / drilldown");
            }
        }

        /**
         * V35 알람 원천(README §4.35, CC1) 위젯 쪽. 알람 목록 API는 IR이 아니라 조건·범위·기능 전제를 받지 않고, 결과 칸은
         * alerting.yaml {@code Alert}의 홑값 속성이다. 그리는 법은 목록·숫자 타일·막대(받은 행 세기)뿐이고, 누르면 Alerts 화면으로만
         * 간다 — 알람은 로그가 아니라 알약·검색·로그 한 건으로 갈 값이 없다. 장비 유형 탭에 놓였을 때의 {@code rule_ids}는
         * 자리 검사({@link #checkAlertsPlacement})가 본다.
         */
        void checkAlertsWidget(JsonNode widget, JsonNode source, String where) {
            for (String field : List.of("scope", "requires", "basis")) {
                if (widget.has(field)) {
                    throw new IllegalStateException(where + ": 알람 원천에는 " + field + "를 두지 않는다 — 알람 목록 API는 IR이 아니다"
                            + "(README §4.35, V35)");
                }
            }
            for (JsonNode rule : source.path("rule_ids")) {
                if (!alertRules.containsKey(rule.asText())) {
                    throw new IllegalStateException(where + " / source.rule_ids: 기본 알람 룰 '" + rule.asText()
                            + "'이 alerts/에 없다. 있는 룰: " + alertRules.keySet() + "(V35)");
                }
            }
            checkGroup(widget, where);
            JsonNode viz = Content.requireNode(widget, "viz", where);
            String vWhere = where + " / viz";
            String kind = Content.requireText(viz, "kind", vWhere);
            if (!ALERT_VIZ.contains(kind)) {
                throw new IllegalStateException(vWhere + ": 알람 원천은 list·stat·bar로만 그린다(README §4.35, V10)");
            }
            for (String computed : List.of("derive", "baseline", "ref_lines", "tags", "score", "reduce", "spark")) {
                if (viz.has(computed)) {
                    throw new IllegalStateException(vWhere + ": 알람 원천에는 " + computed + "를 쓰지 않는다(README §4.35, V10)");
                }
            }
            switch (kind) {
                case "list" -> {
                    for (JsonNode col : viz.path("columns")) {
                        alertColumn(col.path("column").asText(), false, vWhere + " / columns");
                    }
                }
                case "stat" -> alertColumn(viz.path("value").path("column").asText(), true, vWhere + " / value");
                default -> {
                    alertColumn(viz.path("category").asText(), false, vWhere + " / category");
                    if (!ROW_COUNT.equals(viz.path("value").path("column").asText())) {
                        throw new IllegalStateException(vWhere + " / value: 알람 원천의 막대는 value.column = " + ROW_COUNT
                                + "(받은 행을 category 값마다 센다, README §4.35, V10)");
                    }
                    if (viz.has("series")) {
                        alertColumn(viz.path("series").asText(), false, vWhere + " / series");
                    }
                }
            }
            if ("stat".equals(kind) && !ROW_COUNT.equals(viz.path("value").path("column").asText())) {
                throw new IllegalStateException(vWhere + " / value: 알람 원천의 stat은 value.column = " + ROW_COUNT
                        + "(받은 행 수, README §4.35, V10)");
            }
            JsonNode rowFilter = viz.get("row_filter");
            if (rowFilter != null && !rowFilter.isNull()) {
                alertColumn(rowFilter.path("column").asText(), false, vWhere + " / row_filter");
            }
            JsonNode drill = widget.get("drilldown");
            if (drill == null || drill.isNull()) {
                return;
            }
            String dWhere = where + " / drilldown";
            if (!"alerts".equals(drill.path("target").path("screen").asText())) {
                throw new IllegalStateException(dWhere + ": 알람 원천의 대상은 screen alerts(Alerts 화면)뿐이다(README §4.35, V35)");
            }
            for (String field : List.of("pass", "filter", "routes", "time")) {
                if (drill.has(field) && !(drill.get(field).isArray() && drill.get(field).isEmpty())) {
                    throw new IllegalStateException(dWhere + ": 알람 원천의 드릴다운에는 " + field + "를 두지 않는다(README §4.35, V35)");
                }
            }
            for (JsonNode action : drill.path("actions")) {
                if (!"open".equals(action.path("kind").asText())) {
                    throw new IllegalStateException(dWhere + " / actions: 알람 원천은 open만 — 알람은 로그가 아니다(README §4.35, V35)");
                }
            }
            if (drill.has("default") && !"open".equals(drill.path("default").asText())) {
                throw new IllegalStateException(dWhere + " / default: 알람 원천은 open만(README §4.35, V35)");
            }
        }

        /**
         * 기간 알람 요약 원천(README §4.36, FX12). IR이 아니라 조건·범위·기능 전제를 받지 않는다. 숫자 타일만(V10) — 값 칸은
         * {@link #ALERT_SUMMARY_COLUMNS}(V5), 화면 계산 칸은 쓰지 않는다. 누르면 Alerts 화면으로만 간다(알람 원천과 같다).
         */
        void checkAlertSummaryWidget(JsonNode widget, String where) {
            for (String field : List.of("scope", "requires", "basis")) {
                if (widget.has(field)) {
                    throw new IllegalStateException(where + ": 기간 알람 요약 원천에는 " + field + "를 두지 않는다 — 그 API는 IR이 아니다"
                            + "(README §4.36)");
                }
            }
            checkGroup(widget, where);
            JsonNode viz = Content.requireNode(widget, "viz", where);
            String vWhere = where + " / viz";
            if (!"stat".equals(Content.requireText(viz, "kind", vWhere))) {
                throw new IllegalStateException(vWhere + ": 기간 알람 요약 원천은 stat으로만 그린다(README §4.36, V10)");
            }
            for (String computed : List.of("derive", "baseline", "ref_lines", "row_filter", "spark")) {
                if (viz.has(computed)) {
                    throw new IllegalStateException(vWhere + ": 기간 알람 요약 원천에는 " + computed + "를 쓰지 않는다(README §4.36, V10)");
                }
            }
            String column = viz.path("value").path("column").asText();
            if (!ALERT_SUMMARY_COLUMNS.contains(column)) {
                throw new IllegalStateException(vWhere + " / value: '" + column + "'은 기간 알람 요약의 결과 칸이 아니다. 있는 칸: "
                        + ALERT_SUMMARY_COLUMNS + "(README §4.36, V5)");
            }
            JsonNode drill = widget.get("drilldown");
            if (drill == null || drill.isNull()) {
                return;
            }
            String dWhere = where + " / drilldown";
            if (!"alerts".equals(drill.path("target").path("screen").asText())) {
                throw new IllegalStateException(dWhere + ": 기간 알람 요약의 대상은 screen alerts(Alerts 화면)뿐이다(README §4.36)");
            }
            for (String field : List.of("pass", "filter", "routes", "time")) {
                if (drill.has(field) && !(drill.get(field).isArray() && drill.get(field).isEmpty())) {
                    throw new IllegalStateException(dWhere + ": 기간 알람 요약의 드릴다운에는 " + field + "를 두지 않는다(README §4.36)");
                }
            }
            for (JsonNode action : drill.path("actions")) {
                if (!"open".equals(action.path("kind").asText())) {
                    throw new IllegalStateException(dWhere + " / actions: 기간 알람 요약은 open만(README §4.36)");
                }
            }
        }

        /** 알람 원천의 결과 칸(V5). {@code rowCount}면 {@value #ROW_COUNT}도 받는다. */
        private static void alertColumn(String column, boolean rowCount, String where) {
            if (ALERT_COLUMNS.contains(column) || rowCount && ROW_COUNT.equals(column)) {
                return;
            }
            throw new IllegalStateException(where + ": '" + column + "'은 알람 원천의 결과 칸이 아니다. 있는 칸: " + ALERT_COLUMNS
                    + "(README §4.35, V5)");
        }

        /**
         * V35 자리 쪽: 장비 유형 탭·보기에 놓인 알람 위젯. FC1부터 유형은 화면이 넣는 API {@code device_type_code}가 고른다(server가
         * 룰 {@code applies_to}로 — 사용자 룰 {@code user.*}도 든다, README §4.35). 그래서 {@code rule_ids}는 선택이다. 있으면 더 좁히는
         * 것이라 룰마다 {@code applies_to}가 자리 유형과 겹쳐야 한다 — 안 겹치거나 {@code "*"} 룰이면 늘 빈 결과다.
         *
         * @param types 자리의 장비 유형(보드·보기 {@code device_types})
         */
        void checkAlertsPlacement(JsonNode widget, List<String> types, String where) {
            String widgetId = widget.path("id").asText();
            JsonNode rules = widget.path("source").path("rule_ids");
            for (JsonNode rule : rules) {
                List<String> applies = alertRules.getOrDefault(rule.asText(), List.of());
                if (applies.contains(APPLIES_TO_ANY) || applies.stream().noneMatch(types::contains)) {
                    throw new IllegalStateException(where + ": 알람 위젯 '" + widgetId + "'의 룰 '" + rule.asText() + "'(applies_to "
                            + applies + ")이 이 탭의 장비 유형 " + types + "과 겹치지 않는다(README §4.35, V35)");
                }
            }
        }

        /**
         * V17 위젯 쪽(README §4.17): 한 장비 유형으로 범위를 좁힌 위젯은 갈래가 {@code device_type}이다 — 통합·공통 틀이라고
         * 적으면 통합 보기에 놓여 그 유형만 센 값이 "전체"처럼 보인다. 자리 쪽(보기와 갈래)은 화면 검사가 본다.
         */
        void checkGroup(JsonNode widget, String where) {
            String explicit = widget.path("group").asText("");
            if (!explicit.isEmpty() && !Set.of("integrated", "device_type", "any").contains(explicit)) {
                throw new IllegalStateException(where + " / group: 모르는 갈래 '" + explicit + "'(V17)");
            }
            if (!widget.path("scope").path("device_type").asText("").isEmpty() && !"device_type".equals(groupOf(widget))) {
                throw new IllegalStateException(where + " / group: scope.device_type이 있으면 group은 device_type이다(V17)");
            }
        }

        /**
         * 필드 칸(README §4.18): 알약·검색 조건이 될 결과 칸. 집계 차원(time_series면 {@code group_by}, {@code derive}가 있으면
         * {@code per} 중 차원) 또는 검색 {@code fields}. 숫자 타일은 값 칸뿐이라 없다. 시각·목록 필드는 뺀다 — 시각
         * {@code eq}는 뜻이 없고({@code time_zoom}이 맡는다) 목록 칸의 누른 값은 리터럴 하나가 아니다(H16 server와 같은 규칙).
         */
        List<String> fieldColumns(JsonNode source, String sourceKind, JsonNode viz, Allowed allowed) {
            if ("stat".equals(viz.path("kind").asText())) {
                return List.of();
            }
            List<String> dims = new ArrayList<>();
            JsonNode agg = source.path("aggregation");
            switch (sourceKind) {
                case "stats" -> {
                    switch (agg.path("kind").asText()) {
                        case "top_n" -> dims.add(agg.path("field").asText());
                        case "group_by" -> agg.path("fields").forEach(f -> dims.add(f.asText()));
                        case "time_series" -> agg.path("group_by").forEach(f -> dims.add(f.asText()));
                        default -> { }
                    }
                    JsonNode derive = viz.get("derive");
                    if (derive != null && !derive.isNull()) {
                        List<String> per = new ArrayList<>();
                        derive.path("per").forEach(p -> per.add(p.asText()));
                        dims.retainAll(per);
                    }
                }
                case "search" -> {
                    JsonNode fields = source.get("fields");
                    if (fields == null) {
                        dims.addAll(allowed.fields().keySet());
                    } else {
                        fields.forEach(f -> dims.add(f.asText()));
                    }
                }
                default -> { }
            }
            dims.removeIf(name -> {
                List<String> types = allowed.fields().getOrDefault(name, List.of());
                return types.isEmpty() || types.contains("timestamp") || types.stream().anyMatch(t -> t.endsWith("[]"));
            });
            return dims;
        }

        /**
         * V18 누르기 동작(README §4.18). {@code actions}가 없으면 묵시 동작(§4.18 하위 호환)을 계산해 {@code default}만 본다.
         * 동작이 쓸 수 없는 칸·원천을 가리키면 화면은 그 동작을 그릴 수 없거나(없는 칸) 뜻 없는 알약을 만든다.
         */
        void checkActions(JsonNode drill, JsonNode source, String sourceKind, JsonNode viz, Allowed allowed, String where) {
            String vizKind = viz.path("kind").asText();
            boolean stat = "stat".equals(vizKind);
            boolean timeSeries = "stats".equals(sourceKind)
                    && "time_series".equals(source.path("aggregation").path("kind").asText());
            boolean recordSearch = "search".equals(sourceKind) && allowed.records();
            boolean searchTarget = "search".equals(drill.path("target").path("screen").asText());
            boolean hasRoutes = drill.has("routes") && !drill.get("routes").isNull();
            List<String> fieldColumns = fieldColumns(source, sourceKind, viz, allowed);
            Set<String> kinds = new LinkedHashSet<>();
            JsonNode actions = drill.get("actions");
            if (actions == null || actions.isNull()) {
                if (!fieldColumns.isEmpty() || stat && tileConditions(drill.get("filter"))) {
                    kinds.add("filter");
                }
                if (!fieldColumns.isEmpty()) {
                    kinds.add("exclude");
                }
                if (fieldColumns.stream().anyMatch(entityOfField::containsKey)) {
                    kinds.add("peek");
                }
                if (timeSeries) {
                    kinds.add("time_zoom");
                }
                if (recordSearch) {
                    kinds.add("expand");
                }
                kinds.add(searchTarget ? "search" : "open");
            } else {
                int i = 0;
                for (JsonNode action : actions) {
                    String aWhere = where + " / actions[" + i++ + "]";
                    String kind = Content.requireText(action, "kind", aWhere);
                    if (!ACTION_KINDS.contains(kind)) {
                        throw new IllegalStateException(aWhere + ": 모르는 동작 '" + kind + "'(V18)");
                    }
                    if (!kinds.add(kind)) {
                        throw new IllegalStateException(aWhere + ": 동작 '" + kind + "'이 두 번 나온다 — 종류마다 하나(V18)");
                    }
                    switch (kind) {
                        case "filter", "exclude" -> checkFilterAction(action, stat, fieldColumns, allowed, aWhere);
                        case "peek" -> checkPeekAction(action, fieldColumns, aWhere);
                        case "open" -> {
                            if (searchTarget && !hasRoutes) {
                                throw new IllegalStateException(aWhere + ": open은 target이 search가 아니거나 routes가 있을 때만 — "
                                        + "검색으로 가는 이동은 search 동작이다(V18)");
                            }
                        }
                        case "time_zoom" -> {
                            if (!timeSeries) {
                                throw new IllegalStateException(aWhere + ": time_zoom은 time_series 원천에만(V18)");
                            }
                        }
                        case "expand" -> {
                            if (!recordSearch) {
                                throw new IllegalStateException(aWhere + ": expand는 레코드 검색 원천에만(V18)");
                            }
                        }
                        default -> { }
                    }
                }
            }
            String def = drill.path("default").asText("");
            if (!def.isEmpty() && !kinds.contains(def)) {
                throw new IllegalStateException(where + " / default: '" + def + "'이 동작 " + kinds + "에 없다"
                        + (actions == null ? "(actions가 없어 묵시 동작으로 계산)" : "") + "(V18)");
            }
            checkEntityDefault(fieldColumns, kinds, def, where);
        }

        /**
         * V18 개체 칸 기본(README §4.18, G7·SS-D22): 개체 값(IP·공격명·장비·존)은 옆 패널, 범주 값(장비 유형·심각도·국가)은 거르기.
         * 필드 칸에 개체 사전의 필드가 있으면 {@code peek}이 동작에 있고 값 누르기 기본이 거르기가 아니어야 한다 — {@code default}가 없으면
         * §4.18 표로 {@code filter}가 되므로 적어야 한다. 범주 칸을 누르면 화면이 {@code filter}로 거른다(같은 절). 새 위젯이 이 규칙을
         * 어기면 콘텐츠 검사에서 실패시켜, 화면마다 누르기 뜻이 갈리는 일을 막는다.
         */
        void checkEntityDefault(List<String> fieldColumns, Set<String> kinds, String def, String where) {
            List<String> entityColumns = fieldColumns.stream().filter(entityOfField::containsKey).toList();
            if (entityColumns.isEmpty()) {
                return;
            }
            if (!kinds.contains("peek")) {
                throw new IllegalStateException(where + ": 개체 칸 " + entityColumns + "이 있는데 peek 동작이 없다 — "
                        + "개체 값은 옆 패널로 연다(V18, G7)");
            }
            String effective = def.isEmpty() && kinds.contains("filter") ? "filter" : def;
            if ("filter".equals(effective) || "exclude".equals(effective)) {
                throw new IllegalStateException(where + " / default: 개체 칸 " + entityColumns + "이 있으면 기본은 '" + effective
                        + "'이 아니라 peek이다 — 범주 칸은 화면이 거른다(V18, G7)");
            }
        }

        /** 숫자 타일의 묵시 filter(README §4.18): 옛 {@code drilldown.filter}가 상수 참조·{@code eq}·{@code in}뿐일 때. */
        static boolean tileConditions(JsonNode filter) {
            if (filter == null || filter.isNull() || filter.isEmpty()) {
                return false;
            }
            for (JsonNode item : filter) {
                String op = item.path("op").asText();
                if (!item.has("const_ref") && !"eq".equals(op) && !"in".equals(op)) {
                    return false;
                }
            }
            return true;
        }

        void checkFilterAction(JsonNode action, boolean stat, List<String> fieldColumns, Allowed allowed, String where) {
            JsonNode conditions = action.get("conditions");
            if (conditions != null && !conditions.isNull()) {
                if (!stat) {
                    throw new IllegalStateException(where + " / conditions: 타일 조건은 stat에만 — 다른 그림은 누른 칸이 알약이 된다(V18)");
                }
                if (!tileConditions(conditions)) {
                    throw new IllegalStateException(where + " / conditions: 상수 참조와 eq·in 노드만 알약이 된다(V18)");
                }
                checkContentFilter(conditions, where + " / conditions", allowed);
            } else if (stat) {
                throw new IllegalStateException(where + ": stat 타일의 " + action.path("kind").asText()
                        + "은 conditions가 있어야 한다 — 타일에는 누를 칸이 없다(V18)");
            }
            JsonNode columns = action.get("columns");
            if (columns != null && !columns.isNull()) {
                for (JsonNode c : columns) {
                    if (!fieldColumns.contains(c.asText())) {
                        throw new IllegalStateException(where + " / columns: '" + c.asText()
                                + "'은 필드 칸이 아니다. 필드 칸: " + fieldColumns + "(V18)");
                    }
                }
            } else if (!stat && fieldColumns.isEmpty()) {
                throw new IllegalStateException(where + ": 필드 칸이 없는 위젯이라 거를 값이 없다(V18)");
            }
        }

        /** V18 {@code peek}: 칸이 필드 칸이고, 열 개체 종류를 정할 수 있다(사전의 종류 또는 칸 필드의 종류). */
        void checkPeekAction(JsonNode action, List<String> fieldColumns, String where) {
            String column = Content.textOrEmpty(action, "column");
            String entity = Content.textOrEmpty(action, "entity");
            if (!column.isEmpty() && !fieldColumns.contains(column)) {
                throw new IllegalStateException(where + " / column: '" + column + "'은 필드 칸이 아니다. 필드 칸: "
                        + fieldColumns + "(V18)");
            }
            if (!entity.isEmpty()) {
                if (!entities.containsKey(entity)) {
                    throw new IllegalStateException(where + " / entity: 개체 사전에 없는 종류 '" + entity + "'(V18)");
                }
                String ofColumn = entityOfField.get(column);
                if (ofColumn != null && !ofColumn.equals(entity)) {
                    throw new IllegalStateException(where + ": 칸 '" + column + "'은 종류 '" + ofColumn + "'인데 entity가 '"
                            + entity + "'다(V18)");
                }
                return;
            }
            boolean resolvable = column.isEmpty()
                    ? fieldColumns.stream().anyMatch(entityOfField::containsKey)
                    : entityOfField.containsKey(column);
            if (!resolvable) {
                throw new IllegalStateException(where + ": 열 개체를 정할 수 없다 — "
                        + (column.isEmpty() ? "필드 칸 중 개체 사전에 있는 것이 없다" : "칸 '" + column + "'의 필드가 개체 사전에 없다")
                        + "(V18)");
            }
        }

        /**
         * V3: 위젯이 쓸 수 있는 필드. 원천({@code source.from}, 없으면 {@code records})에 따라 둘 중 하나다.
         * {@code attacks} 같은 원천은 spec/ir/sources.json의 닫힌 목록이고, 공격 행에는 카테고리·모듈 칸이 없으므로
         * {@code scope.category}·{@code module}을 거절한다(spec/content/README.md §4.11) — 적어 두면 server가 행에 없는
         * 칸으로 조건을 만들어 엔진이 거절한다.
         */
        Allowed allowedFor(JsonNode widget, String where) {
            return allowedFor(widget.path("source"), widget.get("scope"), where);
        }

        /** 질의 하나({@code source} 또는 보조 질의)의 범위. {@code scope}는 그 질의의 것(보조 질의에 없으면 위젯 것). */
        Allowed allowedFor(JsonNode query, JsonNode scope, String where) {
            String from = query.path("from").asText(IrSources.RECORDS);
            if (IrSources.RECORDS.equals(from)) {
                return allowedFields(scope, where);
            }
            IrSources.Source s = sources.require(from, where + " / source / from");
            for (String key : List.of("category", "module")) {
                if (scope != null && !Content.textOrEmpty(scope, key).isEmpty()) {
                    throw new IllegalStateException(where + " / scope: 원천 '" + from + "'에는 " + key
                            + "를 두지 않는다 — 행에 카테고리·모듈 칸이 없다(README §4.11, V3)");
                }
            }
            String deviceType = scope == null ? "" : Content.textOrEmpty(scope, "device_type");
            if (!deviceType.isEmpty() && registry.deviceTypes().byName(deviceType).isEmpty()) {
                throw new IllegalStateException(where + " / scope: dictionaries/device-type.json에 없는 장비 유형 '"
                        + deviceType + "'(V2)");
            }
            Map<String, List<String>> fields = new LinkedHashMap<>();
            s.fields().keySet().forEach(name -> fields.put(name, s.types(name)));
            return new Allowed(from, fields, s.aggregationKinds());
        }

        /**
         * V2·V3: 레코드 위젯 범위에서 쓸 수 있는 필드. 공통 필드 + {@code category}의 카테고리 필드 + {@code module}에 남은
         * 장비 칸. 장비 칸을 장비 유형만으로 열지 않는 이유: 같은 이름의 칸이 모듈마다 뜻이 다를 수 있다
         * (security-content.md §4.6 규칙 3).
         */
        Allowed allowedFields(JsonNode scope, String where) {
            Map<String, List<String>> names = new LinkedHashMap<>();
            index.entries().values().stream()
                    .filter(e -> e.kind() == FieldIndex.Kind.COMMON)
                    .forEach(e -> names.put(e.name(), e.types()));
            if (scope == null || scope.isNull()) {
                return new Allowed(IrSources.RECORDS, names, null);
            }
            String category = Content.textOrEmpty(scope, "category");
            String deviceType = Content.textOrEmpty(scope, "device_type");
            String module = Content.textOrEmpty(scope, "module");
            if (!category.isEmpty() && !categories.contains(category)) {
                throw new IllegalStateException(where + " / scope: model/categories.json에 없는 카테고리 '" + category + "'(V2)");
            }
            if (!deviceType.isEmpty() && registry.deviceTypes().byName(deviceType).isEmpty()) {
                throw new IllegalStateException(where + " / scope: dictionaries/device-type.json에 없는 장비 유형 '"
                        + deviceType + "'(V2)");
            }
            if (!module.isEmpty()) {
                if (!registry.moduleIds().moduleIds().containsKey(module)) {
                    throw new IllegalStateException(where + " / scope: dictionaries/module-id.json에 없는 모듈 '" + module + "'(V2)");
                }
                String moduleCategory = registry.model().moduleCategories().get(module);
                if (!category.isEmpty() && moduleCategory != null && !moduleCategory.equals(category)) {
                    throw new IllegalStateException(where + " / scope: 모듈 '" + module + "'의 카테고리는 '" + moduleCategory
                            + "'인데 category가 '" + category + "'다(V2)");
                }
                if (category.isEmpty() && moduleCategory != null) {
                    category = moduleCategory;
                }
            }
            String finalCategory = category;
            index.entries().values().stream()
                    .filter(e -> e.kind() == FieldIndex.Kind.CATEGORY && e.categories().contains(finalCategory)
                            || e.kind() == FieldIndex.Kind.DEVICE && !module.isEmpty() && e.modules().contains(module))
                    .forEach(e -> names.put(e.name(), e.types()));
            return new Allowed(IrSources.RECORDS, names, null);
        }

        /** V3: 필드 이름 하나. 주입 필드·별칭·범위 밖 이름을 거절한다. 필드 타입 목록을 돌려준다. */
        List<String> field(String name, String where, Allowed allowed) {
            if (INJECTED_FIELDS.contains(name)) {
                throw new IllegalStateException(where + ": '" + name + "'은 실행 계층이 주입한다. 콘텐츠에 쓰지 않는다(SC-N6, V3)");
            }
            if (!allowed.contains(name) && !allowed.records()) {
                throw new IllegalStateException(where + ": '" + name + "'은 원천 '" + allowed.source() + "'의 필드가 아니다. 있는 필드: "
                        + allowed.fields().keySet() + " (spec/ir/sources.json, V3)");
            }
            if (!allowed.contains(name)) {
                String why = index.entry(name).map(e -> switch (e.kind()) {
                    case ALIAS -> "별칭이다 — 원 필드 '" + e.aliasOf() + "'를 쓴다";
                    case CATEGORY -> "카테고리 " + e.categories() + "의 필드다 — scope.category를 적는다";
                    case DEVICE -> "장비 칸이고 모듈 " + e.modules() + "에만 있다 — scope.module을 적는다";
                    case COMMON -> "공통 필드다";
                }).orElse("field-index.json에 없는 이름이다");
                throw new IllegalStateException(where + ": '" + name + "'은 이 범위에서 쓸 수 없다. " + why + "(V3)");
            }
            return allowed.fields().get(name);
        }

        /** 조건 목록(ContentFilter). 상수 참조는 상수의 노드를 이 범위로 검사한다(V4). */
        void checkContentFilter(JsonNode list, String where, Allowed allowed) {
            if (list == null || list.isNull()) {
                return;
            }
            int i = 0;
            for (JsonNode item : list) {
                String itemWhere = where + "[" + i++ + "]";
                if (item.has("const_ref")) {
                    checkFilterNode(constant(item.get("const_ref").asText(), itemWhere), itemWhere + " (상수)", allowed);
                } else {
                    checkFilterNode(item, itemWhere, allowed);
                }
            }
        }

        JsonNode constant(String name, String where) {
            JsonNode all = constants == null ? null : constants.get("constants");
            JsonNode c = all == null ? null : all.get(name);
            if (c == null) {
                throw new IllegalStateException(where + ": constants.json에 없는 상수 '" + name + "'(V4)");
            }
            return c.get("filter");
        }

        /** IR 필터 노드를 따라가며 필드 이름과 리터럴 타입을 본다(IR README §4.3·§4.6을 생성 단계에서 먼저). */
        void checkFilterNode(JsonNode node, String where, Allowed allowed) {
            if (node.has("nodes")) {
                int i = 0;
                for (JsonNode child : node.get("nodes")) {
                    checkFilterNode(child, where + " / nodes[" + i++ + "]", allowed);
                }
                return;
            }
            if (node.has("node")) {
                checkFilterNode(node.get("node"), where + " / node", allowed);
                return;
            }
            String name = Content.requireText(node, "field", where);
            List<String> types = field(name, where, allowed);
            List<JsonNode> literals = new ArrayList<>();
            for (String key : List.of("value", "from", "to")) {
                if (node.has(key) && node.get(key).isObject()) {
                    literals.add(node.get(key));
                }
            }
            if (node.has("values")) {
                node.get("values").forEach(literals::add);
            }
            for (JsonNode literal : literals) {
                String type = Content.textOrEmpty(literal, "type");
                if (!compatible(type, types)) {
                    throw new IllegalStateException(where + ": '" + name + "'(타입 " + types + ")에 " + type
                            + " 리터럴을 쓸 수 없다(IR README §4.3)");
                }
            }
        }

        /** IR 리터럴 타입이 필드 타입과 맞는가. int32는 int64로, 목록은 원소 타입으로 본다(spec/ir/common.schema.json). */
        static boolean compatible(String literalType, List<String> fieldTypes) {
            for (String t : fieldTypes) {
                String scalar = t.endsWith("[]") ? t.substring(0, t.length() - 2) : t;
                if (scalar.equals(literalType) || "int64".equals(literalType) && "int32".equals(scalar)
                        // cidr는 ip 필드의 우변 전용 리터럴이다(spec/ir/README.md §3.8, S28)
                        || "cidr".equals(literalType) && "ip".equals(scalar)) {
                    return true;
                }
            }
            return fieldTypes.isEmpty();
        }

        /** V5·V6: 통계 원천의 결과 칸(spec/ir/README.md §5). */
        List<String> statsColumns(JsonNode source, String where, Allowed allowed) {
            checkContentFilter(source.get("filter"), where + " / filter", allowed);
            JsonNode agg = Content.requireNode(source, "aggregation", where);
            String aggWhere = where + " / aggregation";
            String kind = Content.requireText(agg, "kind", aggWhere);
            if (allowed.aggregationKinds() != null && !allowed.aggregationKinds().contains(kind)) {
                // 공격 행의 time_series는 버킷 축이 정해지지 않았다(spec/ir/README.md 4.13). 시간 축 부품도 함께 막힌다.
                throw new IllegalStateException(aggWhere + ": 원천 '" + allowed.source() + "'은 집계 '" + kind
                        + "'를 쓸 수 없다. 쓸 수 있는 집계: " + allowed.aggregationKinds() + "(README §4.11, V10)");
            }
            List<String> columns = new ArrayList<>();
            switch (kind) {
                case "count" -> columns.add("count");
                case "distinct_count" -> {
                    String f = Content.requireText(agg, "field", aggWhere);
                    field(f, aggWhere + " / field", allowed);
                    columns.add("distinct_" + f);
                }
                case "top_n" -> {
                    String f = Content.requireText(agg, "field", aggWhere);
                    field(f, aggWhere + " / field", allowed);
                    columns.add(f);
                    JsonNode metric = agg.get("metric");
                    columns.add(metric == null ? "count" : metricColumn(metric, aggWhere + " / metric", allowed));
                }
                case "time_series" -> {
                    columns.add("bucket_start");
                    fieldList(agg.get("group_by"), aggWhere + " / group_by", allowed, columns);
                    metricList(agg.get("metrics"), aggWhere + " / metrics", allowed, columns);
                }
                case "group_by" -> {
                    fieldList(agg.get("fields"), aggWhere + " / fields", allowed, columns);
                    metricList(agg.get("metrics"), aggWhere + " / metrics", allowed, columns);
                    JsonNode sort = agg.get("sort");
                    if (sort != null) {
                        for (JsonNode key : sort) {
                            if (!columns.contains(key.path("key").asText())) {
                                throw new IllegalStateException(aggWhere + " / sort: '" + key.path("key").asText()
                                        + "'은 차원·지표 칸이 아니다(IR README §4.9)");
                            }
                        }
                    }
                }
                default -> throw new IllegalStateException(aggWhere + ": 모르는 집계 종류 '" + kind + "'");
            }
            Set<String> seen = new LinkedHashSet<>();
            for (String c : columns) {
                if (!seen.add(c)) {
                    throw new IllegalStateException(aggWhere + ": 결과 칸 '" + c + "'이 두 번 나온다 — alias를 바꾼다(V6)");
                }
            }
            if (source.path("auto_interval").asBoolean(false) && !"time_series".equals(kind)) {
                throw new IllegalStateException(where + ": auto_interval은 time_series에만 쓴다(V10)");
            }
            return columns;
        }

        void fieldList(JsonNode list, String where, Allowed allowed, List<String> columns) {
            if (list == null) {
                return;
            }
            int i = 0;
            for (JsonNode f : list) {
                field(f.asText(), where + "[" + i++ + "]", allowed);
                columns.add(f.asText());
            }
        }

        void metricList(JsonNode list, String where, Allowed allowed, List<String> columns) {
            if (list == null || !list.isArray()) {
                throw new IllegalStateException(where + ": 지표 목록이 없다");
            }
            int i = 0;
            for (JsonNode m : list) {
                columns.add(metricColumn(m, where + "[" + i++ + "]", allowed));
            }
        }

        /** V6: 지표 칸 이름. v0 밖의 지표는 기본 이름이 이 형식에 정해져 있지 않아 alias를 요구한다. */
        String metricColumn(JsonNode metric, String where, Allowed allowed) {
            String op = Content.requireText(metric, "op", where);
            String f = Content.textOrEmpty(metric, "field");
            if (!f.isEmpty()) {
                field(f, where + " / field", allowed);
            }
            String alias = Content.textOrEmpty(metric, "alias");
            if (!alias.isEmpty()) {
                return alias;
            }
            if (!V0_METRIC_OPS.contains(op)) {
                throw new IllegalStateException(where + ": 지표 '" + op + "'에는 alias를 적는다(V6)");
            }
            return switch (op) {
                case "count" -> "count";
                case "sum" -> "sum_" + f;
                default -> "distinct_" + f;
            };
        }

        /** V5: 검색 원천의 결과 칸 = {@code fields}(없으면 범위의 모든 이름). */
        List<String> searchColumns(JsonNode source, String where, Allowed allowed) {
            checkContentFilter(source.get("filter"), where + " / filter", allowed);
            JsonNode sort = source.get("sort");
            if (sort != null) {
                int i = 0;
                for (JsonNode key : sort) {
                    field(Content.requireText(key, "field", where), where + " / sort[" + i++ + "]", allowed);
                }
            }
            List<String> columns = new ArrayList<>();
            JsonNode fields = source.get("fields");
            if (fields == null) {
                columns.addAll(allowed.fields().keySet());
            } else {
                fieldList(fields, where + " / fields", allowed, columns);
            }
            return columns;
        }

        /** V9: 알려진 기능 이름만. */
        void checkRequires(JsonNode requires, String where) {
            if (requires == null) {
                return;
            }
            for (JsonNode r : requires) {
                String cap = r.asText();
                boolean store = cap.startsWith(STORE_CATEGORY_PREFIX)
                        && categories.contains(cap.substring(STORE_CATEGORY_PREFIX.length()));
                if (!store && !KNOWN_CAPABILITIES.contains(cap)) {
                    throw new IllegalStateException(where + " / requires: 모르는 기능 '" + cap + "' — 쓸 수 있는 값: "
                            + new java.util.TreeSet<>(KNOWN_CAPABILITIES) + ", " + STORE_CATEGORY_PREFIX + "<카테고리>(V9)");
                }
            }
        }

        /**
         * 그리는 법이 보는 표의 칸(spec/content/README.md §4.12·§4.13, S10).
         *
         * <p>장비 상태 원천의 숫자 타일은 받은 행 수({@value #ROW_COUNT})를 그린다. {@code derive}가 있으면 화면이 행을
         * {@code per}로 묶어 계산한 표({@code per} + 계산한 칸)를 그린다 — 그래서 V5는 원천 결과가 아니라 이 표로 본다(V13).
         */
        List<String> drawnColumns(JsonNode viz, JsonNode source, String sourceKind, List<String> columns, String where) {
            List<String> drawn = drawnBeforeTags(viz, source, sourceKind, columns, where);
            JsonNode tags = viz.get("tags");
            if (tags == null || tags.isNull()) {
                return drawn;
            }
            // S12 행 꼬리표(README §4.32): 화면이 규칙으로 꼬리표 칸을 더한다. 규칙 조건은 꼬리표 전의 표를 본다.
            // V32: 이름이 표의 칸과 겹치면 어느 값을 그릴지 모른다. 같은 꼬리표 값이 규칙마다 다른 글자·색이면 같은 행 종류가
            // 두 모양으로 보인다(같은 값을 여러 규칙에 두는 것은 "또는"을 쓰는 방법이다).
            String tWhere = where + " / tags";
            String name = Content.requireText(tags, "name", tWhere);
            if (drawn.contains(name)) {
                throw new IllegalStateException(tWhere + " / name: '" + name + "'이 표의 칸과 겹친다(V32)");
            }
            Map<String, String> looks = new HashMap<>();
            int i = 0;
            for (JsonNode rule : tags.path("rules")) {
                String rWhere = tWhere + " / rules[" + i++ + "]";
                rowConditions(rule.get("when"), drawn, rWhere + " / when", "V32");
                String value = Content.requireText(rule, "value", rWhere);
                String look = rule.path("label").asText() + " / " + rule.path("tone").asText("neutral");
                String other = looks.putIfAbsent(value, look);
                if (other != null && !other.equals(look)) {
                    throw new IllegalStateException(rWhere + ": 꼬리표 값 '" + value + "'의 label·tone이 앞 규칙(" + other
                            + ")과 다르다(V32)");
                }
            }
            List<String> out = new ArrayList<>(drawn);
            out.add(name);
            return out;
        }

        /** 꼬리표를 더하기 전의 표(S10 derive·row_count, S11 점수). */
        List<String> drawnBeforeTags(JsonNode viz, JsonNode source, String sourceKind, List<String> columns, String where) {
            String kind = viz.path("kind").asText();
            if ("device_status".equals(sourceKind) && "stat".equals(kind)) {
                if (!ROW_COUNT.equals(viz.path("value").path("column").asText())) {
                    throw new IllegalStateException(where + ": 장비 상태 원천의 stat은 value.column = " + ROW_COUNT
                            + "(받은 행 수)다(README §4.13, V10)");
                }
                List<String> out = new ArrayList<>(columns);
                out.add(ROW_COUNT);
                return out;
            }
            if (viz.has("row_filter") && "stat".equals(kind)) {
                throw new IllegalStateException(where + ": stat의 row_filter는 장비 상태 원천에만 쓴다(README §4.13, V10)");
            }
            JsonNode score = viz.get("score");
            if (score != null && !score.isNull()) {
                // S11 위험 점수(README §4.23): 화면이 키마다 이은 칸 + 점수 + 이유 칸을 표에 더한다.
                List<String> out = new ArrayList<>(columns);
                score.path("columns").forEach(c -> out.add(c.path("name").asText()));
                out.add(score.path("name").asText());
                out.add(score.path("reasons").asText());
                return out;
            }
            JsonNode derive = viz.get("derive");
            if (derive == null || derive.isNull()) {
                return columns;
            }
            String dWhere = where + " / derive";
            String aggKind = source.path("aggregation").path("kind").asText();
            if (!"stats".equals(sourceKind) || "top_n".equals(aggKind)) {
                // top_n은 상위 N개만 돌려주므로 분모(전체)가 틀린다.
                throw new IllegalStateException(dWhere + ": derive는 top_n이 아닌 stats 원천에만 쓴다(V13)");
            }
            boolean timeSeries = "time_series".equals(aggKind);
            List<String> per = new ArrayList<>();
            if (derive.has("per")) {
                derive.get("per").forEach(c -> per.add(c.asText()));
            } else if (timeSeries) {
                per.add("bucket_start");
            }
            for (String c : per) {
                column(c, columns, dWhere + " / per");
            }
            if (timeSeries && !per.contains("bucket_start")) {
                throw new IllegalStateException(dWhere + " / per: 시계열 원천이면 bucket_start를 넣는다(V13)");
            }
            List<String> out = new ArrayList<>(per);
            int i = 0;
            for (JsonNode d : derive.path("columns")) {
                String cWhere = dWhere + " / columns[" + i++ + "]";
                String name = Content.requireText(d, "name", cWhere);
                if (columns.contains(name) || out.contains(name)) {
                    throw new IllegalStateException(cWhere + ": 계산한 칸 '" + name + "'이 원천 결과 칸·per·다른 계산한 칸과 겹친다(V13)");
                }
                for (String term : List.of("numerator", "denominator")) {
                    checkDeriveTerm(d.path(term), columns, per, cWhere + " / " + term);
                }
                out.add(name);
            }
            for (JsonNode m : viz.path("measures")) {
                if (m.has("rate") && !per.contains(m.path("column").asText())) {
                    throw new IllegalStateException(where + ": 계산한 칸에는 rate를 쓰지 않는다(비율은 초당 값이 아니다, V13)");
                }
            }
            if (viz.path("value").has("rate")) {
                throw new IllegalStateException(where + ": 계산한 칸에는 rate를 쓰지 않는다(V13)");
            }
            return out;
        }

        /** V13: 합할 칸과 행 조건. 상수 조건은 결과 칸 하나의 {@code eq}·{@code in}이어야 server가 {@code {column, in}}으로 풀 수 있다. */
        void checkDeriveTerm(JsonNode term, List<String> columns, List<String> per, String where) {
            column(Content.requireText(term, "column", where), columns, where + " / column");
            JsonNode cond = term.get("where");
            if (cond == null || cond.isNull()) {
                return;
            }
            String condColumn;
            if (cond.has("const_ref")) {
                JsonNode node = constant(cond.get("const_ref").asText(), where + " / where");
                String op = node.path("op").asText();
                if (!"eq".equals(op) && !"in".equals(op)) {
                    throw new IllegalStateException(where + " / where: 상수 '" + cond.get("const_ref").asText()
                            + "'은 eq·in 노드 하나가 아니다 — 행 조건으로 풀 수 없다(V13)");
                }
                List<JsonNode> literals = new ArrayList<>();
                if (node.has("value")) {
                    literals.add(node.get("value"));
                }
                node.path("values").forEach(literals::add);
                for (JsonNode l : literals) {
                    String type = l.path("type").asText();
                    if (!Set.of("string", "int64", "double", "ip", "country").contains(type)) {
                        throw new IllegalStateException(where + " / where: 상수의 리터럴 타입 " + type
                                + "은 행 조건 값(문자열·수)이 될 수 없다(V13)");
                    }
                }
                condColumn = node.path("field").asText();
            } else {
                condColumn = Content.requireText(cond, "column", where + " / where");
            }
            column(condColumn, columns, where + " / where");
            if (per.contains(condColumn)) {
                throw new IllegalStateException(where + " / where: '" + condColumn + "'은 per에 있어 묶음마다 값이 하나다 — 비율이 늘 0 또는 1이 된다(V13)");
            }
        }

        /** V5·V10: 그리는 법이 가리키는 칸이 있고, 시간 축 부품은 시계열 원천과만 쓴다. */
        void checkViz(JsonNode viz, JsonNode source, String sourceKind, List<String> columns, String where) {
            String kind = Content.requireText(viz, "kind", where);
            boolean timeSeries = "stats".equals(sourceKind)
                    && "time_series".equals(source.path("aggregation").path("kind").asText());
            // S11: 시계열 원천의 숫자 타일은 reduce로 버킷을 모은다(README §4.22).
            boolean reducedTile = "stat".equals(kind) && viz.has("reduce");
            if (TIME_VIZ.contains(kind) != timeSeries && !"list".equals(kind) && !(reducedTile && timeSeries)) {
                throw new IllegalStateException(where + ": '" + kind + "'은 "
                        + (timeSeries ? "시계열 원천에 쓸 수 없다" : "time_series 원천에만 쓴다") + "(V10)");
            }
            boolean statusTile = "device_status".equals(sourceKind) && "stat".equals(kind);
            if (!"stats".equals(sourceKind) && !"list".equals(kind) && !statusTile) {
                throw new IllegalStateException(where + ": " + sourceKind + " 원천은 list로만 그린다"
                        + ("device_status".equals(sourceKind) ? "(숫자 타일은 stat + row_count)" : "") + "(V10)");
            }
            // S11: 순위 표의 순위 변화(rank_change, README §4.26)도 비교 질의를 쓴다.
            boolean rankChange = "top_table".equals(kind) && viz.path("rank_change").asBoolean(false);
            if ("previous_period".equals(source.path("compare").asText()) && !"stat".equals(kind) && !rankChange) {
                throw new IllegalStateException(where + ": compare는 stat에만 쓴다(V10)");
            }
            for (String path : List.of("value/column", "series", "row", "bar", "start", "end", "label", "x", "y", "lane",
                    "category", "split/column", "open_when/column", "row_filter/column")) {
                JsonNode c = viz.at("/" + path);
                if (c.isTextual()) {
                    column(c.asText(), columns, where + " / " + path);
                }
            }
            for (String list : List.of("measures", "columns")) {
                int i = 0;
                for (JsonNode item : viz.path(list)) {
                    column(item.path("column").asText(), columns, where + " / " + list + "[" + i++ + "]");
                }
            }
        }

        /**
         * V14: 기준선(README §4.14). {@code column}은 같은 질의의 <b>원천</b> 결과 칸이다 — 장비가 보낸 임계값을 그대로
         * 그리므로 계산한 표({@code derive})가 아니라 질의 결과를 본다. {@code measure}는 그리는 값 하나를 가리키고,
         * {@code side}는 위·아래가 있는 {@code mirror_area}에만 뜻이 있다.
         */
        void checkRefLines(JsonNode viz, List<String> sourceColumns, String where) {
            JsonNode refLines = viz.get("ref_lines");
            if (refLines == null || refLines.isNull()) {
                return;
            }
            String kind = viz.path("kind").asText();
            Set<String> measures = new LinkedHashSet<>();
            viz.path("measures").forEach(m -> measures.add(m.path("column").asText()));
            int i = 0;
            for (JsonNode ref : refLines) {
                String rWhere = where + " / ref_lines[" + i++ + "]";
                if (ref.has("column")) {
                    String c = ref.get("column").asText();
                    if (!sourceColumns.contains(c)) {
                        throw new IllegalStateException(rWhere + " / column: 기준선 칸 '" + c + "'이 원천 결과에 없다. 있는 칸: "
                                + sourceColumns + "(V14)");
                    }
                }
                if (ref.has("measure") && !measures.contains(ref.get("measure").asText())) {
                    throw new IllegalStateException(rWhere + " / measure: '" + ref.get("measure").asText()
                            + "'은 measures[].column이 아니다. 있는 값: " + measures + "(V14)");
                }
                if (ref.has("side") && !"mirror_area".equals(kind)) {
                    throw new IllegalStateException(rWhere + " / side: side는 mirror_area에만 쓴다(V14)");
                }
            }
        }

        static void column(String name, List<String> columns, String where) {
            if (!columns.contains(name)) {
                throw new IllegalStateException(where + ": 결과 칸 '" + name + "'이 원천 결과에 없다. 있는 칸: "
                        + (columns.size() > 20 ? columns.subList(0, 20) + "…" : columns) + "(V5)");
            }
        }

        /** V7: 드릴다운 대상·인자·조건. */
        void checkDrilldown(JsonNode drill, JsonNode source, String sourceKind, List<String> columns,
                            Allowed allowed, Map<String, JsonNode> boards, String where) {
            checkRoutes(drill, source, sourceKind, columns, allowed, boards, where);
            JsonNode target = Content.requireNode(drill, "target", where);
            String board = Content.textOrEmpty(target, "board");
            String screen = Content.textOrEmpty(target, "screen");
            JsonNode pass = drill.get("pass");
            Set<String> passed = new LinkedHashSet<>();
            if (pass != null) {
                int i = 0;
                for (JsonNode p : pass) {
                    String pWhere = where + " / pass[" + i++ + "]";
                    column(p.path("column").asText(), columns, pWhere + " / column");
                    passed.add(p.path("to").asText());
                }
            }
            if (drill.has("filter") && !"search".equals(screen)) {
                throw new IllegalStateException(where + ": filter는 대상이 search일 때만 쓴다(V7)");
            }
            if ("clicked_bucket".equals(drill.path("time").asText())
                    && !"time_series".equals(source.path("aggregation").path("kind").asText())) {
                throw new IllegalStateException(where + ": time=clicked_bucket은 time_series 원천에만 쓴다(V7)");
            }
            if (!board.isEmpty()) {
                JsonNode targetBoard = boards.get(board);
                if (targetBoard == null) {
                    throw new IllegalStateException(where + ": 없는 화면 '" + board + "'(V7)");
                }
                if ("drawer".equals(presentationOf(targetBoard))) {
                    // 옆 패널은 peek(누른 값 하나)으로만 연다 — 이동 대상이면 메뉴·주소 없는 화면이 페이지로 열린다.
                    throw new IllegalStateException(where + ": 화면 '" + board + "'은 옆 패널(drawer)이라 이동 대상이 될 수 없다 — "
                            + "peek 동작으로 연다(V20)");
                }
                String view = Content.textOrEmpty(target, "view");
                if (!view.isEmpty() && viewOf(targetBoard, view) == null) {
                    throw new IllegalStateException(where + ": 화면 '" + board + "'에 보기 '" + view + "'이 없다"
                            + (hasViews(presentationOf(targetBoard)) ? "" : " — tabs·selector 화면이 아니다") + "(V16)");
                }
                Map<String, Boolean> params = new LinkedHashMap<>();
                targetBoard.path("params").forEach(p -> params.put(p.path("name").asText(), p.path("required").asBoolean(false)));
                for (String to : passed) {
                    if (!params.containsKey(to)) {
                        throw new IllegalStateException(where + ": 화면 '" + board + "'에 인자 '" + to + "'이 없다. 있는 인자: "
                                + params.keySet() + "(V7)");
                    }
                }
                params.forEach((name, required) -> {
                    if (required && !passed.contains(name)) {
                        throw new IllegalStateException(where + ": 화면 '" + board + "'의 필수 인자 '" + name + "'을 넘기지 않는다(V7)");
                    }
                });
                return;
            }
            switch (screen) {
                case "search" -> {
                    // Search는 언제나 레코드를 찾는다. 공격 행 위젯은 같은 뜻의 레코드 이름(attack_id·zone 등)으로 넘긴다.
                    Allowed searchable = allowed.records() ? allowed : anyRecordField;
                    for (String to : passed) {
                        field(to, where + " / pass", searchable);
                    }
                    checkContentFilter(drill.get("filter"), where + " / filter", searchable);
                }
                case "log_detail" -> {
                    if (!"search".equals(sourceKind) || !passed.isEmpty() || !allowed.records()) {
                        throw new IllegalStateException(where + ": log_detail은 레코드 검색 원천에서 pass 없이 쓴다(V7)");
                    }
                }
                case "monitor.devices" -> {
                    if (!passed.isEmpty()) {
                        throw new IllegalStateException(where + ": monitor.devices는 인자를 받지 않는다(V7)");
                    }
                }
                default -> throw new IllegalStateException(where + ": 모르는 대상 '" + screen + "'");
            }
        }

        /**
         * V15: 값별 드릴다운(README §4.14). 경우마다 V7을 그대로 본다 — 경우는 기본 대상의 {@code pass}·{@code filter}를
         * 물려받지 않고 {@code time}만 드릴다운의 것을 쓴다. 값이 경우끼리 겹치면 위의 것만 쓰이므로 실수다.
         * {@code device_type} 값은 사전 이름이어야 server가 코드로 풀 수 있고, 대상 화면의 {@code device_types} 밖이면
         * 그 화면은 그 유형에 대해 늘 비어 있다.
         */
        void checkRoutes(JsonNode drill, JsonNode source, String sourceKind, List<String> columns,
                         Allowed allowed, Map<String, JsonNode> boards, String where) {
            JsonNode routes = drill.get("routes");
            if (routes == null || routes.isNull()) {
                return;
            }
            String rWhere = where + " / routes";
            String column = Content.requireText(routes, "column", rWhere);
            column(column, columns, rWhere + " / column");
            boolean deviceType = "device_type".equals(column);
            Map<String, String> seen = new HashMap<>();
            int i = 0;
            for (JsonNode c : routes.path("cases")) {
                String cWhere = rWhere + " / cases[" + i++ + "]";
                List<JsonNode> values = new ArrayList<>();
                if (c.has("equals")) {
                    values.add(c.get("equals"));
                }
                c.path("in").forEach(values::add);
                for (JsonNode v : values) {
                    String other = seen.putIfAbsent(caseKey(v), cWhere);
                    if (other != null) {
                        throw new IllegalStateException(cWhere + ": 값 " + v + "이 " + other + "와 겹친다 — 위의 경우만 쓰인다(V15)");
                    }
                    if (deviceType) {
                        checkRouteDeviceType(v, c.path("target"), boards, cWhere);
                    }
                }
                // 경우의 대상·pass·filter를 드릴다운 하나로 보고 V7을 그대로 적용한다. time은 드릴다운의 값이다.
                ObjectNode asDrill = Content.newObject();
                asDrill.set("target", c.get("target"));
                for (String key : List.of("pass", "filter")) {
                    if (c.has(key)) {
                        asDrill.set(key, c.get(key));
                    }
                }
                if (drill.has("time")) {
                    asDrill.set("time", drill.get("time"));
                }
                checkDrilldown(asDrill, source, sourceKind, columns, allowed, boards, cWhere);
            }
        }

        /** 경우 값 비교 열쇠. 비교 규칙은 row_filter와 같다(README §4.9): 수는 수로({@code 1} = {@code 1.0}), 문자열은 그대로. */
        static String caseKey(JsonNode v) {
            return v.isNumber() ? "n:" + v.decimalValue().stripTrailingZeros().toPlainString() : "s:" + v.asText();
        }

        void checkRouteDeviceType(JsonNode v, JsonNode target, Map<String, JsonNode> boards, String where) {
            String name = v.asText();
            if (!v.isTextual() || registry.deviceTypes().byName(name).isEmpty()) {
                throw new IllegalStateException(where + ": device_type 값 " + v + "이 dictionaries/device-type.json의 "
                        + "장비 유형 이름이 아니다 — server가 코드로 풀 수 없다(V15)");
            }
            JsonNode board = boards.get(target.path("board").asText());
            if (board == null) {
                return;
            }
            // 보기를 가리키면 그 보기의 유형으로 걸러진다(§4.2 7번) — 화면 유형 안이어도 보기 유형 밖이면 늘 비어 있다.
            JsonNode view = viewOf(board, Content.textOrEmpty(target, "view"));
            JsonNode types = view != null && view.has("device_types") ? view.get("device_types") : board.get("device_types");
            if (types == null) {
                return;
            }
            List<String> allowedTypes = new ArrayList<>();
            types.forEach(d -> allowedTypes.add(d.asText()));
            if (!allowedTypes.contains(name)) {
                throw new IllegalStateException(where + ": 장비 유형 '" + name + "'이 대상 '" + target.path("board").asText()
                        + (view == null ? "" : " / " + view.path("id").asText()) + "'의 device_types " + allowedTypes
                        + "에 없다 — 늘 빈 화면이다(V15)");
            }
        }

        /** 화면의 보기 하나. 보기가 없거나 ID가 비었거나 없으면 null. */
        static JsonNode viewOf(JsonNode board, String viewId) {
            if (viewId.isEmpty()) {
                return null;
            }
            for (JsonNode v : board.path("views")) {
                if (viewId.equals(v.path("id").asText())) {
                    return v;
                }
            }
            return null;
        }

        // ------------------------------------------------------------------ S11 화면 계산 (V21~V28)

        /**
         * V21 보조 질의(README §4.21): 원천 + {@code inputs}를 이름 → 질의로 모으고, 질의마다 V2~V4·V6·V10을 그 질의의 범위로 본다.
         * {@code then}·{@code time.anchor}·{@code bind}가 가리키는 질의·칸·필드가 있고, 의존에 순환이 없고 깊이가 2 이하다 —
         * 화면은 기대는 질의를 먼저 보내므로 순환이면 보낼 수 없고, 깊으면 카드 하나가 줄줄이 기다린다.
         */
        Map<String, Query> queries(JsonNode widget, JsonNode source, String kind, Allowed allowed, List<String> columns,
                                   String where) {
            Map<String, Query> out = new LinkedHashMap<>();
            out.put(MAIN, new Query(MAIN, source, kind, allowed, columns));
            int i = 0;
            for (JsonNode in : source.path("inputs")) {
                String iWhere = where + " / source / inputs[" + i++ + "]";
                if (!"stats".equals(kind)) {
                    throw new IllegalStateException(iWhere + ": 보조 질의는 stats 원천에만 둔다(V21)");
                }
                String id = Content.requireText(in, "id", iWhere);
                if (MAIN.equals(id)) {
                    throw new IllegalStateException(iWhere + ": 보조 질의 ID로 '" + MAIN + "'를 쓸 수 없다 — 원천 자신의 이름이다(V21)");
                }
                String qKind = Content.requireText(in, "kind", iWhere);
                // 보조 질의의 scope가 없으면 위젯 scope — server 펼치기와 같은 규칙(README §4.21).
                Allowed a = allowedFor(in, scopeOf(widget, in), iWhere);
                List<String> cols = switch (qKind) {
                    case "stats" -> statsColumns(in, iWhere, a);
                    case "search" -> searchColumns(in, iWhere, a);
                    default -> throw new IllegalStateException(iWhere + ": 모르는 보조 질의 종류 '" + qKind + "'(V21)");
                };
                if (out.put(id, new Query(id, in, qKind, a, cols)) != null) {
                    throw new IllegalStateException(iWhere + ": 보조 질의 ID '" + id + "'가 두 번 나온다(V21)");
                }
            }
            Map<String, List<String>> deps = new LinkedHashMap<>();
            for (Query q : out.values()) {
                String qWhere = where + (MAIN.equals(q.id()) ? " / source" : " / source / inputs." + q.id());
                List<String> on = new ArrayList<>();
                int ti = 0;
                for (JsonNode th : q.node().path("then")) {
                    String tWhere = qWhere + " / then[" + ti++ + "]";
                    Query from = query(out, Content.requireText(th, "input", tWhere), tWhere + " / input");
                    String col = Content.requireText(th, "column", tWhere);
                    if (!from.columns().contains(col)) {
                        throw new IllegalStateException(tWhere + " / column: '" + col + "'이 질의 '" + from.id()
                                + "'의 결과 칸이 아니다. 있는 칸: " + from.columns() + "(V21)");
                    }
                    String f = Content.requireText(th, "field", tWhere);
                    List<String> types = field(f, tWhere + " / field", q.allowed());
                    String type = Content.requireText(th, "type", tWhere);
                    if (!compatible(type, types)) {
                        throw new IllegalStateException(tWhere + " / type: '" + f + "'(타입 " + types + ")에 " + type
                                + " 값을 넣을 수 없다(V21)");
                    }
                    on.add(from.id());
                }
                JsonNode anchor = q.node().path("time").get("anchor");
                if (anchor != null && !anchor.isNull()) {
                    String aWhere = qWhere + " / time / anchor";
                    Query row = query(out, Content.requireText(anchor, "input", aWhere), aWhere + " / input");
                    if (!"search".equals(row.kind())) {
                        throw new IllegalStateException(aWhere + ": 기준 행 질의 '" + row.id()
                                + "'는 검색 원천이어야 한다 — 첫 행의 시각을 읽는다(V21)");
                    }
                    for (String path : List.of("start", "end", "open_when/column")) {
                        JsonNode c = anchor.at("/" + path);
                        if (c.isTextual()) {
                            column(c.asText(), row.columns(), aWhere + " / " + path);
                        }
                    }
                    on.add(row.id());
                }
                int bi = 0;
                for (JsonNode b : q.node().path("bind")) {
                    String bWhere = qWhere + " / bind[" + bi++ + "]";
                    field(Content.requireText(b, "field", bWhere), bWhere + " / field", q.allowed());
                }
                deps.put(q.id(), on);
            }
            for (String id : out.keySet()) {
                int depth = depth(id, deps, new LinkedHashSet<>(), where);
                if (depth > MAX_QUERY_DEPTH) {
                    throw new IllegalStateException(where + " / source: 질의 '" + id + "'의 의존 깊이 " + depth + " — "
                            + MAX_QUERY_DEPTH + "까지(V21)");
                }
            }
            return out;
        }

        /** 질의의 범위: 보조 질의는 자기 {@code scope}, 없으면(그리고 원천은 늘) 위젯 {@code scope}. */
        static JsonNode scopeOf(JsonNode widget, JsonNode query) {
            return query != widget.path("source") && query.has("scope") ? query.get("scope") : widget.get("scope");
        }

        /** 이름으로 질의 하나. 없으면 V21 오류. */
        static Query query(Map<String, Query> queries, String id, String where) {
            Query q = queries.get(id);
            if (q == null) {
                throw new IllegalStateException(where + ": 없는 질의 '" + id + "'. 있는 질의: " + queries.keySet() + "(V21)");
            }
            return q;
        }

        /** 칸의 {@code input}(없으면 원천) 질의. */
        static Query inputOf(JsonNode node, Map<String, Query> queries, String where) {
            return query(queries, node.path("input").asText(MAIN), where + " / input");
        }

        /** 질의 의존 깊이(기대는 것이 없으면 0). 순환이면 V21 오류. */
        static int depth(String id, Map<String, List<String>> deps, Set<String> path, String where) {
            if (!path.add(id)) {
                throw new IllegalStateException(where + " / source: 질의 의존이 순환한다 " + path + " → " + id + "(V21)");
            }
            int d = 0;
            for (String dep : deps.getOrDefault(id, List.of())) {
                d = Math.max(d, depth(dep, deps, path, where) + 1);
            }
            path.remove(id);
            return d;
        }

        /** S11 화면 계산 칸(V22~V28). 원천 결과 칸·보조 질의는 {@link #queries}가 이미 봤다. */
        void checkComputed(JsonNode widget, JsonNode viz, Map<String, Query> queries, String where) {
            String vWhere = where + " / viz";
            Query main = queries.get(MAIN);
            checkBaseline(viz, main, vWhere);
            checkScore(viz, queries, vWhere);
            checkChain(viz, queries, vWhere);
            checkPhaseCompare(viz, main, vWhere);
            checkLayers(viz, queries, vWhere);
            checkHeatmapAndTrend(viz, queries, vWhere);
            checkDeviceTypes(widget, where);
            checkBudget(widget, viz, where);
            checkLookback(viz, queries, where);
            checkCompareWording(widget, viz, where);
            checkEventStrip(viz, queries, vWhere);
        }

        /** 되돌아보기 상한(README §4.29, 스키마 패턴과 같다). */
        static final long LOOKBACK_MAX_S = 90L * 86_400;

        /**
         * V29 되돌아보기(README §4.29): {@code time.lookback}은 시계열 질의에 쓰지 않는다(x축이 화면 기간과 어긋난다), 비교·기준선
         * 위젯에도 쓰지 않는다(둘 다 기간을 따로 옮긴다 — 어느 기간을 옮기는지 모호하다). {@code within_range}의 칸은 시각이다 —
         * 시각 필드 칸 또는 시각 필드의 {@code min}·{@code max} 지표. 수 칸이면 늘 거짓이라 표가 늘 빈다.
         */
        void checkLookback(JsonNode viz, Map<String, Query> queries, String where) {
            Query main = queries.get(MAIN);
            boolean compare = "previous_period".equals(main.node().path("compare").asText());
            JsonNode baseline = viz.get("baseline");
            for (Query q : queries.values()) {
                String lookback = q.node().path("time").path("lookback").asText("");
                if (lookback.isEmpty()) {
                    continue;
                }
                String qWhere = where + (MAIN.equals(q.id()) ? " / source" : " / source / inputs." + q.id())
                        + " / time / lookback";
                if (rangeSeconds(lookback) > LOOKBACK_MAX_S) {
                    throw new IllegalStateException(qWhere + ": 90일까지(V29)");
                }
                if (q.timeSeries()) {
                    throw new IllegalStateException(qWhere + ": 시계열 질의에는 쓰지 않는다 — x축이 화면 기간과 어긋난다(V29)");
                }
                if (compare || baseline != null && !baseline.isNull()) {
                    throw new IllegalStateException(qWhere + ": 비교(compare)·기준선 위젯에는 쓰지 않는다 — 옮길 기간이 모호하다(V29)");
                }
            }
            JsonNode rowFilter = viz.get("row_filter");
            if (rowFilter != null && rowFilter.path("within_range").asBoolean(false)) {
                String column = rowFilter.path("column").asText();
                if (!timestampColumn(main, column)) {
                    throw new IllegalStateException(where + " / viz / row_filter: within_range의 칸 '" + column
                            + "'이 시각이 아니다 — 시각 필드 칸이나 시각 필드의 min·max 지표여야 한다(V29)");
                }
            }
        }

        /** 원천 결과 칸이 시각인가: 시각 필드 칸(차원·검색 칸) 또는 시각 필드의 {@code min}·{@code max} 지표. */
        static boolean timestampColumn(Query q, String column) {
            if (!q.columns().contains(column)) {
                return false;
            }
            String op = metricOp(q.node(), column);
            if (op.isEmpty()) {
                // 지표가 아니면 필드 칸(차원·검색 칸)이다.
                return q.allowed().fields().getOrDefault(column, List.of()).contains("timestamp");
            }
            if (!"min".equals(op) && !"max".equals(op)) {
                return false;
            }
            for (JsonNode m : q.node().path("aggregation").path("metrics")) {
                if (column.equals(Content.textOrEmpty(m, "alias"))) {
                    return q.allowed().fields().getOrDefault(m.path("field").asText(), List.of()).contains("timestamp");
                }
            }
            return false;
        }

        /** 사건 띠 줄 상한(README §4.31). */
        static final int EVENT_STRIP_MAX_LANES = 8;

        /**
         * V31 사건 띠(README §4.31): 원천 시계열 + {@code group_by}에 {@code lane} + 계열 상한 ≤ 8(줄 수), 행 조건 칸, 구간 막대는
         * 검색 질의이고 칸이 그 결과에 있다. 계열 상한이 없으면 줄이 몇 개 올지 몰라 띠가 넘친다.
         */
        void checkEventStrip(JsonNode viz, Map<String, Query> queries, String where) {
            if (!"event_strip".equals(viz.path("kind").asText())) {
                return;
            }
            Query main = queries.get(MAIN);
            String lane = Content.requireText(viz, "lane", where);
            List<String> groupBy = new ArrayList<>();
            main.node().path("aggregation").path("group_by").forEach(g -> groupBy.add(g.asText()));
            long limit = main.node().path("aggregation").path("limit").asLong(0);
            if (!main.timeSeries() || !groupBy.contains(lane) || limit < 1 || limit > EVENT_STRIP_MAX_LANES) {
                throw new IllegalStateException(where + ": event_strip 원천은 time_series + group_by에 '" + lane + "' + limit ≤ "
                        + EVENT_STRIP_MAX_LANES + "(줄 수)다(V31)");
            }
            rowConditions(viz.get("where"), main.columns(), where + " / where", "V31");
            JsonNode spans = viz.get("spans");
            if (spans == null || spans.isNull()) {
                return;
            }
            String sWhere = where + " / spans";
            Query q = query(queries, Content.requireText(spans, "input", sWhere), sWhere + " / input");
            if (!"search".equals(q.kind())) {
                throw new IllegalStateException(sWhere + ": 구간 막대 질의 '" + q.id() + "'는 검색 원천이어야 한다 — 행마다 막대 하나(V31)");
            }
            for (String path : List.of("start", "end", "label", "open_when/column")) {
                JsonNode c = spans.at("/" + path);
                if (c.isTextual()) {
                    column(c.asText(), q.columns(), sWhere + " / " + path);
                }
            }
        }

        /**
         * V22 기준선(README §4.22): {@code stat}·{@code line}·{@code mirror_area}에만, 원천은 레코드 집계(공격 행에는 시계열이 없다).
         * 띠를 그릴 값과 행 조건 칸이 결과에 있다. 시계열 원천의 타일은 {@code reduce}로 값을 만들고, 고유 수 타일은 버킷 합이
         * 기간 값이 아니므로 {@code reduce: sum}·기준선을 쓰지 않는다 — 띠가 다른 값을 그린다.
         */
        void checkBaseline(JsonNode viz, Query main, String where) {
            String kind = viz.path("kind").asText();
            boolean stat = "stat".equals(kind);
            if (stat && "stats".equals(main.kind())) {
                boolean hasReduce = viz.has("reduce") && !viz.get("reduce").isNull();
                if (main.timeSeries() != hasReduce) {
                    throw new IllegalStateException(where + ": " + (main.timeSeries()
                            ? "시계열 원천의 stat은 reduce로 버킷을 모은다" : "reduce는 시계열 원천의 stat에만 쓴다") + "(V22)");
                }
                if ("sum".equals(viz.path("reduce").asText()) && "distinct_count".equals(metricOp(main.node(),
                        viz.path("value").path("column").asText()))) {
                    throw new IllegalStateException(where + " / reduce: 고유 수(distinct_count)의 버킷 합은 기간 고유 수가 아니다(V22)");
                }
            }
            JsonNode baseline = viz.get("baseline");
            if (baseline == null || baseline.isNull()) {
                return;
            }
            String bWhere = where + " / baseline";
            if (!BASELINE_VIZ.contains(kind)) {
                throw new IllegalStateException(bWhere + ": 기준선은 stat·line·mirror_area에만(V22)");
            }
            if (!"stats".equals(main.kind()) || !main.allowed().records()) {
                throw new IllegalStateException(bWhere + ": 기준선은 레코드 stats 원천에만 — 1시간 시계열로 바꿔 읽는다(V22)");
            }
            List<String> values = new ArrayList<>();
            if (stat) {
                values.add(viz.path("value").path("column").asText());
            } else {
                viz.path("measures").forEach(m -> values.add(m.path("column").asText()));
            }
            String measure = Content.textOrEmpty(baseline, "measure");
            if (!measure.isEmpty() && !values.contains(measure)) {
                throw new IllegalStateException(bWhere + " / measure: '" + measure + "'은 그리는 값이 아니다. 있는 값: "
                        + values + "(V22)");
            }
            String value = measure.isEmpty() ? values.get(0) : measure;
            if ("distinct_count".equals(metricOp(main.node(), value))) {
                throw new IllegalStateException(bWhere + ": 고유 수(distinct_count)는 시 칸을 더할 수 없어 기준선을 그릴 수 없다(V22)");
            }
            rowConditions(baseline.get("where"), main.columns(), bWhere + " / where", "V22");
        }

        /** 결과 칸 {@code column}을 만든 지표의 {@code op}. 차원·모르는 칸이면 빈 문자열. */
        static String metricOp(JsonNode query, String column) {
            JsonNode agg = query.path("aggregation");
            String aggKind = agg.path("kind").asText();
            if ("distinct_count".equals(aggKind)) {
                return ("distinct_" + agg.path("field").asText()).equals(column) ? "distinct_count" : "";
            }
            if ("count".equals(aggKind)) {
                return "count".equals(column) ? "count" : "";
            }
            List<JsonNode> metrics = new ArrayList<>();
            agg.path("metrics").forEach(metrics::add);
            if (agg.has("metric")) {
                metrics.add(agg.get("metric"));
            }
            for (JsonNode m : metrics) {
                String op = m.path("op").asText();
                String alias = Content.textOrEmpty(m, "alias");
                String name = !alias.isEmpty() ? alias : switch (op) {
                    case "count" -> "count";
                    case "sum" -> "sum_" + m.path("field").asText();
                    case "distinct_count" -> "distinct_" + m.path("field").asText();
                    default -> "";
                };
                if (name.equals(column)) {
                    return op;
                }
            }
            return "";
        }

        /** 받은 행 조건(README §4.9, S11 수 비교)의 칸이 결과에 있다. */
        static void rowConditions(JsonNode conditions, List<String> columns, String where, String rule) {
            if (conditions == null || conditions.isNull()) {
                return;
            }
            int i = 0;
            for (JsonNode c : conditions) {
                String cWhere = where + "[" + i++ + "]";
                String name = Content.requireText(c, "column", cWhere);
                if (!columns.contains(name)) {
                    throw new IllegalStateException(cWhere + " / column: '" + name + "'이 결과 칸이 아니다. 있는 칸: " + columns
                            + "(" + rule + ")");
                }
            }
        }

        /**
         * V23 위험 점수(README §4.23): 모델·항목이 상수에 있고, 키와 이은 칸이 각 질의의 결과 칸이며, 이은 칸·점수·이유 칸 이름이
         * 원천 칸과 겹치지 않고, 항목이 이은 칸만 읽는다. 모델에 없는 항목은 server가 풀 수 없고, 겹치는 이름은 표가 어느 값을
         * 그릴지 모른다.
         */
        void checkScore(JsonNode viz, Map<String, Query> queries, String where) {
            JsonNode score = viz.get("score");
            if (score == null || score.isNull()) {
                return;
            }
            String sWhere = where + " / score";
            if (!"top_table".equals(viz.path("kind").asText())) {
                throw new IllegalStateException(sWhere + ": 점수는 top_table에만(V23)");
            }
            String model = Content.requireText(score, "model", sWhere);
            JsonNode rules = constants == null ? null : constants.path("scores").path(model).get("factors");
            if (rules == null || rules.isNull()) {
                throw new IllegalStateException(sWhere + " / model: constants.json scores에 없는 모델 '" + model + "'(V23)");
            }
            Query main = queries.get(MAIN);
            String key = Content.requireText(score, "key", sWhere);
            column(key, main.columns(), sWhere + " / key");
            Set<String> names = new LinkedHashSet<>();
            int i = 0;
            for (JsonNode c : score.path("columns")) {
                String cWhere = sWhere + " / columns[" + i++ + "]";
                Query q = inputOf(c, queries, cWhere);
                // S14: 입력마다 키 칸 이름이 다를 수 있다(원천 entities의 entity_ip를 src_ip 키에 잇는다). 기본은 score.key.
                String inputKey = c.path("key").asText(key);
                if (!q.columns().contains(inputKey)) {
                    throw new IllegalStateException(cWhere + ": 키 칸 '" + inputKey + "'이 질의 '" + q.id()
                            + "'의 결과 칸이 아니다 — 행을 이을 수 없다. 다른 이름이면 columns[].key에 적는다(V23)");
                }
                column(Content.requireText(c, "column", cWhere), q.columns(), cWhere + " / column");
                rowConditions(c.get("where"), q.columns(), cWhere + " / where", "V23");
                String name = Content.requireText(c, "name", cWhere);
                if (main.columns().contains(name) || !names.add(name)) {
                    throw new IllegalStateException(cWhere + " / name: 이은 칸 '" + name + "'이 원천 칸·다른 이은 칸과 겹친다(V23)");
                }
            }
            Set<String> joined = new LinkedHashSet<>(names);
            for (String out : List.of("name", "reasons")) {
                String n = Content.requireText(score, out, sWhere);
                if (main.columns().contains(n) || !names.add(n)) {
                    throw new IllegalStateException(sWhere + " / " + out + ": '" + n + "'이 원천 칸·이은 칸·점수·이유 칸과 겹친다(V23)");
                }
            }
            i = 0;
            for (JsonNode f : score.path("factors")) {
                String fWhere = sWhere + " / factors[" + i++ + "]";
                String factor = Content.requireText(f, "factor", fWhere);
                if (!rules.has(factor)) {
                    List<String> known = new ArrayList<>();
                    rules.fieldNames().forEachRemaining(known::add);
                    throw new IllegalStateException(fWhere + ": 항목 '" + factor + "'이 모델 '" + model + "'에 없다. 있는 항목: "
                            + known + "(V23)");
                }
                List<String> cols = new ArrayList<>();
                if (f.has("column")) {
                    cols.add(f.get("column").asText());
                }
                f.path("max").forEach(c -> cols.add(c.asText()));
                f.path("ratio").forEach(c -> cols.add(c.asText()));
                for (String c : cols) {
                    if (!joined.contains(c)) {
                        throw new IllegalStateException(fWhere + ": 항목 값의 칸 '" + c + "'이 이은 칸(score.columns[].name)이 아니다. "
                                + "이은 칸: " + joined + "(V23)");
                    }
                }
                deviceTypeNames(f.get("device_types"), fWhere + " / device_types", "V23");
            }
        }

        /** 장비 유형 이름 목록이 사전에 있다. */
        List<String> deviceTypeNames(JsonNode list, String where, String rule) {
            List<String> out = new ArrayList<>();
            if (list == null || list.isNull()) {
                return out;
            }
            for (JsonNode d : list) {
                if (registry.deviceTypes().byName(d.asText()).isEmpty()) {
                    throw new IllegalStateException(where + ": dictionaries/device-type.json에 없는 장비 유형 '" + d.asText()
                            + "'(" + rule + ")");
                }
                out.add(d.asText());
            }
            return out;
        }

        /**
         * V24 단계 잇기(README §4.24): 단계 ID 유일, 단계 칸이 그 질의 결과 칸, 키로 나누는 단계의 질의에 키 칸이 있다,
         * {@code window} ≤ 7일. 키 칸이 없는 질의를 키로 나누면 모든 단계가 "없음"이 된다.
         */
        void checkChain(JsonNode viz, Map<String, Query> queries, String where) {
            if (!"chain".equals(viz.path("kind").asText())) {
                return;
            }
            String key = Content.textOrEmpty(viz, "key");
            Set<String> ids = new HashSet<>();
            int i = 0;
            for (JsonNode st : viz.path("stages")) {
                String sWhere = where + " / stages[" + i++ + "]";
                String id = Content.requireText(st, "id", sWhere);
                if (!ids.add(id)) {
                    throw new IllegalStateException(sWhere + ": 단계 ID '" + id + "'가 두 번 나온다(V24)");
                }
                Query q = inputOf(st, queries, sWhere);
                for (String c : List.of("first", "last", "count")) {
                    column(Content.requireText(st, c, sWhere), q.columns(), sWhere + " / " + c);
                }
                rowConditions(st.get("where"), q.columns(), sWhere + " / where", "V24");
                if (!key.isEmpty() && st.path("per_key").asBoolean(true) && !q.columns().contains(key)) {
                    throw new IllegalStateException(sWhere + ": 키 '" + key + "'이 질의 '" + q.id() + "'의 결과 칸이 아니다 — "
                            + "키와 무관한 공통 단계면 per_key: false(V24)");
                }
            }
            if (viz.has("window") && rangeSeconds(viz.get("window").asText()) > CHAIN_WINDOW_MAX_S) {
                throw new IllegalStateException(where + " / window: 7일까지(V24)");
            }
        }

        /** V25 전중후(README §4.25): 시계열 원천 + 기준 행 {@code time.anchor}(구간 span), 줄·비율 칸이 원천 결과 칸. */
        void checkPhaseCompare(JsonNode viz, Query main, String where) {
            if (!"phase_compare".equals(viz.path("kind").asText())) {
                return;
            }
            JsonNode anchor = main.node().path("time").get("anchor");
            if (!main.timeSeries() || anchor == null || !"span".equals(anchor.path("part").asText("span"))) {
                throw new IllegalStateException(where + ": phase_compare는 time_series 원천 + time.anchor(part span)다 — "
                        + "전·중·후 세 구간을 한 결과에서 나눈다(V25)");
            }
            int i = 0;
            for (JsonNode r : viz.path("rows")) {
                String rWhere = where + " / rows[" + i++ + "]";
                column(Content.requireText(r, "column", rWhere), main.columns(), rWhere + " / column");
                rowConditions(r.get("where"), main.columns(), rWhere + " / where", "V25");
            }
            i = 0;
            for (JsonNode r : viz.path("ratios")) {
                String rWhere = where + " / ratios[" + i++ + "]";
                for (String term : List.of("numerator", "denominator")) {
                    JsonNode t = r.path(term);
                    String tWhere = rWhere + " / " + term;
                    column(Content.requireText(t, "column", tWhere), main.columns(), tWhere + " / column");
                    JsonNode w = t.get("where");
                    if (w != null && !w.isNull() && !w.has("const_ref")) {
                        column(Content.requireText(w, "column", tWhere + " / where"), main.columns(), tWhere + " / where");
                    }
                }
            }
        }

        /**
         * V25 겹치기(README §4.25): 층마다 시계열 질의, 층 그림은 그 질의로 V5·V10·V14, 층에 기준선·계산한 칸 없음(질의 예산·
         * 섞인 칸), 음영은 검색 질의이고 시각·라벨 칸이 그 결과에 있다.
         */
        void checkLayers(JsonNode viz, Map<String, Query> queries, String where) {
            JsonNode shade = viz.get("shade");
            if (shade != null && !shade.isNull()) {
                String sWhere = where + " / shade";
                Query q = query(queries, Content.requireText(shade, "input", sWhere), sWhere + " / input");
                if (!"search".equals(q.kind())) {
                    throw new IllegalStateException(sWhere + ": 음영 질의 '" + q.id() + "'는 검색 원천이어야 한다 — 행마다 구간 하나(V25)");
                }
                for (String path : List.of("start", "end", "label", "open_when/column")) {
                    JsonNode c = shade.at("/" + path);
                    if (c.isTextual()) {
                        column(c.asText(), q.columns(), sWhere + " / " + path);
                    }
                }
            }
            if (!"layers".equals(viz.path("kind").asText())) {
                return;
            }
            int i = 0;
            for (JsonNode layer : viz.path("layers")) {
                String lWhere = where + " / layers[" + i++ + "]";
                Query q = inputOf(layer, queries, lWhere);
                if (!q.timeSeries()) {
                    throw new IllegalStateException(lWhere + ": 층의 질의 '" + q.id()
                            + "'가 time_series가 아니다 — 층은 x축을 나눠 쓴다(V25)");
                }
                JsonNode chart = Content.requireNode(layer, "chart", lWhere);
                for (String banned : List.of("baseline", "derive")) {
                    if (chart.has(banned)) {
                        throw new IllegalStateException(lWhere + " / chart / " + banned + ": 층에는 " + banned + "를 두지 않는다(V25)");
                    }
                }
                checkViz(chart, q.node(), q.kind(), q.columns(), lWhere + " / chart");
                checkRefLines(chart, q.columns(), lWhere + " / chart");
            }
        }

        /**
         * V26(README §4.26): 히트맵은 1시간 고정 시계열(요일·시 칸으로 접는다 — 간격이 바뀌면 칸이 틀린다), 행 추이는 키로 묶은
         * 시계열 + {@code then key ← main}(표의 행만 읽는다), 순위 변화는 비교 질의가 있어야 한다.
         */
        void checkHeatmapAndTrend(JsonNode viz, Map<String, Query> queries, String where) {
            Query main = queries.get(MAIN);
            if ("heatmap_week".equals(viz.path("kind").asText())) {
                if (!main.timeSeries() || !"1h".equals(main.node().path("aggregation").path("interval").asText())
                        || main.node().path("auto_interval").asBoolean(false)) {
                    throw new IllegalStateException(where + ": heatmap_week 원천은 time_series interval 1h, auto_interval 거짓(V26)");
                }
                rowConditions(viz.get("where"), main.columns(), where + " / where", "V26");
            }
            JsonNode trend = viz.get("row_trend");
            if (trend != null && !trend.isNull()) {
                String tWhere = where + " / row_trend";
                Query q = query(queries, Content.requireText(trend, "input", tWhere), tWhere + " / input");
                String key = Content.requireText(trend, "key", tWhere);
                column(key, main.columns(), tWhere + " / key");
                List<String> groupBy = new ArrayList<>();
                q.node().path("aggregation").path("group_by").forEach(g -> groupBy.add(g.asText()));
                if (!q.timeSeries() || !groupBy.contains(key)) {
                    throw new IllegalStateException(tWhere + ": 행 추이 질의 '" + q.id() + "'는 group_by에 '" + key
                            + "'가 있는 time_series다(V26)");
                }
                column(Content.requireText(trend, "column", tWhere), q.columns(), tWhere + " / column");
                boolean keyed = false;
                for (JsonNode th : q.node().path("then")) {
                    keyed |= MAIN.equals(th.path("input").asText()) && key.equals(th.path("column").asText());
                }
                if (!keyed) {
                    throw new IllegalStateException(tWhere + ": 행 추이 질의 '" + q.id() + "'에 then " + key + " ← main이 없다 — "
                            + "표에 없는 행까지 읽는다(V26)");
                }
            }
            if (viz.path("rank_change").asBoolean(false)
                    && !"previous_period".equals(main.node().path("compare").asText())) {
                throw new IllegalStateException(where + " / rank_change: 원천에 compare: previous_period가 있어야 한다(V26)");
            }
        }

        /**
         * V27 카드 장비 유형 칩(README §4.27): 이름이 사전에 있고, 한 유형으로 좁힌 위젯이면 그 하나다 — 칩이 질의와 다른 유형을
         * 보이면 보는 사람이 다른 장비의 값으로 읽는다.
         */
        void checkDeviceTypes(JsonNode widget, String where) {
            List<String> types = deviceTypeNames(widget.get("device_types"), where + " / device_types", "V27");
            String scoped = widget.path("scope").path("device_type").asText("");
            if (!types.isEmpty() && !scoped.isEmpty() && !(types.size() == 1 && types.get(0).equals(scoped))) {
                throw new IllegalStateException(where + " / device_types: scope.device_type '" + scoped + "'이 있으면 그 하나다(V27)");
            }
        }

        /**
         * V28 질의 예산(SC2-N2, README §4.28): 원천 + 보조 질의 + 비교 + 기준선(+ 지난주) ≤ 3. 기준선 타일의 변화 배지는
         * 지난주 대비라 이전 기간 비교와 함께 쓰지 않고, 기준선 위젯에는 보조 질의를 두지 않는다.
         */
        void checkBudget(JsonNode widget, JsonNode viz, String where) {
            JsonNode source = widget.path("source");
            int inputs = source.path("inputs").size();
            boolean compare = "previous_period".equals(source.path("compare").asText());
            JsonNode baseline = viz.get("baseline");
            boolean hasBaseline = baseline != null && !baseline.isNull();
            boolean lastWeek = hasBaseline && baseline.path("last_week").asBoolean(true);
            if (lastWeek && compare) {
                throw new IllegalStateException(where + ": baseline.last_week와 compare: previous_period를 함께 쓰지 않는다 — "
                        + "변화 배지는 지난주 같은 시각 대비다(V28)");
            }
            if (hasBaseline && inputs > 0) {
                throw new IllegalStateException(where + ": 기준선 위젯에는 보조 질의를 두지 않는다 — 작은 추이는 reduce로 원천을 쓴다(V28)");
            }
            int n = 1 + inputs + (compare ? 1 : 0) + (hasBaseline ? 1 : 0) + (lastWeek ? 1 : 0);
            if (n > QUERY_BUDGET) {
                throw new IllegalStateException(where + ": 질의 " + n + "개 — 위젯 하나는 " + QUERY_BUDGET + "개까지(SC2-N2, V28)");
            }
        }

        /**
         * V28 비교 기준 문구: 질문 줄과 변화 배지가 같은 비교 기준을 말해야 한다 — 한 타일 안에서 "이전 기간"과 "지난주 대비"가
         * 함께 보이면 보는 사람이 어느 쪽과 비교한 숫자인지 모른다(R3-21). 모양 검사(V28 예산·V29) 뒤에 본다.
         */
        void checkCompareWording(JsonNode widget, JsonNode viz, String where) {
            JsonNode baseline = viz.get("baseline");
            boolean lastWeek = baseline != null && !baseline.isNull() && baseline.path("last_week").asBoolean(true);
            boolean compare = "previous_period".equals(widget.path("source").path("compare").asText());
            String question = widget.path("question").asText("");
            if (lastWeek && question.contains("이전 기간")) {
                throw new IllegalStateException(where + " / question: 변화 배지는 지난주 같은 시각 대비인데 질문이 '이전 기간'이다 — "
                        + "'지난주 같은 시각보다'로 적는다(V28)");
            }
            if (compare && question.contains("지난주")) {
                throw new IllegalStateException(where + " / question: 변화 배지는 이전 같은 길이 기간 대비인데 질문이 '지난주'다(V28)");
            }
        }

        /** 상대 기간({@code <양수><m|h|d>}, common.schema.json RelativeRange)의 초. */
        static long rangeSeconds(String range) {
            if (range.length() < 2) {
                throw new IllegalStateException("상대 기간이 아니다: '" + range + "'");
            }
            long n = Long.parseLong(range.substring(0, range.length() - 1));
            return switch (range.charAt(range.length() - 1)) {
                case 'm' -> n * 60;
                case 'h' -> n * 3600;
                case 'd' -> n * 86_400;
                default -> throw new IllegalStateException("상대 기간이 아니다: '" + range + "'");
            };
        }

        /**
         * V21 자리 쪽·V22 점 상한(README §4.21·§4.28): 놓인 위젯의 {@code bind}가 이 화면 인자를 가리키고 필드 타입이 인자와 맞으며,
         * 자리가 그 인자를 {@code ignore_params}에 적었다(같은 인자가 §4.10 {@code or}로도 붙으면 방향이 사라진다).
         * 기준선 계열 × 점이 상한 안이다 — 점 = (주 − 1) × 168 + 이 화면 최대 기간(시).
         */
        void checkPlacedComputed(JsonNode board, Placement pl, JsonNode widget, Map<String, JsonNode> params,
                                 Set<String> ignored) {
            String where = pl.where();
            String widgetId = widget.path("id").asText();
            List<JsonNode> nodes = new ArrayList<>();
            nodes.add(widget.path("source"));
            widget.path("source").path("inputs").forEach(nodes::add);
            for (JsonNode q : nodes) {
                if (!q.has("bind")) {
                    continue;
                }
                Allowed a = allowedFor(q, scopeOf(widget, q), where);
                for (JsonNode b : q.path("bind")) {
                    String name = b.path("param").asText();
                    JsonNode param = params.get(name);
                    if (param == null) {
                        throw new IllegalStateException(where + ": 위젯 '" + widgetId + "'의 bind 인자 '" + name
                                + "'이 이 화면에 없다. 있는 인자: " + params.keySet() + "(V21)");
                    }
                    String f = b.path("field").asText();
                    if (!compatible(param.path("type").asText(), a.fields().getOrDefault(f, List.of("?")))) {
                        throw new IllegalStateException(where + ": 위젯 '" + widgetId + "'의 bind '" + name + "' → '" + f
                                + "'의 타입이 인자 타입 " + param.path("type").asText() + "과 맞지 않다(V21)");
                    }
                    if (!ignored.contains(name)) {
                        throw new IllegalStateException(where + ": 위젯 '" + widgetId + "'은 인자 '" + name
                                + "'을 bind로 묶는다 — 자리의 ignore_params에 '" + name + "'을 적는다(README §4.21, V21)");
                    }
                }
            }
            JsonNode baseline = widget.path("viz").get("baseline");
            if (baseline == null || baseline.isNull()) {
                return;
            }
            JsonNode agg = widget.path("source").path("aggregation");
            long series = 1;
            if ("time_series".equals(agg.path("kind").asText()) && !agg.path("group_by").isEmpty()) {
                // 계열 상한이 없으면 IR 상한(1,000)까지 올 수 있다.
                series = agg.path("limit").asLong(1000);
            }
            long hours = (rangeSeconds(board.path("time").path("max_range").asText(DEFAULT_MAX_RANGE)) + 3599) / 3600;
            long points = (baseline.path("weeks").asLong(4) - 1) * 168 + hours;
            if (series * points > BASELINE_POINT_LIMIT) {
                throw new IllegalStateException(where + ": 위젯 '" + widgetId + "'의 기준선 계열 " + series + " × 점 " + points
                        + " = " + series * points + " — " + BASELINE_POINT_LIMIT + "까지(SC2-N1, V22). 계열 limit·weeks를 줄이거나 "
                        + "최대 기간이 짧은 화면에 둔다");
            }
        }

        // ------------------------------------------------------------------ 화면

        void checkBoard(String id, JsonNode board, Map<String, JsonNode> widgets, Map<String, String> menuSlots) {
            String where = DIR + "/boards/" + id + ".json";

            List<String> deviceTypes = new ArrayList<>();
            board.path("device_types").forEach(d -> {
                if (registry.deviceTypes().byName(d.asText()).isEmpty()) {
                    throw new IllegalStateException(where + " / device_types: dictionaries/device-type.json에 없는 장비 유형 '"
                            + d.asText() + "'(V8)");
                }
                deviceTypes.add(d.asText());
            });
            if (board.path("device_selector").asBoolean(false) && deviceTypes.isEmpty()) {
                throw new IllegalStateException(where + ": device_selector는 device_types가 있어야 쓴다(V8)");
            }

            JsonNode menu = board.get("menu");
            if (menu != null && !menu.isNull()) {
                String slot = menu.path("section").asText() + "#" + menu.path("order").asInt();
                String other = menuSlots.putIfAbsent(slot, id);
                if (other != null) {
                    throw new IllegalStateException(where + " / menu: 화면 '" + other + "'과 같은 자리(" + slot + ")다(V8)");
                }
            }

            // 배치를 먼저 본다 — 화면의 filter·params는 "배치된 위젯이 무엇을 쓸 수 있나"로 검사한다(V3·V8).
            // 보기가 있는 화면(tabs·selector)은 보기마다 배치가 따로다(README §4.16) — 모든 보기의 자리를 함께 본다.
            String presentation = presentationOf(board);
            if (!PRESENTATIONS.contains(presentation)) {
                throw new IllegalStateException(where + " / presentation: 모르는 모양 '" + presentation + "'(V16)");
            }
            boolean viewed = hasViews(presentation);
            if (viewed != board.has("views") || viewed == board.has("layout")) {
                throw new IllegalStateException(where + ": " + presentation + " 화면은 "
                        + (viewed ? "views를 두고 화면 layout을 두지 않는다" : "layout을 두고 views를 두지 않는다") + "(V16)");
            }
            if ("drawer".equals(presentation)) {
                checkDrawerShape(board, where);
            }
            String tab = tabOf(board);
            if (!tab.isEmpty()) {
                checkTabBoard(board, tab, deviceTypes, widgets, where);
            }
            List<Placement> placements = viewed
                    ? checkViews(board, deviceTypes, widgets, where)
                    : checkLayout(board.path("layout"), where + " / layout", deviceTypes, deviceTypes,
                            tab.isEmpty() ? null : TAB_OVERVIEW.equals(tab) ? "integrated" : "device_type", widgets);
            List<Allowed> placed = new ArrayList<>();
            for (Placement pl : placements) {
                if (pl.allowed() != null) {
                    placed.add(pl.allowed());
                }
            }

            Map<String, JsonNode> params = new LinkedHashMap<>();
            int pi = 0;
            for (JsonNode param : board.path("params")) {
                String pWhere = where + " / params[" + pi++ + "]";
                String name = Content.requireText(param, "name", pWhere);
                if (params.put(name, param) != null) {
                    throw new IllegalStateException(pWhere + ": 인자 이름 '" + name + "'이 두 번 나온다(V8)");
                }
                checkParamFields(param, pWhere, placed);
            }
            checkContentFilter(board.get("filter"), where + " / filter", sharedFields(placed, where));

            for (Placement pl : placements) {
                JsonNode item = pl.item();
                String iWhere = pl.where();
                Set<String> ignored = new LinkedHashSet<>();
                for (JsonNode n : item.path("ignore_params")) {
                    if (!params.containsKey(n.asText())) {
                        throw new IllegalStateException(iWhere + " / ignore_params: 화면 인자가 아니다 '" + n.asText()
                                + "'. 있는 인자: " + params.keySet() + "(README §4.10 ④, V8)");
                    }
                    ignored.add(n.asText());
                }
                checkPlacedComputed(board, pl, widgets.get(item.path("widget").asText()), params, ignored);
                Allowed allowed = pl.allowed();
                if (allowed == null) {
                    continue;
                }
                params.forEach((name, param) -> {
                    boolean applies = false;
                    for (JsonNode f : param.path("fields")) {
                        applies |= allowed.contains(f.asText());
                    }
                    if (!applies && !ignored.contains(name)) {
                        // 조용히 빼면 오타·범위 실수가 "거르지 않은 위젯"이 되어, 보는 사람이 그 숫자를 인자 하나의 것으로 믿는다.
                        throw new IllegalStateException(iWhere + ": 위젯 '" + item.path("widget").asText() + "'은 인자 '" + name
                                + "'의 필드 " + Content.textList(param, "fields") + " 중 쓸 수 있는 것이 없다 — 맥락 위젯이면 "
                                + "ignore_params에 '" + name + "'을 적는다(README §4.10 ③, V8)");
                    }
                });
            }
        }

        /**
         * V34 탭 보드 하나(README §4.34): page 모양만, 장비 유형 탭은 {@code device_types}·{@code tab_label}이 있고 통합 탭은
         * {@code tab_label}이 없다(스키마와 같은 검사 — 생성기만 돌려도 잡히게), {@code badge} 위젯이 있고 {@code stat}.
         */
        void checkTabBoard(JsonNode board, String tab, List<String> deviceTypes, Map<String, JsonNode> widgets, String where) {
            if (!"page".equals(presentationOf(board))) {
                throw new IllegalStateException(where + ": 탭 보드(menu.tab)는 page 화면이어야 한다(V34)");
            }
            boolean overview = TAB_OVERVIEW.equals(tab);
            boolean labeled = board.path("menu").has("tab_label");
            if (overview == labeled) {
                throw new IllegalStateException(where + " / menu: " + (overview
                        ? "통합 탭(overview)에는 tab_label을 두지 않는다 — 글자는 화면이 \"통합\""
                        : "장비 유형 탭에는 tab_label이 있어야 한다") + "(V34)");
            }
            if (!overview && deviceTypes.isEmpty()) {
                throw new IllegalStateException(where + ": 장비 유형 탭 보드에는 device_types가 있어야 한다 — 숨김·거르기의 근거(V34)");
            }
            JsonNode badge = board.get("badge");
            if (badge == null || badge.isNull()) {
                return;
            }
            String badgeWidget = Content.requireText(badge, "widget", where + " / badge");
            JsonNode w = widgets.get(badgeWidget);
            if (w == null) {
                throw new IllegalStateException(where + " / badge: 없는 위젯 '" + badgeWidget + "'(V34)");
            }
            if (!"stat".equals(w.path("viz").path("kind").asText())) {
                throw new IllegalStateException(where + " / badge: 위젯 '" + badgeWidget + "'이 stat이 아니다 — 머리 숫자는 값 하나다(V34)");
            }
            JsonNode baseline = w.path("viz").get("baseline");
            if ("outside_baseline".equals(badge.path("when").asText()) && (baseline == null || baseline.isNull())) {
                throw new IllegalStateException(where + " / badge: when outside_baseline의 위젯 '" + badgeWidget
                        + "'에 viz.baseline이 없다(V22)");
            }
            String scoped = w.path("scope").path("device_type").asText("");
            if (!scoped.isEmpty() && !deviceTypes.isEmpty() && !deviceTypes.contains(scoped)) {
                throw new IllegalStateException(where + " / badge: 위젯 '" + badgeWidget + "'의 장비 유형 '" + scoped
                        + "'이 화면 유형 " + deviceTypes + "에 없다 — 늘 0이다(V34)");
            }
        }

        /**
         * V34 구역 단위(README §4.34): 탭 보드가 있는 구역은 메뉴가 있는 콘텐츠 보드가 모두 탭 보드다(보기 화면과 섞지 않는다).
         * 통합 탭 보드는 없어도 된다 — 화면이 구역의 내장 통합 화면을 쓴다(Analysis = 조사). 같은 탭의 보드끼리 {@code tab_label}·{@code device_types}가 같고 {@code badge}는 하나다 — 탭 하나가
         * 숨김·글자·머리 숫자를 하나로 정해야 한다.
         */
        void checkTabSections(Map<String, JsonNode> boards) {
            Map<String, List<String>> tabbed = new TreeMap<>();
            Map<String, List<String>> plain = new TreeMap<>();
            Map<String, JsonNode> firstOfTab = new HashMap<>();
            Map<String, String> badgeOfTab = new HashMap<>();
            boards.forEach((id, board) -> {
                JsonNode menu = board.get("menu");
                if (menu == null || menu.isNull()) {
                    return;
                }
                String section = menu.path("section").asText();
                String tab = tabOf(board);
                if (tab.isEmpty()) {
                    plain.computeIfAbsent(section, k -> new ArrayList<>()).add(id);
                    return;
                }
                tabbed.computeIfAbsent(section, k -> new ArrayList<>()).add(id);
                String key = section + "#" + tab;
                String where = DIR + "/boards/" + id + ".json";
                JsonNode first = firstOfTab.putIfAbsent(key, board);
                if (first != null) {
                    if (!first.path("menu").path("tab_label").equals(menu.path("tab_label"))) {
                        throw new IllegalStateException(where + " / menu.tab_label: 같은 탭(" + key + ")의 화면 '"
                                + first.path("id").asText() + "'과 다르다(V34)");
                    }
                    if (!new TreeSet<>(Content.textList(first, "device_types")).equals(new TreeSet<>(Content.textList(board, "device_types")))) {
                        throw new IllegalStateException(where + " / device_types: 같은 탭(" + key + ")의 화면 '"
                                + first.path("id").asText() + "'과 다르다 — 탭 숨김이 하나로 정해지지 않는다(V34)");
                    }
                }
                JsonNode badge = board.get("badge");
                if (badge != null && !badge.isNull()) {
                    String other = badgeOfTab.putIfAbsent(key, id);
                    if (other != null) {
                        throw new IllegalStateException(where + " / badge: 같은 탭(" + key + ")의 화면 '" + other
                                + "'에도 badge가 있다 — 탭 머리 숫자는 하나(V34)");
                    }
                }
            });
            tabbed.forEach((section, ids) -> {
                if (plain.containsKey(section)) {
                    throw new IllegalStateException(DIR + "/boards: 구역 " + section + "에 탭 보드 " + ids + "와 탭이 아닌 메뉴 화면 "
                            + plain.get(section) + "가 섞였다 — 구역의 메뉴 화면은 모두 탭 보드여야 한다(V34)");
                }
                checkTabOverlap(section, ids, boards);
            });
        }

        /**
         * V34 한 정보는 한 곳에(type-tabs T4, README §4.34): 같은 구역에서 통합 탭 보드에 둔 위젯을 장비 유형 탭 보드에 다시 두지 않는다.
         * 유형 탭에 같은 공통 위젯을 두면 화면이 "○○으로 거름"으로 같은 질문을 되풀이해, 보는 사람은 같은 카드를 탭마다 다시 읽는다
         * (사용자 결정 2026-12-26 — 공통 위젯과 수신이 끊긴 장비는 통합 탭에만). 메뉴 사이의 반복은 역할(기본 기간)이 달라 여기서 보지 않는다.
         */
        void checkTabOverlap(String section, List<String> ids, Map<String, JsonNode> boards) {
            Map<String, String> overviewWidgets = new TreeMap<>();
            for (String id : ids) {
                if (TAB_OVERVIEW.equals(tabOf(boards.get(id)))) {
                    for (JsonNode item : boards.get(id).path("layout").path("items")) {
                        overviewWidgets.putIfAbsent(item.path("widget").asText(), id);
                    }
                }
            }
            for (String id : ids) {
                JsonNode board = boards.get(id);
                if (TAB_OVERVIEW.equals(tabOf(board))) {
                    continue;
                }
                for (JsonNode item : board.path("layout").path("items")) {
                    String widget = item.path("widget").asText();
                    String overview = overviewWidgets.get(widget);
                    if (overview != null) {
                        throw new IllegalStateException(DIR + "/boards/" + id + ".json / layout: 위젯 '" + widget + "'이 통합 탭 '"
                                + overview + "'에도 있다 — 공통 위젯은 통합 탭에만, 유형 탭은 그 유형 고유 위젯으로(구역 " + section
                                + ", type-tabs T4, V34)");
                    }
                }
            }
        }

        /**
         * V20 옆 패널 화면(README §4.19): 메뉴·장비 고르개·보기가 없고 필수 인자 하나만 받는다 — 화면은 누른 값 하나를
         * 그 인자로 넘겨 연다. 메뉴가 있으면 인자 없이 열려 모든 위젯이 비거나 전체 값을 보인다.
         */
        void checkDrawerShape(JsonNode board, String where) {
            if (board.has("menu") || board.path("device_selector").asBoolean(false)) {
                throw new IllegalStateException(where + ": drawer 화면에는 menu·device_selector를 두지 않는다(V20)");
            }
            JsonNode params = board.path("params");
            if (params.size() != 1 || !params.get(0).path("required").asBoolean(false)) {
                throw new IllegalStateException(where + ": drawer 화면은 필수 인자 하나만 받는다(V20)");
            }
        }

        /**
         * V16 보기(README §4.16): 통합 보기 하나가 가장 작은 {@code order}(첫 탭·기본 보기), 보기 ID·{@code order} 유일,
         * 장비 유형 보기의 유형이 사전에 있고 화면 유형 안, {@code badge} 위젯이 {@code stat}. 보기마다 배치는 V8·V17로 본다.
         */
        List<Placement> checkViews(JsonNode board, List<String> boardTypes, Map<String, JsonNode> widgets, String where) {
            List<Placement> out = new ArrayList<>();
            Set<String> ids = new HashSet<>();
            Set<Integer> orders = new HashSet<>();
            String integrated = null;
            int integratedOrder = Integer.MAX_VALUE;
            int minOrder = Integer.MAX_VALUE;
            int vi = 0;
            for (JsonNode view : board.path("views")) {
                String vWhere = where + " / views[" + vi++ + "]";
                String viewId = Content.requireText(view, "id", vWhere);
                vWhere = where + " / views." + viewId;
                if (!ids.add(viewId)) {
                    throw new IllegalStateException(vWhere + ": 보기 ID '" + viewId + "'이 두 번 나온다(V16)");
                }
                int order = view.path("order").asInt();
                if (!orders.add(order)) {
                    throw new IllegalStateException(vWhere + ": 보기 order " + order + "가 두 번 나온다(V16)");
                }
                minOrder = Math.min(minOrder, order);
                String group = Content.requireText(view, "group", vWhere);
                List<String> viewTypes = new ArrayList<>();
                view.path("device_types").forEach(d -> viewTypes.add(d.asText()));
                if ("integrated".equals(group)) {
                    if (integrated != null) {
                        throw new IllegalStateException(vWhere + ": 통합 보기가 둘이다('" + integrated + "')(V16)");
                    }
                    if (!viewTypes.isEmpty()) {
                        throw new IllegalStateException(vWhere + ": 통합 보기에는 device_types를 두지 않는다(V16)");
                    }
                    integrated = viewId;
                    integratedOrder = order;
                } else if ("device_type".equals(group)) {
                    if (viewTypes.isEmpty()) {
                        throw new IllegalStateException(vWhere + ": 장비 유형 보기에는 device_types가 있어야 한다(V16)");
                    }
                    for (String t : viewTypes) {
                        if (registry.deviceTypes().byName(t).isEmpty()) {
                            throw new IllegalStateException(vWhere + " / device_types: dictionaries/device-type.json에 없는 장비 유형 '"
                                    + t + "'(V16)");
                        }
                        if (!boardTypes.isEmpty() && !boardTypes.contains(t)) {
                            throw new IllegalStateException(vWhere + " / device_types: '" + t + "'이 화면의 device_types "
                                    + boardTypes + "에 없다(V16)");
                        }
                    }
                } else {
                    throw new IllegalStateException(vWhere + " / group: 모르는 갈래 '" + group + "'(V16)");
                }
                JsonNode badge = view.get("badge");
                if (badge != null && !badge.isNull()) {
                    String badgeWidget = Content.requireText(badge, "widget", vWhere + " / badge");
                    JsonNode w = widgets.get(badgeWidget);
                    if (w == null) {
                        throw new IllegalStateException(vWhere + " / badge: 없는 위젯 '" + badgeWidget + "'(V16)");
                    }
                    if (!"stat".equals(w.path("viz").path("kind").asText())) {
                        throw new IllegalStateException(vWhere + " / badge: 위젯 '" + badgeWidget + "'이 stat이 아니다 — 머리 숫자는 값 하나다(V16)");
                    }
                    JsonNode badgeBaseline = w.path("viz").get("baseline");
                    if ("outside_baseline".equals(badge.path("when").asText())
                            && (badgeBaseline == null || badgeBaseline.isNull())) {
                        throw new IllegalStateException(vWhere + " / badge: when outside_baseline의 위젯 '" + badgeWidget
                                + "'에 viz.baseline이 없다 — 벗어남을 판정할 띠가 없다(V22)");
                    }
                    String badgeScope = w.path("scope").path("device_type").asText("");
                    List<String> badgeTypes = viewTypes.isEmpty() ? boardTypes : viewTypes;
                    if (!badgeScope.isEmpty() && !badgeTypes.isEmpty() && !badgeTypes.contains(badgeScope)) {
                        throw new IllegalStateException(vWhere + " / badge: 위젯 '" + badgeWidget + "'의 장비 유형 '" + badgeScope
                                + "'이 보기 유형 " + badgeTypes + "에 없다 — 늘 0이다(V16)");
                    }
                }
                out.addAll(checkLayout(view.path("layout"), vWhere + " / layout",
                        viewTypes.isEmpty() ? boardTypes : viewTypes, boardTypes, group, widgets));
            }
            if (integrated == null) {
                throw new IllegalStateException(where + " / views: 통합 보기(group integrated)가 하나 있어야 한다 — 첫 탭·기본 보기(V16)");
            }
            if (integratedOrder != minOrder) {
                throw new IllegalStateException(where + " / views." + integrated + ": 통합 보기의 order가 가장 작아야 한다 — 첫 탭·기본 보기(V16)");
            }
            return out;
        }

        /**
         * 배치 하나(화면 또는 보기)의 자리들. V8: 위젯이 있고, 격자 안·겹치지 않음, 위젯 {@code scope.device_type}이 이 자리의
         * 유형 안. V17(보기에서만): 통합 위젯은 장비 유형 보기에 {@code global} 자리로만, 유형별 위젯은 통합 보기에 두지 않는다 —
         * 유형으로 거른 통합 값은 뜻이 없고, 통합 보기의 유형별 위젯은 그 유형 값을 "전체"처럼 보인다.
         *
         * @param itemTypes   자리의 위젯 유형이 들어야 할 목록(보기 유형, 통합 보기·화면이면 화면 유형). 비면 보지 않는다
         * @param globalTypes {@code global} 자리의 목록(유형 거르기가 붙지 않으므로 화면 유형)
         * @param viewGroup   보기 갈래. 보기가 아니면 null
         */
        List<Placement> checkLayout(JsonNode layout, String where, List<String> itemTypes, List<String> globalTypes,
                                    String viewGroup, Map<String, JsonNode> widgets) {
            // 장비 상태 원천은 조건을 받지 않으므로(README §4.2) 인자·화면 조건 검사에서 뺀다(allowed = null).
            boolean[][] grid = new boolean[100 + 12][GRID_COLUMNS];
            List<Placement> out = new ArrayList<>();
            int li = 0;
            for (JsonNode item : layout.path("items")) {
                String iWhere = where + ".items[" + li++ + "]";
                String widgetId = Content.requireText(item, "widget", iWhere);
                JsonNode widget = widgets.get(widgetId);
                if (widget == null) {
                    throw new IllegalStateException(iWhere + ": 없는 위젯 '" + widgetId + "'(V8)");
                }
                boolean global = item.path("global").asBoolean(false);
                List<String> types = global ? globalTypes : itemTypes;
                String scoped = widget.path("scope").path("device_type").asText("");
                if (!scoped.isEmpty() && !types.isEmpty() && !types.contains(scoped)) {
                    throw new IllegalStateException(iWhere + ": 위젯 '" + widgetId + "'의 장비 유형 '" + scoped
                            + "'이 " + (viewGroup == null ? "화면" : "보기") + "의 device_types " + types + "에 없다 — 늘 빈 결과다(V8)");
                }
                String group = groupOf(widget);
                boolean alerts = "alerts".equals(widget.path("source").path("kind").asText());
                if (alerts && "device_type".equals(viewGroup) && !global) {
                    checkAlertsPlacement(widget, types, iWhere);
                }
                if ("integrated".equals(viewGroup) && "device_type".equals(group)) {
                    throw new IllegalStateException(iWhere + ": 장비 유형별 위젯 '" + widgetId + "'은 통합 보기에 두지 않는다(V17)");
                }
                if ("device_type".equals(viewGroup) && "integrated".equals(group) && !global) {
                    throw new IllegalStateException(iWhere + ": 통합 위젯 '" + widgetId + "'은 장비 유형 보기에 global 자리로만 둔다(V17)");
                }
                if (global && viewGroup == null) {
                    throw new IllegalStateException(iWhere + ": global은 보기가 있는 화면(tabs·selector)의 자리에만 뜻이 있다(V16)");
                }
                if (global && !where.contains(" / views.")) {
                    // 탭 보드(README §4.34): 화면 device_types(§4.2 1번)는 정적이라 자리에서 풀 수 없다 — 그 정보는 통합 탭에 둔다.
                    throw new IllegalStateException(iWhere + ": 탭 보드에는 global 자리를 두지 않는다(V34)");
                }
                place(grid, item, iWhere);
                // 장비 상태·끊긴 시간 원천은 IR이 아니라 필드 전제(allowed)를 보지 않는다.
                String placedKind = widget.path("source").path("kind").asText();
                boolean status = "device_status".equals(placedKind) || "device_outages".equals(placedKind)
                        || "alert_summary".equals(placedKind);
                out.add(new Placement(iWhere, item, status || alerts ? null : allowedFor(widget, iWhere)));
            }
            return out;
        }

        /**
         * V8 인자(README §4.10 ①②): 필드마다 배치된 위젯 하나 이상이 쓸 수 있고(아무도 못 쓰면 오타다), 쓸 수 있는 곳의
         * 타입이 인자 타입과 맞는다.
         */
        void checkParamFields(JsonNode param, String pWhere, Collection<Allowed> placed) {
            String type = Content.requireText(param, "type", pWhere);
            for (JsonNode f : param.path("fields")) {
                String name = f.asText();
                if (INJECTED_FIELDS.contains(name)) {
                    throw new IllegalStateException(pWhere + " / fields: '" + name + "'은 실행 계층이 주입한다(SC-N6, V3)");
                }
                boolean used = false;
                for (Allowed a : placed) {
                    if (!a.contains(name)) {
                        continue;
                    }
                    used = true;
                    List<String> types = a.fields().get(name);
                    if (!compatible(type, types)) {
                        throw new IllegalStateException(pWhere + ": 인자 타입 " + type + "이 필드 '" + name + "'(" + types
                                + ")와 맞지 않는다(V8)");
                    }
                }
                if (!used) {
                    throw new IllegalStateException(pWhere + " / fields: '" + name + "'을 쓸 수 있는 위젯이 이 화면에 없다"
                            + "(README §4.10 ②, V8)");
                }
            }
        }

        /** V3 화면 filter: 배치된 **모든** 위젯이 쓸 수 있는 이름(교집합). 배치된 위젯이 없으면 공통 필드. */
        Allowed sharedFields(Collection<Allowed> placed, String where) {
            Allowed common = allowedFields(null, where);
            if (placed.isEmpty()) {
                return common;
            }
            Map<String, List<String>> shared = null;
            for (Allowed a : placed) {
                if (shared == null) {
                    shared = new LinkedHashMap<>(a.fields());
                } else {
                    shared.keySet().retainAll(a.fields().keySet());
                }
            }
            // 레코드 위젯만이면 오류 문구(별칭·카테고리 안내)를 그대로 쓰도록 records로 둔다.
            boolean allRecords = placed.stream().allMatch(Allowed::records);
            return new Allowed(allRecords ? IrSources.RECORDS : "화면의 모든 위젯", shared, null);
        }

        /** V8: 격자 안, 겹치지 않음. */
        static void place(boolean[][] grid, JsonNode item, String where) {
            int x = item.path("x").asInt();
            int y = item.path("y").asInt();
            int w = item.path("w").asInt();
            int h = item.path("h").asInt();
            if (x < 0 || w < 1 || x + w > GRID_COLUMNS || y < 0 || h < 1 || y + h > grid.length) {
                throw new IllegalStateException(where + ": 격자 밖이다(x+w ≤ " + GRID_COLUMNS + ")(V8)");
            }
            for (int r = y; r < y + h; r++) {
                for (int c = x; c < x + w; c++) {
                    if (grid[r][c]) {
                        throw new IllegalStateException(where + ": 다른 위젯과 겹친다(줄 " + r + ", 칸 " + c + ")(V8)");
                    }
                    grid[r][c] = true;
                }
            }
        }
    }
}
