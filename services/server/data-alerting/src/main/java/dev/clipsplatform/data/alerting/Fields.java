package dev.clipsplatform.data.alerting;

// JSON 객체에서 칸을 꺼내는 도우미. 요청 본문은 적대적 입력이라(docs/coding-rules.md §3.1) 모양이 틀리면 빈 값을 주고,
// 호출자가 400·422로 바꾼다. null 칸은 없는 칸과 같게 본다(계약의 nullable 칸).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 칸 읽기. 상태가 없다. */
final class Fields {

    private Fields() {
    }

    /** 칸 값. 없거나 null이면 빈 값. */
    static Optional<Json> member(JsonObject object, String name) {
        return object.find(name).filter(value -> !(value instanceof JsonNull));
    }

    static boolean present(JsonObject object, String name) {
        return member(object, name).isPresent();
    }

    static Optional<String> text(JsonObject object, String name) {
        return member(object, name).filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value());
    }

    /** 정수 칸. 소수·범위 밖이면 빈 값. */
    static Optional<Long> integer(JsonObject object, String name) {
        return member(object, name).filter(JsonNumber.class::isInstance).map(JsonNumber.class::cast)
                .filter(JsonNumber::integral).map(JsonNumber::longValue);
    }

    static Optional<Boolean> bool(JsonObject object, String name) {
        return member(object, name).filter(JsonBool.class::isInstance).map(value -> ((JsonBool) value).value());
    }

    static Optional<JsonObject> object(JsonObject object, String name) {
        return member(object, name).filter(JsonObject.class::isInstance).map(JsonObject.class::cast);
    }

    static Optional<JsonArray> array(JsonObject object, String name) {
        return member(object, name).filter(JsonArray.class::isInstance).map(JsonArray.class::cast);
    }

    /** 문자열 배열. 문자열이 아닌 원소가 있으면 빈 값. */
    static Optional<List<String>> texts(JsonObject object, String name) {
        Optional<JsonArray> array = array(object, name);
        if (array.isEmpty()) {
            return Optional.empty();
        }
        List<String> values = new ArrayList<>();
        for (Json item : array.get().items()) {
            if (!(item instanceof JsonString text)) {
                return Optional.empty();
            }
            values.add(text.value());
        }
        return Optional.of(List.copyOf(values));
    }

    /**
     * 값 어디엔가 NUL(U+0000)이 있나. JSON은 {@code \u0000}으로 NUL을 담을 수 있지만 PostgreSQL text·jsonb는 받지 않는다 —
     * 요청 본문은 저장 전에 400으로 거절해야 저장소 실패(503)로 보이지 않는다.
     */
    static boolean containsNul(Json value) {
        return switch (value) {
            case JsonString text -> text.value().indexOf('\u0000') >= 0;
            case JsonArray array -> array.items().stream().anyMatch(Fields::containsNul);
            case JsonObject object -> object.members().entrySet().stream()
                    .anyMatch(entry -> entry.getKey().indexOf('\u0000') >= 0 || containsNul(entry.getValue()));
            default -> false;
        };
    }

    /**
     * 요청 본문 → JSON 객체. JSON이 아니거나 객체가 아니거나 NUL이 있으면 400이다.
     *
     * @throws Rejection 400
     */
    static JsonObject requestObject(String body) throws Rejection {
        Json parsed;
        try {
            parsed = Json.parse(body);
        } catch (JsonParseException e) {
            throw Rejection.badRequest("본문이 JSON이 아니다");
        }
        if (!(parsed instanceof JsonObject object)) {
            throw Rejection.badRequest("본문이 JSON 객체가 아니다");
        }
        if (containsNul(object)) {
            throw Rejection.badRequest("본문에 NUL 문자가 있다");
        }
        return object;
    }

    static JsonArray textArray(List<String> values) {
        List<Json> items = new ArrayList<>(values.size());
        for (String value : values) {
            items.add(Json.of(value));
        }
        return JsonArray.of(items);
    }

    static Json nullable(Optional<? extends Json> value) {
        return value.isPresent() ? value.get() : Json.ofNull();
    }

    static Json nullableText(Optional<String> value) {
        return value.isPresent() ? Json.of(value.get()) : Json.ofNull();
    }
}
