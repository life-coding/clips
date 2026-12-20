package dev.clipsplatform.data.query.json;

/**
 * 최소 JSON 값 트리.
 *
 * <p>IR(spec/ir/*.schema.json)을 읽고 쓰는 데 필요한 만큼만 둔다. 외부 라이브러리를 쓰지 않는 이유는
 * 두 가지다. 하나, {@code data-query}는 계층의 맨 아래이고 직렬화 프레임워크에 묶이면 안 된다.
 * 둘, IR 검증 오류에 RFC 6901 JSON Pointer를 붙여야 해서(spec/openapi/common.yaml {@code ProblemItem})
 * 트리를 직접 들고 있는 편이 단순하다.
 */
public sealed interface Json
        permits JsonArray, JsonBool, JsonNull, JsonNumber, JsonObject, JsonString {

    /** JSON 문서 하나를 읽는다. */
    static Json parse(String text) throws JsonParseException {
        return JsonParser.parseDocument(text);
    }

    static Json of(String value) {
        return new JsonString(value);
    }

    static Json of(long value) {
        return JsonNumber.of(value);
    }

    static Json of(double value) {
        return JsonNumber.of(value);
    }

    static Json of(boolean value) {
        return JsonBool.of(value);
    }

    static Json ofNull() {
        return JsonNull.INSTANCE;
    }

    /** 이 값을 writer에 쓴다. */
    void writeTo(JsonWriter writer);

    /** 이 값의 JSON 표기. 사람이 읽을 들여쓰기는 넣지 않는다. */
    default String toJson() {
        StringBuilder out = new StringBuilder();
        writeTo(new JsonWriter(out));
        return out.toString();
    }

    /** 값 종류 이름. 오류 메시지에 쓴다. */
    String typeName();
}
