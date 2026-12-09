package dev.clipsplatform.data.query.content;

// 콘텐츠 화면 펼치기 (작업 H14). 계약: spec/openapi/content.yaml(BoardListResponse·Board·Widget),
// 규칙: spec/content/README.md §4.1(펼치기)·§4.2(조립 순서)·§4.5(사용 가능 여부)·§4.7(새로고침),
// S8 §4.10(인자 적용 필드 param_fields)·§4.11(원천 from → IR source), S10 §4.12(derive where 상수)·§4.14(routes).
//
// 왜 data 계층인가(ADR-0001): 콘텐츠 해석은 검색 프리셋·사전(catalog)과 같은 "스키마 콘텐츠를 질의 계약(IR)으로 바꾸는"
// 데이터 플랫폼 일이다. 결과는 IR 틀이고 실행은 기존 실행 API가 한다(SC-D6). HTTP 모양(파라미터·ETag)만 app 계층
// (app-visibility-search)이 맡는다. 장비 대장은 인터페이스(RegisteredDeviceTypes)로 받아 data-query가 DB를 모른다.
//
// 장비 중립(ADR-0009): 이 클래스에는 장비 유형·카테고리·모듈 이름이 없다. 이름 → 코드는 표시용 사전(device_type,
// module_id)으로만 푼다.

import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.catalog.DisplayDictionary;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.ir.IrSchema;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.query.source.AttackSource;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 콘텐츠 화면 목록과 화면 하나를 펼친다. 만든 뒤에는 불변이고, 요청마다 읽는 구성요소({@link FieldRegistry},
 * {@link RegisteredDeviceTypes})가 스레드 안전하므로 스레드 안전하다.
 *
 * <p><b>무엇을 언제 하는가.</b> 테넌트·실행 상태와 무관한 부분(이름 → 코드, 상수 풀기, §4.2 1~4 합치기, 새로고침 고르기)은
 * 만들 때 한 번 한다. 콘텐츠는 빌드 산출물이라 여기서 어긋나면 기동이 실패한다. 요청마다 하는 것은 화면의
 * {@code enabled}(테넌트 장비 대장)와 위젯의 {@code availability}(필드 레지스트리는 실행 중 사용자 로그 유형으로 늘 수
 * 있다)뿐이다.
 */
public final class ContentBoards {

    /** content.yaml {@code MenuSection} — 목록 정렬 순서이기도 하다(dashboard → monitor → analysis → report). */
    public static final List<String> MENU_SECTIONS = List.of("dashboard", "monitor", "analysis", "report");

    /** content.yaml {@code DisabledReason}. */
    static final String NO_REGISTERED_DEVICE = "no_registered_device";

    /** content.yaml {@code WidgetAvailability.reasons[].code}. */
    static final String CAPABILITY_MISSING = "capability_missing";
    static final String FIELD_MISSING = "field_missing";

    /** content.yaml {@code WidgetAvailability.reasons.maxItems}·{@code detail.maxLength}. */
    private static final int MAX_REASONS = 16;
    private static final int MAX_DETAIL = 256;

    /** spec/content/README.md §4.5 {@code requires} 값의 앞부분. */
    private static final String REQUIRES_METRIC = "ir.metric.";
    private static final String REQUIRES_STORE_CATEGORY = "store.category.";

    /** IR 버전. 콘텐츠 팩 버전과 따로 움직인다(spec/content/README.md §8). */
    private static final String IR_VERSION = "v0";

    /** 질의 조건이 되는 헤더·공통 필드 이름(spec/content/README.md §4.2 표 — 계약이 정한 이름이다). */
    private static final String DEVICE_TYPE = "device_type";
    private static final String CATEGORY = "category";
    private static final String MODULE_ID = "module_id";

    private final String packVersion;
    private final List<Board> boards;
    private final Map<String, Board> byId;
    private final FieldRegistry fields;
    private final Capabilities capabilities;
    private final Optional<Set<String>> storedCategories;
    private final RegisteredDeviceTypes registered;

    /**
     * @param pack 콘텐츠 팩 묶음
     * @param dictionaries 장비 유형·모듈 이름 → 코드 사전
     * @param fields 지금 쓸 수 있는 필드(별칭 포함). {@code field_missing}을 판단한다
     * @param capabilities 화면이 위젯 질의를 보낼 기본 엔진의 capability. IR 지표 지원을 판단한다
     * @param storedCategories 기본 엔진이 원본을 저장하는 카테고리. 모르면 빈 값 — {@code store.category.*}를 막지 않는다
     * @param registered 테넌트의 등록 장비 유형
     * @throws IllegalStateException 콘텐츠가 사전·상수와 어긋난다(없는 장비 유형·모듈·상수·위젯)
     */
    public ContentBoards(ContentPack pack, DisplayDictionaries dictionaries, FieldRegistry fields,
            Capabilities capabilities, Optional<Set<String>> storedCategories, RegisteredDeviceTypes registered) {
        this.packVersion = pack.packVersion();
        this.fields = fields;
        this.capabilities = capabilities;
        this.storedCategories = storedCategories.map(Set::copyOf);
        this.registered = registered;
        Expander expander = new Expander(pack, dictionaries, fields);
        List<Board> built = new ArrayList<>();
        for (JsonObject board : pack.boards().values()) {
            built.add(expander.board(board));
        }
        built.sort(Comparator.comparingInt(ContentBoards::sectionRank)
                .thenComparingLong(board -> board.menu().map(Menu::order).orElse(0L))
                .thenComparing(Board::id));
        this.boards = List.copyOf(built);
        Map<String, Board> index = new HashMap<>();
        for (Board board : built) {
            index.put(board.id(), board);
        }
        this.byId = Map.copyOf(index);
    }

    /** 콘텐츠 팩 버전. */
    public String packVersion() {
        return packVersion;
    }

    /**
     * {@code GET /api/v1/content/boards}의 본문({@code BoardListResponse}).
     *
     * @param section 메뉴 구역. 있으면 그 구역의 메뉴 화면만, 없으면 메뉴 없는 화면까지 전부
     * @param tenantId 호출자 테넌트. {@code enabled}를 그 테넌트 대장으로 계산한다
     */
    public JsonObject list(Optional<String> section, long tenantId) {
        Optional<Set<Long>> codes = registered.codes(tenantId);
        List<Json> items = new ArrayList<>();
        for (Board board : boards) {
            if (section.isPresent() && !board.menu().map(menu -> menu.section().equals(section.get())).orElse(false)) {
                continue;
            }
            JsonObject.Builder item = JsonObject.builder();
            summary(item, board, codes);
            items.add(item.build());
        }
        return JsonObject.builder().put("pack_version", packVersion).put("items", JsonArray.of(items)).build();
    }

    /**
     * {@code GET /api/v1/content/boards/{id}}의 본문({@code Board}).
     *
     * @param id 화면 ID. 모양 검사는 호출자가 했다
     * @return 없는 화면이면 빈 값({@code 404})
     */
    public Optional<JsonObject> board(String id, long tenantId) {
        Board board = byId.get(id);
        if (board == null) {
            return Optional.empty();
        }
        JsonObject.Builder out = JsonObject.builder().put("pack_version", packVersion).put("id", board.id())
                .put("spec_ref", nullable(board.specRef()));
        summaryAfterId(out, board, registered.codes(tenantId));
        out.put("device_selector", board.deviceSelector())
                .put("time", board.time())
                .put("refresh_s", board.refreshSeconds())
                .put("params", board.params())
                .put("layout", board.layout());
        JsonObject.Builder widgets = JsonObject.builder();
        for (Widget widget : board.widgets()) {
            widgets.put(widget.id(), widget(widget));
        }
        out.put("widgets", widgets.build());
        return Optional.of(out.build());
    }

    // ------------------------------------------------------------------ 요청마다

    private void summary(JsonObject.Builder out, Board board, Optional<Set<Long>> codes) {
        out.put("id", board.id());
        summaryAfterId(out, board, codes);
    }

    private void summaryAfterId(JsonObject.Builder out, Board board, Optional<Set<Long>> codes) {
        out.put("title", board.title()).put("description", nullable(board.description()));
        out.put("menu", board.menu().map(menu -> (Json) JsonObject.builder().put("section", menu.section())
                .put("order", menu.order()).put("label", menu.label()).build()).orElse(JsonNull.INSTANCE));
        List<Json> types = new ArrayList<>();
        for (DeviceTypeRef type : board.deviceTypes()) {
            types.add(JsonObject.builder().put("code", type.code()).put("name", type.name())
                    .put("display_name", type.displayName()).build());
        }
        out.put("device_types", JsonArray.of(types));
        boolean enabled = enabled(board, codes);
        out.put("enabled", enabled).put("disabled_reason", enabled ? JsonNull.INSTANCE : Json.of(NO_REGISTERED_DEVICE));
    }

    /**
     * SC-D4: 화면에 장비 유형이 있고 테넌트에 그 유형의 삭제되지 않은 장비가 하나도 없으면 흐린다. 장비 유형이 없는
     * 화면(Dashboard)과 대장을 모르는 server는 늘 enabled다.
     */
    private static boolean enabled(Board board, Optional<Set<Long>> codes) {
        if (board.deviceTypes().isEmpty() || codes.isEmpty()) {
            return true;
        }
        for (DeviceTypeRef type : board.deviceTypes()) {
            if (codes.get().contains(type.code())) {
                return true;
            }
        }
        return false;
    }

    private JsonObject widget(Widget widget) {
        return JsonObject.builder().put("id", widget.id()).put("spec_ref", nullable(widget.specRef()))
                .put("title", widget.title()).put("question", widget.question()).put("basis", nullable(widget.basis()))
                .put("availability", availability(widget)).put("source", widget.source()).put("viz", widget.viz())
                .put("drilldown", widget.drilldown()).build();
    }

    /** spec/content/README.md §4.5. 순서: IR 지표 → requires → 필드. 같은 이유는 한 번만 적는다. */
    private JsonObject availability(Widget widget) {
        Set<String> capabilityReasons = new LinkedHashSet<>();
        widget.from().ifPresent(from -> {
            // §4.5·§4.11: 원천(S8)을 엔진이 못 하면(query-engine.md §5.10 sources) 막는다 — 틀린 원천으로 조용히 읽지 않게.
            if (!capabilities.sources().contains(from)) {
                capabilityReasons.add("IR 원천 " + from + "을(를) 지금 엔진이 실행하지 못한다");
            }
        });
        for (String op : widget.metricOps()) {
            if (!capabilities.metricOps().contains(op)) {
                capabilityReasons.add("IR 지표 " + op + "를 지금 엔진이 실행하지 못한다");
            }
        }
        for (String requirement : widget.requires()) {
            missingRequirement(requirement).ifPresent(capabilityReasons::add);
        }
        List<Json> reasons = new ArrayList<>();
        for (String detail : capabilityReasons) {
            reasons.add(reason(CAPABILITY_MISSING, detail));
        }
        for (String field : widget.fields()) {
            // 원천 attacks의 칸은 필드 레지스트리가 아니라 spec/ir/sources.json이 정한다(생성기 V3가 검사했다). 그 목록은
            // server가 코드로 들고 있어(AttackSource) 실행 중 바뀌지 않는다 — 레지스트리만 요청마다 본다.
            if (widget.from().isEmpty() && fields.find(field).isEmpty()) {
                reasons.add(reason(FIELD_MISSING, "필드 " + field + "가 지금 스키마 레지스트리에 없다"));
            } else if (widget.from().filter(Source.ATTACKS.wireName()::equals).isPresent()
                    && AttackSource.REGISTRY.find(field).isEmpty()) {
                reasons.add(reason(FIELD_MISSING, "필드 " + field + "가 원천 attacks에 없다"));
            }
        }
        List<Json> shown = reasons.size() > MAX_REASONS ? reasons.subList(0, MAX_REASONS) : reasons;
        return JsonObject.builder().put("state", reasons.isEmpty() ? "available" : "unavailable")
                .put("reasons", JsonArray.of(shown)).build();
    }

    private Optional<String> missingRequirement(String requirement) {
        if (requirement.startsWith(REQUIRES_METRIC)) {
            String op = requirement.substring(REQUIRES_METRIC.length());
            return capabilities.metricOps().contains(op) ? Optional.empty()
                    : Optional.of("IR 지표 " + op + "를 지금 엔진이 실행하지 못한다");
        }
        if (requirement.startsWith(REQUIRES_STORE_CATEGORY)) {
            String category = requirement.substring(REQUIRES_STORE_CATEGORY.length());
            boolean missing = storedCategories.map(stored -> !stored.contains(category)).orElse(false);
            return missing ? Optional.of("카테고리 " + category + "의 로그를 지금 저장하지 않는다") : Optional.empty();
        }
        // 콘텐츠가 server보다 새 기능을 요구한다(생성기 V9 목록 밖). 할 수 있다고 가정하지 않는다.
        return Optional.of("이 server가 모르는 기능이다: " + requirement);
    }

    private static Json reason(String code, String detail) {
        String text = detail.length() > MAX_DETAIL ? detail.substring(0, MAX_DETAIL) : detail;
        return JsonObject.builder().put("code", code).put("detail", text).build();
    }

    private static int sectionRank(Board board) {
        // 메뉴 없는 화면(드릴다운 전용)은 맨 뒤, id 순(content.yaml listContentBoards).
        return board.menu().map(menu -> MENU_SECTIONS.indexOf(menu.section())).orElse(MENU_SECTIONS.size());
    }

    private static Json nullable(Optional<String> value) {
        return value.map(Json::of).orElse(JsonNull.INSTANCE);
    }

    // ------------------------------------------------------------------ 만들 때 한 번

    private record Menu(String section, long order, String label) {
    }

    private record DeviceTypeRef(long code, String name, String displayName) {
    }

    /** 펼친 화면. JSON 값은 응답에 그대로 쓰는 부분이다. */
    private record Board(String id, Optional<String> specRef, String title, Optional<String> description,
            Optional<Menu> menu, List<DeviceTypeRef> deviceTypes, boolean deviceSelector, JsonObject time,
            long refreshSeconds, JsonArray params, JsonObject layout, List<Widget> widgets) {
    }

    /**
     * 펼친 위젯(한 화면 맥락). 같은 위젯도 화면마다 조건(§4.2 1·2)이 달라 화면마다 따로 만든다.
     *
     * @param metricOps 질의가 쓰는 IR 지표 연산(선 이름)
     * @param fields 질의가 쓰는 필드 이름(조건·집계·정렬·투영)
     */
    private record Widget(String id, Optional<String> specRef, String title, String question, Optional<String> basis,
            JsonObject source, JsonObject viz, Json drilldown, List<String> requires, Set<String> metricOps,
            Set<String> fields, Optional<String> from, Optional<Scope> scope) {
    }

    /**
     * 위젯이 쓸 수 있는 필드의 범위(V3, §4.10). 원천 레코드 위젯만 있다 — 장비 상태 원천은 인자를 받지 않고, 원천
     * {@code attacks}의 칸은 레지스트리 밖(AttackSource)이다.
     *
     * @param category {@code scope.category}, 없으면 {@code scope.module}의 카테고리
     * @param module {@code scope.module}
     */
    private record Scope(Optional<String> category, Optional<String> module) {
    }

    /** 원천 JSON → 펼친 값. 만들 때만 쓰는 도우미다. */
    private static final class Expander {

        private final ContentPack pack;
        private final FieldRegistry registry;
        private final Map<String, DeviceTypeRef> deviceTypes = new HashMap<>();
        private final Map<String, Long> modules = new HashMap<>();
        private final Map<String, String> moduleCategories = new HashMap<>();

        Expander(ContentPack pack, DisplayDictionaries dictionaries, FieldRegistry registry) {
            this.pack = pack;
            this.registry = registry;
            DisplayDictionary types = dictionaries.find(DEVICE_TYPE)
                    .orElseThrow(() -> new IllegalStateException("표시용 사전에 device_type이 없다"));
            for (Json item : types.entries().items()) {
                JsonObject entry = (JsonObject) item;
                long code = number(entry, "code", "device_type 사전");
                String label = text(entry, "label", "device_type 사전");
                String display = optionalText(entry, "display_name").orElse(label);
                deviceTypes.put(label, new DeviceTypeRef(code, label, display));
            }
            dictionaries.find(MODULE_ID).ifPresent(dictionary -> {
                for (Json item : dictionary.entries().items()) {
                    JsonObject entry = (JsonObject) item;
                    String key = text(entry, "label", "module_id 사전");
                    modules.put(key, number(entry, "code", "module_id 사전"));
                    optionalText(entry, "category").ifPresent(category -> moduleCategories.put(key, category));
                }
            });
        }

        Board board(JsonObject source) {
            String id = text(source, "id", "화면");
            String where = "화면 " + id;
            List<JsonObject> boardParams = new ArrayList<>();
            if (source.find("params").isPresent()) {
                for (Json json : array(source, "params", where)) {
                    boardParams.add(object(json, where + ".params"));
                }
            }
            Optional<Menu> menu = source.find("menu").filter(JsonObject.class::isInstance).map(json -> {
                JsonObject m = (JsonObject) json;
                String section = text(m, "section", where + ".menu");
                if (!MENU_SECTIONS.contains(section)) {
                    throw new IllegalStateException(where + ": 모르는 메뉴 구역 " + section);
                }
                return new Menu(section, number(m, "order", where + ".menu"),
                        optionalText(m, "label").orElseGet(() -> text(source, "title", where)));
            });
            List<DeviceTypeRef> types = new ArrayList<>();
            for (String name : texts(source, "device_types", where)) {
                DeviceTypeRef type = deviceTypes.get(name);
                if (type == null) {
                    // 사용자 정의 장비 유형은 내장 화면 이름에 없다(README §4.1). 내장 사전에 없으면 콘텐츠·server가 어긋났다.
                    throw new IllegalStateException(where + ": device_type 사전에 없는 장비 유형 " + name);
                }
                types.add(type);
            }
            // §4.2 1·2: 화면 장비 유형, 화면 조건.
            List<Json> boardConditions = new ArrayList<>();
            if (!types.isEmpty()) {
                List<Json> values = new ArrayList<>();
                for (DeviceTypeRef type : types) {
                    values.add(int64(type.code()));
                }
                boardConditions.add(JsonObject.builder().put("op", "in").put("field", DEVICE_TYPE)
                        .put("values", JsonArray.of(values)).build());
            }
            boardConditions.addAll(conditions(source, "filter", where));
            long boardRefresh = optionalNumber(source, "refresh_s").orElse(0L);

            JsonObject layoutSource = object(source.find("layout").orElse(null), where + ".layout");
            List<Json> items = new ArrayList<>();
            Map<String, Widget> widgets = new LinkedHashMap<>();
            for (Json json : array(layoutSource, "items", where + ".layout")) {
                JsonObject item = object(json, where + ".layout.items");
                String widgetId = text(item, "widget", where + ".layout.items");
                JsonObject widget = pack.widgets().get(widgetId);
                if (widget == null) {
                    throw new IllegalStateException(where + ": 없는 위젯 " + widgetId);
                }
                // §4.7: 자리 값 → 위젯 값 → 화면 값 → 0.
                long refresh = optionalNumber(item, "refresh_s")
                        .or(() -> optionalNumber(widget, "refresh_s")).orElse(boardRefresh);
                Widget expanded = widgets.computeIfAbsent(widgetId, ignored -> widget(widget, boardConditions));
                JsonObject.Builder out = JsonObject.builder().put("widget", widgetId).put("x", number(item, "x", where))
                        .put("y", number(item, "y", where)).put("w", number(item, "w", where))
                        .put("h", number(item, "h", where)).put("refresh_s", refresh);
                paramFields(boardParams, item, expanded, where).ifPresent(map -> out.put("param_fields", map));
                items.add(out.build());
            }
            JsonObject layout = JsonObject.builder().put("columns", 12).put("items", JsonArray.of(items)).build();
            return new Board(id, optionalText(source, "spec_ref"), text(source, "title", where),
                    optionalText(source, "description"), menu, List.copyOf(types),
                    source.find("device_selector").filter(JsonBool.class::isInstance)
                            .map(v -> ((JsonBool) v).value()).orElse(false),
                    time(source, where), boardRefresh, params(source, where), layout, List.copyOf(widgets.values()));
        }

        /**
         * §4.10: 자리마다 인자별 적용 필드 = {@code p.fields} 중 그 위젯 범위에서 쓸 수 있는 것(원래 순서), {@code ignore_params}면
         * 빈 목록. 화면에 인자가 없거나 장비 상태 원천이면 빠진다. 원천 {@code attacks} 위젯은 spec/ir/sources.json
         * {@code attacks.fields}(AttackSource)가 범위다.
         */
        private Optional<JsonObject> paramFields(List<JsonObject> params, JsonObject item, Widget widget, String where) {
            if (params.isEmpty() || (widget.scope().isEmpty() && widget.from().isEmpty())) {
                return Optional.empty();
            }
            Set<String> ignored = new LinkedHashSet<>(texts(item, "ignore_params", where + ".layout.items"));
            JsonObject.Builder out = JsonObject.builder();
            for (JsonObject param : params) {
                String name = text(param, "name", where + ".params");
                List<Json> applied = new ArrayList<>();
                if (!ignored.contains(name)) {
                    for (String field : texts(param, "fields", where + ".params." + name)) {
                        if (usable(field, widget)) {
                            applied.add(Json.of(field));
                        }
                    }
                }
                out.put(name, JsonArray.of(applied));
            }
            return Optional.of(out.build());
        }

        /**
         * V3: 공통 필드 + 범위 카테고리의 카테고리 필드 + 범위 모듈의 장비 칸. 레지스트리에 없는 이름은 쓸 수 없다. 원천
         * {@code attacks} 위젯은 그 원천의 닫힌 이름 공간(§4.11)이고, server가 모르는 원천이면 쓸 수 있는 필드가 없다.
         */
        private boolean usable(String field, Widget widget) {
            if (widget.from().isPresent()) {
                return widget.from().get().equals(Source.ATTACKS.wireName())
                        && AttackSource.REGISTRY.find(field).isPresent();
            }
            Scope scope = widget.scope().orElseThrow();
            Optional<dev.clipsplatform.data.query.fields.FieldDefinition> found = registry.find(field);
            if (found.isEmpty()) {
                return false;
            }
            var definition = found.get();
            return switch (definition.tier()) {
                case COMMON -> true;
                case CATEGORY -> scope.category().map(definition.categories()::contains).orElse(false);
                case DEVICE -> scope.module().map(definition.modules()::contains).orElse(false);
            };
        }

        private static JsonObject time(JsonObject board, String where) {
            JsonObject time = object(board.find("time").orElse(null), where + ".time");
            return JsonObject.builder().put("default_range", text(time, "default_range", where + ".time"))
                    .put("ranges", time.find("ranges").orElse(JsonArray.of(List.of())))
                    .put("max_range", time.find("max_range").orElse(JsonNull.INSTANCE)).build();
        }

        private static JsonArray params(JsonObject board, String where) {
            List<Json> out = new ArrayList<>();
            if (board.find("params").isEmpty()) {
                return JsonArray.of(out);
            }
            for (Json json : array(board, "params", where)) {
                JsonObject param = object(json, where + ".params");
                String name = text(param, "name", where + ".params");
                out.add(JsonObject.builder().put("name", name).put("label", optionalText(param, "label").orElse(name))
                        .put("type", text(param, "type", where + ".params"))
                        .put("fields", param.find("fields").orElseThrow(
                                () -> new IllegalStateException(where + ".params." + name + "에 fields가 없다")))
                        .put("required", param.find("required").orElse(JsonBool.of(false))).build());
            }
            return JsonArray.of(out);
        }

        private Widget widget(JsonObject source, List<Json> boardConditions) {
            String id = text(source, "id", "위젯");
            String where = "위젯 " + id;
            JsonObject src = object(source.find("source").orElse(null), where + ".source");
            String kind = text(src, "kind", where + ".source");
            // §4.2 3·4: 위젯 범위, 위젯 조건. 1~4를 이 순서로 and로 묶는다.
            List<Json> conditions = new ArrayList<>(boardConditions);
            source.find("scope").filter(JsonObject.class::isInstance)
                    .ifPresent(scope -> conditions.addAll(scope((JsonObject) scope, where)));
            conditions.addAll(conditions(src, "filter", where + ".source"));
            Optional<Json> filter = combine(conditions, where);
            Set<String> metricOps = new TreeSet<>();
            Set<String> usedFields = new LinkedHashSet<>();
            filter.ifPresent(node -> collectFilterFields(node, usedFields));
            JsonObject expanded;
            Optional<String> basis = optionalText(source, "basis");
            // S8 §4.11: 위젯 source.from → IR 루트 source. 없으면 records(생략).
            Optional<String> from = optionalText(src, "from");
            Optional<Scope> scope = Optional.empty();
            if (!kind.equals("device_status") && from.isEmpty()) {
                Optional<JsonObject> scopeObject = source.find("scope").filter(JsonObject.class::isInstance)
                        .map(JsonObject.class::cast);
                Optional<String> module = scopeObject.flatMap(o -> optionalText(o, "module"));
                Optional<String> category = scopeObject.flatMap(o -> optionalText(o, CATEGORY))
                        .or(() -> module.map(moduleCategories::get));
                scope = Optional.of(new Scope(category, module));
            }
            switch (kind) {
                case "stats" -> {
                    JsonObject aggregation = object(src.find("aggregation").orElse(null), where + ".source.aggregation");
                    collectAggregation(aggregation, usedFields, metricOps);
                    JsonObject.Builder request = JsonObject.builder().put("version", IR_VERSION);
                    from.ifPresent(name -> request.put("source", name));
                    filter.ifPresent(node -> request.put("filter", node));
                    request.put("aggregation", aggregation);
                    expanded = JsonObject.builder().put("kind", kind).put("request", request.build())
                            .put("auto_interval", src.find("auto_interval").orElse(JsonBool.of(false)))
                            .put("compare", src.find("compare").orElse(Json.of("none"))).build();
                }
                case "search" -> {
                    JsonObject.Builder request = JsonObject.builder().put("version", IR_VERSION);
                    from.ifPresent(name -> request.put("source", name));
                    filter.ifPresent(node -> request.put("filter", node));
                    src.find("sort").ifPresent(sort -> {
                        request.put("sort", sort);
                        for (Json key : ((JsonArray) sort).items()) {
                            optionalText((JsonObject) key, "field").ifPresent(usedFields::add);
                        }
                    });
                    request.put("limit", number(src, "limit", where + ".source"));
                    src.find("fields").ifPresent(list -> {
                        request.put("fields", list);
                        usedFields.addAll(texts(src, "fields", where));
                    });
                    expanded = JsonObject.builder().put("kind", kind).put("request", request.build()).build();
                }
                case "device_status" -> {
                    // §4.2: 장비 상태 원천에는 조건·기간을 적용하지 않는다(그 API에 인자가 없다).
                    usedFields.clear();
                    JsonObject.Builder query = JsonObject.builder();
                    src.find("state").ifPresent(state -> query.put("state", state));
                    query.put("limit", number(src, "limit", where + ".source"));
                    expanded = JsonObject.builder().put("kind", kind).put("query", query.build()).build();
                    basis = Optional.empty();
                }
                default -> throw new IllegalStateException(where + ": 모르는 원천 " + kind);
            }
            return new Widget(id, optionalText(source, "spec_ref"), text(source, "title", where),
                    text(source, "question", where), basis, expanded,
                    viz(object(source.find("viz").orElse(null), where + ".viz"), where), drilldown(source, where),
                    source.find("requires").isPresent() ? texts(source, "requires", where) : List.of(),
                    Set.copyOf(metricOps), Set.copyOf(usedFields), from, scope);
        }

        /** §4.2 3: category → eq string, device_type → eq int64 코드, module → eq module_id int64 코드. */
        private List<Json> scope(JsonObject scope, String where) {
            List<Json> out = new ArrayList<>();
            optionalText(scope, CATEGORY).ifPresent(category -> out.add(eq(CATEGORY,
                    JsonObject.builder().put("type", "string").put("value", category).build())));
            optionalText(scope, DEVICE_TYPE).ifPresent(name -> {
                DeviceTypeRef type = deviceTypes.get(name);
                if (type == null) {
                    throw new IllegalStateException(where + ".scope: device_type 사전에 없는 장비 유형 " + name);
                }
                out.add(eq(DEVICE_TYPE, int64(type.code())));
            });
            optionalText(scope, "module").ifPresent(key -> {
                Long code = modules.get(key);
                if (code == null) {
                    throw new IllegalStateException(where + ".scope: module_id 사전에 없는 모듈 " + key);
                }
                out.add(eq(MODULE_ID, int64(code)));
            });
            return out;
        }

        private Json drilldown(JsonObject widget, String where) {
            Optional<Json> source = widget.find("drilldown");
            if (source.isEmpty() || source.get() instanceof JsonNull) {
                return JsonNull.INSTANCE;
            }
            JsonObject drilldown = object(source.get(), where + ".drilldown");
            Optional<Json> filter = combine(conditions(drilldown, "filter", where + ".drilldown"), where);
            JsonObject.Builder out = JsonObject.builder()
                    .put("target", drilldown.find("target").orElseThrow(
                            () -> new IllegalStateException(where + ".drilldown에 target이 없다")))
                    .put("pass", drilldown.find("pass").orElse(JsonArray.of(List.of())))
                    .put("filter", filter.orElse(JsonNull.INSTANCE))
                    .put("time", drilldown.find("time").orElse(Json.of("board")));
            drilldown.find("routes").filter(JsonObject.class::isInstance)
                    .ifPresent(routes -> out.put("routes", routes((JsonObject) routes, where + ".drilldown.routes")));
            return out.build();
        }

        /**
         * S10 §4.14 값별 대상: {@code equals} → 한 개짜리 {@code in}, {@code column}이 {@code device_type}이면 이름 → 코드
         * (사전에 없는 이름 = 사용자 정의 유형은 빠진다 — 그 값은 기본 대상으로 간다), 경우마다 {@code pass}(없으면 [])와
         * {@code filter}(상수 풀어 IR 노드 또는 null). 값이 하나도 남지 않은 경우는 뺀다.
         */
        private JsonObject routes(JsonObject routes, String where) {
            String column = text(routes, "column", where);
            List<Json> cases = new ArrayList<>();
            for (Json json : array(routes, "cases", where)) {
                JsonObject item = object(json, where + ".cases");
                List<Json> given = new ArrayList<>();
                item.find("equals").ifPresent(given::add);
                item.find("in").filter(JsonArray.class::isInstance).ifPresent(in -> given.addAll(((JsonArray) in).items()));
                List<Json> values = given;
                if (column.equals(DEVICE_TYPE)) {
                    List<Json> codes = new ArrayList<>();
                    for (Json value : given) {
                        if (value instanceof JsonString name && deviceTypes.containsKey(name.value())) {
                            codes.add(Json.of(deviceTypes.get(name.value()).code()));
                        } else if (value instanceof JsonNumber) {
                            codes.add(value);
                        }
                    }
                    values = codes;
                }
                if (values.isEmpty()) {
                    continue;
                }
                Optional<Json> filter = combine(conditions(item, "filter", where + ".cases"), where);
                cases.add(JsonObject.builder().put("in", JsonArray.of(values))
                        .put("target", item.find("target").orElseThrow(
                                () -> new IllegalStateException(where + ".cases에 target이 없다")))
                        .put("pass", item.find("pass").orElse(JsonArray.of(List.of())))
                        .put("filter", filter.orElse(JsonNull.INSTANCE)).build());
            }
            return JsonObject.builder().put("column", column).put("cases", JsonArray.of(cases)).build();
        }

        /**
         * 그리는 법은 그대로 주되(content.yaml {@code Widget.viz}), S10 §4.12의 한 가지만 바꾼다: {@code derive.columns[]}의
         * {@code numerator.where}·{@code denominator.where}에 있는 상수 참조를 {@code {column, in: [값…]}}으로 푼다 — 화면은
         * 상수 파일을 모른다. 상수는 결과 칸 하나에 대한 {@code eq}·{@code in}이어야 한다(생성기가 검사했다).
         */
        private JsonObject viz(JsonObject viz, String where) {
            Optional<JsonObject> derive = viz.find("derive").filter(JsonObject.class::isInstance).map(JsonObject.class::cast);
            if (derive.isEmpty() || derive.get().find("columns").isEmpty()) {
                return viz;
            }
            List<Json> columns = new ArrayList<>();
            for (Json json : array(derive.get(), "columns", where + ".viz.derive")) {
                JsonObject column = object(json, where + ".viz.derive.columns");
                for (String side : List.of("numerator", "denominator")) {
                    Optional<JsonObject> part = column.find(side).filter(JsonObject.class::isInstance)
                            .map(JsonObject.class::cast);
                    if (part.isPresent()) {
                        column = with(column, side, deriveSide(part.get(), where));
                    }
                }
                columns.add(column);
            }
            return with(viz, "derive", with(derive.get(), "columns", JsonArray.of(columns)));
        }

        private JsonObject deriveSide(JsonObject side, String where) {
            Optional<String> ref = side.find("where").filter(JsonObject.class::isInstance)
                    .flatMap(w -> optionalText((JsonObject) w, "const_ref"));
            if (ref.isEmpty()) {
                return side;
            }
            JsonObject constant = pack.constants().get(ref.get());
            if (constant == null) {
                throw new IllegalStateException(where + ".viz.derive: 없는 상수 " + ref.get());
            }
            JsonObject node = object(constant.find("filter").orElse(null), "상수 " + ref.get() + ".filter");
            String op = text(node, "op", "상수 " + ref.get());
            List<Json> literals = new ArrayList<>();
            if (op.equals("eq")) {
                node.find("value").ifPresent(literals::add);
            } else if (op.equals("in")) {
                literals.addAll(array(node, "values", "상수 " + ref.get()));
            } else {
                throw new IllegalStateException(where + ".viz.derive: 상수 " + ref.get() + "는 eq·in이어야 한다");
            }
            List<Json> values = new ArrayList<>();
            for (Json literal : literals) {
                // IR 리터럴 {type, value}에서 값만 꺼낸다(결과 칸 값과 비교한다, §4.9).
                values.add(object(literal, "상수 " + ref.get()).find("value").orElseThrow(
                        () -> new IllegalStateException("상수 " + ref.get() + "의 리터럴에 value가 없다")));
            }
            return with(side, "where", JsonObject.builder().put("column", text(node, "field", "상수 " + ref.get()))
                    .put("in", JsonArray.of(values)).build());
        }

        /** 멤버 하나를 바꾼 사본(순서 유지). */
        private static JsonObject with(JsonObject object, String name, Json value) {
            Map<String, Json> members = new LinkedHashMap<>(object.members());
            members.put(name, value);
            return new JsonObject(members);
        }

        /** 조건 목록(ContentFilter)의 항목을 IR 노드로. {@code const_ref}는 상수의 필터로 바꾼다(§4.1 2). */
        private List<Json> conditions(JsonObject parent, String name, String where) {
            List<Json> out = new ArrayList<>();
            if (parent.find(name).isEmpty()) {
                return out;
            }
            for (Json item : array(parent, name, where)) {
                JsonObject node = object(item, where + "." + name);
                Optional<String> ref = optionalText(node, "const_ref");
                if (ref.isPresent()) {
                    JsonObject constant = pack.constants().get(ref.get());
                    if (constant == null) {
                        throw new IllegalStateException(where + ": 없는 상수 " + ref.get());
                    }
                    out.add(object(constant.find("filter").orElse(null), "상수 " + ref.get() + ".filter"));
                } else {
                    out.add(node);
                }
            }
            return out;
        }

        /** §4.2: 하나면 그 노드, 여럿이면 and, 없으면 빈 값. */
        private static Optional<Json> combine(List<Json> nodes, String where) {
            if (nodes.isEmpty()) {
                return Optional.empty();
            }
            if (nodes.size() == 1) {
                return Optional.of(nodes.get(0));
            }
            if (nodes.size() > IrSchema.NODE_LIST_MAX_ITEMS) {
                throw new IllegalStateException(where + ": 합친 조건이 " + IrSchema.NODE_LIST_MAX_ITEMS + "개를 넘는다");
            }
            return Optional.of(JsonObject.builder().put("op", "and").put("nodes", JsonArray.of(nodes)).build());
        }

        private static JsonObject eq(String field, Json value) {
            return JsonObject.builder().put("op", "eq").put("field", field).put("value", value).build();
        }

        private static JsonObject int64(long value) {
            return JsonObject.builder().put("type", "int64").put("value", value).build();
        }

        /** 필터 트리의 필드 이름. 모양은 IR(spec/ir/filter.schema.json)이다: {@code field}, {@code nodes}, {@code node}. */
        private static void collectFilterFields(Json json, Set<String> out) {
            if (!(json instanceof JsonObject node)) {
                return;
            }
            optionalText(node, "field").ifPresent(out::add);
            node.find("nodes").filter(JsonArray.class::isInstance)
                    .ifPresent(nodes -> ((JsonArray) nodes).items().forEach(child -> collectFilterFields(child, out)));
            node.find("node").ifPresent(child -> collectFilterFields(child, out));
        }

        /** 집계의 필드와 지표 연산(spec/ir/aggregation.schema.json). */
        private static void collectAggregation(JsonObject aggregation, Set<String> fields, Set<String> ops) {
            optionalText(aggregation, "field").ifPresent(fields::add);
            for (String list : List.of("fields", "group_by")) {
                aggregation.find(list).filter(JsonArray.class::isInstance).ifPresent(array -> {
                    for (Json item : ((JsonArray) array).items()) {
                        if (item instanceof JsonString name) {
                            fields.add(name.value());
                        }
                    }
                });
            }
            List<Json> metrics = new ArrayList<>();
            aggregation.find("metric").ifPresent(metrics::add);
            aggregation.find("metrics").filter(JsonArray.class::isInstance)
                    .ifPresent(array -> metrics.addAll(((JsonArray) array).items()));
            for (Json json : metrics) {
                if (json instanceof JsonObject metric) {
                    optionalText(metric, "op").ifPresent(ops::add);
                    optionalText(metric, "field").ifPresent(fields::add);
                }
            }
        }

        // --- 작은 읽기 도우미. 콘텐츠는 생성기가 검사한 빌드 산출물이라 어긋나면 기동 실패다.

        private static JsonObject object(Json value, String what) {
            if (value instanceof JsonObject object) {
                return object;
            }
            throw new IllegalStateException(what + "은(는) 객체여야 한다");
        }

        private static List<Json> array(JsonObject parent, String name, String what) {
            if (parent.find(name).orElse(null) instanceof JsonArray array) {
                return array.items();
            }
            throw new IllegalStateException(what + "의 " + name + "은(는) 배열이어야 한다");
        }

        private static List<String> texts(JsonObject parent, String name, String what) {
            List<String> out = new ArrayList<>();
            if (parent.find(name).isEmpty()) {
                return out;
            }
            for (Json item : array(parent, name, what)) {
                if (!(item instanceof JsonString text)) {
                    throw new IllegalStateException(what + "의 " + name + "은(는) 문자열 배열이어야 한다");
                }
                out.add(text.value());
            }
            return out;
        }

        private static String text(JsonObject parent, String name, String what) {
            return optionalText(parent, name)
                    .orElseThrow(() -> new IllegalStateException(what + "에 문자열 " + name + "이(가) 없다"));
        }

        private static Optional<String> optionalText(JsonObject parent, String name) {
            return parent.find(name).filter(JsonString.class::isInstance).map(v -> ((JsonString) v).value());
        }

        private static long number(JsonObject parent, String name, String what) {
            return optionalNumber(parent, name)
                    .orElseThrow(() -> new IllegalStateException(what + "에 정수 " + name + "이(가) 없다"));
        }

        private static Optional<Long> optionalNumber(JsonObject parent, String name) {
            return parent.find(name).filter(v -> v instanceof JsonNumber n && n.integral())
                    .map(v -> ((JsonNumber) v).longValue());
        }
    }
}
