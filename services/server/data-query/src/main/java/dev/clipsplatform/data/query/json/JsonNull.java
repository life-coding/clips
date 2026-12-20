package dev.clipsplatform.data.query.json;

/** JSON {@code null}. */
public final class JsonNull implements Json {

    public static final JsonNull INSTANCE = new JsonNull();

    private JsonNull() {
    }

    @Override
    public void writeTo(JsonWriter writer) {
        writer.writeNull();
    }

    @Override
    public String typeName() {
        return "null";
    }

    @Override
    public String toString() {
        return "null";
    }
}
