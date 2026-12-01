package dev.clipsplatform.app.visibility.search;

// 테스트가 응답 JSON을 집어보는 길. JSON Pointer로 값을 찾는다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.List;

/** 응답 JSON에서 값을 집는다. */
final class JsonAt {

    private JsonAt() {
    }

    /** {@code /meta/engine} 같은 포인터로 값을 집는다. */
    static Json at(Json root, String pointer) {
        Json current = root;
        for (String segment : pointer.split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            if (current instanceof JsonArray array) {
                current = array.get(Integer.parseInt(segment));
            } else if (current instanceof JsonObject object) {
                current = object.find(segment).orElseThrow(
                        () -> new AssertionError("응답에 없는 위치다: " + pointer + " (" + root.toJson() + ")"));
            } else {
                throw new AssertionError("객체도 배열도 아니다: " + pointer);
            }
        }
        return current;
    }

    static String text(Json root, String pointer) {
        Json value = at(root, pointer);
        if (value instanceof JsonString string) {
            return string.value();
        }
        throw new AssertionError("문자열이 아니다: " + pointer + " = " + value.toJson());
    }

    static long number(Json root, String pointer) {
        Json value = at(root, pointer);
        if (value instanceof JsonNumber num) {
            return num.longValue();
        }
        throw new AssertionError("숫자가 아니다: " + pointer + " = " + value.toJson());
    }

    static boolean bool(Json root, String pointer) {
        Json value = at(root, pointer);
        if (value instanceof JsonBool flag) {
            return flag.value();
        }
        throw new AssertionError("불리언이 아니다: " + pointer + " = " + value.toJson());
    }

    static boolean isNull(Json root, String pointer) {
        return at(root, pointer) instanceof JsonNull;
    }

    static JsonArray array(Json root, String pointer) {
        Json value = at(root, pointer);
        if (value instanceof JsonArray array) {
            return array;
        }
        throw new AssertionError("배열이 아니다: " + pointer + " = " + value.toJson());
    }

    static int size(Json root, String pointer) {
        return array(root, pointer).size();
    }

    /** 검색 응답의 행에서 필드 하나를 모아 본다. 값이 없는 행은 건너뛴다. */
    static List<String> fieldValues(Json root, String field) {
        List<String> values = new ArrayList<>();
        for (Json row : array(root, "/rows").items()) {
            Json fields = at(row, "/fields");
            if (fields instanceof JsonObject object) {
                object.find(field).ifPresent(value -> values.add(
                        value instanceof JsonString string ? string.value() : value.toJson()));
            }
        }
        return values;
    }
}
