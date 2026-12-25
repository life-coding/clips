package dev.clipsplatform.data.ingestconfig.mapping;

// 매핑이 기댈 수 있는 콘텐츠: OCSF 카탈로그(GET /api/v1/ingest/ocsf/classes), 변환 규칙, 내장 사전.
//
// 카탈로그는 spec 그대로 "기존 공통·카테고리 필드 중 ocsf_path가 있는 것"이다(ADR-0011 §9-4: 사용자는 새 공통 필드를 만들
// 수 없다). 원본은 schema/model/common-fields.json·categories.json이고 class 이름·activity는 OCSF 1.10.0 스냅샷
// (schema/ocsf/1.10.0/snapshot.json)에서 읽는다. 목 서버(web/mock-server)의 작은 손 목록을 대신한다.
//
// 빼는 것과 그 이유:
// - 엔진이 헤더에 직접 채우는 칸(recv_time·tenant_id·site_id·device_id·device_type·module_id) — 매핑 대상이 아니다
// - 분류 필드(class_uid·category_uid·activity_id·type_uid·status_id·action_id·disposition_id) — 매핑의 ocsf 블록과
//   action 라벨에서 컴파일러가 계산한다(D3 mapping.go classifier). common에 쓰면 컴파일이 거절한다
// - unmapped.* 경로 — OCSF 대응이 없다는 표시다
// 더하는 것: action(조치 라벨). common-fields에는 ocsf_path가 비었지만(action_id로 유도) OCSF에 같은 이름의 문자열 속성
// `action`이 있고, 라벨이 있어야 action_id·disposition_id가 나간다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 콘텐츠 카탈로그. 불변이고 스레드 안전하다. */
public final class MappingContent {

    /** 클래스패스 위치(data-ingest-config build.gradle.kts processResources가 원본 경로에서 싣는다). */
    static final String RESOURCE_ROOT = "ingest-config-content/";

    /** 플랫폼 고정 OCSF 버전(ADR-0011 §2). */
    public static final String OCSF_VERSION = "1.10.0";

    private static final Set<String> ENGINE_HEADERS = Set.of("recv_time", "tenant_id", "site_id", "device_id",
            "device_type", "module_id");
    static final Set<String> CLASSIFICATION = Set.of("class_uid", "category_uid", "activity_id", "type_uid",
            "status_id", "action_id", "disposition_id");
    /**
     * 자체 OCSF 확장 class(schema/ocsf/extension/events, ADR-0011 §6). 장비 지표 로그(metrics 카테고리)를 등록할 때 고른다
     * (작업 J44, lead 결정 2026-12-25). 파일 이름은 고정 목록이다 — 외부 입력으로 리소스 이름을 만들지 않는다. 확장 class가
     * 늘면 여기와 build.gradle.kts를 함께 고친다(MappingContentExtensionTest가 빠진 파일을 알린다).
     */
    static final List<String> EXTENSION_CLASSES = List.of("device_metrics.json");

    private static final List<String> DICTIONARIES = List.of("action.json", "direction.json", "proto.json",
            "session-state.json", "severity.json");

    /**
     * 카탈로그 속성 하나(spec OcsfAttribute) + 엔진 쪽 정보.
     *
     * @param path OCSF 경로
     * @param flatName 저장 이름 = 엔진 매핑 대상 필드 이름
     * @param type 표준 타입
     * @param requirement {@code required}·{@code recommended}·{@code optional}
     * @param category 카테고리 필드면 그 카테고리, 공통 필드면 빈 값
     * @param enumValues 닫힌 값 목록(있으면)
     */
    public record Attribute(String path, String flatName, String type, String requirement,
            Optional<String> category, List<String> enumValues) {

        public Attribute {
            enumValues = List.copyOf(enumValues);
        }
    }

    /**
     * 카탈로그 class 하나.
     *
     * @param activities activity_id → 이름
     * @param categories 이 class를 쓰는 엔진 카테고리(categories.json 순서)
     */
    public record OcsfClass(long uid, String name, long categoryUid, String categoryName, Map<Long, String> activities,
            List<Attribute> attributes, List<String> categories) {

        public OcsfClass {
            activities = Map.copyOf(activities);
            attributes = List.copyOf(attributes);
            categories = List.copyOf(categories);
        }

        /** 경로와 저장 이름이 모두 맞는 속성. 저장 이름을 주지 않으면 경로가 맞는 첫 속성. */
        public Optional<Attribute> attribute(String path, Optional<String> flatName) {
            return attributes.stream().filter(a -> a.path().equals(path))
                    .filter(a -> flatName.isEmpty() || a.flatName().equals(flatName.get())).findFirst();
        }
    }

    private final Map<Long, OcsfClass> classes;
    private final Set<String> timeFormats;
    private final Map<String, String> dictionaryTargets;
    private final Map<String, Map<String, String>> dictionaryValues;
    private final Map<String, Map<String, String>> objects;
    private final Map<Long, Map<String, String>> classAttributeTypes;
    private final JsonObject catalogJson;

    private MappingContent(Map<Long, OcsfClass> classes, Set<String> timeFormats, Map<String, String> dictionaryTargets,
            Map<String, Map<String, String>> dictionaryValues, Map<String, Map<String, String>> objects,
            Map<Long, Map<String, String>> classAttributeTypes) {
        this.classes = Map.copyOf(classes);
        this.timeFormats = Set.copyOf(timeFormats);
        // 순서를 지킨다: dictionaryTablesFor가 사전 파일 순서로 돌려줘야 제안이 결정적이다.
        this.dictionaryTargets = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(dictionaryTargets));
        this.dictionaryValues = Map.copyOf(dictionaryValues);
        this.objects = Map.copyOf(objects);
        this.classAttributeTypes = Map.copyOf(classAttributeTypes);
        this.catalogJson = toJson(classes);
    }

    /**
     * 빌드에 실린 콘텐츠를 읽는다.
     *
     * @throws IllegalStateException 리소스가 없거나 모양이 다르다(빌드 결함)
     */
    public static MappingContent load() {
        JsonObject common = resource("model/common-fields.json");
        JsonObject categoriesDoc = resource("model/categories.json");
        JsonObject snapshot = resource("ocsf/snapshot.json");
        JsonObject transforms = resource("model/transforms.json");

        List<Attribute> commonAttributes = new ArrayList<>();
        for (JsonObject field : objects(common, "fields")) {
            String name = text(field, "name");
            String path = text(field, "ocsf_path");
            boolean header = text(field, "journal").startsWith("header:");
            if ("action".equals(name)) {
                commonAttributes.add(new Attribute("action", name, text(field, "type"), "recommended",
                        Optional.empty(), strings(field, "enum")));
                continue;
            }
            if (path.isEmpty() || path.startsWith("unmapped.") || CLASSIFICATION.contains(name)
                    || (header && ENGINE_HEADERS.contains(name))) {
                continue;
            }
            commonAttributes.add(new Attribute(path, name, text(field, "type"),
                    "event_time".equals(name) ? "required" : "optional", Optional.empty(), strings(field, "enum")));
        }

        Map<Long, String> categoryCaptions = new LinkedHashMap<>();
        for (JsonObject category : objects(snapshot, "categories")) {
            categoryCaptions.put(number(category, "uid"), text(category, "caption"));
        }
        Map<Long, JsonObject> snapshotClasses = new LinkedHashMap<>();
        Map<Long, Map<String, String>> classAttributeTypes = new LinkedHashMap<>();
        for (JsonObject c : objects(snapshot, "classes")) {
            snapshotClasses.put(number(c, "uid"), c);
            classAttributeTypes.put(number(c, "uid"), stringMap(c, "attributes"));
        }
        addExtensionClasses(snapshot, snapshotClasses, classAttributeTypes);
        Map<String, Map<String, String>> objectTypes = new LinkedHashMap<>();
        for (JsonObject o : objects(snapshot, "objects")) {
            objectTypes.put(text(o, "name"), stringMap(o, "attributes"));
        }

        Map<Long, List<Attribute>> categoryAttributes = new LinkedHashMap<>();
        Map<Long, List<String>> classCategories = new LinkedHashMap<>();
        for (JsonObject category : objects(categoriesDoc, "categories")) {
            String name = text(category, "name");
            List<Attribute> fields = new ArrayList<>();
            for (JsonObject field : objects(category, "fields")) {
                String path = text(field, "ocsf_path");
                if (!path.isEmpty() && !path.startsWith("unmapped.")) {
                    fields.add(new Attribute(path, text(field, "name"), text(field, "type"), "optional",
                            Optional.of(name), strings(field, "enum")));
                }
            }
            for (Json uid : array(category, "ocsf_classes").items()) {
                long classUid = ((JsonNumber) uid).longValue();
                categoryAttributes.computeIfAbsent(classUid, ignored -> new ArrayList<>()).addAll(fields);
                classCategories.computeIfAbsent(classUid, ignored -> new ArrayList<>()).add(name);
            }
        }

        Map<Long, OcsfClass> classes = new LinkedHashMap<>();
        for (Map.Entry<Long, List<String>> entry : classCategories.entrySet()) {
            JsonObject c = snapshotClasses.get(entry.getKey());
            if (c == null) {
                continue;
            }
            Map<Long, String> activities = new LinkedHashMap<>();
            c.find("enums").filter(JsonObject.class::isInstance).flatMap(e -> ((JsonObject) e).find("activity_id"))
                    .filter(JsonObject.class::isInstance).ifPresent(e -> ((JsonObject) e).members()
                            .forEach((id, label) -> activities.put(Long.parseLong(id), ((JsonString) label).value())));
            List<Attribute> attributes = new ArrayList<>(commonAttributes);
            Set<String> seen = new LinkedHashSet<>();
            attributes.forEach(a -> seen.add(a.flatName()));
            for (Attribute a : categoryAttributes.getOrDefault(entry.getKey(), List.of())) {
                if (seen.add(a.flatName())) {
                    attributes.add(a);
                }
            }
            long categoryUid = number(c, "category_uid");
            classes.put(entry.getKey(), new OcsfClass(entry.getKey(), text(c, "caption"), categoryUid,
                    categoryCaptions.getOrDefault(categoryUid, ""), activities, attributes, entry.getValue()));
        }

        Set<String> timeFormats = new LinkedHashSet<>();
        transforms.find("transforms").filter(JsonObject.class::isInstance)
                .flatMap(t -> ((JsonObject) t).find("time")).filter(JsonObject.class::isInstance)
                .flatMap(t -> ((JsonObject) t).find("formats")).filter(JsonObject.class::isInstance)
                .ifPresent(f -> timeFormats.addAll(((JsonObject) f).names()));

        Map<String, String> dictionaryTargets = new LinkedHashMap<>();
        Map<String, Map<String, String>> dictionaryValues = new LinkedHashMap<>();
        for (String file : DICTIONARIES) {
            JsonObject dictionary = resource("dictionaries/" + file);
            String target = text(dictionary, "target_field");
            dictionary.find("tables").filter(JsonObject.class::isInstance).ifPresent(tables ->
                    ((JsonObject) tables).members().forEach((table, body) -> {
                        dictionaryTargets.put(table, target);
                        Map<String, String> values = new LinkedHashMap<>();
                        ((JsonObject) body).find("values").filter(JsonObject.class::isInstance)
                                .ifPresent(v -> ((JsonObject) v).members().forEach((key, value) ->
                                        MappingDocument.scalar(value).ifPresent(text -> values.put(key, text))));
                        dictionaryValues.put(table, values);
                    }));
        }
        return new MappingContent(classes, timeFormats, dictionaryTargets, dictionaryValues, objectTypes,
                classAttributeTypes);
    }

    /** spec OcsfCatalog. */
    public JsonObject catalogJson() {
        return catalogJson;
    }

    public Optional<OcsfClass> ocsfClass(long uid) {
        return Optional.ofNullable(classes.get(uid));
    }

    /** 그 카테고리를 쓰는 첫 class(categories.json의 ocsf_classes 순서). */
    public Optional<Long> classForCategory(String category) {
        return classes.values().stream().filter(c -> c.categories().contains(category)).map(OcsfClass::uid)
                .findFirst();
    }

    /** transforms.json의 시각 형식(엔진이 아는 것뿐). */
    public Set<String> timeFormats() {
        return timeFormats;
    }

    /** 내장 사전 표의 대상 필드. 모르는 표면 빈 값. */
    public Optional<String> dictionaryTarget(String table) {
        return Optional.ofNullable(dictionaryTargets.get(table));
    }

    /** 그 필드를 대상으로 하는 내장 사전 표 이름(사전 파일 순서). 제안의 "사전 값 일치"(LO-R7 ②)가 쓴다. */
    public List<String> dictionaryTablesFor(String targetField) {
        List<String> out = new ArrayList<>();
        dictionaryTargets.forEach((table, target) -> {
            if (target.equals(targetField)) {
                out.add(table);
            }
        });
        return out;
    }

    /** 내장 사전 표의 값(미리보기가 쓴다). */
    public Map<String, String> dictionaryValues(String table) {
        return dictionaryValues.getOrDefault(table, Map.of());
    }

    /**
     * 경로가 OCSF 1.10.0의 그 class에 있는가(path_only 검사). 객체를 따라 내려가며 본다. {@code unmapped.*}는 OCSF의
     * unmapped 객체라 언제나 받는다.
     */
    public boolean pathExists(long classUid, String path) {
        if (path.startsWith("unmapped.") && path.length() > "unmapped.".length()) {
            return true;
        }
        Map<String, String> attributes = classAttributeTypes.get(classUid);
        String[] parts = path.split("\\.", -1);
        for (int i = 0; i < parts.length; i++) {
            if (attributes == null) {
                return false;
            }
            String type = attributes.get(parts[i]);
            if (type == null) {
                return false;
            }
            if (i < parts.length - 1) {
                attributes = objects.get(type.endsWith("[]") ? type.substring(0, type.length() - 2) : type);
            }
        }
        return true;
    }

    private static JsonObject toJson(Map<Long, OcsfClass> classes) {
        List<Json> items = new ArrayList<>();
        for (OcsfClass c : classes.values()) {
            List<Json> activities = new ArrayList<>();
            c.activities().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(a -> activities.add(
                    JsonObject.builder().put("id", a.getKey()).put("name", a.getValue()).build()));
            List<Json> attributes = new ArrayList<>();
            for (Attribute a : c.attributes()) {
                JsonObject.Builder attr = JsonObject.builder().put("path", a.path()).put("flat_name", a.flatName())
                        .put("type", a.type()).put("requirement", a.requirement());
                a.category().ifPresent(category -> attr.put("description", "카테고리 " + category + " 필드"));
                attributes.add(attr.build());
            }
            items.add(JsonObject.builder().put("class_uid", c.uid()).put("name", c.name())
                    .put("category_uid", c.categoryUid()).put("category_name", c.categoryName())
                    .put("activities", new JsonArray(activities)).put("attributes", new JsonArray(attributes)).build());
        }
        return JsonObject.builder().put("ocsf_version", OCSF_VERSION).put("classes", new JsonArray(items)).build();
    }

    /**
     * 확장 class를 스냅샷 class와 같은 모양으로 더한다: uid = internal_class_uid(내부 값, OCSF 레지스트리에 없다), 카테고리는
     * 스냅샷 카테고리 이름으로 찾고, 속성은 base_event 속성 + 확장 사전(dictionary.json)의 속성, activity는 class의 enum이다.
     * 코어 class와 uid가 겹치면 넣지 않는다(생성기도 겹치면 실패한다 — OcsfSchema).
     */
    private static void addExtensionClasses(JsonObject snapshot, Map<Long, JsonObject> classes,
            Map<Long, Map<String, String>> attributeTypes) {
        JsonObject dictionary = resource("ocsf/extension/dictionary.json");
        Map<String, String> extensionTypes = new LinkedHashMap<>();
        dictionary.find("attributes").filter(JsonObject.class::isInstance).ifPresent(a -> ((JsonObject) a).members()
                .forEach((name, body) -> {
                    if (!name.startsWith("$") && body instanceof JsonObject o) {
                        extensionTypes.put(name, text(o, "type"));
                    }
                }));
        Map<String, String> baseTypes = snapshot.find("base_event").filter(JsonObject.class::isInstance)
                .map(b -> stringMap((JsonObject) b, "attributes")).orElse(Map.of());
        Map<String, Long> categoryByName = new LinkedHashMap<>();
        for (JsonObject category : objects(snapshot, "categories")) {
            categoryByName.put(text(category, "name"), number(category, "uid"));
        }
        for (String file : EXTENSION_CLASSES) {
            JsonObject event = resource("ocsf/extension/events/" + file);
            long uid = number(event, "internal_class_uid");
            Long categoryUid = categoryByName.get(text(event, "category"));
            if (classes.containsKey(uid) || categoryUid == null) {
                continue;
            }
            Map<String, String> types = new LinkedHashMap<>(baseTypes);
            JsonObject activityEnum = JsonObject.builder().build();
            JsonObject attributes = event.find("attributes").filter(JsonObject.class::isInstance)
                    .map(JsonObject.class::cast).orElse(JsonObject.builder().build());
            for (Map.Entry<String, Json> attribute : attributes.members().entrySet()) {
                if ("activity_id".equals(attribute.getKey()) && attribute.getValue() instanceof JsonObject a) {
                    JsonObject.Builder labels = JsonObject.builder();
                    a.find("enum").filter(JsonObject.class::isInstance).ifPresent(e -> ((JsonObject) e).members()
                            .forEach((id, body) -> labels.put(id, body instanceof JsonObject o ? text(o, "caption") : id)));
                    activityEnum = labels.build();
                } else if (extensionTypes.containsKey(attribute.getKey())) {
                    types.put(attribute.getKey(), extensionTypes.get(attribute.getKey()));
                }
            }
            JsonObject.Builder typeJson = JsonObject.builder();
            types.forEach(typeJson::put);
            classes.put(uid, JsonObject.builder().put("uid", uid).put("name", text(event, "name"))
                    .put("caption", text(event, "caption")).put("category_uid", categoryUid)
                    .put("attributes", typeJson.build())
                    .put("enums", JsonObject.builder().put("activity_id", activityEnum).build()).build());
            attributeTypes.put(uid, types);
        }
    }

    private static JsonObject resource(String path) {
        try (InputStream in = MappingContent.class.getClassLoader().getResourceAsStream(RESOURCE_ROOT + path)) {
            if (in == null) {
                throw new IllegalStateException("콘텐츠 리소스가 없다: " + path);
            }
            return (JsonObject) Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException | JsonParseException | ClassCastException e) {
            throw new IllegalStateException("콘텐츠 리소스를 읽지 못했다: " + path, e);
        }
    }

    private static List<JsonObject> objects(JsonObject parent, String name) {
        List<JsonObject> out = new ArrayList<>();
        for (Json item : array(parent, name).items()) {
            if (item instanceof JsonObject object) {
                out.add(object);
            }
        }
        return out;
    }

    private static JsonArray array(JsonObject parent, String name) {
        return parent.find(name).filter(JsonArray.class::isInstance).map(JsonArray.class::cast)
                .orElse(new JsonArray(List.of()));
    }

    private static String text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(v -> ((JsonString) v).value()).orElse("");
    }

    private static long number(JsonObject object, String name) {
        return object.find(name).filter(JsonNumber.class::isInstance).map(v -> ((JsonNumber) v).longValue())
                .orElse(-1L);
    }

    private static List<String> strings(JsonObject object, String name) {
        List<String> out = new ArrayList<>();
        array(object, name).items().forEach(v -> {
            if (v instanceof JsonString s) {
                out.add(s.value());
            }
        });
        return out;
    }

    private static Map<String, String> stringMap(JsonObject object, String name) {
        Map<String, String> out = new LinkedHashMap<>();
        object.find(name).filter(JsonObject.class::isInstance).ifPresent(map -> ((JsonObject) map).members()
                .forEach((key, value) -> {
                    if (value instanceof JsonString s) {
                        out.put(key, s.value());
                    }
                }));
        return out;
    }
}
