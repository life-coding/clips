package dev.clipsplatform.data.query.catalog;

// 스키마 생성물(JSON)을 읽는 도우미. 사전·프리셋 카탈로그가 함께 쓴다.
//
// 생성물은 신뢰하는 빌드 산출물이지만, 모양이 이 코드가 아는 것과 다르면 기동 때 실패해야 한다.
// 조용히 건너뛰면 사전·프리셋이 빠진 채로 서버가 뜬다. 그래서 모든 오류가 IllegalStateException이다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.schema.SchemaResources;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.Set;

/** 생성물 JSON 읽기. 상태가 없다. */
final class ContentReader {

    private ContentReader() {
    }

    static String resource(String path) {
        try (InputStream in = SchemaResources.open(path)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new UncheckedIOException("스키마 리소스를 읽을 수 없다: " + path, e);
        }
    }

    static JsonObject document(String text, String what) {
        Json value;
        try {
            value = Json.parse(text);
        } catch (JsonParseException e) {
            throw new IllegalStateException(what + "을(를) JSON으로 읽을 수 없다 (" + e.line() + "행 " + e.column() + "열)", e);
        }
        return object(value, what);
    }

    static JsonObject object(Json value, String what) {
        if (value instanceof JsonObject object) {
            return object;
        }
        throw new IllegalStateException(what + "은(는) 객체여야 한다");
    }

    static JsonObject object(JsonObject parent, String name, String what) {
        return object(parent.find(name).orElseThrow(() -> missing(name, what)), what + "." + name);
    }

    static JsonArray array(JsonObject parent, String name, String what) {
        if (parent.find(name).orElseThrow(() -> missing(name, what)) instanceof JsonArray array) {
            return array;
        }
        throw new IllegalStateException(what + "의 " + name + "은(는) 배열이어야 한다");
    }

    static String text(JsonObject parent, String name, String what) {
        if (parent.find(name).orElseThrow(() -> missing(name, what)) instanceof JsonString string) {
            return string.value();
        }
        throw new IllegalStateException(what + "의 " + name + "은(는) 문자열이어야 한다");
    }

    /** 없거나 {@code null}이면 빈 값. 있으면 문자열이어야 한다. */
    static Optional<String> nullableText(JsonObject parent, String name, String what) {
        Json value = parent.find(name).orElse(JsonNull.INSTANCE);
        if (value instanceof JsonNull) {
            return Optional.empty();
        }
        if (value instanceof JsonString string) {
            return Optional.of(string.value());
        }
        throw new IllegalStateException(what + "의 " + name + "은(는) 문자열이나 null이어야 한다");
    }

    /** 0 이상의 정수. */
    static long count(JsonObject parent, String name, String what) {
        return nonNegative(parent.find(name).orElseThrow(() -> missing(name, what)), what + "." + name);
    }

    static long nonNegative(Json value, String what) {
        if (value instanceof JsonNumber number && number.integral() && number.longValue() >= 0) {
            return number.longValue();
        }
        throw new IllegalStateException(what + "은(는) 0 이상의 정수여야 한다");
    }

    /** {@code additionalProperties: false}를 생성물에도 건다. 모르는 멤버는 모양이 바뀌었다는 뜻이다. */
    static void allowOnly(JsonObject object, Set<String> allowed, String what) {
        for (String name : object.names()) {
            if (!allowed.contains(name)) {
                throw new IllegalStateException(what + "에 모르는 멤버가 있다: " + name);
            }
        }
    }

    private static IllegalStateException missing(String name, String what) {
        return new IllegalStateException(what + "에 " + name + "이(가) 없다");
    }
}
