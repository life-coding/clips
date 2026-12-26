package dev.clipsplatform.data.query.content;

// 콘텐츠 화면 펼치기 (작업 H14). 계약: spec/openapi/content.yaml(BoardListResponse·Board·Widget),
// 규칙: spec/content/README.md §4.1(펼치기)·§4.2(조립 순서)·§4.5(사용 가능 여부)·§4.7(새로고침),
// S8 §4.10(인자 적용 필드 param_fields)·§4.11(원천 from → IR source), S10 §4.12(derive where 상수)·§4.14(routes),
// S11-IA(H16) §4.16(보기 views·badge·global)·§4.17(group)·§4.18(interaction — WidgetInteractions)·§4.19(개체 사전 —
// EntityDictionary)·§4.20(알약 필드 filter_fields).
// S11(H17) §4.21(보조 질의 inputs → WidgetInput, then·bind·time 옮기기, 자리 input_fields, 사용 가능 여부 = 모든 질의)·
// §4.22(badge when)·§4.23(점수 모델 — ScoreModels)·§4.27(카드 장비 유형 칩 device_types)·§4.28(질의 예산 — QueryBudget).
//
// 왜 data 계층인가(ADR-0001): 콘텐츠 해석은 검색 프리셋·사전(catalog)과 같은 "스키마 콘텐츠를 질의 계약(IR)으로 바꾸는"
// 데이터 플랫폼 일이다. 결과는 IR 틀이고 실행은 기존 실행 API가 한다(SC-D6). HTTP 모양(파라미터·ETag)만 app 계층
// (app-visibility-search)이 맡는다. 장비 대장은 인터페이스(RegisteredDeviceTypes)로 받아 data-query가 DB를 모른다.
//
// 장비 중립(ADR-0009): 이 클래스에는 장비 유형·카테고리·모듈 이름이 없다. 이름 → 코드는 표시용 사전(device_type,
// module_id)으로만 푼다.

import static dev.clipsplatform.data.query.content.ContentJson.array;
import static dev.clipsplatform.data.query.content.ContentJson.collectFilterFields;
import static dev.clipsplatform.data.query.content.ContentJson.number;
import static dev.clipsplatform.data.query.content.ContentJson.object;
import static dev.clipsplatform.data.query.content.ContentJson.optionalNumber;
import static dev.clipsplatform.data.query.content.ContentJson.optionalText;
import static dev.clipsplatform.data.query.content.ContentJson.requireAtMost;
import static dev.clipsplatform.data.query.content.ContentJson.text;
import static dev.clipsplatform.data.query.content.ContentJson.texts;
import static dev.clipsplatform.data.query.content.ContentJson.with;

import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.catalog.DisplayDictionary;
import dev.clipsplatform.data.query.fields.FieldDefinition;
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
import dev.clipsplatform.data.query.source.EntitySource;
import dev.clipsplatform.data.query.source.SourceFields;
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
import java.util.function.Function;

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

    /** content.yaml {@code Presentation}(S11-IA). 없으면 {@code page}. */
    static final String PAGE = "page";
    static final String TABS = "tabs";
    static final String SELECTOR = "selector";
    static final String DRAWER = "drawer";
    private static final List<String> PRESENTATIONS = List.of(PAGE, TABS, SELECTOR, DRAWER);

    /** board.schema.json {@code View.group}·widget.schema.json {@code group}(README §4.16·§4.17). */
    private static final String GROUP_INTEGRATED = "integrated";
    private static final String GROUP_DEVICE_TYPE = "device_type";
    private static final String GROUP_ANY = "any";

    /** 알람 원천의 종류 이름(widget.schema.json {@code AlertsSource}, README §4.35). */
    private static final String ALERTS = "alerts";
    /** 장비 끊긴 시간 원천(H39, spec/content/widget.schema.json DeviceOutagesSource). */
    private static final String DEVICE_OUTAGES = "device_outages";
    /** FX12: 기간 알람 요약 원천(spec/content README §4.36, content.yaml AlertSummaryWidgetSource). */
    private static final String ALERT_SUMMARY = "alert_summary";

    /** 알람 원천 {@code handling_state}를 생략했을 때 = 열린 알람(alerting.yaml {@code HandlingState} 중 해결 전, README §4.35). */
    private static final JsonArray OPEN_ALERT_STATES = JsonArray.of(
            List.of(Json.of("new"), Json.of("acknowledged"), Json.of("assigned")));

    /** content.yaml 응답 상한: {@code Board.views}·{@code widgets}·{@code filter_fields}, {@code Layout.items}. */
    private static final int MAX_VIEWS = 16;
    private static final int MAX_WIDGETS = 128;
    private static final int MAX_FILTER_FIELDS = 64;
    private static final int MAX_LAYOUT_ITEMS = 32;

    /** board.schema.json {@code ViewBadge.refresh_s} 기본값(SC2-N5 — 머리 숫자는 30초마다). */
    private static final long BADGE_REFRESH_DEFAULT = 30;
    /** 통합 탭의 탭 키(README §4.34). */
    private static final String TAB_OVERVIEW = "overview";

    /** board.schema.json {@code ViewBadge.when}(S11, README §4.22). 없으면 {@code nonzero}. */
    private static final String BADGE_NONZERO = "nonzero";
    private static final String BADGE_OUTSIDE_BASELINE = "outside_baseline";

    /** content.yaml {@code WidgetDeviceTypes.source}(README §4.27)·{@code items.maxItems}. */
    private static final String CHIPS_DECLARED = "declared";
    private static final String CHIPS_QUERY = "query";
    private static final String CHIPS_CATEGORY = "category";
    private static final String CHIPS_NONE = "none";
    private static final int MAX_CHIPS = 16;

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
    private final EntityDictionary entities;

    /**
     * @param pack 콘텐츠 팩 묶음
     * @param dictionaries 장비 유형·모듈 이름 → 코드 사전
     * @param fields 지금 쓸 수 있는 필드(별칭 포함). {@code field_missing}을 판단한다
     * @param capabilities 화면이 위젯 질의를 보낼 기본 엔진의 capability. IR 지표 지원을 판단한다
     * @param storedCategories 기본 엔진이 원본을 저장하는 카테고리. 모르면 빈 값 — {@code store.category.*}를 막지 않는다
     * @param registered 테넌트의 등록 장비 유형
     * @throws IllegalStateException 콘텐츠가 사전·상수와 어긋난다(없는 장비 유형·모듈·상수·위젯·개체 종류·점수 모델·항목), 펼친
     *     응답이 content.yaml 상한(보기 16, 위젯 128, 알약 필드 64, 배치 32, 칩 16)을 넘는다, 위젯이 질의 예산(README §4.28)을
     *     넘거나 보조 질의 잇기가 어긋난다, {@code badge.when: outside_baseline} 위젯에 기준선이 없다
     */
    public ContentBoards(ContentPack pack, DisplayDictionaries dictionaries, FieldRegistry fields,
            Capabilities capabilities, Optional<Set<String>> storedCategories, RegisteredDeviceTypes registered) {
        this.packVersion = pack.packVersion();
        this.fields = fields;
        this.capabilities = capabilities;
        this.storedCategories = storedCategories.map(Set::copyOf);
        this.registered = registered;
        this.entities = EntityDictionary.of(pack.entities(), pack.boards());
        Expander expander = new Expander(pack, dictionaries, fields, entities);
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
        Optional<Set<Long>> codes = registered.codes(tenantId);
        JsonObject.Builder out = JsonObject.builder().put("pack_version", packVersion).put("id", board.id())
                .put("spec_ref", nullable(board.specRef()));
        summaryAfterId(out, board, codes);
        out.put("device_selector", board.deviceSelector())
                .put("time", board.time())
                .put("refresh_s", board.refreshSeconds())
                .put("params", board.params())
                .put("layout", board.layout());
        if (!board.views().isEmpty()) {
            boolean boardEnabled = enabled(board, codes);
            List<Json> views = new ArrayList<>();
            for (View view : board.views()) {
                views.add(view(view, boardEnabled, codes));
            }
            out.put("views", JsonArray.of(views));
        }
        out.put("badge", board.badge());
        out.put("filter_fields", board.filterFields());
        JsonObject.Builder widgets = JsonObject.builder();
        for (Widget widget : board.widgets()) {
            widgets.put(widget.id(), widget(widget, codes));
        }
        out.put("widgets", widgets.build());
        return Optional.of(out.build());
    }

    /**
     * {@code GET /api/v1/content/entities}의 본문({@code EntityListResponse}, README §4.19). 테넌트와 무관하다.
     */
    public JsonObject entities() {
        return JsonObject.builder().put("pack_version", packVersion).put("items", entities.toJson()).build();
    }

    // ------------------------------------------------------------------ 요청마다

    private void summary(JsonObject.Builder out, Board board, Optional<Set<Long>> codes) {
        out.put("id", board.id());
        summaryAfterId(out, board, codes);
    }

    private void summaryAfterId(JsonObject.Builder out, Board board, Optional<Set<Long>> codes) {
        out.put("presentation", board.presentation());
        out.put("title", board.title()).put("description", nullable(board.description()));
        out.put("menu", board.menu().map(menu -> (Json) JsonObject.builder().put("section", menu.section())
                .put("order", menu.order()).put("label", menu.label())
                .put("tab", menu.tab().map(Json::of).orElse(JsonNull.INSTANCE))
                .put("tab_label", menu.tabLabel().map(Json::of).orElse(JsonNull.INSTANCE)).build())
                .orElse(JsonNull.INSTANCE));
        out.put("device_types", deviceTypes(board.deviceTypes()));
        boolean enabled = enabled(board, codes);
        out.put("enabled", enabled).put("disabled_reason", enabled ? JsonNull.INSTANCE : Json.of(NO_REGISTERED_DEVICE));
    }

    private static JsonArray deviceTypes(List<DeviceTypeRef> refs) {
        List<Json> types = new ArrayList<>();
        for (DeviceTypeRef type : refs) {
            types.add(JsonObject.builder().put("code", type.code()).put("name", type.name())
                    .put("display_name", type.displayName()).build());
        }
        return JsonArray.of(types);
    }

    /**
     * SC-D4: 화면에 장비 유형이 있고 테넌트에 그 유형의 삭제되지 않은 장비가 하나도 없으면 흐린다. 장비 유형이 없는
     * 화면(Dashboard)과 대장을 모르는 server는 늘 enabled다.
     */
    private static boolean enabled(Board board, Optional<Set<Long>> codes) {
        return anyRegistered(board.deviceTypes(), codes);
    }

    private static boolean anyRegistered(List<DeviceTypeRef> types, Optional<Set<Long>> codes) {
        if (types.isEmpty() || codes.isEmpty()) {
            return true;
        }
        for (DeviceTypeRef type : types) {
            if (codes.get().contains(type.code())) {
                return true;
            }
        }
        return false;
    }

    /**
     * content.yaml {@code BoardView}. SC2-D16: 장비 유형 보기는 그 유형 목록 중 하나라도 등록 장비가 있으면 보이고, 통합 보기는
     * 화면의 {@code enabled}를 따른다. 숨은 보기도 준다 — 화면이 "＋ 다른 장비 유형" 목록을 그린다.
     */
    private static JsonObject view(View view, boolean boardEnabled, Optional<Set<Long>> codes) {
        boolean enabled = view.group().equals(GROUP_INTEGRATED) ? boardEnabled
                : anyRegistered(view.deviceTypes(), codes);
        return JsonObject.builder().put("id", view.id()).put("label", view.label()).put("group", view.group())
                .put("device_types", deviceTypes(view.deviceTypes())).put("order", view.order())
                .put("enabled", enabled).put("disabled_reason", enabled ? JsonNull.INSTANCE : Json.of(NO_REGISTERED_DEVICE))
                .put("refresh_s", view.refreshSeconds()).put("badge", view.badge()).put("layout", view.layout())
                .build();
    }

    private JsonObject widget(Widget widget, Optional<Set<Long>> codes) {
        return JsonObject.builder().put("id", widget.id()).put("spec_ref", nullable(widget.specRef()))
                .put("title", widget.title()).put("question", widget.question()).put("basis", nullable(widget.basis()))
                .put("availability", availability(widget)).put("source", widget.source())
                .put("viz", widget.viz().forTenant(codes)).put("drilldown", widget.drilldown())
                .put("group", widget.group()).put("device_types", chips(widget.chips(), codes))
                .put("interaction", widget.interaction()).build();
    }

    /**
     * content.yaml {@code WidgetDeviceTypes}(README §4.27). {@code registered} = 테넌트에 그 유형의 등록 장비가 있다. 대장을
     * 모르면 참 — 화면 {@code enabled}와 같은 방침(모른다 ≠ 없다)이라 칩이 사라지지 않는다.
     */
    private static JsonObject chips(DeviceTypeChips chips, Optional<Set<Long>> codes) {
        List<Json> items = new ArrayList<>();
        for (DeviceTypeRef type : chips.items()) {
            items.add(JsonObject.builder().put("code", type.code()).put("name", type.name())
                    .put("display_name", type.displayName())
                    .put("registered", codes.map(set -> set.contains(type.code())).orElse(true)).build());
        }
        return JsonObject.builder().put("source", chips.source()).put("items", JsonArray.of(items)).build();
    }

    /**
     * spec/content/README.md §4.5. 순서: IR 지표 → requires → 필드. 같은 이유는 한 번만 적는다. S11(§4.21): 원천과 보조 질의
     * <b>모두</b>를 본다 — 하나라도 실행할 수 없으면 위젯 전체가 {@code unavailable}이다(점수 항목이 조용히 빠지지 않게).
     * 보조 질의의 이유는 앞에 질의 ID를 단다. 원천의 문구는 S11 전과 같다.
     */
    private JsonObject availability(Widget widget) {
        Set<String> capabilityReasons = new LinkedHashSet<>();
        for (Query query : widget.queries()) {
            String prefix = query.main() ? "" : "보조 질의 " + query.id() + ": ";
            query.from().ifPresent(from -> {
                // §4.5·§4.11: 원천(S8)을 엔진이 못 하면(query-engine.md §5.10 sources) 막는다 — 틀린 원천으로 조용히 읽지 않게.
                if (!capabilities.sources().contains(from)) {
                    capabilityReasons.add(prefix + "IR 원천 " + from + "을(를) 지금 엔진이 실행하지 못한다");
                }
            });
            for (String op : query.metricOps()) {
                if (!capabilities.metricOps().contains(op)) {
                    capabilityReasons.add(prefix + "IR 지표 " + op + "를 지금 엔진이 실행하지 못한다");
                }
            }
        }
        for (String requirement : widget.requires()) {
            missingRequirement(requirement).ifPresent(capabilityReasons::add);
        }
        List<Json> reasons = new ArrayList<>();
        for (String detail : capabilityReasons) {
            reasons.add(reason(CAPABILITY_MISSING, detail));
        }
        Set<String> fieldReasons = new LinkedHashSet<>();
        for (Query query : widget.queries()) {
            String prefix = query.main() ? "" : "보조 질의 " + query.id() + ": ";
            for (String field : query.fields()) {
                // 원천 attacks·entities의 칸은 필드 레지스트리가 아니라 spec/ir/sources.json이 정한다(생성기 V3가 검사했다). 그
                // 목록은 server가 코드로 들고 있어(SourceFields) 실행 중 바뀌지 않는다 — 레지스트리만 요청마다 본다.
                if (query.from().isEmpty() && fields.find(field).isEmpty()) {
                    fieldReasons.add(prefix + "필드 " + field + "가 지금 스키마 레지스트리에 없다");
                } else if (query.from().isPresent() && SourceFields.of(query.from().get())
                        .flatMap(registry -> registry.find(field)).isEmpty()) {
                    fieldReasons.add(prefix + "필드 " + field + "가 원천 " + query.from().get() + "에 없다");
                }
            }
        }
        for (String detail : fieldReasons) {
            reasons.add(reason(FIELD_MISSING, detail));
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

    /**
     * 메뉴 자리. {@code tab}·{@code tabLabel}은 탭 보드(J39, README §4.34)일 때만 — 통합 탭은 {@code tab = overview}이고 글자가 없다.
     */
    private record Menu(String section, long order, String label, Optional<String> tab, Optional<String> tabLabel) {
    }

    private record DeviceTypeRef(long code, String name, String displayName) {
    }

    /**
     * 펼친 화면. JSON 값은 응답에 그대로 쓰는 부분이다.
     *
     * @param layout {@code page}·{@code drawer}는 화면 배치, {@code tabs}·{@code selector}는 첫 보기(통합)의 배치(content.yaml
     *     하위 호환 — 보기를 모르는 화면이 통합 보기를 그린다)
     * @param views {@code tabs}·{@code selector}의 보기({@code order} 순). 그 밖은 비었다
     * @param filterFields content.yaml {@code Board.filter_fields}
     * @param badge 탭 보드의 머리 숫자(content.yaml {@code Board.badge}, README §4.34). 없으면 {@code null} 값
     */
    private record Board(String id, Optional<String> specRef, String title, Optional<String> description,
            String presentation, Optional<Menu> menu, List<DeviceTypeRef> deviceTypes, boolean deviceSelector,
            JsonObject time, long refreshSeconds, JsonArray params, JsonObject layout, List<View> views,
            JsonArray filterFields, List<Widget> widgets, Json badge) {
    }

    /**
     * 펼친 보기(README §4.16). {@code enabled}는 요청마다 테넌트 대장으로 계산한다.
     *
     * @param refreshSeconds 보기 값 → 화면 값
     * @param badge content.yaml {@code ViewBadge} 또는 {@code null}
     */
    private record View(String id, String label, String group, List<DeviceTypeRef> deviceTypes, long order,
            long refreshSeconds, Json badge, JsonObject layout) {
    }

    /**
     * 펼친 위젯(한 화면 맥락). 같은 위젯도 화면마다 조건(§4.2 1·2)이 달라 화면마다 따로 만든다.
     *
     * @param viz 점수 모델을 푼 그리는 법. 숨는 점수 항목은 요청마다 뺀다(§4.23)
     * @param main 원천 질의(§4.21 {@code main})
     * @param inputs 보조 질의(콘텐츠 순서). 없으면 비었다
     * @param group 갈래(§4.17). 콘텐츠에 없으면 {@code scope.device_type}으로 유도한 값
     * @param interaction content.yaml {@code WidgetInteraction}
     * @param pillFields 이 위젯 동작이 알약으로 만들 수 있는 필드(§4.20)
     * @param vizKind 그리는 법({@code badge}는 {@code stat}만, V16)
     * @param baseline {@code viz.baseline}이 있다({@code badge.when: outside_baseline}은 이것만, V22)
     * @param chips 카드 장비 유형 칩(§4.27)
     */
    private record Widget(String id, Optional<String> specRef, String title, String question, Optional<String> basis,
            JsonObject source, ScoreModels.Resolved viz, Json drilldown, List<String> requires, Query main,
            List<Query> inputs, String group, JsonObject interaction, Set<String> pillFields, String vizKind,
            boolean baseline, DeviceTypeChips chips) {

        /** 원천과 보조 질의(원천 먼저). */
        List<Query> queries() {
            List<Query> out = new ArrayList<>(1 + inputs.size());
            out.add(main);
            out.addAll(inputs);
            return out;
        }
    }

    /**
     * 펼친 질의 하나(README §4.21 — 원천 {@code main} 또는 보조 질의). 장비 상태 원천은 조건·필드가 없는 {@code main} 하나다.
     *
     * @param metricOps 질의가 쓰는 IR 지표 연산
     * @param fields 질의가 쓰는 필드(조건·집계·정렬·투영, {@code then}·{@code bind}가 붙일 조건의 필드)
     * @param from IR 원천(S8). 없으면 records
     * @param scope 필드 범위(V3). 장비 상태·원천 {@code attacks}는 비었다
     * @param queryTypes §4.27 2번: 펼친 정적 조건의 {@code device_type} {@code eq}·{@code in} 코드(범위의 장비 유형 포함)
     * @param categoryTypes §4.27 3번: 범위 모듈(없으면 카테고리)을 매핑한 장비 유형 코드(레지스트리 사전)
     */
    private record Query(String id, Set<String> metricOps, Set<String> fields, Optional<String> from,
            Optional<Scope> scope, Set<Long> queryTypes, Set<Long> categoryTypes) {

        static Query deviceStatus() {
            return new Query(QueryBudget.MAIN, Set.of(), Set.of(), Optional.empty(), Optional.empty(), Set.of(),
                    Set.of());
        }

        boolean main() {
            return id.equals(QueryBudget.MAIN);
        }
    }

    /** IR 틀과 질의 요약. 만들 때만 쓴다. */
    private record BuiltQuery(JsonObject request, Query query) {
    }

    /** 카드 장비 유형 칩(README §4.27). {@code registered}는 요청마다 붙인다. */
    private record DeviceTypeChips(String source, List<DeviceTypeRef> items) {
    }

    /** content.yaml {@code FilterField}. */
    private record FilterField(String field, String type, Optional<String> entity) {
    }

    /** 원천 보기 하나(또는 {@code page}·{@code drawer} 화면의 배치 하나). 만들 때만 쓴다. */
    private record ViewSource(Optional<JsonObject> view, JsonObject layout, Optional<Long> refreshSeconds) {
    }

    /**
     * 위젯이 쓸 수 있는 필드의 범위(V3, §4.10). 원천 레코드 위젯만 있다 — 장비 상태 원천은 인자를 받지 않고, 원천
     * {@code attacks}·{@code entities}의 칸은 레지스트리 밖(SourceFields)이다.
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
        /** 사전 순서(sort_order)의 장비 유형. 칩 순서다(§4.27). */
        private final List<DeviceTypeRef> typeOrder = new ArrayList<>();
        /** §4.27 3번: 모듈 키 → 장비 유형 코드, 카테고리 → 그 카테고리 모듈들의 장비 유형 코드 합집합. */
        private final Map<String, Set<Long>> moduleTypes = new HashMap<>();
        private final Map<String, Set<Long>> categoryTypes = new HashMap<>();
        private final EntityDictionary entities;
        private final WidgetInteractions interactions;
        private final ScoreModels scores;

        Expander(ContentPack pack, DisplayDictionaries dictionaries, FieldRegistry registry, EntityDictionary entities) {
            this.pack = pack;
            this.registry = registry;
            this.entities = entities;
            this.interactions = new WidgetInteractions(pack.constants(), entities);
            this.scores = new ScoreModels(pack.scores());
            DisplayDictionary types = dictionaries.find(DEVICE_TYPE)
                    .orElseThrow(() -> new IllegalStateException("표시용 사전에 device_type이 없다"));
            for (Json item : types.entries().items()) {
                JsonObject entry = (JsonObject) item;
                long code = number(entry, "code", "device_type 사전");
                String label = text(entry, "label", "device_type 사전");
                String display = optionalText(entry, "display_name").orElse(label);
                DeviceTypeRef ref = new DeviceTypeRef(code, label, display);
                deviceTypes.put(label, ref);
                typeOrder.add(ref);
            }
            dictionaries.find(MODULE_ID).ifPresent(dictionary -> {
                for (Json item : dictionary.entries().items()) {
                    JsonObject entry = (JsonObject) item;
                    String key = text(entry, "label", "module_id 사전");
                    modules.put(key, number(entry, "code", "module_id 사전"));
                    Optional<String> category = optionalText(entry, "category");
                    category.ifPresent(name -> moduleCategories.put(key, name));
                    Set<Long> codes = new LinkedHashSet<>();
                    entry.find("device_types").filter(JsonArray.class::isInstance).ifPresent(list -> {
                        for (Json code : ((JsonArray) list).items()) {
                            if (code instanceof JsonNumber number && number.integral()) {
                                codes.add(number.longValue());
                            }
                        }
                    });
                    moduleTypes.put(key, codes);
                    category.ifPresent(name -> categoryTypes.computeIfAbsent(name, ignored -> new LinkedHashSet<>())
                            .addAll(codes));
                }
            });
        }

        private DeviceTypeRef deviceType(String name, String where) {
            DeviceTypeRef type = deviceTypes.get(name);
            if (type == null) {
                throw new IllegalStateException(where + ": device_type 사전에 없는 장비 유형 " + name);
            }
            return type;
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
                Optional<String> tab = optionalText(m, "tab");
                Optional<String> tabLabel = optionalText(m, "tab_label");
                if (tab.isPresent() && !presentation(source, where).equals(PAGE)) {
                    // board.schema.json: 탭 보드는 page 모양만(README §4.34). 보기 화면과 섞이면 탭 줄을 두 방식으로 만들게 된다.
                    throw new IllegalStateException(where + ": 탭 보드(menu.tab)는 page 화면이어야 한다");
                }
                if (tab.isPresent() && !tab.get().equals(TAB_OVERVIEW) && tabLabel.isEmpty()) {
                    throw new IllegalStateException(where + ": 장비 유형 탭 보드에 menu.tab_label이 없다");
                }
                return new Menu(section, number(m, "order", where + ".menu"),
                        optionalText(m, "label").orElseGet(() -> text(source, "title", where)), tab,
                        tab.isPresent() && !tab.get().equals(TAB_OVERVIEW) ? tabLabel : Optional.empty());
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

            String presentation = presentation(source, where);
            List<ViewSource> sources = viewSources(source, presentation, where);
            // §4.28: 기준선 점 상한은 놓인 화면의 최대 기간으로 센다.
            Optional<String> maxRange = source.find("time").filter(JsonObject.class::isInstance)
                    .flatMap(time -> optionalText((JsonObject) time, "max_range"));

            // 위젯을 먼저 모두 펼친다 — 화면 filter_fields(모든 보기 위젯의 합집합)가 자리마다 filter_fields의 재료다.
            Map<String, Widget> widgets = new LinkedHashMap<>();
            for (ViewSource view : sources) {
                for (Json json : array(view.layout(), "items", where + ".layout")) {
                    String widgetId = text(object(json, where + ".layout.items"), "widget", where + ".layout.items");
                    widgets.computeIfAbsent(widgetId,
                            ignored -> widget(rawWidget(widgetId, where), boardConditions, maxRange));
                }
                view.view().flatMap(v -> v.find("badge")).filter(JsonObject.class::isInstance).ifPresent(badge ->
                        checkBadge((JsonObject) badge, widgets, boardConditions, maxRange, where + ".views.badge"));
            }
            // J39 탭 보드의 머리 숫자(README §4.34): 보기 badge와 같은 검사, 위젯은 이 화면 조건으로 펼친다.
            Json boardBadge = source.find("badge").filter(JsonObject.class::isInstance).map(json -> {
                if (menu.flatMap(Menu::tab).isEmpty()) {
                    throw new IllegalStateException(where + ": badge는 탭 보드(menu.tab)에만 둔다");
                }
                JsonObject badge = (JsonObject) json;
                checkBadge(badge, widgets, boardConditions, maxRange, where + ".badge");
                return badgeJson(badge, where + ".badge");
            }).orElse(JsonNull.INSTANCE);
            requireAtMost(widgets.size(), MAX_WIDGETS, where + "의 위젯");
            List<FilterField> filterFields = filterFields(widgets.values(), where);

            List<View> views = new ArrayList<>();
            JsonObject firstLayout = null;
            for (ViewSource view : sources) {
                long viewRefresh = view.refreshSeconds().orElse(boardRefresh);
                JsonObject layout = layout(view.layout(), viewRefresh, boardParams, widgets, filterFields, where);
                if (firstLayout == null) {
                    firstLayout = layout;
                }
                if (view.view().isPresent()) {
                    views.add(view(view.view().get(), viewRefresh, layout, where));
                }
            }
            List<Json> filterFieldJson = new ArrayList<>();
            for (FilterField field : filterFields) {
                filterFieldJson.add(JsonObject.builder().put("field", field.field()).put("type", field.type())
                        .put("entity", field.entity().map(Json::of).orElse(JsonNull.INSTANCE)).build());
            }
            return new Board(id, optionalText(source, "spec_ref"), text(source, "title", where),
                    optionalText(source, "description"), presentation, menu, List.copyOf(types),
                    source.find("device_selector").filter(JsonBool.class::isInstance)
                            .map(v -> ((JsonBool) v).value()).orElse(false),
                    time(source, where), boardRefresh, params(source, where), firstLayout, List.copyOf(views),
                    JsonArray.of(filterFieldJson), List.copyOf(widgets.values()), boardBadge);
        }

        private static String presentation(JsonObject source, String where) {
            String presentation = optionalText(source, "presentation").orElse(PAGE);
            if (!PRESENTATIONS.contains(presentation)) {
                throw new IllegalStateException(where + ": 모르는 presentation " + presentation);
            }
            return presentation;
        }

        /** 머리 숫자 위젯을 펼쳐 {@code widgets}에 넣고 V16·V22를 본다(보기 badge·보드 badge 공통). */
        private void checkBadge(JsonObject badge, Map<String, Widget> widgets, List<Json> boardConditions,
                Optional<String> maxRange, String where) {
            String widgetId = text(badge, "widget", where);
            Widget expanded = widgets.computeIfAbsent(widgetId,
                    ignored -> widget(rawWidget(widgetId, where), boardConditions, maxRange));
            if (!expanded.vizKind().equals("stat")) {
                // V16: 머리 숫자는 값 하나다. 표·추이를 숫자 하나로 줄이는 규칙이 없다.
                throw new IllegalStateException(where + ": badge 위젯 " + widgetId + "가 stat이 아니다");
            }
            if (badgeWhen(badge, where).equals(BADGE_OUTSIDE_BASELINE) && !expanded.baseline()) {
                // V22: "!"는 기준선 띠를 벗어났다는 뜻이다. 띠가 없는 타일이면 화면이 판단할 수 없다.
                throw new IllegalStateException(where + ": badge when outside_baseline 위젯 " + widgetId
                        + "에 viz.baseline이 없다");
            }
        }

        /** content.yaml {@code ViewBadge}(기본값을 채운 것). */
        private static Json badgeJson(JsonObject b, String where) {
            return JsonObject.builder().put("widget", text(b, "widget", where))
                    .put("tone", text(b, "tone", where))
                    .put("range", optionalText(b, "range").map(Json::of).orElse(JsonNull.INSTANCE))
                    .put("refresh_s", optionalNumber(b, "refresh_s").orElse(BADGE_REFRESH_DEFAULT))
                    .put("when", badgeWhen(b, where)).build();
        }

        /**
         * 배치 원천들. {@code tabs}·{@code selector}는 보기마다({@code order} 순 — 첫 보기 = 통합 = 기본, README §4.16), 그 밖은 화면
         * {@code layout} 하나.
         */
        private List<ViewSource> viewSources(JsonObject source, String presentation, String where) {
            if (!presentation.equals(TABS) && !presentation.equals(SELECTOR)) {
                return List.of(new ViewSource(Optional.empty(), object(source.find("layout").orElse(null),
                        where + ".layout"), Optional.empty()));
            }
            List<JsonObject> views = new ArrayList<>();
            for (Json json : array(source, "views", where)) {
                views.add(object(json, where + ".views"));
            }
            if (views.isEmpty()) {
                throw new IllegalStateException(where + ": " + presentation + " 화면에 보기가 없다");
            }
            requireAtMost(views.size(), MAX_VIEWS, where + "의 보기");
            views.sort(Comparator.comparingLong(view -> number(view, "order", where + ".views")));
            List<ViewSource> out = new ArrayList<>();
            for (JsonObject view : views) {
                out.add(new ViewSource(Optional.of(view), object(view.find("layout").orElse(null),
                        where + ".views.layout"), optionalNumber(view, "refresh_s")));
            }
            return out;
        }

        private JsonObject rawWidget(String widgetId, String where) {
            JsonObject widget = pack.widgets().get(widgetId);
            if (widget == null) {
                throw new IllegalStateException(where + ": 없는 위젯 " + widgetId);
            }
            return widget;
        }

        /** 보기 하나(content.yaml {@code BoardView}에서 {@code enabled}·{@code disabled_reason}을 뺀 것). */
        private View view(JsonObject view, long refresh, JsonObject layout, String where) {
            String viewWhere = where + ".views." + text(view, "id", where + ".views");
            String group = text(view, "group", viewWhere);
            List<DeviceTypeRef> types = new ArrayList<>();
            for (String name : texts(view, "device_types", viewWhere)) {
                DeviceTypeRef type = deviceTypes.get(name);
                if (type == null) {
                    throw new IllegalStateException(viewWhere + ": device_type 사전에 없는 장비 유형 " + name);
                }
                types.add(type);
            }
            if (group.equals(GROUP_DEVICE_TYPE) == types.isEmpty()) {
                // board.schema.json View: 장비 유형 보기는 device_types가 있고 통합 보기는 없다. 숨김 판단(SC2-D16)이 기대는 모양이다.
                throw new IllegalStateException(viewWhere + ": group " + group + "와 device_types가 맞지 않다");
            }
            Json badge = view.find("badge").filter(JsonObject.class::isInstance)
                    .map(json -> badgeJson((JsonObject) json, viewWhere + ".badge")).orElse(JsonNull.INSTANCE);
            return new View(text(view, "id", viewWhere), text(view, "label", viewWhere), group, List.copyOf(types),
                    number(view, "order", viewWhere), refresh, badge, layout);
        }

        /** board.schema.json {@code ViewBadge.when}(S11). 없으면 {@code nonzero}. 모르는 값은 기동 실패. */
        private static String badgeWhen(JsonObject badge, String where) {
            String when = optionalText(badge, "when").orElse(BADGE_NONZERO);
            if (!when.equals(BADGE_NONZERO) && !when.equals(BADGE_OUTSIDE_BASELINE)) {
                throw new IllegalStateException(where + ": 모르는 badge when " + when);
            }
            return when;
        }

        /**
         * 배치 하나를 펼친다. 자리마다: §4.7 새로고침(자리 → 위젯 → 보기 → 화면 → 0), {@code global}(§4.16), {@code filter_fields}
         * (§4.20 — 화면 알약 필드 중 이 위젯 범위에서 쓸 수 있는 것), {@code param_fields}(§4.10). S11: 보조 질의가 있는 위젯은
         * {@code input_fields}(§4.21 — 같은 계산을 그 질의의 범위로, {@code ignore_params}는 모든 질의에 같다).
         *
         * @param defaultRefresh 보기 값 → 화면 값
         */
        private JsonObject layout(JsonObject layoutSource, long defaultRefresh, List<JsonObject> boardParams,
                Map<String, Widget> widgets, List<FilterField> filterFields, String where) {
            List<Json> items = new ArrayList<>();
            List<Json> sourceItems = array(layoutSource, "items", where + ".layout");
            requireAtMost(sourceItems.size(), MAX_LAYOUT_ITEMS, where + "의 배치 자리");
            for (Json json : sourceItems) {
                JsonObject item = object(json, where + ".layout.items");
                String widgetId = text(item, "widget", where + ".layout.items");
                Widget expanded = widgets.get(widgetId);
                long refresh = optionalNumber(item, "refresh_s")
                        .or(() -> optionalNumber(rawWidget(widgetId, where), "refresh_s")).orElse(defaultRefresh);
                JsonObject.Builder out = JsonObject.builder().put("widget", widgetId).put("x", number(item, "x", where))
                        .put("y", number(item, "y", where)).put("w", number(item, "w", where))
                        .put("h", number(item, "h", where)).put("refresh_s", refresh)
                        .put("global", item.find("global").filter(JsonBool.class::isInstance)
                                .map(v -> ((JsonBool) v).value()).orElse(false))
                        .put("filter_fields", appliedFilterFields(filterFields, expanded.main()));
                if (!expanded.inputs().isEmpty()) {
                    JsonObject.Builder inputFields = JsonObject.builder();
                    for (Query input : expanded.inputs()) {
                        inputFields.put(input.id(), JsonObject.builder()
                                .put("filter_fields", appliedFilterFields(filterFields, input))
                                .put("param_fields", paramFields(boardParams, item, input, where)
                                        .orElseGet(() -> JsonObject.builder().build()))
                                .build());
                    }
                    out.put("input_fields", inputFields.build());
                }
                paramFields(boardParams, item, expanded.main(), where).ifPresent(map -> out.put("param_fields", map));
                items.add(out.build());
            }
            return JsonObject.builder().put("columns", 12).put("items", JsonArray.of(items)).build();
        }

        /** 화면 알약 필드 중 이 질의 범위(V3)에서 쓸 수 있는 것(화면 순서 = 이름 순). */
        private JsonArray appliedFilterFields(List<FilterField> filterFields, Query query) {
            List<Json> applied = new ArrayList<>();
            for (FilterField field : filterFields) {
                if (usable(field.field(), query)) {
                    applied.add(Json.of(field.field()));
                }
            }
            return JsonArray.of(applied);
        }

        /**
         * content.yaml {@code Board.filter_fields}: 위젯 동작이 알약으로 만들 수 있는 필드의 합집합(이름 순). 타입은 IR 리터럴
         * 타입(목록은 원소, int32는 int64), 개체 종류는 개체 사전. 레코드·원천 attacks·entities 어디에도 없는 이름은 알약 값을 만들 수
         * 없어 뺀다(개체 사전의 필드가 아직 레지스트리에 없을 때 — 예: 매핑 전 필드).
         */
        private List<FilterField> filterFields(java.util.Collection<Widget> widgets, String where) {
            Set<String> names = new TreeSet<>();
            for (Widget widget : widgets) {
                names.addAll(widget.pillFields());
            }
            List<FilterField> out = new ArrayList<>();
            for (String name : names) {
                Optional<FieldDefinition> definition = registry.find(name).or(() -> AttackSource.REGISTRY.find(name))
                        .or(() -> EntitySource.REGISTRY.find(name));
                definition.ifPresent(field -> out.add(new FilterField(name, field.type().literalType().wireName(),
                        entities.ofField(name).map(EntityDictionary.Entity::kind))));
            }
            requireAtMost(out.size(), MAX_FILTER_FIELDS, where + "의 filter_fields");
            return out;
        }

        /**
         * §4.10: 자리마다 인자별 적용 필드 = {@code p.fields} 중 그 위젯 범위에서 쓸 수 있는 것(원래 순서), {@code ignore_params}면
         * 빈 목록. 화면에 인자가 없거나 장비 상태 원천이면 빠진다. 원천 {@code attacks}·{@code entities} 위젯은
         * spec/ir/sources.json의 그 원천 {@code fields}(SourceFields)가 범위다.
         */
        private Optional<JsonObject> paramFields(List<JsonObject> params, JsonObject item, Query query, String where) {
            if (params.isEmpty() || (query.scope().isEmpty() && query.from().isEmpty())) {
                return Optional.empty();
            }
            Set<String> ignored = new LinkedHashSet<>(texts(item, "ignore_params", where + ".layout.items"));
            JsonObject.Builder out = JsonObject.builder();
            for (JsonObject param : params) {
                String name = text(param, "name", where + ".params");
                List<Json> applied = new ArrayList<>();
                if (!ignored.contains(name)) {
                    for (String field : texts(param, "fields", where + ".params." + name)) {
                        if (usable(field, query)) {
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
         * {@code attacks}·{@code entities} 위젯은 그 원천의 닫힌 이름 공간(§4.11·§4.30)이고, server가 모르는 원천이면 쓸 수 있는 필드가 없다.
         */
        private boolean usable(String field, Query query) {
            if (query.scope().isEmpty() && query.from().isEmpty()) {
                // 장비 상태 원천: 조건을 받지 않는다(§4.2).
                return false;
            }
            if (query.from().isPresent()) {
                return SourceFields.of(query.from().get()).flatMap(registry -> registry.find(field)).isPresent();
            }
            Scope scope = query.scope().orElseThrow();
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

        private Widget widget(JsonObject source, List<Json> boardConditions, Optional<String> maxRange) {
            String id = text(source, "id", "위젯");
            String where = "위젯 " + id;
            // §4.28·§4.21: 질의 예산·보조 질의 잇기를 먼저 본다(생성기 V21·V22·V28 전 server가 마지막 방어선).
            QueryBudget.check(source, maxRange, where);
            JsonObject src = object(source.find("source").orElse(null), where + ".source");
            String kind = text(src, "kind", where + ".source");
            Optional<JsonObject> widgetScope = source.find("scope").filter(JsonObject.class::isInstance)
                    .map(JsonObject.class::cast);
            Optional<String> basis = optionalText(source, "basis");
            JsonObject expanded;
            Query main;
            List<Query> inputs = new ArrayList<>();
            if (kind.equals("device_status")) {
                // §4.2: 장비 상태 원천에는 조건·기간을 적용하지 않는다(그 API에 인자가 없다).
                JsonObject.Builder query = JsonObject.builder();
                src.find("state").ifPresent(state -> query.put("state", state));
                query.put("limit", number(src, "limit", where + ".source"));
                expanded = JsonObject.builder().put("kind", kind).put("query", query.build()).build();
                basis = Optional.empty();
                main = Query.deviceStatus();
            } else if (kind.equals(DEVICE_OUTAGES)) {
                // H39: 장비 끊긴 시간 원천(content.yaml DeviceOutagesWidgetSource) — IR이 아니다. 화면이 기간·보기의 유형을 더한다.
                JsonObject query = JsonObject.builder().put("limit", number(src, "limit", where + ".source")).build();
                expanded = JsonObject.builder().put("kind", kind).put("query", query).build();
                basis = Optional.empty();
                main = Query.deviceStatus();
            } else if (kind.equals(ALERT_SUMMARY)) {
                // FX12(§4.36): 기간 알람 요약 API는 IR이 아니다 — 화면이 기간·보기의 유형을 더한다. rule_kind → API kind.
                JsonObject.Builder query = JsonObject.builder();
                src.find("rule_kind").ifPresent(kinds -> query.put("kind", kinds));
                expanded = JsonObject.builder().put("kind", kind).put("query", query.build())
                        .put("compare", src.find("compare").orElse(Json.of("none"))).build();
                basis = Optional.empty();
                main = Query.deviceStatus();
            } else if (kind.equals(ALERTS)) {
                // §4.35(CC1): 알람 목록 API는 IR이 아니다 — 화면·위젯 조건을 적용하지 않는다(장비 상태 원천과 같다).
                expanded = alertsSource(src, where + ".source");
                basis = Optional.empty();
                main = Query.deviceStatus();
            } else {
                BuiltQuery built = query(QueryBudget.MAIN, kind, src, widgetScope, boardConditions, where + ".source");
                main = built.query();
                JsonObject.Builder out = JsonObject.builder().put("kind", kind).put("request", built.request());
                if (kind.equals("stats")) {
                    out.put("auto_interval", src.find("auto_interval").orElse(JsonBool.of(false)))
                            .put("compare", src.find("compare").orElse(Json.of("none")));
                    // §4.21: then·bind·time은 그대로 옮긴다. 없으면 S11 전 응답과 같게 칸을 두지 않는다.
                    src.find("then").ifPresent(value -> out.put("then", value));
                    src.find("bind").ifPresent(value -> out.put("bind", value));
                    src.find("time").ifPresent(value -> out.put("time", value));
                    if (src.find("inputs").isPresent()) {
                        List<Json> expandedInputs = new ArrayList<>();
                        for (Json json : array(src, "inputs", where + ".source")) {
                            JsonObject input = object(json, where + ".source.inputs");
                            String inputId = text(input, "id", where + ".source.inputs");
                            BuiltQuery inputQuery = input(input, inputId, widgetScope, boardConditions,
                                    where + ".source.inputs." + inputId);
                            inputs.add(inputQuery.query());
                            expandedInputs.add(inputQuery.request());
                        }
                        out.put("inputs", JsonArray.of(expandedInputs));
                    }
                } else {
                    src.find("bind").ifPresent(value -> out.put("bind", value));
                }
                expanded = out.build();
            }
            JsonObject vizSource = object(source.find("viz").orElse(null), where + ".viz");
            ScoreModels.Resolved viz = scores.resolve(viz(vizSource, where),
                    name -> deviceType(name, where + ".viz.score.factors").code(), where);
            // §4.17: 갈래가 없으면 scope.device_type으로 읽는다(옛 위젯 그대로 유효).
            String group = optionalText(source, "group").orElseGet(() -> widgetScope
                    .flatMap(o -> optionalText(o, DEVICE_TYPE)).isPresent() ? GROUP_DEVICE_TYPE : GROUP_ANY);
            Optional<String> from = main.from();
            Function<String, Optional<FieldDefinition>> lookup = from.isPresent()
                    ? name -> SourceFields.of(from.get()).flatMap(registry -> registry.find(name))
                    : registry::find;
            WidgetInteractions.Interaction interaction = interactions.of(source, lookup);
            List<Query> queries = new ArrayList<>(inputs);
            queries.add(0, main);
            return new Widget(id, optionalText(source, "spec_ref"), text(source, "title", where),
                    text(source, "question", where), basis, expanded, viz, drilldown(source, where),
                    source.find("requires").isPresent() ? texts(source, "requires", where) : List.of(),
                    main, List.copyOf(inputs), group, interaction.json(), interaction.pillFields(),
                    optionalText(vizSource, "kind").orElse(""), vizSource.find("baseline").isPresent(),
                    chips(source, queries, where));
        }

        /**
         * 알람 원천(§4.35, CC1)을 content.yaml {@code AlertsWidgetSource}로. 콘텐츠 {@code rule_ids}가 있으면 룰마다 요청 하나(API
         * {@code rule_id}가 하나뿐이다), 없으면 하나. {@code handling_state}가 없으면 열린 알람 셋으로 채운다 — 화면이 기본값을
         * 따로 알 필요가 없게. {@code rule_kind}는 API 이름 {@code kind}로 옮긴다.
         */
        private static JsonObject alertsSource(JsonObject src, String where) {
            Json states = src.find("handling_state").orElse(OPEN_ALERT_STATES);
            List<Json> queries = new ArrayList<>();
            List<Json> rules = src.find("rule_ids").isPresent() ? array(src, "rule_ids", where) : List.of();
            if (rules.size() > QueryBudget.MAX_QUERIES) {
                throw new IllegalStateException(where + ": rule_ids가 " + rules.size() + "개다 — 룰마다 요청 하나라 "
                        + QueryBudget.MAX_QUERIES + "개까지(README §4.28·§4.35)");
            }
            for (int i = 0; i < Math.max(1, rules.size()); i++) {
                JsonObject.Builder query = JsonObject.builder().put("handling_state", states);
                src.find("condition_state").ifPresent(v -> query.put("condition_state", v));
                src.find("severity").ifPresent(v -> query.put("severity", v));
                src.find("rule_kind").ifPresent(v -> query.put("kind", v));
                if (!rules.isEmpty()) {
                    query.put("rule_id", rules.get(i));
                }
                queries.add(query.build());
            }
            return JsonObject.builder().put("kind", ALERTS).put("queries", JsonArray.of(queries))
                    .put("sort", src.find("sort").orElse(Json.of("severity")))
                    .put("range", src.find("range").orElse(Json.of("none")))
                    .put("limit", number(src, "limit", where)).build();
        }

        /**
         * 보조 질의 하나(§4.21)를 content.yaml {@code WidgetInput}으로. 범위는 그 질의의 {@code scope}, 없으면 위젯 {@code scope}.
         * {@code then}·{@code bind}·{@code time}은 그대로 옮기고, 없으면 빈 배열·{@code null}(content.yaml 필수 칸).
         */
        private BuiltQuery input(JsonObject input, String inputId, Optional<JsonObject> widgetScope,
                List<Json> boardConditions, String where) {
            String kind = text(input, "kind", where);
            if (!kind.equals("stats") && !kind.equals("search")) {
                throw new IllegalStateException(where + ": 보조 질의는 stats·search다: " + kind);
            }
            Optional<JsonObject> scope = input.find("scope").filter(JsonObject.class::isInstance)
                    .map(JsonObject.class::cast).or(() -> widgetScope);
            BuiltQuery built = query(inputId, kind, input, scope, boardConditions, where);
            JsonObject expanded = JsonObject.builder().put("id", inputId).put("kind", kind)
                    .put("request", built.request())
                    .put("auto_interval", input.find("auto_interval").orElse(JsonBool.of(false)))
                    .put("then", input.find("then").orElse(JsonArray.of(List.of())))
                    .put("bind", input.find("bind").orElse(JsonArray.of(List.of())))
                    .put("time", input.find("time").orElse(JsonNull.INSTANCE)).build();
            return new BuiltQuery(expanded, built.query());
        }

        /**
         * 질의 하나(원천 또는 보조)의 IR 틀: §4.1 펼치기 + §4.2 1~4(화면 장비 유형·조건, 이 질의의 범위·조건)를 {@code and}로.
         *
         * @param scopeObject 이 질의의 {@code scope}(보조 질의는 이미 위젯 범위로 채웠다)
         */
        private BuiltQuery query(String queryId, String kind, JsonObject src, Optional<JsonObject> scopeObject,
                List<Json> boardConditions, String where) {
            List<Json> conditions = new ArrayList<>(boardConditions);
            scopeObject.ifPresent(scope -> conditions.addAll(scope(scope, where)));
            conditions.addAll(conditions(src, "filter", where));
            Optional<Json> filter = combine(conditions, where);
            Set<String> metricOps = new TreeSet<>();
            Set<String> usedFields = new LinkedHashSet<>();
            filter.ifPresent(node -> collectFilterFields(node, usedFields));
            // S8 §4.11: source.from → IR 루트 source. 없으면 records(생략).
            Optional<String> from = optionalText(src, "from");
            Optional<Scope> scope = Optional.empty();
            if (from.isEmpty()) {
                Optional<String> module = scopeObject.flatMap(o -> optionalText(o, "module"));
                Optional<String> category = scopeObject.flatMap(o -> optionalText(o, CATEGORY))
                        .or(() -> module.map(moduleCategories::get));
                scope = Optional.of(new Scope(category, module));
            }
            JsonObject.Builder request = JsonObject.builder().put("version", IR_VERSION);
            from.ifPresent(name -> request.put("source", name));
            filter.ifPresent(node -> request.put("filter", node));
            switch (kind) {
                case "stats" -> {
                    JsonObject aggregation = object(src.find("aggregation").orElse(null), where + ".aggregation");
                    collectAggregation(aggregation, usedFields, metricOps);
                    request.put("aggregation", aggregation);
                }
                case "search" -> {
                    src.find("sort").ifPresent(sort -> {
                        request.put("sort", sort);
                        for (Json key : ((JsonArray) sort).items()) {
                            optionalText((JsonObject) key, "field").ifPresent(usedFields::add);
                        }
                    });
                    request.put("limit", number(src, "limit", where));
                    src.find("fields").ifPresent(list -> {
                        request.put("fields", list);
                        usedFields.addAll(texts(src, "fields", where));
                    });
                }
                default -> throw new IllegalStateException(where + ": 모르는 원천 " + kind);
            }
            // §4.21: then·bind가 화면에서 붙일 조건의 필드도 이 질의가 쓰는 필드다 — 레지스트리에 없으면 사용 불가로 알린다.
            for (String list : List.of("then", "bind")) {
                if (src.find(list).isPresent()) {
                    for (Json json : array(src, list, where)) {
                        optionalText(object(json, where + "." + list), "field").ifPresent(usedFields::add);
                    }
                }
            }
            Set<Long> categoryCodes = scopeObject.flatMap(o -> optionalText(o, "module")).map(moduleTypes::get)
                    .or(() -> scopeObject.flatMap(o -> optionalText(o, CATEGORY)).map(categoryTypes::get))
                    .orElse(Set.of());
            return new BuiltQuery(request.build(), new Query(queryId, Set.copyOf(metricOps), Set.copyOf(usedFields),
                    from, scope, deviceTypeCodes(filter), Set.copyOf(categoryCodes)));
        }

        /**
         * §4.27 2번: 펼친 정적 조건에서 {@code device_type}의 {@code eq}·{@code in} 코드. 맨 위 노드와 맨 위 {@code and}의 자식만
         * 본다 — {@code or}·{@code not} 아래의 값은 "이 질의가 읽는 유형"이 아니다.
         */
        private static Set<Long> deviceTypeCodes(Optional<Json> filter) {
            Set<Long> out = new LinkedHashSet<>();
            if (filter.isEmpty() || !(filter.get() instanceof JsonObject root)) {
                return out;
            }
            List<Json> nodes = optionalText(root, "op").filter("and"::equals).isPresent()
                    ? root.find("nodes").filter(JsonArray.class::isInstance).map(n -> ((JsonArray) n).items())
                            .orElse(List.of())
                    : List.of(root);
            for (Json json : nodes) {
                if (!(json instanceof JsonObject node)
                        || !optionalText(node, "field").filter(DEVICE_TYPE::equals).isPresent()) {
                    continue;
                }
                String op = optionalText(node, "op").orElse("");
                List<Json> literals = op.equals("eq") ? node.find("value").map(List::of).orElse(List.of())
                        : op.equals("in") ? node.find("values").filter(JsonArray.class::isInstance)
                                .map(v -> ((JsonArray) v).items()).orElse(List.of())
                        : List.of();
                for (Json literal : literals) {
                    if (literal instanceof JsonObject value && value.find("value").orElse(null) instanceof JsonNumber n
                            && n.integral()) {
                        out.add(n.longValue());
                    }
                }
            }
            return out;
        }

        /**
         * §4.27 카드 칩: {@code declared}(위젯 {@code device_types}) → {@code query}(모든 질의의 정적 조건) → {@code category}
         * (모든 질의의 범위 모듈·카테고리 → 레지스트리 장비 유형) → {@code none}. 사전에 없는 코드(사용자 정의 유형)는 빠지고,
         * 그래서 비면 다음 단계로 간다. 순서는 선언 순서, 그 밖은 사전 순서.
         */
        private DeviceTypeChips chips(JsonObject widget, List<Query> queries, String where) {
            List<String> declared = texts(widget, "device_types", where);
            if (!declared.isEmpty()) {
                List<DeviceTypeRef> refs = new ArrayList<>();
                for (String name : declared) {
                    refs.add(deviceType(name, where + ".device_types"));
                }
                requireAtMost(refs.size(), MAX_CHIPS, where + "의 device_types");
                return new DeviceTypeChips(CHIPS_DECLARED, List.copyOf(refs));
            }
            Set<Long> queryCodes = new LinkedHashSet<>();
            Set<Long> categoryCodes = new LinkedHashSet<>();
            for (Query query : queries) {
                queryCodes.addAll(query.queryTypes());
                categoryCodes.addAll(query.categoryTypes());
            }
            List<DeviceTypeRef> fromQuery = known(queryCodes);
            if (!fromQuery.isEmpty()) {
                return new DeviceTypeChips(CHIPS_QUERY, fromQuery);
            }
            List<DeviceTypeRef> fromCategory = known(categoryCodes);
            if (!fromCategory.isEmpty()) {
                return new DeviceTypeChips(CHIPS_CATEGORY, fromCategory);
            }
            return new DeviceTypeChips(CHIPS_NONE, List.of());
        }

        /** 사전 순서로 고른 유형. 사전 크기가 칩 상한을 넘을 수 없으므로(사전 = 내장 유형) 자르지 않는다. */
        private List<DeviceTypeRef> known(Set<Long> codes) {
            List<DeviceTypeRef> out = new ArrayList<>();
            for (DeviceTypeRef type : typeOrder) {
                if (codes.contains(type.code())) {
                    out.add(type);
                }
            }
            requireAtMost(out.size(), MAX_CHIPS, "카드 장비 유형 칩");
            return List.copyOf(out);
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
    }
}
