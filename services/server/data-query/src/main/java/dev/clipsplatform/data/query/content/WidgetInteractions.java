package dev.clipsplatform.data.query.content;

// 위젯 누르기 동작 풀기 (작업 H16). 규칙: spec/content/README.md §4.18(누르기 동작·기본 동작 표·하위 호환 묵시 동작),
// §4.19(peek → 옆 패널), §4.20(알약 필드). 응답: spec/openapi/content.yaml WidgetInteraction·WidgetAction.
//
// 왜 server가 푸는가: 화면은 필드 이름·개체 종류·장비 유형을 모른다(ADR-0009). 어떤 칸이 알약이 되는지, 어떤 값이 개체인지,
// 옛 콘텐츠(actions 없음)가 무엇을 하는지를 여기서 정해 주면 화면은 interaction만 보고 그린다.

import static dev.clipsplatform.data.query.content.ContentJson.array;
import static dev.clipsplatform.data.query.content.ContentJson.collectFilterFields;
import static dev.clipsplatform.data.query.content.ContentJson.object;
import static dev.clipsplatform.data.query.content.ContentJson.optionalText;
import static dev.clipsplatform.data.query.content.ContentJson.requireAtMost;
import static dev.clipsplatform.data.query.content.ContentJson.text;
import static dev.clipsplatform.data.query.content.ContentJson.texts;

import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.FieldType;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** 위젯 하나의 {@code interaction}을 만든다. 만들 때만 쓰고 상태를 들고 있지 않는다. */
final class WidgetInteractions {

    // spec/content/widget.schema.json ActionKind(README §4.18).
    static final String FILTER = "filter";
    static final String EXCLUDE = "exclude";
    static final String PEEK = "peek";
    static final String SEARCH = "search";
    static final String OPEN = "open";
    static final String TIME_ZOOM = "time_zoom";
    static final String EXPAND = "expand";

    /** content.yaml {@code WidgetInteraction.actions.maxItems}. 종류가 7개라 넘을 수 없지만 계약 상한을 지킨다. */
    private static final int MAX_ACTIONS = 8;
    /** content.yaml {@code WidgetAction.columns.maxItems}. */
    static final int MAX_COLUMNS = 8;
    /** content.yaml {@code WidgetAction.conditions.maxItems}. */
    private static final int MAX_CONDITIONS = 16;

    /** IR 집계 결과의 시각 칸(spec/ir/README.md §5). 필드가 아니다. */
    private static final String BUCKET_START = "bucket_start";

    /**
     * 펼친 누르기.
     *
     * @param json content.yaml {@code WidgetInteraction}
     * @param pillFields 이 위젯이 알약으로 만들 수 있는 필드: {@code filter}·{@code exclude}의 칸, 타일 {@code conditions}의 필드,
     *     {@code peek} 개체의 필드(README §4.20 "위젯 동작의 필드 칸 + 개체 필드"). 화면 {@code filter_fields}의 재료다
     */
    record Interaction(JsonObject json, Set<String> pillFields) {
    }

    /** 펼친 동작 하나(응답 칸 그대로). */
    private record Action(String kind, Optional<String> label, List<String> columns, Optional<String> column,
            Optional<String> entity, Optional<String> drawer, List<Json> conditions) {

        static Action plain(String kind, Optional<String> label) {
            return new Action(kind, label, List.of(), Optional.empty(), Optional.empty(), Optional.empty(), List.of());
        }

        JsonObject toJson() {
            return JsonObject.builder().put("kind", kind).put("label", nullable(label))
                    .put("columns", strings(columns)).put("column", nullable(column)).put("entity", nullable(entity))
                    .put("drawer", nullable(drawer)).put("conditions", JsonArray.of(conditions)).build();
        }
    }

    private final Map<String, JsonObject> constants;
    private final EntityDictionary entities;

    /**
     * @param constants 상수 이름 → 원천(타일 {@code conditions}의 상수 알약)
     * @param entities 개체 사전
     */
    WidgetInteractions(Map<String, JsonObject> constants, EntityDictionary entities) {
        this.constants = constants;
        this.entities = entities;
    }

    /**
     * @param widget 원천 위젯
     * @param lookup 위젯 원천의 이름 공간에서 필드를 찾는다(레코드 레지스트리 또는 원천 attacks)
     * @throws IllegalStateException 동작이 콘텐츠와 어긋난다(개체를 정할 수 없는 peek, 동작에 없는 default, 없는 상수)
     */
    Interaction of(JsonObject widget, Function<String, Optional<FieldDefinition>> lookup) {
        String where = "위젯 " + text(widget, "id", "위젯");
        JsonObject source = object(widget.find("source").orElse(null), where + ".source");
        String kind = text(source, "kind", where + ".source");
        JsonObject viz = object(widget.find("viz").orElse(null), where + ".viz");
        boolean stat = optionalText(viz, "kind").filter("stat"::equals).isPresent();
        Optional<JsonObject> drilldown = widget.find("drilldown").filter(JsonObject.class::isInstance)
                .map(JsonObject.class::cast);
        boolean timeSeries = kind.equals("stats") && source.find("aggregation").filter(JsonObject.class::isInstance)
                .flatMap(a -> optionalText((JsonObject) a, "kind")).filter("time_series"::equals).isPresent();
        boolean recordSearch = kind.equals("search") && optionalText(source, "from").isEmpty();
        boolean targetIsSearch = drilldown.flatMap(d -> d.find("target")).filter(JsonObject.class::isInstance)
                .flatMap(t -> optionalText((JsonObject) t, "screen")).filter(SEARCH::equals).isPresent();
        List<String> fieldColumns = stat ? List.of() : fieldColumns(source, kind, viz, lookup, where);

        List<Action> actions = new ArrayList<>();
        Optional<List<Json>> explicit = drilldown.flatMap(d -> d.find("actions")).filter(JsonArray.class::isInstance)
                .map(a -> ((JsonArray) a).items());
        if (explicit.isPresent()) {
            for (Json json : explicit.get()) {
                actions.add(explicitAction(object(json, where + ".drilldown.actions"), fieldColumns, targetIsSearch,
                        where));
            }
        } else {
            actions.addAll(implicitActions(fieldColumns, stat, drilldown, timeSeries, recordSearch, targetIsSearch,
                    where));
        }
        requireAtMost(actions.size(), MAX_ACTIONS, where + "의 동작");

        Optional<String> explicitDefault = drilldown.flatMap(d -> optionalText(d, "default"));
        if (explicitDefault.isPresent() && actions.stream().noneMatch(a -> a.kind().equals(explicitDefault.get()))) {
            // V18: default ∈ 동작(묵시 포함). 없는 동작을 기본으로 두면 화면이 누를 때 할 일이 없다.
            throw new IllegalStateException(where + ": drilldown.default " + explicitDefault.get() + "가 동작에 없다");
        }
        Optional<String> firstMove = actions.stream().map(Action::kind)
                .filter(k -> k.equals(OPEN) || k.equals(SEARCH)).findFirst();
        boolean columnFilter = actions.stream().anyMatch(a -> a.kind().equals(FILTER) && !a.columns().isEmpty());
        boolean tileFilter = actions.stream().anyMatch(a -> a.kind().equals(FILTER) && !a.conditions().isEmpty());
        // README §4.18 기본 동작 표. 값: default → filter(필드 칸이 있을 때) → open·search 중 첫 것 → 없음(메뉴만).
        Optional<String> value = explicitDefault.or(() -> columnFilter ? Optional.of(FILTER) : firstMove);
        Optional<String> bucket = has(actions, TIME_ZOOM) ? Optional.of(TIME_ZOOM) : value;
        Optional<String> tile = tileFilter ? Optional.of(FILTER) : firstMove;
        Optional<String> row = has(actions, EXPAND) ? Optional.of(EXPAND) : value;
        JsonObject defaults = JsonObject.builder().put("value", nullable(value)).put("bucket", nullable(bucket))
                .put("tile", nullable(tile)).put("row", nullable(row)).build();

        List<Json> actionJson = new ArrayList<>();
        Set<String> pillFields = new LinkedHashSet<>();
        for (Action action : actions) {
            actionJson.add(action.toJson());
            pillFields.addAll(pillFields(action, fieldColumns));
        }
        return new Interaction(JsonObject.builder().put("defaults", defaults).put("actions", JsonArray.of(actionJson))
                .build(), Set.copyOf(pillFields));
    }

    /**
     * 그린 표의 필드 칸(README §4.18 "필드 칸"): 이름이 필드인 결과 칸 — 집계 차원, 검색 {@code fields}. 지표·{@code bucket_start}·
     * {@code derive} 칸은 아니다. {@code derive}가 있으면 그린 표는 {@code per} + 계산한 칸이라 {@code per} 중 차원만 남는다(V5와 같은 표).
     *
     * <p>알약 값이 될 수 없는 칸도 뺀다: 원천 이름 공간에 없는 이름, 조건으로 못 쓰는 필드, 목록 필드(누른 칸의 값이 목록이라
     * 리터럴 하나가 아니다 — IR 4.15로 차원이 될 수도 없다), 시각 필드(시각은 {@code time_zoom}·화면 기간으로 좁힌다 — 마이크로초
     * {@code eq} 알약은 뜻이 없다). 상한(8)을 넘으면 앞의 8개.
     */
    private static List<String> fieldColumns(JsonObject source, String kind, JsonObject viz,
            Function<String, Optional<FieldDefinition>> lookup, String where) {
        List<String> candidates = new ArrayList<>();
        if (kind.equals("stats")) {
            JsonObject aggregation = object(source.find("aggregation").orElse(null), where + ".source.aggregation");
            optionalText(aggregation, "field").ifPresent(candidates::add);
            candidates.addAll(texts(aggregation, "fields", where));
            candidates.addAll(texts(aggregation, "group_by", where));
            Optional<JsonObject> derive = viz.find("derive").filter(JsonObject.class::isInstance)
                    .map(JsonObject.class::cast);
            if (derive.isPresent()) {
                List<String> per = texts(derive.get(), "per", where + ".viz.derive");
                candidates.retainAll(per);
            }
        } else if (kind.equals("search")) {
            if (source.find("fields").isPresent()) {
                candidates.addAll(texts(source, "fields", where));
            } else {
                for (Json json : viz.find("columns").filter(JsonArray.class::isInstance).map(a -> ((JsonArray) a).items())
                        .orElse(List.of())) {
                    optionalText(object(json, where + ".viz.columns"), "column").ifPresent(candidates::add);
                }
            }
        }
        // 장비 상태 원천의 칸은 device-registry 속성이라 IR 필드가 아니다(§4.2 — 조건을 받지 않는다).
        List<String> out = new ArrayList<>();
        for (String name : candidates) {
            if (name.equals(BUCKET_START) || out.contains(name)) {
                continue;
            }
            Optional<FieldDefinition> field = lookup.apply(name);
            if (field.isEmpty() || !field.get().searchable() || field.get().list()
                    || field.get().types().stream().allMatch(type -> type == FieldType.TIMESTAMP)) {
                continue;
            }
            out.add(name);
        }
        return out.size() > MAX_COLUMNS ? List.copyOf(out.subList(0, MAX_COLUMNS)) : List.copyOf(out);
    }

    private Action explicitAction(JsonObject action, List<String> fieldColumns, boolean targetIsSearch, String where) {
        String kind = text(action, "kind", where + ".drilldown.actions");
        Optional<String> label = optionalText(action, "label");
        return switch (kind) {
            case FILTER, EXCLUDE -> {
                List<String> columns = action.find("columns").isPresent()
                        ? texts(action, "columns", where + ".drilldown.actions") : fieldColumns;
                List<Json> conditions = action.find("conditions").isPresent()
                        ? conditions(array(action, "conditions", where), where) : List.of();
                yield new Action(kind, label, List.copyOf(columns), Optional.empty(), Optional.empty(),
                        Optional.empty(), conditions);
            }
            case PEEK -> peek(optionalText(action, "column"), optionalText(action, "entity"), label, where);
            case SEARCH -> searchAction(label, fieldColumns, targetIsSearch);
            case OPEN, TIME_ZOOM, EXPAND -> Action.plain(kind, label);
            default -> throw new IllegalStateException(where + ": 모르는 동작 " + kind);
        };
    }

    /**
     * README §4.18 "하위 호환": {@code actions}가 없는 위젯. 순서 = filter·exclude(필드 칸이 있을 때) → peek(그 칸 중 개체가
     * 있을 때) → time_zoom(시계열) → expand(레코드 검색) → search 또는 open(옛 target). 숫자 타일의 filter는 옛
     * {@code drilldown.filter}가 상수 참조·{@code eq}·{@code in}뿐일 때 그것을 conditions로 쓴다.
     */
    private List<Action> implicitActions(List<String> fieldColumns, boolean stat, Optional<JsonObject> drilldown,
            boolean timeSeries, boolean recordSearch, boolean targetIsSearch, String where) {
        List<Action> out = new ArrayList<>();
        if (!fieldColumns.isEmpty()) {
            out.add(new Action(FILTER, Optional.empty(), fieldColumns, Optional.empty(), Optional.empty(),
                    Optional.empty(), List.of()));
            out.add(new Action(EXCLUDE, Optional.empty(), fieldColumns, Optional.empty(), Optional.empty(),
                    Optional.empty(), List.of()));
            if (fieldColumns.stream().anyMatch(column -> entities.ofField(column).isPresent())) {
                out.add(peek(Optional.empty(), Optional.empty(), Optional.empty(), where));
            }
        } else if (stat) {
            Optional<List<Json>> legacy = drilldown.flatMap(d -> d.find("filter")).filter(JsonArray.class::isInstance)
                    .map(a -> ((JsonArray) a).items()).filter(items -> !items.isEmpty() && items.stream()
                            .allMatch(WidgetInteractions::pillCondition));
            legacy.ifPresent(items -> out.add(new Action(FILTER, Optional.empty(), List.of(), Optional.empty(),
                    Optional.empty(), Optional.empty(), conditions(items, where))));
        }
        if (timeSeries) {
            out.add(Action.plain(TIME_ZOOM, Optional.empty()));
        }
        if (recordSearch) {
            out.add(Action.plain(EXPAND, Optional.empty()));
        }
        if (drilldown.isPresent()) {
            out.add(targetIsSearch ? searchAction(Optional.empty(), fieldColumns, true)
                    : Action.plain(OPEN, Optional.empty()));
        }
        return out;
    }

    /** 옛 드릴다운 조건 중 알약이 될 수 있는 것: 상수 참조, {@code eq}·{@code in} 노드(README §4.18). */
    private static boolean pillCondition(Json json) {
        if (!(json instanceof JsonObject node)) {
            return false;
        }
        if (node.has("const_ref")) {
            return true;
        }
        return optionalText(node, "op").filter(op -> op.equals("eq") || op.equals("in")).isPresent();
    }

    /**
     * {@code search}: 대상이 검색이면 누른 행은 드릴다운 {@code pass}·{@code filter}로 가고(칸 없음), 아니면 누른 행의 필드 칸
     * 값마다 {@code eq}(content.yaml {@code WidgetAction}).
     */
    private static Action searchAction(Optional<String> label, List<String> fieldColumns, boolean targetIsSearch) {
        return new Action(SEARCH, label, targetIsSearch ? List.of() : fieldColumns, Optional.empty(), Optional.empty(),
                Optional.empty(), List.of());
    }

    /**
     * {@code peek}: 종류가 정해지면(콘텐츠 {@code entity} 또는 {@code column}의 필드) 옆 패널 화면까지 준다. 둘 다 없으면 누른
     * 칸마다 화면 {@code filter_fields[].entity}로 정한다(content.yaml). 정할 수 없는 종류는 기동 실패(V18).
     */
    private Action peek(Optional<String> column, Optional<String> entityName, Optional<String> label, String where) {
        Optional<EntityDictionary.Entity> entity;
        if (entityName.isPresent()) {
            entity = Optional.of(entities.find(entityName.get()).orElseThrow(
                    () -> new IllegalStateException(where + ": 개체 사전에 없는 종류 " + entityName.get())));
        } else if (column.isPresent()) {
            entity = Optional.of(entities.ofField(column.get()).orElseThrow(
                    () -> new IllegalStateException(where + ": 칸 " + column.get() + "의 필드가 개체 사전에 없다")));
        } else {
            entity = Optional.empty();
        }
        return new Action(PEEK, label, List.of(), column, entity.map(EntityDictionary.Entity::kind),
                entity.map(EntityDictionary.Entity::drawer), List.of());
    }

    /** 타일 {@code conditions}: 상수는 {@code const_ref}·{@code title}·풀린 노드, IR 노드는 그대로(content.yaml). */
    private List<Json> conditions(List<Json> items, String where) {
        requireAtMost(items.size(), MAX_CONDITIONS, where + "의 conditions");
        List<Json> out = new ArrayList<>();
        for (Json json : items) {
            JsonObject item = object(json, where + ".conditions");
            Optional<String> ref = optionalText(item, "const_ref");
            if (ref.isPresent()) {
                JsonObject constant = constants.get(ref.get());
                if (constant == null) {
                    throw new IllegalStateException(where + ": 없는 상수 " + ref.get());
                }
                out.add(JsonObject.builder().put("const_ref", ref.get())
                        .put("title", nullable(optionalText(constant, "title")))
                        .put("filter", object(constant.find("filter").orElse(null), "상수 " + ref.get() + ".filter"))
                        .build());
            } else {
                out.add(JsonObject.builder().put("const_ref", JsonNull.INSTANCE).put("title", JsonNull.INSTANCE)
                        .put("filter", item).build());
            }
        }
        return out;
    }

    /** 동작이 알약으로 만들 수 있는 필드(README §4.20). */
    private Set<String> pillFields(Action action, List<String> fieldColumns) {
        Set<String> out = new LinkedHashSet<>();
        switch (action.kind()) {
            case FILTER, EXCLUDE -> {
                out.addAll(action.columns());
                for (Json condition : action.conditions()) {
                    collectFilterFields(((JsonObject) condition).find("filter").orElseThrow(), out);
                }
            }
            case PEEK -> {
                // 옆 패널 안의 filter·exclude는 보던 화면에 알약을 더한다(§4.19) — 그 개체의 필드가 모두 알약 후보다.
                if (action.entity().isPresent()) {
                    out.addAll(entities.find(action.entity().get()).orElseThrow().fields());
                } else {
                    for (String column : fieldColumns) {
                        entities.ofField(column).ifPresent(entity -> out.addAll(entity.fields()));
                    }
                }
            }
            default -> {
                // search·open·time_zoom·expand는 알약을 만들지 않는다.
            }
        }
        return out;
    }

    private static boolean has(List<Action> actions, String kind) {
        return actions.stream().anyMatch(action -> action.kind().equals(kind));
    }

    private static Json nullable(Optional<String> value) {
        return value.map(Json::of).orElse(JsonNull.INSTANCE);
    }

    private static JsonArray strings(List<String> values) {
        List<Json> out = new ArrayList<>();
        values.forEach(value -> out.add(Json.of(value)));
        return JsonArray.of(out);
    }
}
