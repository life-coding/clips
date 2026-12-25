package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.ModelField;
import dev.clipsplatform.data.schema.suggest.content.OcsfSchema;
import dev.clipsplatform.data.schema.suggest.content.SourceSchema;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 표시용 사전 (작업 A3). {@code schema/dictionaries/display.json}이 고른 사전을
 * spec/openapi/data-query.yaml의 {@code Dictionary} 모양으로 편다.
 *
 * <p>원천 사전은 모양이 제각각이다(S1 남은 문제 2): {@code device_types[]}, {@code modules[]} +
 * {@code categories.json}, {@code scale}, {@code names}. 원천을 고치지 않고 여기서 한 모양으로
 * 맞춘다. server(H3)는 생성물을 그대로 내보내기만 한다 — 장비별 분기 없이 콘텐츠만 바꿔
 * 사전을 더할 수 있게 하려는 것이다 (ADR-0009).
 *
 * <p>파서용 변환표({@code tables})는 내보내지 않는다. 화면은 저장된 값만 보기 때문이다(S1 결정).
 */
public final class DisplayDictionaries {

    /** spec DictionaryName의 길이 상한. */
    private static final int MAX_NAME_LENGTH = 64;
    /** spec DictionaryEntry.label·display_name의 길이 상한. */
    private static final int MAX_LABEL_LENGTH = 256;

    /** 표시 전용 사전(label_map)의 원천 디렉터리. {@code dictionaries/} 아래다. */
    private static final String LABELS_DIR = "labels";

    private final int version;
    private final List<ObjectNode> dictionaries;

    private DisplayDictionaries(int version, List<ObjectNode> dictionaries) {
        this.version = version;
        this.dictionaries = List.copyOf(dictionaries);
    }

    /**
     * 목록 파일을 읽고 사전마다 원천을 펴서 검사한다.
     *
     * @throws IllegalStateException 목록이나 원천이 spec 모양을 만들 수 없을 때. 생성이 실패한다
     */
    public static DisplayDictionaries build(Registry registry) {
        Path dictionariesDir = registry.schemaDir().resolve("dictionaries");
        Path manifestFile = dictionariesDir.resolve("display.json");
        String where = manifestFile.toString();
        JsonNode manifest = Content.read(manifestFile);

        Set<String> names = new LinkedHashSet<>();
        List<ObjectNode> built = new ArrayList<>();
        for (JsonNode item : Content.requireNode(manifest, "dictionaries", where)) {
            String name = Content.requireText(item, "name", where);
            String itemWhere = where + " / 사전 '" + name + "'";
            checkName(name, itemWhere);
            if (!names.add(name)) {
                throw new IllegalStateException(itemWhere + ": 사전 이름이 겹친다");
            }
            String source = Content.requireText(item, "source", itemWhere);
            // 목록은 사람이 고치는 파일이다. source가 dictionaries/ 밖을 가리키지 못하게 파일 이름만 받는다
            // (docs/coding-rules.md: 경로 조작 방지). 'ocsf'는 파일이 아니라 OCSF 스냅샷을 뜻하는 예약어다(A6).
            if (!"ocsf".equals(source) && (source.contains("/") || source.contains("\\") || source.startsWith(".")
                    || !source.endsWith(".json"))) {
                throw new IllegalStateException(itemWhere + ": source는 dictionaries/ 안의 파일 이름 하나다: '" + source + "'");
            }
            String shape = Content.requireText(item, "shape", itemWhere);

            ObjectNode dictionary = Content.newObject();
            dictionary.put("name", name);
            ArrayNode entries;
            switch (shape) {
                case "device_types" -> {
                    dictionary.put("version", registry.deviceTypes().version());
                    dictionary.put("key_type", "int64");
                    entries = deviceTypeEntries(registry);
                }
                case "modules" -> {
                    dictionary.put("version", ModuleIdLedger.VERSION);
                    dictionary.put("key_type", "int64");
                    entries = moduleEntries(registry, itemWhere);
                }
                case "code_map" -> {
                    JsonNode root = Content.read(dictionariesDir.resolve(source));
                    JsonNode version = Content.requireNode(root, "version", itemWhere);
                    if (!version.canConvertToInt() || version.asInt() < 0) {
                        throw new IllegalStateException(itemWhere + ": 원천 version은 0 이상의 정수다: " + version);
                    }
                    dictionary.put("version", version.asInt());
                    dictionary.put("key_type", "int64");
                    String entriesKey = Content.requireText(item, "entries", itemWhere);
                    entries = codeMapEntries(Content.requireNode(root, entriesKey, itemWhere + " / " + entriesKey),
                            itemWhere + " / " + source + " " + entriesKey);
                }
                case "label_map" -> {
                    // 표시 전용 원천은 dictionaries/labels/에 둔다. 수집 쪽(생성기 Dictionaries, ingest mapcompile)은
                    // dictionaries/ 바로 아래 파일만 변환표로 읽으므로 하위 디렉터리는 수집 규칙에 섞이지 않는다.
                    JsonNode root = Content.read(dictionariesDir.resolve(LABELS_DIR).resolve(source));
                    JsonNode version = Content.requireNode(root, "version", itemWhere);
                    if (!version.canConvertToInt() || version.asInt() < 0) {
                        throw new IllegalStateException(itemWhere + ": 원천 version은 0 이상의 정수다: " + version);
                    }
                    dictionary.put("version", version.asInt());
                    dictionary.put("key_type", "string");
                    String entriesKey = Content.requireText(item, "entries", itemWhere);
                    String entriesWhere = itemWhere + " / " + source + " " + entriesKey;
                    entries = labelMapEntries(Content.requireNode(root, entriesKey, entriesWhere), entriesWhere);
                    checkCoverage(registry, Content.textOrEmpty(item, "values_of"), entries, entriesWhere);
                }
                case "ocsf" -> {
                    if (!"ocsf".equals(source)) {
                        throw new IllegalStateException(itemWhere + ": shape ocsf의 source는 'ocsf'다");
                    }
                    // 라벨은 고정 버전 스냅샷에서 온다. 스냅샷이 바뀌면(업그레이드 PR) display.json의 version을 올린다.
                    dictionary.put("version", Content.requireNode(manifest, "version", where).asInt());
                    dictionary.put("key_type", "int64");
                    entries = ocsfEntries(registry.ocsf(), Content.requireText(item, "entries", itemWhere), itemWhere);
                }
                default -> throw new IllegalStateException(itemWhere + ": 모르는 shape '" + shape
                        + "' — device_types | modules | code_map | label_map | ocsf");
            }
            String description = Content.textOrEmpty(item, "description");
            if (description.isEmpty()) {
                dictionary.putNull("description");
            } else {
                dictionary.put("description", description);
            }
            checkEntries(entries, itemWhere);
            dictionary.set("entries", entries);
            built.add(dictionary);
        }
        if (built.isEmpty()) {
            throw new IllegalStateException(where + ": 사전이 하나도 없다");
        }
        JsonNode version = Content.requireNode(manifest, "version", where);
        return new DisplayDictionaries(version.asInt(), built);
    }

    private static ArrayNode deviceTypeEntries(Registry registry) {
        ArrayNode entries = Content.newObject().arrayNode();
        registry.deviceTypes().all().stream()
                .sorted(Comparator.comparingInt(DeviceTypes.DeviceType::sortOrder)
                        .thenComparingInt(DeviceTypes.DeviceType::code))
                .forEach(type -> {
                    ObjectNode entry = entries.addObject();
                    entry.put("code", type.code());
                    entry.put("label", type.name());
                    entry.put("display_name", type.displayName());
                    entry.put("sort_order", type.sortOrder());
                });
        return entries;
    }

    /**
     * module_id 사전. 범위 트리(docs/ui/search.md §3.2)를 그릴 수 있게 카테고리·장비 유형·원래 키를 붙인다.
     * {@code label}은 모듈 키, {@code source_key}는 원천 logId다(spec 예시와 같다).
     */
    private static ArrayNode moduleEntries(Registry registry, String where) {
        Map<String, String> moduleCategories = registry.model().moduleCategories();
        Set<String> categoryNames = new LinkedHashSet<>();
        registry.model().categories().forEach(c -> categoryNames.add(c.name()));

        ArrayNode entries = Content.newObject().arrayNode();
        // ModuleIdLedger.moduleIds()는 코드 오름차순이다.
        registry.moduleIds().moduleIds().forEach((moduleKey, code) -> {
            SourceSchema.SourceModule module = registry.source().module(moduleKey);
            String moduleWhere = where + " / 모듈 '" + moduleKey + "'";
            ObjectNode entry = entries.addObject();
            entry.put("code", code);
            entry.put("label", moduleKey);
            putTextOrNull(entry, "display_name", module.logName().strip());
            String category = moduleCategories.get(moduleKey);
            if (category == null) {
                // v0 범위 밖 모듈. 카테고리가 정해지지 않았음을 null로 알린다(spec DictionaryEntry.category).
                entry.putNull("category");
            } else {
                if (!categoryNames.contains(category)) {
                    throw new IllegalStateException(moduleWhere + ": 카테고리 '" + category + "'가 categories.json에 없다");
                }
                entry.put("category", category);
            }
            ArrayNode deviceTypes = entry.putArray("device_types");
            registry.deviceTypes().codesForSourceDevice(module.device(), moduleWhere).forEach(deviceTypes::add);
            putTextOrNull(entry, "source_key", module.logId());
        });
        return entries;
    }

    /**
     * OCSF 라벨 사전 (작업 A6). {@code label}은 기계 이름(클래스·카테고리 이름 또는 caption을 snake_case로),
     * {@code display_name}은 OCSF caption이다. 폐기 클래스는 넣지 않는다 — 저장 데이터에 나올 수 없다(생성기가 막는다).
     * status_id·action_id·disposition_id는 base_event의 기본 값 집합이다.
     */
    private static ArrayNode ocsfEntries(OcsfSchema ocsf, String which, String where) {
        ArrayNode entries = Content.newObject().arrayNode();
        java.util.List<OcsfSchema.OcsfClass> classes = ocsf.classes().values().stream()
                .filter(c -> !c.deprecated())
                .sorted(Comparator.comparingInt(OcsfSchema.OcsfClass::uid))
                .toList();
        switch (which) {
            case "class_uid" -> classes.forEach(c -> addEntry(entries, c.uid(), c.name(), c.caption()));
            case "category_uid" -> ocsf.categories().forEach((uid, caption) ->
                    addEntry(entries, uid, ocsf.categoryNames().get(uid), caption));
            case "type_uid" -> classes.forEach(c -> c.enumOf("activity_id").orElse(Map.of()).forEach((act, caption) ->
                    addEntry(entries, (long) c.uid() * 100 + act, c.name() + "." + snake(caption),
                            c.caption() + ": " + caption)));
            case "status_id", "action_id", "disposition_id" -> ocsf.baseEvent().enumOf(which)
                    .orElseThrow(() -> new IllegalStateException(where + ": base_event에 " + which + "가 없다"))
                    .forEach((code, caption) -> addEntry(entries, code, snake(caption), caption));
            default -> throw new IllegalStateException(where + ": 모르는 ocsf entries '" + which
                    + "' — class_uid | category_uid | type_uid | status_id | action_id | disposition_id");
        }
        return entries;
    }

    private static void addEntry(ArrayNode entries, long code, String label, String displayName) {
        ObjectNode entry = entries.addObject();
        entry.put("code", code);
        entry.put("label", label);
        entry.put("display_name", displayName);
    }

    /** OCSF caption → 기계 이름. 영문자·숫자 밖의 글자는 {@code _} 하나로 줄인다. */
    static String snake(String caption) {
        String lower = caption.toLowerCase(java.util.Locale.ROOT).replaceAll("[^a-z0-9]+", "_");
        return lower.replaceAll("^_+|_+$", "");
    }

    /** {@code "코드": "라벨"} 객체. {@code $}로 시작하는 키는 설명이라 건너뛴다. 코드 오름차순으로 낸다. */
    private static ArrayNode codeMapEntries(JsonNode map, String where) {
        if (!map.isObject()) {
            throw new IllegalStateException(where + ": '코드 → 라벨' 객체가 아니다");
        }
        List<long[]> order = new ArrayList<>();
        List<String> labels = new ArrayList<>();
        for (Map.Entry<String, JsonNode> e : map.properties()) {
            if (Content.isComment(e.getKey())) {
                continue;
            }
            long code;
            try {
                code = Long.parseLong(e.getKey());
            } catch (NumberFormatException ex) {
                throw new IllegalStateException(where + ": 코드 '" + e.getKey() + "'가 정수가 아니다 (key_type int64)", ex);
            }
            if (!e.getValue().isTextual()) {
                throw new IllegalStateException(where + ": 코드 " + code + "의 라벨이 문자열이 아니다");
            }
            order.add(new long[] {code, labels.size()});
            labels.add(e.getValue().asText());
        }
        order.sort(Comparator.comparingLong(pair -> pair[0]));
        ArrayNode entries = Content.newObject().arrayNode();
        for (long[] pair : order) {
            ObjectNode entry = entries.addObject();
            entry.put("code", pair[0]);
            entry.put("label", labels.get((int) pair[1]));
        }
        return entries;
    }

    /**
     * {@code "저장값": "표시 이름"} 객체 (작업 A18). 저장값이 라벨 문자열인 필드(action·category)와 국가 코드처럼
     * 코드가 문자열인 사전을 운영자 말로 보이려고 쓴다. {@code code}·{@code label}은 저장값, {@code display_name}은
     * 표시 이름이다. 원천의 선언 순서를 화면 순서로 지키려고 {@code sort_order}를 단다(문자열 코드 정렬은 뜻이 없다).
     */
    static ArrayNode labelMapEntries(JsonNode map, String where) {
        if (!map.isObject()) {
            throw new IllegalStateException(where + ": '저장값 → 표시 이름' 객체가 아니다");
        }
        ArrayNode entries = Content.newObject().arrayNode();
        int order = 0;
        for (Map.Entry<String, JsonNode> e : map.properties()) {
            if (Content.isComment(e.getKey())) {
                continue;
            }
            if (e.getKey().isEmpty() || !e.getValue().isTextual() || e.getValue().asText().isBlank()) {
                throw new IllegalStateException(where + ": 저장값 '" + e.getKey() + "'의 표시 이름이 빈 문자열이 아니어야 한다");
            }
            ObjectNode entry = entries.addObject();
            entry.put("code", e.getKey());
            entry.put("label", e.getKey());
            entry.put("display_name", e.getValue().asText());
            entry.put("sort_order", order++);
        }
        if (entries.isEmpty()) {
            throw new IllegalStateException(where + ": 항목이 없다");
        }
        return entries;
    }

    /**
     * {@code values_of}가 있으면 사전의 저장값 집합이 그 필드가 가질 수 있는 값 집합과 같아야 한다 — 라벨이 빠진 값이
     * 화면에 원문으로 섞이거나, 없는 값에 라벨이 남는 일을 생성 때 막는다. {@code category}는 카테고리 이름 전부,
     * 그 밖은 공통·카테고리 필드의 {@code enum}이다.
     */
    static void checkCoverage(Registry registry, String valuesOf, ArrayNode entries, String where) {
        if (valuesOf.isEmpty()) {
            return;
        }
        Set<String> expected = new java.util.TreeSet<>();
        if ("category".equals(valuesOf)) {
            registry.model().categories().forEach(c -> expected.add(c.name()));
        } else {
            ModelField field = registry.commonField(valuesOf)
                    .or(() -> registry.model().categories().stream().flatMap(c -> c.fields().stream())
                            .filter(f -> f.name().equals(valuesOf)).findFirst())
                    .orElseThrow(() -> new IllegalStateException(where + ": values_of '" + valuesOf + "'는 공통·카테고리 필드가 아니다"));
            if (field.enumValues().isEmpty()) {
                throw new IllegalStateException(where + ": values_of '" + valuesOf + "'는 값 목록(enum)이 있는 필드여야 한다");
            }
            expected.addAll(field.enumValues());
        }
        Set<String> actual = new java.util.TreeSet<>();
        entries.forEach(e -> actual.add(e.get("code").asText()));
        if (!expected.equals(actual)) {
            throw new IllegalStateException(where + ": 저장값이 '" + valuesOf + "'의 값 집합과 다르다. 기대 " + expected
                    + ", 실제 " + actual);
        }
    }

    private static void putTextOrNull(ObjectNode node, String field, String value) {
        if (value.isEmpty()) {
            node.putNull(field);
        } else {
            node.put(field, value);
        }
    }

    private static void checkName(String name, String where) {
        boolean ok = !name.isEmpty() && name.length() <= MAX_NAME_LENGTH
                && name.charAt(0) >= 'a' && name.charAt(0) <= 'z'
                && name.chars().allMatch(c -> c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_');
        if (!ok) {
            throw new IllegalStateException(where + ": 사전 이름은 ^[a-z][a-z0-9_]*$, 64자 이하다");
        }
    }

    /** spec이 요구하는 항목 규칙: code 유일, label 1~256자, display_name 256자 이하. */
    private static void checkEntries(ArrayNode entries, String where) {
        Set<String> codes = new LinkedHashSet<>();
        for (JsonNode entry : entries) {
            // 문자열 코드(label_map)와 정수 코드를 같은 규칙으로 본다 — 한 사전 안에서 key_type은 하나다.
            String code = entry.get("code").asText();
            if (!codes.add(code)) {
                throw new IllegalStateException(where + ": 코드 " + code + "가 겹친다");
            }
            String label = entry.get("label").asText();
            if (label.isEmpty() || label.length() > MAX_LABEL_LENGTH) {
                throw new IllegalStateException(where + ": 코드 " + code + "의 label은 1~256자다: '" + label + "'");
            }
            JsonNode displayName = entry.get("display_name");
            if (displayName != null && displayName.asText().length() > MAX_LABEL_LENGTH) {
                throw new IllegalStateException(where + ": 코드 " + code + "의 display_name이 256자를 넘는다");
            }
        }
    }

    /** 사전 이름들. 목록 파일 순서다. */
    public List<String> names() {
        return dictionaries.stream().map(d -> d.get("name").asText()).toList();
    }

    /** {@code gen/json/dictionaries.json}의 내용. {@code dictionaries[]}의 항목 하나가 spec {@code Dictionary} 하나다. */
    public ObjectNode toJson(int schemaVersion) {
        ObjectNode root = Content.newObject();
        root.put("$comment", "표시용 코드값 사전 (작업 A3). 생성물이다 — 손으로 고치지 않는다. 원천: "
                + "dictionaries/display.json이 고른 사전들. dictionaries[]의 항목 하나가 "
                + "spec/openapi/data-query.yaml의 Dictionary 하나이고, 목록 응답(DictionarySummary)은 "
                + "여기서 entry_count를 세어 만든다. 항목 순서는 sort_order가 있으면 그것, 없으면 code 오름차순이다.");
        root.put("version", version);
        root.put("schema_version", schemaVersion);
        ArrayNode list = root.putArray("dictionaries");
        dictionaries.forEach(d -> list.add(d.deepCopy()));
        return root;
    }
}
