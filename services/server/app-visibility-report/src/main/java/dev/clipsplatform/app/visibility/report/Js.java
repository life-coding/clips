package dev.clipsplatform.app.visibility.report;

// 최소 JSON 트리(data-query json) 읽기 도우미. 틀린 모양은 IllegalArgumentException — 요청 본문 검증은 ReportRequests가 따로 한다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** JSON 읽기·쓰기 도우미. 상태가 없다. */
final class Js {

    private Js() {
    }

    static Optional<String> text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value());
    }

    static JsonObject object(JsonObject object, String name) {
        return optionalObject(object, name).orElseThrow(() -> new IllegalArgumentException(name + " 객체가 없다"));
    }

    static Optional<JsonObject> optionalObject(JsonObject object, String name) {
        return object.find(name).filter(JsonObject.class::isInstance).map(JsonObject.class::cast);
    }

    static List<Json> array(JsonObject object, String name) {
        return object.find(name).filter(JsonArray.class::isInstance).map(value -> ((JsonArray) value).items())
                .orElse(List.of());
    }

    static List<String> texts(JsonObject object, String name) {
        List<String> out = new ArrayList<>();
        for (Json item : array(object, name)) {
            if (item instanceof JsonString text) {
                out.add(text.value());
            }
        }
        return out;
    }

    static Optional<Boolean> bool(JsonObject object, String name) {
        return object.find(name).filter(JsonBool.class::isInstance).map(value -> ((JsonBool) value).value());
    }

    static Optional<Long> integer(JsonObject object, String name) {
        return object.find(name).filter(value -> value instanceof JsonNumber number && number.integral())
                .map(value -> ((JsonNumber) value).longValue());
    }

    static JsonArray strings(List<String> values) {
        return JsonArray.of(values.stream().map(Json::of).toList());
    }

    static Json nullable(Optional<String> value) {
        return value.<Json>map(Json::of).orElse(JsonNull.INSTANCE);
    }

    /** 결과 칸 값(문자열·수·참거짓·null)을 JSON으로. */
    static Json scalar(Object value) {
        if (value == null) {
            return JsonNull.INSTANCE;
        }
        if (value instanceof String text) {
            return Json.of(text);
        }
        if (value instanceof Double || value instanceof Float) {
            return Json.of(((Number) value).doubleValue());
        }
        if (value instanceof Number number) {
            return Json.of(number.longValue());
        }
        if (value instanceof Boolean flag) {
            return Json.of(flag);
        }
        return Json.of(value.toString());
    }

    /** JSON 값 → 결과 칸 값(골든·저장 읽기). */
    static Object value(Json json) {
        return switch (json) {
            case JsonString text -> text.value();
            case JsonNumber number -> number.integral() ? (Object) number.longValue() : (Object) number.doubleValue();
            case JsonBool flag -> flag.value();
            case JsonNull ignored -> null;
            default -> json.toJson();
        };
    }
}
