package dev.clipsplatform.app.visibility.search;

// 요청 본문(JSON)을 읽는 도우미. 모양이 명세와 다르면 RFC 9457 오류로 거절한다.
//
// 이 클래스도 신뢰 경계다(docs/coding-rules.md §3.1). 본문 크기에 상한을 두고, 오류 메시지에는
// 입력에서 온 발췌만 SafeText로 다듬어 담는다. 내부 경로·스택은 담지 않는다.

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.SafeText;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/** 요청 본문을 읽는다. */
final class JsonRequests {

    /**
     * 본문 길이 상한.
     *
     * <p>근거: 사람이 쓴 질의는 DSL 상한인 8192자 안에 들어오고(spec/openapi/data-query.yaml
     * {@code SearchRequestDsl.dsl}), 가장 큰 예제 IR도 2KB가 되지 않는다. 1MiB는 그보다 한참
     * 넉넉하면서 파싱 비용을 묶는다. 스키마가 허용하는 최악의 IR({@code in.values} 4096개 ×
     * 문자열 4096자)은 이 상한을 넘지만, 그런 질의는 기계가 만든 것이고 조건을 좁혀 보내야 한다.
     */
    static final int MAX_BODY_LENGTH = 1024 * 1024;

    private JsonRequests() {
    }

    /**
     * 본문을 JSON 객체로 읽는다.
     *
     * @param body 요청 본문
     * @return 객체
     * @throws QueryException 비었거나, 상한을 넘거나, JSON 객체가 아니다
     */
    static JsonObject body(String body) throws QueryException {
        if (body == null || body.isBlank()) {
            throw badRequest("", "본문이 없다");
        }
        if (body.length() > MAX_BODY_LENGTH) {
            // 바인딩(HTTP)이 바이트로 먼저 막는다. 이 검사는 바인딩을 거치지 않고 부르는 호출자를 위한 두 번째 선이다.
            throw new QueryException(ProblemTypes.PAYLOAD_TOO_LARGE,
                    "본문이 상한 " + MAX_BODY_LENGTH + "바이트를 넘었다");
        }
        Json value;
        try {
            value = Json.parse(body);
        } catch (JsonParseException e) {
            // 예외 메시지에는 줄·열 번호만 담는다. 파서 내부와 입력 전문은 담지 않는다.
            throw badRequest("", "JSON이 아니다 (" + e.line() + "행 " + e.column() + "열)");
        }
        if (value instanceof JsonObject object) {
            return object;
        }
        throw badRequest("", "객체가 와야 한다");
    }

    /** 명세에 없는 멤버가 있으면 거절한다 ({@code additionalProperties: false}). */
    static void allowOnly(JsonObject node, String pointer, Set<String> allowed) throws QueryException {
        for (String name : node.names()) {
            if (!allowed.contains(name)) {
                throw badRequest(pointer, "명세에 없는 멤버다: " + SafeText.safe(name));
            }
        }
    }

    /** 반드시 있어야 하는 멤버. */
    static Json require(JsonObject node, String name, String pointer) throws QueryException {
        return node.find(name).orElseThrow(() -> badRequest(pointer, name + "이(가) 없다"));
    }

    static Optional<String> optionalString(JsonObject node, String name, String pointer)
            throws QueryException {
        if (!node.has(name)) {
            return Optional.empty();
        }
        return Optional.of(string(node.members().get(name), pointer + "/" + name));
    }

    static String string(Json value, String pointer) throws QueryException {
        if (value instanceof JsonString text) {
            return text.value();
        }
        throw badRequest(pointer, "문자열이 와야 한다");
    }

    static Optional<Integer> optionalInt(JsonObject node, String name, String pointer, int min, int max)
            throws QueryException {
        if (!node.has(name)) {
            return Optional.empty();
        }
        return Optional.of(integer(node.members().get(name), pointer + "/" + name, min, max));
    }

    static int integer(Json value, String pointer, int min, int max) throws QueryException {
        if (!(value instanceof JsonNumber number) || !number.integral()) {
            throw badRequest(pointer, "정수가 와야 한다");
        }
        long raw = number.longValue();
        if (raw < min || raw > max) {
            throw badRequest(pointer, min + "에서 " + max + " 사이여야 한다: " + raw);
        }
        return (int) raw;
    }

    /** 배열 하나. 항목 수가 명세의 범위를 벗어나면 거절한다. */
    static JsonArray array(Json value, String pointer, int minItems, int maxItems) throws QueryException {
        if (!(value instanceof JsonArray array)) {
            throw badRequest(pointer, "배열이 와야 한다");
        }
        if (array.size() < minItems || array.size() > maxItems) {
            throw badRequest(pointer, "항목 수는 " + minItems + "에서 " + maxItems + " 사이여야 한다: "
                    + array.size());
        }
        return array;
    }

    /** 문자열 배열. */
    static List<String> strings(Json value, String pointer, int minItems, int maxItems)
            throws QueryException {
        JsonArray array = array(value, pointer, minItems, maxItems);
        List<String> out = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            out.add(string(array.get(i), pointer + "/" + i));
        }
        return out;
    }

    /** 위치(JSON Pointer)가 있는 400 오류. API 계층이 {@code errors[].pointer}로 옮긴다. */
    static IrException badRequest(String pointer, String reason) {
        return at(ProblemTypes.BAD_REQUEST, pointer, reason);
    }

    /** 위치가 있는 오류. 유형을 직접 고를 때 쓴다(시간 범위 누락, 커서 오류 등). */
    static IrException at(String problemType, String pointer, String reason) {
        return new IrException(problemType, pointer, reason);
    }
}
