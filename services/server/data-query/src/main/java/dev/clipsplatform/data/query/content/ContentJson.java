package dev.clipsplatform.data.query.content;

// 콘텐츠 원천 JSON을 읽는 작은 도우미 (H14에서 ContentBoards 안에 있던 것을 H16이 보기·누르기·개체 사전과 함께 쓰려고 뺐다).
// 콘텐츠는 생성기가 검사한 빌드 산출물이라 모양이 어긋나면 기동 실패다(IllegalStateException) — 요청 경로에서는 부르지 않는다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 콘텐츠 원천 JSON 읽기 도우미. 상태가 없어 스레드 안전하다. */
final class ContentJson {

    private ContentJson() {
    }

    static JsonObject object(Json value, String what) {
        if (value instanceof JsonObject object) {
            return object;
        }
        throw new IllegalStateException(what + "은(는) 객체여야 한다");
    }

    static List<Json> array(JsonObject parent, String name, String what) {
        if (parent.find(name).orElse(null) instanceof JsonArray array) {
            return array.items();
        }
        throw new IllegalStateException(what + "의 " + name + "은(는) 배열이어야 한다");
    }

    /** 없으면 빈 목록. 있는데 문자열 배열이 아니면 기동 실패. */
    static List<String> texts(JsonObject parent, String name, String what) {
        List<String> out = new ArrayList<>();
        if (parent.find(name).isEmpty()) {
            return out;
        }
        for (Json item : array(parent, name, what)) {
            if (!(item instanceof JsonString text)) {
                throw new IllegalStateException(what + "의 " + name + "은(는) 문자열 배열이어야 한다");
            }
            out.add(text.value());
        }
        return out;
    }

    static String text(JsonObject parent, String name, String what) {
        return optionalText(parent, name)
                .orElseThrow(() -> new IllegalStateException(what + "에 문자열 " + name + "이(가) 없다"));
    }

    static Optional<String> optionalText(JsonObject parent, String name) {
        return parent.find(name).filter(JsonString.class::isInstance).map(v -> ((JsonString) v).value());
    }

    static long number(JsonObject parent, String name, String what) {
        return optionalNumber(parent, name)
                .orElseThrow(() -> new IllegalStateException(what + "에 정수 " + name + "이(가) 없다"));
    }

    static Optional<Long> optionalNumber(JsonObject parent, String name) {
        return parent.find(name).filter(v -> v instanceof JsonNumber n && n.integral())
                .map(v -> ((JsonNumber) v).longValue());
    }

    /** 멤버 하나를 바꾼 사본(순서 유지). */
    static JsonObject with(JsonObject object, String name, Json value) {
        Map<String, Json> members = new LinkedHashMap<>(object.members());
        members.put(name, value);
        return new JsonObject(members);
    }

    /** 필터 트리의 필드 이름. 모양은 IR(spec/ir/filter.schema.json)이다: {@code field}, {@code nodes}, {@code node}. */
    static void collectFilterFields(Json json, Set<String> out) {
        if (!(json instanceof JsonObject node)) {
            return;
        }
        optionalText(node, "field").ifPresent(out::add);
        node.find("nodes").filter(JsonArray.class::isInstance)
                .ifPresent(nodes -> ((JsonArray) nodes).items().forEach(child -> collectFilterFields(child, out)));
        node.find("node").ifPresent(child -> collectFilterFields(child, out));
    }

    /** 상한을 넘으면 기동 실패. content.yaml의 {@code maxItems}·{@code maxProperties}를 응답이 넘지 않게 한다. */
    static void requireAtMost(int size, int max, String what) {
        if (size > max) {
            throw new IllegalStateException(what + "이(가) content.yaml 상한 " + max + "개를 넘는다: " + size);
        }
    }
}
