package dev.clipsplatform.app.visibility.search;

// 필드 목록 테스트가 쓸 코드값을 스키마 생성물에서 고른다. 코드값(장비 유형·모듈 번호)을 테스트에 적지 않아
// 스키마가 바뀌어도 테스트가 따라간다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.SchemaResources;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 스키마 사전에서 고른 코드값. */
final class FieldScopes {

    private FieldScopes() {
    }

    /** 장비 유형 이름의 코드. */
    static long deviceTypeCode(String name) {
        for (Json item : items(SchemaResources.DEVICE_TYPE, "device_types")) {
            if (text(item, "name").equals(name)) {
                return number(item, "code");
            }
        }
        throw new IllegalStateException("장비 유형 사전에 없다: " + name);
    }

    /** 사전에는 있지만 매핑된 모듈을 하나도 내지 않는 장비 유형. */
    static long unmappedDeviceType() {
        Set<String> mapped = new HashSet<>();
        for (Modules.Module module : Modules.MODULES) {
            mapped.addAll(module.deviceTypes());
        }
        for (Json item : items(SchemaResources.DEVICE_TYPE, "device_types")) {
            if (!mapped.contains(text(item, "name"))) {
                return number(item, "code");
            }
        }
        throw new IllegalStateException("매핑되지 않은 장비 유형이 없다. 테스트를 다시 본다");
    }

    /** 사전에는 있지만 필드 매핑이 없는 모듈. */
    static long unmappedModule() {
        for (Json item : items(SchemaResources.MODULE_ID, "modules")) {
            long code = number(item, "module_id");
            if (Modules.byId((int) code).isEmpty()) {
                return code;
            }
        }
        throw new IllegalStateException("매핑되지 않은 모듈이 없다. 테스트를 다시 본다");
    }

    /** 두 사전 어디에도 없는 코드. 사전의 최댓값 + 1이다. */
    static long unknownCode(String resource, String array, String member) {
        long max = 0;
        for (Json item : items(resource, array)) {
            max = Math.max(max, number(item, member));
        }
        return max + 1;
    }

    private static List<Json> items(String resource, String array) {
        try (InputStream in = SchemaResources.open(resource)) {
            JsonObject root = (JsonObject) Json.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            return ((JsonArray) root.find(array).orElseThrow()).items();
        } catch (IOException | dev.clipsplatform.data.query.json.JsonParseException e) {
            throw new IllegalStateException(resource, e);
        }
    }

    private static String text(Json item, String member) {
        return ((JsonString) ((JsonObject) item).find(member).orElseThrow()).value();
    }

    private static long number(Json item, String member) {
        return ((JsonNumber) ((JsonObject) item).find(member).orElseThrow()).longValue();
    }
}
