package dev.clipsplatform.data.query.json;

/**
 * JSON 불리언.
 *
 * @param value 값
 */
public record JsonBool(boolean value) implements Json {

    private static final JsonBool TRUE = new JsonBool(true);
    private static final JsonBool FALSE = new JsonBool(false);

    public static JsonBool of(boolean value) {
        return value ? TRUE : FALSE;
    }

    @Override
    public void writeTo(JsonWriter writer) {
        writer.writeBool(value);
    }

    @Override
    public String typeName() {
        return "boolean";
    }
}
