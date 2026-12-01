package dev.clipsplatform.data.query.json;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * JSON 객체.
 *
 * <p>속성 순서는 읽은 순서를 지킨다(오류 메시지와 골든 테스트 출력이 안정되게). 같은 이름이 두 번
 * 나오면 읽는 쪽이 거절한다.
 *
 * @param members 속성
 */
public record JsonObject(Map<String, Json> members) implements Json {

    public JsonObject {
        // Map.copyOf는 순서를 지키지 않는다. 속성 순서를 지켜야 쓰기 결과와 골든 파일이 안정된다.
        members = Collections.unmodifiableMap(new LinkedHashMap<>(members));
    }

    public static Builder builder() {
        return new Builder();
    }

    public boolean has(String name) {
        return members.containsKey(name);
    }

    public Optional<Json> find(String name) {
        return Optional.ofNullable(members.get(name));
    }

    public Set<String> names() {
        return members.keySet();
    }

    @Override
    public void writeTo(JsonWriter writer) {
        writer.beginObject();
        for (Map.Entry<String, Json> member : members.entrySet()) {
            writer.name(member.getKey());
            member.getValue().writeTo(writer);
        }
        writer.endObject();
    }

    @Override
    public String typeName() {
        return "object";
    }

    /** 속성을 넣은 순서대로 쌓는다. {@code null}과 빈 Optional은 넣지 않는다. */
    public static final class Builder {

        private final Map<String, Json> members = new LinkedHashMap<>();

        private Builder() {
        }

        public Builder put(String name, Json value) {
            members.put(name, value);
            return this;
        }

        public Builder put(String name, String value) {
            return put(name, Json.of(value));
        }

        public Builder put(String name, long value) {
            return put(name, Json.of(value));
        }

        public Builder put(String name, boolean value) {
            return put(name, Json.of(value));
        }

        /** 값이 있을 때만 넣는다. */
        public Builder putIfPresent(String name, Optional<? extends Json> value) {
            value.ifPresent(present -> put(name, present));
            return this;
        }

        public JsonObject build() {
            return new JsonObject(members);
        }
    }
}
