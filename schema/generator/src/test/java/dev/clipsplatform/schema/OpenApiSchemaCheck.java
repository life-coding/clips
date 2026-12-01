package dev.clipsplatform.schema;

import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * spec/openapi의 컴포넌트 스키마로 값을 검사한다 (작업 A3, 테스트 전용).
 *
 * <p>spec의 모양이 바뀌면(필수 키 추가 등) 생성물 검사가 따라 바뀌어야 하므로 키 목록을 테스트에
 * 옮겨 적지 않고 YAML을 직접 읽는다. 생성물이 쓰는 키워드만 다룬다: {@code $ref}, {@code type}
 * (배열 포함), {@code required}, {@code properties}, {@code additionalProperties: false}, {@code items},
 * {@code maxItems}, {@code minimum}, {@code minLength}, {@code maxLength}, {@code pattern}, {@code enum},
 * {@code oneOf}. **모르는 키워드를 만나면 실패한다** — 조용히 건너뛰면 검사가 비는 줄 모른다.
 *
 * <p>입력 값은 JSON을 Java 기본 모양(Map·List·String·Number·Boolean·null)으로 바꾼 것이다.
 */
final class OpenApiSchemaCheck {

    /** 검사에 영향이 없는 설명용 키워드. */
    private static final List<String> ANNOTATIONS = List.of("title", "description", "default", "examples", "example");
    private static final List<String> KNOWN = List.of("$ref", "type", "required", "properties", "additionalProperties",
            "items", "maxItems", "minimum", "minLength", "maxLength", "pattern", "enum", "oneOf");

    private final Path openapiDir;
    private final Map<String, Map<String, Object>> documents = new HashMap<>();

    OpenApiSchemaCheck(Path openapiDir) {
        this.openapiDir = openapiDir;
    }

    /**
     * @param file   spec/openapi 안의 파일 이름 (예: {@code data-query.yaml})
     * @param schema {@code components/schemas} 아래 이름
     * @return 위반 목록. 비었으면 통과
     */
    List<String> check(Object value, String file, String schema) {
        List<String> violations = new ArrayList<>();
        validate(value, component(file, schema), file, "$", violations);
        return violations;
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> component(String file, String schema) {
        Map<String, Object> components = (Map<String, Object>) document(file).get("components");
        Map<String, Object> schemas = (Map<String, Object>) components.get("schemas");
        Object found = schemas.get(schema);
        if (found == null) {
            throw new IllegalStateException(file + "에 스키마 '" + schema + "'가 없다");
        }
        return (Map<String, Object>) found;
    }

    private Map<String, Object> document(String file) {
        return documents.computeIfAbsent(file, f -> {
            try {
                // SafeConstructor: spec 파일이라도 YAML 태그로 임의 객체를 만들지 않는다.
                Yaml yaml = new Yaml(new SafeConstructor(new LoaderOptions()));
                return yaml.load(Files.readString(openapiDir.resolve(f)));
            } catch (IOException e) {
                throw new UncheckedIOException("spec 읽기 실패: " + f, e);
            }
        });
    }

    @SuppressWarnings("unchecked")
    private void validate(Object value, Map<String, Object> schema, String file, String path, List<String> out) {
        for (String keyword : schema.keySet()) {
            if (!KNOWN.contains(keyword) && !ANNOTATIONS.contains(keyword)) {
                throw new IllegalStateException(file + " " + path + ": 이 검사기가 모르는 키워드 '" + keyword
                        + "' — OpenApiSchemaCheck에 더한다");
            }
        }
        Object ref = schema.get("$ref");
        if (ref != null) {
            String text = (String) ref;
            int hash = text.indexOf('#');
            String targetFile = hash == 0 ? file : text.substring(0, hash);
            String name = text.substring(text.lastIndexOf('/') + 1);
            validate(value, component(targetFile, name), targetFile, path, out);
            return;
        }
        Object oneOf = schema.get("oneOf");
        if (oneOf != null) {
            int matched = 0;
            for (Object option : (List<Object>) oneOf) {
                List<String> trial = new ArrayList<>();
                validate(value, (Map<String, Object>) option, file, path, trial);
                if (trial.isEmpty()) {
                    matched++;
                }
            }
            if (matched != 1) {
                out.add(path + ": oneOf 중 정확히 하나와 맞아야 하는데 " + matched + "개와 맞는다: " + value);
            }
        }
        Object type = schema.get("type");
        if (type != null) {
            List<Object> types = type instanceof List<?> list ? (List<Object>) list : List.of(type);
            if (types.stream().noneMatch(t -> hasType(value, (String) t))) {
                out.add(path + ": 타입이 " + types + "가 아니다: " + value);
                return;
            }
        }
        Object enumValues = schema.get("enum");
        if (enumValues != null && !((List<Object>) enumValues).contains(value)) {
            out.add(path + ": 값 '" + value + "'이 " + enumValues + "에 없다");
        }
        if (value instanceof String text) {
            if (schema.get("minLength") instanceof Integer min && text.length() < min) {
                out.add(path + ": " + min + "자보다 짧다");
            }
            if (schema.get("maxLength") instanceof Integer max && text.length() > max) {
                out.add(path + ": " + max + "자보다 길다");
            }
            if (schema.get("pattern") instanceof String pattern && !Pattern.compile(pattern).matcher(text).find()) {
                out.add(path + ": '" + text + "'이 패턴 " + pattern + "과 맞지 않는다");
            }
        }
        if (value instanceof Number number && schema.get("minimum") instanceof Number min
                && number.doubleValue() < min.doubleValue()) {
            out.add(path + ": " + min + "보다 작다: " + number);
        }
        if (value instanceof List<?> list) {
            if (schema.get("maxItems") instanceof Integer max && list.size() > max) {
                out.add(path + ": 항목이 " + max + "개를 넘는다");
            }
            if (schema.get("items") instanceof Map<?, ?> items) {
                for (int i = 0; i < list.size(); i++) {
                    validate(list.get(i), (Map<String, Object>) items, file, path + "[" + i + "]", out);
                }
            }
        }
        if (value instanceof Map<?, ?> object) {
            Map<String, Object> properties = schema.get("properties") instanceof Map<?, ?> p
                    ? (Map<String, Object>) p : Map.of();
            if (schema.get("required") instanceof List<?> required) {
                for (Object key : required) {
                    if (!object.containsKey(key)) {
                        out.add(path + ": 필수 키 '" + key + "'이 없다");
                    }
                }
            }
            for (Map.Entry<?, ?> entry : object.entrySet()) {
                Object propertySchema = properties.get(entry.getKey());
                if (propertySchema == null) {
                    if (Boolean.FALSE.equals(schema.get("additionalProperties"))) {
                        out.add(path + ": spec에 없는 키 '" + entry.getKey() + "'");
                    }
                    continue;
                }
                validate(entry.getValue(), (Map<String, Object>) propertySchema, file,
                        path + "." + entry.getKey(), out);
            }
        }
    }

    private static boolean hasType(Object value, String type) {
        return switch (type) {
            case "null" -> value == null;
            case "string" -> value instanceof String;
            case "integer" -> value instanceof Integer || value instanceof Long
                    || value instanceof java.math.BigInteger;
            case "number" -> value instanceof Number;
            case "boolean" -> value instanceof Boolean;
            case "array" -> value instanceof List<?>;
            case "object" -> value instanceof Map<?, ?>;
            default -> throw new IllegalStateException("모르는 type: " + type);
        };
    }
}
