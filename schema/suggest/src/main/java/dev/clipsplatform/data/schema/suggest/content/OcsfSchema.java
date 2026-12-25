package dev.clipsplatform.data.schema.suggest.content;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 고정 버전의 OCSF 사전 스냅샷 + 자체 확장 정의 (작업 A6, ADR-0011 §2·§6).
 *
 * <p>입력은 {@code schema/ocsf/<버전>/snapshot.json}(커밋된 스냅샷, {@link OcsfSnapshotBuilder})과
 * {@code schema/ocsf/extension/}(OCSF 확장 형식의 자체 확장)이다. 빌드는 이 파일만 읽는다 — 네트워크를 쓰지 않는다.
 *
 * <p>여기서 던지는 예외가 곧 빌드 실패다: 스냅샷에 없는 {@code ocsf_path}, 폐기된 클래스·속성,
 * 코어와 겹치는 확장 uid.
 *
 * <p>스레드 안전: 생성 뒤 불변이다.
 */
public final class OcsfSchema {

    /** OCSF에 대응이 없는 원천 속성의 경로 접두어. 뒤 이름은 검사하지 않는다(OCSF가 구조를 정하지 않는다). */
    public static final String UNMAPPED_PREFIX = "unmapped.";

    private final String version;
    private final Map<Integer, String> categories;
    private final Map<Integer, String> categoryNames;
    private final Map<Integer, OcsfClass> classes;
    private final OcsfClass baseEvent;
    private final Map<String, Map<String, String>> objects;
    private final Map<String, Set<String>> deprecatedObjectAttributes;
    private final Set<String> deprecatedObjects;
    private final Extension extension;

    private OcsfSchema(String version,
                       Map<Integer, String> categories,
                       Map<Integer, String> categoryNames,
                       Map<Integer, OcsfClass> classes,
                       OcsfClass baseEvent,
                       Map<String, Map<String, String>> objects,
                       Map<String, Set<String>> deprecatedObjectAttributes,
                       Set<String> deprecatedObjects,
                       Extension extension) {
        this.version = version;
        this.categories = Collections.unmodifiableMap(new LinkedHashMap<>(categories));
        this.categoryNames = Collections.unmodifiableMap(new LinkedHashMap<>(categoryNames));
        this.classes = Collections.unmodifiableMap(new LinkedHashMap<>(classes));
        this.baseEvent = baseEvent;
        this.objects = Collections.unmodifiableMap(new LinkedHashMap<>(objects));
        this.deprecatedObjectAttributes = Collections.unmodifiableMap(new LinkedHashMap<>(deprecatedObjectAttributes));
        this.deprecatedObjects = Collections.unmodifiableSet(new LinkedHashSet<>(deprecatedObjects));
        this.extension = extension;
    }

    /**
     * 스냅샷과 확장 정의를 읽는다.
     *
     * @param ocsfDir {@code schema/ocsf}
     * @param version {@code registry.json}의 {@code ocsf_version}. 스냅샷의 버전과 같아야 한다
     */
    public static OcsfSchema load(Path ocsfDir, String version) {
        Path snapshotFile = ocsfDir.resolve(version).resolve("snapshot.json");
        if (!Files.exists(snapshotFile)) {
            throw new IllegalStateException("OCSF 스냅샷이 없다: " + snapshotFile
                    + " (registry.json의 ocsf_version과 schema/ocsf/<버전>/ 디렉터리가 맞아야 한다)");
        }
        JsonNode root = Content.read(snapshotFile);
        String where = snapshotFile.toString();
        String snapshotVersion = Content.requireText(root, "ocsf_version", where);
        if (!snapshotVersion.equals(version)) {
            throw new IllegalStateException(where + ": 스냅샷 버전 " + snapshotVersion
                    + "이 registry.json의 ocsf_version " + version + "과 다르다");
        }

        Map<Integer, String> categories = new TreeMap<>();
        Map<String, Integer> categoryByName = new TreeMap<>();
        for (JsonNode c : Content.requireNode(root, "categories", where)) {
            categories.put(c.path("uid").asInt(), c.path("caption").asText());
            categoryByName.put(c.path("name").asText(), c.path("uid").asInt());
        }

        Map<Integer, OcsfClass> classes = new LinkedHashMap<>();
        for (JsonNode c : Content.requireNode(root, "classes", where)) {
            OcsfClass parsed = readClass(c, c.path("uid").asInt(), c.path("category_uid").asInt(), false);
            classes.put(parsed.uid(), parsed);
        }
        OcsfClass baseEvent = readClass(Content.requireNode(root, "base_event", where), 0, 0, false);

        Map<String, Map<String, String>> objects = new TreeMap<>();
        Map<String, Set<String>> deprecatedAttrs = new TreeMap<>();
        Set<String> deprecatedObjects = new LinkedHashSet<>();
        for (JsonNode o : Content.requireNode(root, "objects", where)) {
            String name = o.path("name").asText();
            objects.put(name, textMap(o.path("attributes")));
            deprecatedAttrs.put(name, textSet(o.path("deprecated_attributes")));
            if (o.path("deprecated").asBoolean(false)) {
                deprecatedObjects.add(name);
            }
        }

        Extension extension = Extension.load(ocsfDir.resolve("extension"), baseEvent, classes, categoryByName);
        extension.classes().forEach((uid, c) -> classes.put(uid, c));
        Map<Integer, String> categoryNames = new TreeMap<>();
        categoryByName.forEach((name, uid) -> categoryNames.put(uid, name));
        return new OcsfSchema(snapshotVersion, categories, categoryNames, classes, baseEvent, objects, deprecatedAttrs,
                deprecatedObjects, extension);
    }

    private static OcsfClass readClass(JsonNode c, int uid, int categoryUid, boolean extension) {
        Map<String, Map<Long, String>> enums = new LinkedHashMap<>();
        c.path("enums").properties().forEach(e -> enums.put(e.getKey(), longKeyed(e.getValue())));
        return new OcsfClass(uid, c.path("name").asText("base_event"), c.path("caption").asText("Base Event"),
                categoryUid, c.path("deprecated").asBoolean(false), textMap(c.path("attributes")),
                textSet(c.path("deprecated_attributes")), enums, extension);
    }

    public static Map<Long, String> longKeyed(JsonNode node) {
        Map<Long, String> out = new TreeMap<>();
        node.properties().forEach(e -> out.put(Long.parseLong(e.getKey()), e.getValue().asText()));
        return Collections.unmodifiableMap(out);
    }

    private static Map<String, String> textMap(JsonNode node) {
        Map<String, String> out = new LinkedHashMap<>();
        node.properties().forEach(e -> out.put(e.getKey(), e.getValue().asText()));
        return Content.ordered(out);
    }

    private static Set<String> textSet(JsonNode node) {
        Set<String> out = new LinkedHashSet<>();
        node.forEach(n -> out.add(n.asText()));
        return Collections.unmodifiableSet(out);
    }

    public String version() {
        return version;
    }

    /** OCSF 카테고리 uid → 표시 이름(caption). */
    public Map<Integer, String> categories() {
        return categories;
    }

    /** OCSF 카테고리 uid → 기계 이름(network, findings …). */
    public Map<Integer, String> categoryNames() {
        return categoryNames;
    }

    /** class_uid 오름차순이 아니라 스냅샷 순서(코어) + 확장 순서다. 폐기 클래스도 들어 있다. */
    public Map<Integer, OcsfClass> classes() {
        return classes;
    }

    public OcsfClass baseEvent() {
        return baseEvent;
    }

    public Extension extension() {
        return extension;
    }

    /**
     * 매핑·카테고리가 쓸 클래스. 없거나 폐기됐으면 빌드 실패다.
     *
     * @throws IllegalStateException 스냅샷·확장에 없는 class_uid, 또는 폐기 클래스
     */
    public OcsfClass requireUsableClass(int classUid, String where) {
        OcsfClass c = classes.get(classUid);
        if (c == null) {
            throw new IllegalStateException(where + ": class_uid " + classUid + "이 OCSF " + version
                    + " 스냅샷에도 자체 확장에도 없다");
        }
        if (c.deprecated()) {
            throw new IllegalStateException(where + ": class_uid " + classUid + " (" + c.caption()
                    + ")은 OCSF " + version + "에서 폐기된 클래스다. 대체 클래스를 쓴다");
        }
        return c;
    }

    /**
     * {@code ocsf_path}가 스냅샷(또는 자체 확장)에 실제로 있는지 본다.
     *
     * <p>규칙: {@code unmapped.<이름>}은 통과(이름 모양만 본다). 첫 조각은 {@code scope} 클래스들 중 하나의 최상위
     * 속성이거나 자체 확장 사전의 속성이어야 한다. 나머지 조각은 객체 타입을 따라 내려간다(배열은 건너 본다).
     * 폐기된 속성·객체를 지나면 실패한다.
     *
     * @param scope 첫 조각을 찾을 클래스들. 공통 필드는 코어의 폐기되지 않은 모든 클래스 + base_event
     * @return 경로가 배열을 지나는가. 배열 경로는 1:1 대응이 아니라 자동 별칭을 만들지 않는다
     * @throws IllegalStateException 경로가 없거나 폐기된 것을 지날 때
     */
    public boolean checkPath(String path, Collection<OcsfClass> scope, String where) {
        String[] parts = path.split("\\.", -1);
        for (String part : parts) {
            if (part.isEmpty() || !part.chars().allMatch(ch -> ch >= 'a' && ch <= 'z' || ch >= '0' && ch <= '9' || ch == '_')) {
                throw new IllegalStateException(where + ": ocsf_path '" + path + "'의 조각은 [a-z0-9_]+이다");
            }
        }
        if (path.startsWith(UNMAPPED_PREFIX)) {
            if (parts.length != 2) {
                throw new IllegalStateException(where + ": unmapped 경로는 'unmapped.<이름>' 한 단계다: '" + path + "'");
            }
            return false;
        }
        String first = parts[0];
        String type = null;
        boolean deprecatedEverywhere = true;
        for (OcsfClass c : scope) {
            String t = c.attributes().get(first);
            if (t != null) {
                type = type == null ? t : type;
                deprecatedEverywhere &= c.deprecatedAttributes().contains(first);
            }
        }
        if (type == null) {
            type = extension.attributes().get(first);
            deprecatedEverywhere = false;
        }
        if (type == null) {
            throw new IllegalStateException(where + ": ocsf_path '" + path + "'의 '" + first
                    + "'이 OCSF " + version + "의 해당 클래스(" + classNames(scope) + ")에도 자체 확장 사전에도 없다");
        }
        if (deprecatedEverywhere) {
            throw new IllegalStateException(where + ": ocsf_path '" + path + "'의 '" + first + "'은 폐기된 속성이다");
        }
        boolean array = type.endsWith("[]");
        for (int i = 1; i < parts.length; i++) {
            String objectName = type.endsWith("[]") ? type.substring(0, type.length() - 2) : type;
            Map<String, String> attrs = objects.get(objectName);
            if (attrs == null) {
                throw new IllegalStateException(where + ": ocsf_path '" + path + "'에서 '" + parts[i - 1]
                        + "'은 객체가 아니다(타입 " + type + ")");
            }
            if (deprecatedObjects.contains(objectName)) {
                throw new IllegalStateException(where + ": ocsf_path '" + path + "'이 폐기된 객체 '" + objectName + "'을 지난다");
            }
            String next = attrs.get(parts[i]);
            if (next == null) {
                throw new IllegalStateException(where + ": ocsf_path '" + path + "'의 '" + parts[i]
                        + "'이 OCSF " + version + " 객체 '" + objectName + "'에 없다");
            }
            if (deprecatedObjectAttributes.getOrDefault(objectName, Set.of()).contains(parts[i])) {
                throw new IllegalStateException(where + ": ocsf_path '" + path + "'의 '" + parts[i]
                        + "'은 객체 '" + objectName + "'에서 폐기된 속성이다");
            }
            type = next;
            array |= type.endsWith("[]");
        }
        if (objects.containsKey(type.endsWith("[]") ? type.substring(0, type.length() - 2) : type)) {
            throw new IllegalStateException(where + ": ocsf_path '" + path + "'이 값이 아니라 객체(" + type
                    + ")를 가리킨다. 잎 속성까지 적는다");
        }
        return array;
    }

    /** 공통 필드의 경로 검사 범위: 폐기되지 않은 코어 클래스 전부 + base_event. */
    public List<OcsfClass> allUsableClasses() {
        List<OcsfClass> out = new ArrayList<>();
        out.add(baseEvent);
        classes.values().stream().filter(c -> !c.deprecated()).forEach(out::add);
        return List.copyOf(out);
    }

    private static String classNames(Collection<OcsfClass> scope) {
        if (scope.size() > 3) {
            return scope.size() + "개 클래스";
        }
        return String.join(", ", scope.stream().map(c -> c.caption() + "(" + c.uid() + ")").toList());
    }

    /**
     * OCSF 클래스 하나(코어 또는 자체 확장).
     *
     * @param attributes 상속·profile include를 푼 최상위 속성 → 타입({@code ip_t}, 객체 이름, 배열은 {@code []})
     * @param enums      분류 enum(activity_id, status_id, severity_id, action_id, disposition_id) 코드 → caption
     * @param extension  자체 확장 클래스인가. 그렇다면 uid는 내부 전용이다(ADR-0011 미결정 1의 결정)
     */
    public record OcsfClass(int uid,
                            String name,
                            String caption,
                            int categoryUid,
                            boolean deprecated,
                            Map<String, String> attributes,
                            Set<String> deprecatedAttributes,
                            Map<String, Map<Long, String>> enums,
                            boolean extension) {

        public OcsfClass {
            attributes = Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
            deprecatedAttributes = Collections.unmodifiableSet(new LinkedHashSet<>(deprecatedAttributes));
            enums = Collections.unmodifiableMap(new LinkedHashMap<>(enums));
        }

        /** 이 클래스의 enum. 클래스가 그 속성을 갖지 않으면 빈 값. */
        public Optional<Map<Long, String>> enumOf(String attribute) {
            return Optional.ofNullable(enums.get(attribute));
        }
    }

    /**
     * 자체 확장 ({@code schema/ocsf/extension/}). 이름은 {@code extension.json}의 {@code name} 한 곳에만 있다.
     *
     * @param name       확장 이름(사용자 결정 2026-12-06: {@code secdev}). OCSF 메타스키마 규칙으로 검사한다
     * @param attributes 확장 사전 속성 → OCSF 타입
     * @param classes    확장 클래스. 키는 내부 class_uid
     */
    public record Extension(String name, Map<String, String> attributes, Map<Integer, OcsfClass> classes) {

        /**
         * OCSF 1.10.0 {@code metaschema/extension.schema.json}의 {@code name} 규칙(소문자·숫자·밑줄).
         * 메타스키마는 빈 문자열도 허용하지만 이름 없는 확장은 의미가 없어 한 글자 이상으로 묶는다.
         */
        public static final Pattern EXTENSION_NAME = Pattern.compile("^[a-z0-9_]+$");

        public Extension {
            attributes = Collections.unmodifiableMap(new LinkedHashMap<>(attributes));
            classes = Collections.unmodifiableMap(new LinkedHashMap<>(classes));
        }

        static Extension load(Path dir,
                              OcsfClass baseEvent,
                              Map<Integer, OcsfClass> coreClasses,
                              Map<String, Integer> categoryByName) {
            Path extFile = dir.resolve("extension.json");
            JsonNode ext = Content.read(extFile);
            String name = Content.requireText(ext, "name", extFile.toString());
            if (!EXTENSION_NAME.matcher(name).matches()) {
                // OCSF는 확장 이름을 속성·profile 앞에 붙여 쓴다(확장/이름). 규칙 밖 이름은 OCSF 도구가 거절한다.
                throw new IllegalStateException(extFile + ": 확장 이름 '" + name + "'이 OCSF 규칙 "
                        + EXTENSION_NAME.pattern() + "에 맞지 않는다(metaschema/extension.schema.json)");
            }
            if (!ext.path("uid").isNull()) {
                // 사용자 결정(2026-12-03): 레지스트리 등록 전까지 내부 전용. uid를 적는 순간 OCSF로 내보낼 수 있다고
                // 오해하게 되므로, 등록할 때 이 검사와 함께 바꾼다.
                throw new IllegalStateException(extFile + ": uid는 등록 전까지 null이다(ADR-0011 미결정 1의 결정)");
            }
            Path dictFile = dir.resolve("dictionary.json");
            Map<String, String> attributes = new LinkedHashMap<>();
            Content.requireNode(Content.read(dictFile), "attributes", dictFile.toString()).properties().forEach(e -> {
                if (!Content.isComment(e.getKey())) {
                    attributes.put(e.getKey(), Content.requireText(e.getValue(), "type", dictFile + " / " + e.getKey()));
                }
            });
            for (String attr : attributes.keySet()) {
                if (baseEvent.attributes().containsKey(attr)
                        || coreClasses.values().stream().anyMatch(c -> c.attributes().containsKey(attr))) {
                    throw new IllegalStateException(dictFile + ": 확장 속성 '" + attr
                            + "'이 OCSF 코어에 이미 있다. 코어 속성을 쓴다(ADR-0011 §6)");
                }
            }

            Map<Integer, OcsfClass> classes = new LinkedHashMap<>();
            Path eventsDir = dir.resolve("events");
            List<Path> files;
            try (Stream<Path> stream = Files.list(eventsDir)) {
                files = stream.filter(p -> Content.fileNameOf(p).endsWith(".json")).sorted().toList();
            } catch (IOException e) {
                throw new UncheckedIOException("확장 클래스 디렉터리 읽기 실패: " + eventsDir, e);
            }
            for (Path file : files) {
                JsonNode c = Content.read(file);
                String where = file.toString();
                if (!"base_event".equals(Content.requireText(c, "extends", where))) {
                    throw new IllegalStateException(where + ": 확장 클래스는 base_event만 상속한다(초안 범위)");
                }
                int classUid = Content.requireNode(c, "internal_class_uid", where).asInt();
                String categoryName = Content.requireText(c, "category", where);
                Integer categoryUid = categoryByName.get(categoryName);
                if (categoryUid == null) {
                    throw new IllegalStateException(where + ": OCSF 스냅샷에 없는 카테고리 이름 '" + categoryName + "'");
                }
                if (classUid / 1000 != categoryUid) {
                    throw new IllegalStateException(where + ": internal_class_uid " + classUid
                            + "은 category_uid * 1000 + uid 모양이어야 한다(category " + categoryName + ")");
                }
                if (coreClasses.containsKey(classUid)) {
                    throw new IllegalStateException(where + ": internal_class_uid " + classUid
                            + "이 OCSF 코어 클래스 '" + coreClasses.get(classUid).caption() + "'와 겹친다");
                }
                Map<String, String> classAttrs = new LinkedHashMap<>(baseEvent.attributes());
                Map<String, Map<Long, String>> enums = new LinkedHashMap<>(baseEvent.enums());
                JsonNode attrs = c.path("attributes");
                for (Map.Entry<String, JsonNode> a : attrs.properties()) {
                    String attr = a.getKey();
                    String type = baseEvent.attributes().getOrDefault(attr, attributes.get(attr));
                    if (type == null) {
                        throw new IllegalStateException(where + ": 속성 '" + attr
                                + "'이 base_event에도 확장 사전에도 없다");
                    }
                    classAttrs.put(attr, type);
                    if (a.getValue().has("enum")) {
                        Map<Long, String> merged = new TreeMap<>(enums.getOrDefault(attr, Map.of()));
                        a.getValue().path("enum").properties().forEach(en ->
                                merged.put(Long.parseLong(en.getKey()), en.getValue().path("caption").asText()));
                        enums.put(attr, Collections.unmodifiableMap(merged));
                    }
                }
                classes.put(classUid, new OcsfClass(classUid, Content.requireText(c, "name", where),
                        Content.requireText(c, "caption", where), categoryUid, false, classAttrs, Set.of(), enums, true));
            }
            return new Extension(name, attributes, classes);
        }
    }
}
