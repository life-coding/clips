package dev.clipsplatform.app.visibility.ops;

// spec/openapi/*.yaml을 읽어 응답을 대조한다. 명세를 손으로 옮겨 적으면 반드시 어긋나므로
// 원본 파일을 그대로 읽는다.
//
// app-visibility-search 테스트의 OpenApiSchema를 옮겨 ops-metrics.yaml용으로 고친 것이다(테스트 소스는 모듈끼리
// 나눠 쓸 수 없다). 더한 것: unevaluatedProperties: false(Listener), minimum·maximum, maxLength, pattern,
// minItems — 운영 지표는 "음수가 아니다", "0~1"이 규칙의 일부라서다.
//
// 전체 JSON Schema 구현이 아니다. 응답을 검사하는 데 필요한 것만 다룬다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.yaml.snakeyaml.Yaml;

/** OpenAPI 스키마로 응답을 검사한다. */
final class OpenApiSchema {

    /** build.gradle.kts가 넘기는 spec 디렉터리 경로. */
    private static final String SPEC_DIR_PROPERTY = "spec.dir";

    private static final String OPS = "ops-metrics.yaml";
    private static final String COMMON = "common.yaml";

    /** {@code $ref} 사슬의 최대 길이. 순환 참조에서 멈추기 위한 것이다. */
    private static final int MAX_REF_HOPS = 16;

    private final Map<String, Map<String, Object>> documents = new LinkedHashMap<>();

    /** 수신 설정(S5) 명세. 서로를 참조하므로 함께 싣는다. */
    static final String DEVICE_REGISTRY = "device-registry.yaml";
    static final String INGEST_CONFIG = "ingest-config.yaml";
    static final String LOG_ONBOARDING = "log-onboarding.yaml";
    private static final String DATA_QUERY = "data-query.yaml";

    OpenApiSchema() {
        documents.put(OPS, load("openapi/" + OPS));
        documents.put(COMMON, load("openapi/" + COMMON));
        for (String name : List.of(DEVICE_REGISTRY, INGEST_CONFIG, LOG_ONBOARDING, DATA_QUERY)) {
            documents.put(name, load("openapi/" + name));
        }
    }

    /**
     * 다른 명세 파일의 스키마로 검사한다.
     *
     * @param document 명세 파일 이름(예 {@link #DEVICE_REGISTRY})
     */
    List<String> violations(String document, String schemaName, Json value) {
        return violationsIn(document, schemaName, value);
    }

    /**
     * 응답이 명세의 스키마와 맞는지 본다.
     *
     * @param schemaName {@code ops-metrics.yaml}의 {@code components.schemas} 이름
     * @param value 검사할 응답
     * @return 어긋난 점. 비어 있으면 맞다
     */
    List<String> violations(String schemaName, Json value) {
        return violationsIn(OPS, schemaName, value);
    }

    /**
     * 같은 일을 {@code common.yaml}의 스키마로 한다.
     *
     * @param schemaName {@code common.yaml}의 {@code components.schemas} 이름 (예: {@code Problem})
     */
    List<String> violationsInCommon(String schemaName, Json value) {
        return violationsIn(COMMON, schemaName, value);
    }

    private List<String> violationsIn(String document, String schemaName, Json value) {
        List<String> problems = new ArrayList<>();
        Node root = resolve(new Node(Map.of("$ref", "#/components/schemas/" + schemaName), document));
        check(root, value, "", problems);
        return problems;
    }

    private void check(Node node, Json value, String pointer, List<String> problems) {
        Node resolved = resolve(node);
        if (resolved.schema().containsKey("oneOf")) {
            checkOneOf(resolved, value, pointer, problems);
            return;
        }
        Node merged = resolved.schema().containsKey("allOf") ? flatten(resolved) : resolved;
        if (!matchesType(merged.schema().get("type"), value)) {
            problems.add(pointer + ": 타입이 " + merged.schema().get("type") + "가 아니다 ("
                    + value.typeName() + ")");
            return;
        }
        checkEnum(merged.schema(), value, pointer, problems);
        checkBounds(merged.schema(), value, pointer, problems);
        if (value instanceof JsonObject object) {
            checkObject(merged, object, pointer, problems);
        } else if (value instanceof JsonArray array
                && merged.schema().get("items") instanceof Map<?, ?> items) {
            for (int i = 0; i < array.size(); i++) {
                check(merged.child(asMap(items)), array.get(i), pointer + "/" + i, problems);
            }
        }
    }

    /**
     * {@code allOf}를 하나의 스키마로 합친다.
     *
     * <p><b>왜 가지마다 따로 검사하지 않는가:</b> 엄격한 JSON Schema에서는 {@code allOf}의 각 가지가
     * 독립으로 성립해야 하고, {@code SearchMeta}가 {@code additionalProperties: false}이므로
     * {@code StatsMeta}는 어떤 인스턴스로도 만족시킬 수 없다. 하지만 명세의 글이
     * "검색의 {@code SearchMeta}에 롤업 사용 여부를 <b>더한 것</b>"이라고 밝히고 있고, OpenAPI
     * 도구들도 {@code allOf}를 상속(합치기)으로 다룬다. 그래서 글이 말하는 뜻으로 읽는다.
     * (이 긴장은 F4에 보고했다 — H1 결과 절)
     */
    private Node flatten(Node node) {
        Map<String, Object> merged = new LinkedHashMap<>(node.schema());
        merged.remove("allOf");
        Map<String, Object> properties = new LinkedHashMap<>();
        Set<Object> required = new LinkedHashSet<>();
        if (merged.get("properties") instanceof Map<?, ?> own) {
            properties.putAll(asMap(own));
        }
        required.addAll(asList(merged.get("required")));
        for (Object branch : asList(node.schema().get("allOf"))) {
            Node resolved = resolve(node.child(asMap(branch)));
            Node branchNode = resolved.schema().containsKey("allOf") ? flatten(resolved) : resolved;
            branchNode.schema().forEach((name, declared) -> {
                if (!"properties".equals(name) && !"required".equals(name)) {
                    merged.putIfAbsent(name, declared);
                }
            });
            if (branchNode.schema().get("properties") instanceof Map<?, ?> branchProperties) {
                properties.putAll(asMap(branchProperties));
            }
            required.addAll(asList(branchNode.schema().get("required")));
        }
        merged.put("properties", properties);
        merged.put("required", new ArrayList<>(required));
        return new Node(merged, node.document());
    }

    /** {@code oneOf}는 하나라도 맞으면 된다. 전부 틀렸을 때만 알린다. */
    private void checkOneOf(Node node, Json value, String pointer, List<String> problems) {
        List<String> attempts = new ArrayList<>();
        for (Object branch : asList(node.schema().get("oneOf"))) {
            List<String> branchProblems = new ArrayList<>();
            check(node.child(asMap(branch)), value, pointer, branchProblems);
            if (branchProblems.isEmpty()) {
                return;
            }
            attempts.addAll(branchProblems);
        }
        problems.add(pointer + ": oneOf의 어느 쪽과도 맞지 않다 " + attempts);
    }

    private void checkObject(Node node, JsonObject object, String pointer, List<String> problems) {
        Map<String, Object> properties = node.schema().get("properties") instanceof Map<?, ?> map
                ? asMap(map) : Map.of();
        for (Object required : asList(node.schema().get("required"))) {
            if (!object.has(String.valueOf(required))) {
                problems.add(pointer + ": 필수 멤버가 없다: " + required);
            }
        }
        boolean closed = Boolean.FALSE.equals(node.schema().get("additionalProperties"))
                || Boolean.FALSE.equals(node.schema().get("unevaluatedProperties"));
        for (String name : object.names()) {
            Object property = properties.get(name);
            if (property == null) {
                if (closed && !properties.isEmpty()) {
                    problems.add(pointer + ": 명세에 없는 멤버다: " + name);
                }
                continue;
            }
            check(node.child(asMap(property)), object.members().get(name), pointer + "/" + name,
                    problems);
        }
    }

    private static void checkEnum(Map<String, Object> schema, Json value, String pointer,
            List<String> problems) {
        if (!(schema.get("enum") instanceof List<?> allowed) || !(value instanceof JsonString text)) {
            return;
        }
        if (!allowed.contains(text.value())) {
            problems.add(pointer + ": 열거에 없는 값이다: " + text.value() + " (" + allowed + ")");
        }
    }

    private static void checkBounds(Map<String, Object> schema, Json value, String pointer, List<String> problems) {
        if (value instanceof JsonNumber number) {
            if (schema.get("minimum") instanceof Number min && number.doubleValue() < min.doubleValue()) {
                problems.add(pointer + ": minimum " + min + "보다 작다: " + number.doubleValue());
            }
            if (schema.get("maximum") instanceof Number max && number.doubleValue() > max.doubleValue()) {
                problems.add(pointer + ": maximum " + max + "보다 크다: " + number.doubleValue());
            }
            if (schema.get("exclusiveMinimum") instanceof Number min && number.doubleValue() <= min.doubleValue()) {
                problems.add(pointer + ": exclusiveMinimum " + min + " 이하다: " + number.doubleValue());
            }
        } else if (value instanceof JsonString text) {
            if (schema.get("maxLength") instanceof Number max && text.value().length() > max.intValue()) {
                problems.add(pointer + ": maxLength " + max + "를 넘는다");
            }
            if (schema.get("pattern") instanceof String pattern
                    && !java.util.regex.Pattern.compile(pattern).matcher(text.value()).find()) {
                problems.add(pointer + ": pattern " + pattern + "과 맞지 않다: " + text.value());
            }
        } else if (value instanceof JsonArray array
                && schema.get("minItems") instanceof Number min && array.size() < min.intValue()) {
            problems.add(pointer + ": minItems " + min + "보다 적다");
        }
    }

    /** {@code type}은 문자열 하나 또는 {@code ['integer','null']} 같은 합집합이다. */
    private static boolean matchesType(Object type, Json value) {
        if (type == null) {
            return true;
        }
        if (type instanceof List<?> union) {
            for (Object single : union) {
                if (matchesType(single, value)) {
                    return true;
                }
            }
            return false;
        }
        return switch (String.valueOf(type)) {
            case "object" -> value instanceof JsonObject;
            case "array" -> value instanceof JsonArray;
            case "string" -> value instanceof JsonString;
            case "boolean" -> value instanceof JsonBool;
            case "null" -> value instanceof JsonNull;
            case "integer" -> value instanceof JsonNumber number && number.integral();
            case "number" -> value instanceof JsonNumber;
            default -> true;
        };
    }

    /**
     * {@code $ref}를 따라간다.
     *
     * <p>참조를 따라가면 <b>기준 문서도 함께 바뀐다.</b> {@code common.yaml}의 {@code PageInfo}가
     * 같은 파일의 {@code #/components/schemas/Cursor}를 가리키므로, 기준 문서를 들고 다니지 않으면
     * 그 참조를 {@code data-query.yaml}에서 찾게 된다.
     */
    private Node resolve(Node node) {
        Node current = node;
        for (int hops = 0; current.schema().get("$ref") instanceof String ref && hops < MAX_REF_HOPS;
                hops++) {
            int hash = ref.indexOf('#');
            String document = hash > 0 ? ref.substring(0, hash) : current.document();
            Map<String, Object> target = documents.get(document);
            if (target == null) {
                throw new AssertionError("모르는 명세 파일이다: " + ref);
            }
            current = new Node(pointerInto(target, ref.substring(hash + 1)), document);
        }
        return current;
    }

    private static Map<String, Object> pointerInto(Map<String, Object> document, String pointer) {
        Object current = document;
        for (String segment : pointer.split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            current = asMap(current).get(segment);
            if (current == null) {
                throw new AssertionError("명세에 없는 위치다: " + pointer);
            }
        }
        return asMap(current);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return (Map<String, Object>) value;
    }

    private static List<?> asList(Object value) {
        return value instanceof List<?> list ? list : List.of();
    }

    private static Map<String, Object> load(String relativePath) {
        String directory = System.getProperty(SPEC_DIR_PROPERTY);
        if (directory == null || directory.isBlank()) {
            throw new IllegalStateException(
                    "시스템 속성 " + SPEC_DIR_PROPERTY + "가 없다. build.gradle.kts를 확인한다");
        }
        Path path = Path.of(directory).resolve(relativePath);
        try {
            return new Yaml().load(Files.readString(path, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("명세를 읽을 수 없다: " + relativePath, e);
        }
    }

    /**
     * 스키마 조각과 그것이 들어 있는 파일.
     *
     * @param schema 스키마 조각
     * @param document 이 조각이 있는 명세 파일 이름. 상대 {@code $ref}의 기준이다
     */
    private record Node(Map<String, Object> schema, String document) {

        /** 같은 문서 안의 하위 조각. */
        Node child(Map<String, Object> inner) {
            return new Node(inner, document);
        }
    }
}
