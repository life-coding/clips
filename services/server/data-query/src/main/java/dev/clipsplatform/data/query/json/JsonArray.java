package dev.clipsplatform.data.query.json;

import java.util.List;

/**
 * JSON 배열.
 *
 * @param items 요소
 */
public record JsonArray(List<Json> items) implements Json {

    public JsonArray {
        items = List.copyOf(items);
    }

    public static JsonArray of(List<Json> items) {
        return new JsonArray(items);
    }

    public int size() {
        return items.size();
    }

    public Json get(int index) {
        return items.get(index);
    }

    @Override
    public void writeTo(JsonWriter writer) {
        writer.beginArray();
        for (Json item : items) {
            item.writeTo(writer);
        }
        writer.endArray();
    }

    @Override
    public String typeName() {
        return "array";
    }
}
