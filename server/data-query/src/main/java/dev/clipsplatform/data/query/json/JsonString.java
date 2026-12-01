package dev.clipsplatform.data.query.json;

import java.util.Objects;

/**
 * JSON 문자열.
 *
 * @param value 값
 */
public record JsonString(String value) implements Json {

    public JsonString {
        Objects.requireNonNull(value, "value");
    }

    @Override
    public void writeTo(JsonWriter writer) {
        writer.writeString(value);
    }

    @Override
    public String typeName() {
        return "string";
    }
}
