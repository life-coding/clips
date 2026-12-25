package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Stream;

/**
 * OCSF 스키마 저장소(github.com/ocsf/ocsf-schema)의 한 태그에서 생성기 입력용 사전 스냅샷을 만든다
 * (작업 A6, ADR-0011 §2).
 *
 * <p>왜 따로 있는가: 빌드는 오프라인이어야 한다(빌드 중 내려받지 않는다). 그래서 사람이 OCSF 저장소를
 * 한 번 받아 이 도구로 스냅샷을 만들고 {@code schema/ocsf/<버전>/snapshot.json}으로 커밋한다.
 * {@code generate}는 커밋된 스냅샷만 읽는다. 업그레이드는 이 도구를 새 태그로 다시 돌리는 별도 PR이다.
 *
 * <p>무엇을 담는가: 생성기 검사에 필요한 것만 — 카테고리, 클래스(상속·profile include를 푼 최상위 속성과
 * 분류 enum), 객체(상속·include를 푼 속성), 분류 enum. 설명 문장은 담지 않는다(크기를 줄이려고).
 * 속성 타입은 {@code "ip_t"}, 객체면 객체 이름, 배열이면 뒤에 {@code []}를 붙인 문자열 하나로 적는다.
 *
 * <p>입력은 내려받은 저장소라 신뢰하지 않는다: 파일은 {@code events/}, {@code objects/}, {@code profiles/}
 * 아래의 {@code .json}만 읽고, include 경로가 저장소 밖을 가리키면 실패한다.
 */
public final class OcsfSnapshotBuilder {

    /** 분류 enum으로 스냅샷에 담는 속성. 생성기가 사전·값 검사를 이 enum으로 한다. */
    static final List<String> CLASSIFICATION_ENUMS =
            List.of("activity_id", "status_id", "severity_id", "action_id", "disposition_id");

    private final Path root;
    private final JsonNode dictionary;

    private OcsfSnapshotBuilder(Path root) {
        this.root = root.toAbsolutePath().normalize();
        this.dictionary = Content.read(this.root.resolve("dictionary.json")).path("attributes");
    }

    /**
     * 사용법: {@code OcsfSnapshotBuilder <ocsf-schema 저장소> <출력 파일> <태그> <커밋>}.
     * {@code ./gradlew :schema:generator:ocsfSnapshot -PocsfDir=... -PocsfTag=... -PocsfCommit=...}가 부른다.
     */
    public static void main(String[] args) {
        if (args.length != 4) {
            System.err.println("사용법: OcsfSnapshotBuilder <ocsf-schema 디렉터리> <출력 snapshot.json> <태그> <커밋>");
            System.exit(2);
            return;
        }
        ObjectNode snapshot = new OcsfSnapshotBuilder(Path.of(args[0])).build(args[2], args[3]);
        Content.write(Path.of(args[1]), snapshot);
        System.out.println("OCSF 스냅샷: " + args[1] + " (version " + snapshot.get("ocsf_version").asText() + ")");
    }

    ObjectNode build(String tag, String commit) {
        ObjectNode out = Content.newObject();
        out.put("$comment", "OCSF 사전 스냅샷 (작업 A6, ADR-0011 §2). 생성물이 아니라 커밋된 입력이다 — "
                + "OcsfSnapshotBuilder로 OCSF 저장소의 한 태그에서 만든다(schema/README.md §12). 손으로 고치지 않는다. "
                + "원본 라이선스: Apache License 2.0, 같은 디렉터리의 LICENSE·NOTICE.");
        out.put("ocsf_version", Content.read(root.resolve("version.json")).path("version").asText());
        ObjectNode source = out.putObject("source");
        source.put("repository", "https://github.com/ocsf/ocsf-schema");
        source.put("tag", tag);
        source.put("commit", commit);
        out.put("license", "Apache-2.0");

        ArrayNode categories = out.putArray("categories");
        Map<String, Integer> categoryUids = new TreeMap<>();
        JsonNode categoryAttrs = Content.read(root.resolve("categories.json")).path("attributes");
        new TreeMap<>(fields(categoryAttrs)).forEach((name, node) -> categoryUids.put(name, node.path("uid").asInt()));
        categoryUids.entrySet().stream()
                .sorted(Map.Entry.comparingByValue())
                .forEach(e -> {
                    ObjectNode c = categories.addObject();
                    c.put("uid", e.getValue());
                    c.put("name", e.getKey());
                    c.put("caption", categoryAttrs.path(e.getKey()).path("caption").asText());
                });

        ObjectNode enums = out.putObject("enums");
        for (String name : CLASSIFICATION_ENUMS) {
            enums.set(name, sortedByCode(enumCaptions(dictionary.path(name).path("enum"))));
        }

        Map<String, JsonNode> events = readDir("events");
        ArrayNode classes = out.putArray("classes");
        Map<Integer, ObjectNode> byUid = new TreeMap<>();
        for (Map.Entry<String, JsonNode> e : events.entrySet()) {
            JsonNode node = e.getValue();
            if (!node.has("uid")) {
                continue; // 추상 클래스(network, system …). 상속으로만 쓰인다.
            }
            String categoryName = inherited(events, node, "category");
            int categoryUid = categoryName.isEmpty() || "other".equals(categoryName)
                    ? 0 : requireCategory(categoryUids, categoryName, e.getKey());
            int classUid = categoryUid * 1000 + node.path("uid").asInt();
            ObjectNode c = Content.newObject();
            c.put("uid", classUid);
            c.put("name", node.path("name").asText());
            c.put("caption", node.path("caption").asText());
            c.put("category_uid", categoryUid);
            c.put("deprecated", node.has("@deprecated"));
            putAttributesAndEnums(c, resolveAttributes(events, node, e.getKey()));
            if (byUid.put(classUid, c) != null) {
                throw new IllegalStateException("OCSF class_uid가 겹친다: " + classUid + " (" + e.getKey() + ")");
            }
        }
        byUid.values().forEach(classes::add);

        // 추상 base_event: 자체 확장 클래스(ADR-0011 §6)가 상속하는 속성과 기본 enum. uid가 없어 위 목록에 없다.
        JsonNode baseEvent = events.get("base_event");
        if (baseEvent == null) {
            throw new IllegalStateException("events/base_event.json이 없다");
        }
        putAttributesAndEnums(out.putObject("base_event"), resolveAttributes(events, baseEvent, "base_event"));

        Map<String, JsonNode> objects = readDir("objects");
        ArrayNode objectsOut = out.putArray("objects");
        new TreeMap<>(objects).forEach((file, node) -> {
            String name = node.path("name").asText();
            if (name.isEmpty()) {
                return;
            }
            ObjectNode o = objectsOut.addObject();
            o.put("name", name);
            o.put("deprecated", node.has("@deprecated"));
            ObjectNode attrOut = o.putObject("attributes");
            List<String> deprecatedAttrs = new ArrayList<>();
            new TreeMap<>(resolveAttributes(objects, node, file)).forEach((attrName, attr) -> {
                attrOut.put(attrName, typeOf(attrName, attr));
                if (attr.has("@deprecated") || dictionary.path(attrName).has("@deprecated")) {
                    deprecatedAttrs.add(attrName);
                }
            });
            ArrayNode dep = o.putArray("deprecated_attributes");
            deprecatedAttrs.forEach(dep::add);
        });
        return out;
    }

    /** 상속을 푼 속성 표, 폐기 속성 목록, 분류 enum(사전 enum 위에 정의의 enum을 덮은 것)을 담는다. */
    private void putAttributesAndEnums(ObjectNode target, Map<String, JsonNode> attributes) {
        ObjectNode attrOut = target.putObject("attributes");
        List<String> deprecatedAttrs = new ArrayList<>();
        ObjectNode enumsOut = target.putObject("enums");
        new TreeMap<>(attributes).forEach((name, attr) -> {
            attrOut.put(name, typeOf(name, attr));
            if (attr.has("@deprecated") || dictionary.path(name).has("@deprecated")) {
                deprecatedAttrs.add(name);
            }
            if (CLASSIFICATION_ENUMS.contains(name)) {
                ObjectNode merged = enumCaptions(dictionary.path(name).path("enum"));
                merged.setAll(enumCaptions(attr.path("enum")));
                enumsOut.set(name, sortedByCode(merged));
            }
        });
        ArrayNode dep = target.putArray("deprecated_attributes");
        deprecatedAttrs.forEach(dep::add);
    }

    private static int requireCategory(Map<String, Integer> uids, String name, String where) {
        Integer uid = uids.get(name);
        if (uid == null) {
            throw new IllegalStateException(where + ": categories.json에 없는 카테고리 '" + name + "'");
        }
        return uid;
    }

    /** 이름 → 노드. 키는 디렉터리 기준 상대 경로가 아니라 정의의 {@code name}이다(상속이 이름으로 가리킨다). */
    private Map<String, JsonNode> readDir(String dir) {
        Map<String, JsonNode> byName = new TreeMap<>();
        try (Stream<Path> files = Files.walk(root.resolve(dir))) {
            files.filter(p -> Content.fileNameOf(p).endsWith(".json"))
                    .sorted()
                    .forEach(p -> {
                        JsonNode node = Content.read(p);
                        String name = node.path("name").asText();
                        if (!name.isEmpty()) {
                            byName.put(name, node);
                        }
                    });
        } catch (IOException e) {
            throw new UncheckedIOException("OCSF 디렉터리 읽기 실패: " + dir, e);
        }
        return byName;
    }

    /** 상속 사슬을 따라 처음 비지 않은 칸 값. */
    private static String inherited(Map<String, JsonNode> defs, JsonNode node, String field) {
        Set<String> seen = new LinkedHashSet<>();
        JsonNode current = node;
        while (current != null) {
            String value = current.path(field).asText("");
            if (!value.isEmpty()) {
                return value;
            }
            String parent = current.path("extends").asText("");
            if (parent.isEmpty() || !seen.add(parent)) {
                return "";
            }
            current = defs.get(parent);
        }
        return "";
    }

    /** 상속(부모 먼저) + {@code $include}(profile 파일)를 푼 속성. 자식 정의가 부모를 덮는다. */
    private Map<String, JsonNode> resolveAttributes(Map<String, JsonNode> defs, JsonNode node, String where) {
        List<JsonNode> chain = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        JsonNode current = node;
        while (current != null) {
            chain.add(0, current);
            String parent = current.path("extends").asText("");
            if (parent.isEmpty() || !seen.add(parent)) {
                break;
            }
            current = defs.get(parent);
        }
        Map<String, JsonNode> merged = new LinkedHashMap<>();
        for (JsonNode def : chain) {
            JsonNode attrs = def.path("attributes");
            for (String include : includes(attrs.path("$include"))) {
                fields(Content.read(safeResolve(include, where)).path("attributes"))
                        .forEach((k, v) -> mergeAttr(merged, k, v));
            }
            fields(attrs).forEach((k, v) -> mergeAttr(merged, k, v));
        }
        return merged;
    }

    private static void mergeAttr(Map<String, JsonNode> merged, String name, JsonNode attr) {
        if (Content.isComment(name)) {
            return;
        }
        JsonNode previous = merged.get(name);
        if (previous == null || !previous.isObject() || !attr.isObject()) {
            merged.put(name, attr);
            return;
        }
        ObjectNode combined = ((ObjectNode) previous).deepCopy();
        attr.properties().forEach(p -> {
            if ("enum".equals(p.getKey()) && combined.path("enum").isObject() && p.getValue().isObject()) {
                ((ObjectNode) combined.get("enum")).setAll((ObjectNode) p.getValue());
            } else {
                combined.set(p.getKey(), p.getValue());
            }
        });
        merged.put(name, combined);
    }

    private static List<String> includes(JsonNode node) {
        List<String> out = new ArrayList<>();
        if (node.isTextual()) {
            out.add(node.asText());
        } else if (node.isArray()) {
            node.forEach(n -> out.add(n.asText()));
        }
        return out;
    }

    /** include 경로를 저장소 안으로만 푼다. 받은 저장소는 신뢰하지 않는다. */
    private Path safeResolve(String include, String where) {
        Path resolved = root.resolve(include).normalize();
        if (!resolved.startsWith(root) || !include.endsWith(".json")) {
            throw new IllegalStateException(where + ": 저장소 밖을 가리키는 include '" + include + "'");
        }
        return resolved;
    }

    /** 속성 타입 문자열. 정의에 type이 있으면 그것, 없으면 사전의 것. 배열이면 {@code []}. */
    private String typeOf(String name, JsonNode attr) {
        JsonNode dict = dictionary.path(name);
        String type = attr.path("type").asText(dict.path("type").asText(""));
        if ("object_t".equals(type)) {
            type = attr.path("object_type").asText(dict.path("object_type").asText("object"));
        }
        if (type.isEmpty()) {
            throw new IllegalStateException("OCSF 속성 '" + name + "'의 타입을 dictionary.json에서 찾지 못했다");
        }
        boolean array = attr.path("is_array").asBoolean(dict.path("is_array").asBoolean(false));
        return array ? type + "[]" : type;
    }

    private static ObjectNode enumCaptions(JsonNode enumNode) {
        ObjectNode out = Content.newObject();
        fields(enumNode).forEach((code, v) -> out.put(code, v.path("caption").asText(code)));
        return out;
    }

    private static ObjectNode sortedByCode(ObjectNode node) {
        ObjectNode out = Content.newObject();
        List<String> codes = new ArrayList<>();
        node.fieldNames().forEachRemaining(codes::add);
        codes.sort((a, b) -> Long.compare(Long.parseLong(a), Long.parseLong(b)));
        codes.forEach(code -> out.set(code, node.get(code)));
        return out;
    }

    private static Map<String, JsonNode> fields(JsonNode node) {
        Map<String, JsonNode> out = new LinkedHashMap<>();
        if (node != null && node.isObject()) {
            node.properties().forEach(p -> out.put(p.getKey(), p.getValue()));
        }
        return out;
    }
}
