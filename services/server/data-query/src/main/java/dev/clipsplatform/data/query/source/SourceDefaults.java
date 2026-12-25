package dev.clipsplatform.data.query.source;

// 원천 attacks·entities의 콘텐츠 값(작업 H39 할 일 7, AN-K3 — G9 "장비 지식은 콘텐츠로", ADR-0009).
//
// 공격 단위 원천의 레코드 카테고리(spec/ir/sources.json attacks.record_category)와 개체 종류 기본 목록
// (schema/ddl/clickhouse/storage.properties entity.kinds·entity.action.*)을 Java 상수로 두지 않고 그 파일에서 읽는다 — 카테고리·종류를
// 바꿀 때 코드를 고치지 않게. 두 파일은 이 모듈 jar에 원본 경로 그대로 리소스로 들어간다(build.gradle.kts processResources).
// 파일이 없거나 모양이 틀리면 클래스 초기화가 실패한다 — 조용히 옛 값으로 돌면 저장소(MV)와 질의가 어긋난다.

import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Properties;

/** 읽기 전용 값. 불변이라 스레드 안전하다. */
final class SourceDefaults {

    /** 클래스패스 경로(저장소 원본 경로와 같다). */
    static final String SOURCES_RESOURCE = "spec/ir/sources.json";
    static final String STORAGE_RESOURCE = "schema/ddl/clickhouse/storage.properties";

    private SourceDefaults() {
    }

    /** sources.json {@code sources.attacks.record_category}. */
    static String attackRecordCategory() {
        return attackRecordCategory(read(SOURCES_RESOURCE));
    }

    static String attackRecordCategory(String sourcesJson) {
        try {
            Json root = Json.parse(sourcesJson);
            if (root instanceof JsonObject object
                    && object.find("sources").orElse(null) instanceof JsonObject sources
                    && sources.find("attacks").orElse(null) instanceof JsonObject attacks
                    && attacks.find("record_category").orElse(null) instanceof JsonString category
                    && !category.value().isBlank()) {
                return category.value();
            }
        } catch (JsonParseException e) {
            throw new IllegalStateException(SOURCES_RESOURCE + "를 읽을 수 없다", e);
        }
        throw new IllegalStateException(SOURCES_RESOURCE + "에 sources.attacks.record_category가 없다");
    }

    /** storage.properties의 개체 종류. 모양은 필드 타입에서 정한다(StorageLayout과 같은 규칙). */
    static List<EntitySource.Kind> entityKinds() {
        return entityKinds(read(STORAGE_RESOURCE), SchemaFieldRegistry.load());
    }

    static List<EntitySource.Kind> entityKinds(String storageProperties, FieldRegistry fields) {
        Properties props = new Properties();
        try {
            props.load(new StringReader(storageProperties));
        } catch (IOException e) {
            throw new IllegalStateException(STORAGE_RESOURCE + "를 읽을 수 없다", e);
        }
        List<EntitySource.Kind> out = new ArrayList<>();
        for (String entry : split(props.getProperty("entity.kinds", ""))) {
            int dot = entry.indexOf('.');
            if (dot <= 0 || dot == entry.length() - 1) {
                throw new IllegalStateException("entity.kinds 항목 '" + entry + "'은 <카테고리>.<필드>여야 한다");
            }
            String category = entry.substring(0, dot);
            String field = entry.substring(dot + 1);
            FieldDefinition definition = fields.find(field).orElseThrow(
                    () -> new IllegalStateException("entity.kinds의 필드 '" + field + "'가 스키마에 없다"));
            out.add(new EntitySource.Kind(category, field, shape(field, definition),
                    split(props.getProperty("entity.action." + entry, ""))));
        }
        if (out.isEmpty()) {
            throw new IllegalStateException(STORAGE_RESOURCE + "에 entity.kinds가 없다");
        }
        return List.copyOf(out);
    }

    private static EntitySource.Shape shape(String field, FieldDefinition definition) {
        return switch (definition.type()) {
            case IP -> EntitySource.Shape.IP;
            case INT32 -> field.endsWith("_port") ? EntitySource.Shape.PORT : EntitySource.Shape.INTEGER;
            case INT64 -> EntitySource.Shape.INTEGER;
            case STRING, COUNTRY -> EntitySource.Shape.TEXT;
            default -> throw new IllegalStateException("entity.kinds의 필드 '" + field + "' 타입 "
                    + definition.type() + "은 개체로 모을 수 없다");
        };
    }

    private static List<String> split(String list) {
        return Arrays.stream(list.split(",")).map(String::strip).filter(item -> !item.isEmpty()).toList();
    }

    private static String read(String resource) {
        try (InputStream in = SourceDefaults.class.getClassLoader().getResourceAsStream(resource)) {
            if (in == null) {
                throw new IllegalStateException("클래스패스에 " + resource + "가 없다(data-query processResources)");
            }
            StringBuilder text = new StringBuilder();
            try (InputStreamReader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
                char[] buffer = new char[8192];
                for (int n; (n = reader.read(buffer)) >= 0;) {
                    text.append(buffer, 0, n);
                }
            }
            return text.toString();
        } catch (IOException e) {
            throw new IllegalStateException(resource + " 읽기 실패", e);
        }
    }
}
