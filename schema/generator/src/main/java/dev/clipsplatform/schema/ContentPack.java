package dev.clipsplatform.schema;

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
import java.util.stream.Stream;

/**
 * 콘텐츠 팩(위젯·화면·상수, {@code schema/content/})의 **뜻** 검사 (작업 S6).
 *
 * <p>모양(JSON Schema, IR 포함)은 {@code spec/verify}의 Go 테스트가 본다. 여기서는 스키마 레지스트리를
 * 알아야 하는 규칙만 본다 — spec/content/README.md §5의 V1~V20: 파일 이름 = id, 범위의 이름이 사전에 있다,
 * 쓰는 필드가 그 범위에서 쓸 수 있는 이름이다, 그리는 법·드릴다운이 가리키는 결과 칸이 있다,
 * 드릴다운 대상 화면과 인자가 있다, 배치가 격자 안에서 겹치지 않는다, 보기·갈래·누르기 동작·개체 사전(S11-IA, A17) 등.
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

    /**
     * 시간 축 부품. S11의 히트맵·전중후 비교·겹쳐 그리기도 시계열 원천만 받는다(spec/content/README.md §4.25·§4.26).
     * S11 칸의 뜻 검사(V21~V28)는 A 후속이다 — 여기서는 새 부품이 옛 규칙에 걸려 거절되지 않게만 한다.
     */
    private static final Set<String> TIME_VIZ = Set.of("line", "stacked_bar", "mirror_area",
            "heatmap_week", "phase_compare", "layers");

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
                + "원천: content/constants.json, content/widgets/*.json, content/boards/*.json. 생성기 뜻 검사(V1~V20)를 통과한 원천을 "
                + "그대로 담는다(키 = id, 정렬). entities = constants.json의 개체 사전(README §4.19). "
                + "장비 유형·모듈 이름 → 코드 풀이는 server가 요청 때 한다. "
                + "pack_version = 원천 전체({\"boards\",\"constants\",\"widgets\"} 객체)의 RFC 8785 정규화 바이트의 SHA-256.");
        out.put("schema_version", schemaVersion);
        out.put("pack_version", packVersion());
        out.set("constants", constantsMap().deepCopy());
        // H16 server가 묶음의 최상위 entities를 개체 사전으로 읽는다(README §7). 상수 파일의 entities 그대로, 종류 순.
        out.set("entities", entitiesMap().deepCopy());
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
        ObjectNode out = Content.newObject();
        if (constants == null) {
            return out;
        }
        Map<String, JsonNode> sorted = new TreeMap<>();
        constants.path("entities").properties().forEach(e -> sorted.put(e.getKey(), e.getValue()));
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
                registry, index);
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
        Checker checker = new Checker(registry, index, constants, IrSources.forSchemaDir(registry.schemaDir()));
        Map<String, JsonNode> widgetById = checker.byId(widgets, "widgets");
        Map<String, JsonNode> boardById = checker.byId(boards, "boards");
        checker.checkConstants();
        widgetById.forEach((id, widget) -> checker.checkWidget(id, widget, boardById));
        Map<String, String> menuSlots = new HashMap<>();
        boardById.forEach((id, board) -> checker.checkBoard(id, board, widgetById, menuSlots));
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

    /** 개체 종류 하나(README §4.19). {@code page}가 없으면 빈 문자열. {@code where}는 오류 문구용 자리. */
    record Entity(String kind, String type, List<String> fields, String drawer, String page, String where) {
    }

    /** 화면 모양(README §4.16). 없으면 {@code page}. */
    static String presentationOf(JsonNode board) {
        return board.path("presentation").asText("page");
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

        Checker(Registry registry, FieldIndex index, JsonNode constants, IrSources sources) {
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
            Allowed allowed = allowedFor(widget, where);
            List<String> columns = switch (kind) {
                case "stats" -> statsColumns(source, where + " / source", allowed);
                case "search" -> searchColumns(source, where + " / source", allowed);
                case "device_status" -> DEVICE_STATUS_COLUMNS;
                default -> throw new IllegalStateException(where + ": 모르는 원천 종류 '" + kind + "'");
            };
            checkRequires(widget.get("requires"), where);
            JsonNode viz = Content.requireNode(widget, "viz", where);
            // 그리는 법·드릴다운이 가리키는 칸은 화면이 계산한 뒤의 표다(S10: derive, row_count).
            List<String> drawn = drawnColumns(viz, source, kind, columns, where + " / viz");
            checkViz(viz, source, kind, drawn, where + " / viz");
            checkRefLines(viz, columns, where + " / viz");
            checkGroup(widget, where);
            JsonNode drill = widget.get("drilldown");
            if (drill != null && !drill.isNull()) {
                checkDrilldown(drill, source, kind, drawn, allowed, boards, where + " / drilldown");
                checkActions(drill, source, kind, viz, allowed, where + " / drilldown");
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
            JsonNode source = widget.path("source");
            String from = source.path("from").asText(IrSources.RECORDS);
            if (IrSources.RECORDS.equals(from)) {
                return allowedFields(widget.get("scope"), where);
            }
            IrSources.Source s = sources.require(from, where + " / source / from");
            JsonNode scope = widget.get("scope");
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
                if (scalar.equals(literalType) || "int64".equals(literalType) && "int32".equals(scalar)) {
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
            for (String path : List.of("value/column", "series", "row", "bar", "start", "end", "label", "x", "y",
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
            List<Placement> placements = viewed
                    ? checkViews(board, deviceTypes, widgets, where)
                    : checkLayout(board.path("layout"), where + " / layout", deviceTypes, deviceTypes, null, widgets);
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
                if ("integrated".equals(viewGroup) && "device_type".equals(group)) {
                    throw new IllegalStateException(iWhere + ": 장비 유형별 위젯 '" + widgetId + "'은 통합 보기에 두지 않는다(V17)");
                }
                if ("device_type".equals(viewGroup) && "integrated".equals(group) && !global) {
                    throw new IllegalStateException(iWhere + ": 통합 위젯 '" + widgetId + "'은 장비 유형 보기에 global 자리로만 둔다(V17)");
                }
                if (global && viewGroup == null) {
                    throw new IllegalStateException(iWhere + ": global은 보기가 있는 화면(tabs·selector)의 자리에만 뜻이 있다(V16)");
                }
                place(grid, item, iWhere);
                boolean status = "device_status".equals(widget.path("source").path("kind").asText());
                out.add(new Placement(iWhere, item, status ? null : allowedFor(widget, iWhere)));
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
