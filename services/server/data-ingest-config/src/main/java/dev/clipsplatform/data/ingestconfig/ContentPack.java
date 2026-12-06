package dev.clipsplatform.data.ingestconfig;

// 콘텐츠 팩(빌드에 들어간 schema/)에서 수신 설정이 쓰는 것: 내장 장비 유형, 내장 로그 유형, schema_version.
//
// schema_version은 설정 리비전의 바닥이다(IC-D12: 리비전은 바닥 + 1에서 시작하고, 팩이 올라 바닥이 리비전 이상이 되면 건너뛴다).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Parsers;
import dev.clipsplatform.data.schema.SchemaResources;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * 콘텐츠 팩의 수신 설정 부분. 불변이고 스레드 안전하다.
 *
 * @param schemaVersion 콘텐츠 {@code schema_version}(리비전의 바닥)
 * @param deviceTypes 내장 장비 유형(폐기된 코드 포함), 코드 오름차순
 * @param logTypeIds 내장 로그 유형 ID(파서 정의 {@code id})
 */
public record ContentPack(int schemaVersion, Map<Long, DeviceType> deviceTypes, Set<String> logTypeIds) {

    /** 내장 장비 유형 코드 상한(spec DeviceTypeDefinition: 내장 1~999). */
    public static final long MAX_BUILTIN_CODE = 999;

    public ContentPack {
        deviceTypes = Map.copyOf(deviceTypes);
        logTypeIds = Set.copyOf(logTypeIds);
    }

    /**
     * 빌드에 들어간 콘텐츠를 읽는다.
     *
     * @throws IllegalStateException 사전이 없거나 모양이 다르다(빌드 결함)
     */
    public static ContentPack load() {
        String text;
        try (InputStream in = SchemaResources.open(SchemaResources.DEVICE_TYPE)) {
            text = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("콘텐츠의 장비 유형 사전을 읽지 못했다", e);
        }
        List<String> logTypes = new ArrayList<>();
        Map<String, String> defaultByTypeName = new LinkedHashMap<>();
        for (Parsers.Parser parser : Parsers.PARSERS) {
            logTypes.add(parser.id());
            // 장비 유형의 기본 로그 유형 = 그 유형을 선택 키로 가진 첫 파서 정의(IC-R6 2단계). 지금은 유형마다 하나다.
            for (String typeName : parser.deviceTypes()) {
                defaultByTypeName.putIfAbsent(typeName, parser.id());
            }
        }
        return of(text, FieldIds.SCHEMA_VERSION, logTypes, defaultByTypeName);
    }

    /**
     * 사전 글자와 파서 목록으로 만든다(테스트가 작은 팩을 만든다).
     *
     * @param deviceTypeDictionary {@code schema/dictionaries/device-type.json} 내용
     */
    static ContentPack of(String deviceTypeDictionary, int schemaVersion, List<String> logTypeIds,
            Map<String, String> defaultLogTypeByTypeName) {
        JsonObject dictionary;
        try {
            dictionary = (JsonObject) Json.parse(deviceTypeDictionary);
        } catch (JsonParseException | ClassCastException e) {
            throw new IllegalStateException("장비 유형 사전이 JSON 객체가 아니다", e);
        }
        Map<Long, DeviceType> types = new LinkedHashMap<>();
        for (Json item : array(dictionary, "device_types").items()) {
            JsonObject entry = (JsonObject) item;
            long code = number(entry, "code");
            String name = text(entry, "name").orElseThrow();
            types.put(code, new DeviceType(code, name, text(entry, "display_name").orElse(name), true,
                    Optional.empty(), false, Optional.ofNullable(defaultLogTypeByTypeName.get(name)),
                    OptionalLong.empty()));
        }
        for (Json item : array(dictionary, "retired_codes").items()) {
            JsonObject entry = (JsonObject) item;
            long code = number(entry, "code");
            String name = text(entry, "name").orElseThrow();
            // 폐기 코드의 화면 이름은 사전에 없다. ID를 그대로 보인다(spec: "폐기된 유형이면 그 ID 그대로").
            types.putIfAbsent(code, new DeviceType(code, name, name, true, Optional.empty(), true, Optional.empty(),
                    OptionalLong.empty()));
        }
        return new ContentPack(schemaVersion, types, new LinkedHashSet<>(logTypeIds));
    }

    private static JsonArray array(JsonObject object, String name) {
        return object.find(name).filter(JsonArray.class::isInstance).map(JsonArray.class::cast)
                .orElseThrow(() -> new IllegalStateException("장비 유형 사전에 " + name + " 배열이 없다"));
    }

    private static long number(JsonObject object, String name) {
        return object.find(name).filter(JsonNumber.class::isInstance).map(v -> ((JsonNumber) v).longValue())
                .orElseThrow(() -> new IllegalStateException("장비 유형 사전 항목에 " + name + " 숫자가 없다"));
    }

    private static Optional<String> text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(v -> ((JsonString) v).value());
    }
}
