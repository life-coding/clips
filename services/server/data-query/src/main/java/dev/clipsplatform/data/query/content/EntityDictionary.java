package dev.clipsplatform.data.query.content;

// 개체 사전 (작업 H16). 규칙: spec/content/README.md §4.19, 형식: spec/content/constants.schema.json entities,
// 응답: spec/openapi/content.yaml EntityListResponse·Entity (GET /api/v1/content/entities).
//
// 장비 중립(ADR-0009): 어떤 필드가 "개체"(IP·존·공격 …)인지는 이 사전만 정한다. 이 클래스에 필드·종류 이름이 없다.

import static dev.clipsplatform.data.query.content.ContentJson.number;
import static dev.clipsplatform.data.query.content.ContentJson.optionalText;
import static dev.clipsplatform.data.query.content.ContentJson.requireAtMost;
import static dev.clipsplatform.data.query.content.ContentJson.text;
import static dev.clipsplatform.data.query.content.ContentJson.texts;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/** 개체 종류 목록과 필드 → 종류 색인. 불변이므로 스레드 안전하다. */
final class EntityDictionary {

    /** spec/content/common.schema.json {@code EntityName}, content.yaml {@code Entity.kind}. */
    static final Pattern KIND_PATTERN = Pattern.compile("^[a-z][a-z0-9_]{0,31}$");

    /** content.yaml {@code EntityListResponse.items.maxItems}, constants.schema.json {@code entities.maxProperties}. */
    static final int MAX_ENTITIES = 16;

    /** content.yaml {@code Entity.fields.maxItems}. */
    private static final int MAX_FIELDS = 16;

    /** content.yaml {@code Entity.type} — IR 리터럴 타입(spec/ir/common.schema.json {@code LiteralType}). */
    private static final Set<String> LITERAL_TYPES =
            Set.of("string", "int64", "double", "bool", "ip", "country", "timestamp");

    /**
     * 개체 종류 하나.
     *
     * @param page 전체 화면. 콘텐츠에 없으면 {@code drawer}와 같다(content.yaml {@code Entity.page})
     */
    record Entity(String kind, String title, String type, List<String> fields, String drawer, String page, long order) {
    }

    static final EntityDictionary EMPTY = new EntityDictionary(List.of());

    private final List<Entity> ordered;
    private final Map<String, Entity> byKind = new HashMap<>();
    private final Map<String, Entity> byField = new HashMap<>();

    private EntityDictionary(List<Entity> entities) {
        List<Entity> sorted = new ArrayList<>(entities);
        sorted.sort(Comparator.comparingLong(Entity::order).thenComparing(Entity::kind));
        this.ordered = List.copyOf(sorted);
        for (Entity entity : sorted) {
            byKind.put(entity.kind(), entity);
            for (String field : entity.fields()) {
                Entity previous = byField.put(field, entity);
                if (previous != null) {
                    // V19: 필드 하나는 종류 하나에만. 둘이면 값을 눌렀을 때 어느 옆 패널을 열지 정할 수 없다.
                    throw new IllegalStateException("개체 사전: 필드 " + field + "가 종류 " + previous.kind() + "·"
                            + entity.kind() + " 둘에 있다");
                }
            }
        }
    }

    /**
     * 콘텐츠 팩의 {@code entities}에서 만든다.
     *
     * @param raw 종류 → 원천 객체(constants.json {@code entities} 그대로)
     * @param boards 화면 ID → 원천 화면. 옆 패널·전체 화면이 있는지 본다
     * @throws IllegalStateException 모양·상한·화면 참조가 어긋난다
     */
    static EntityDictionary of(Map<String, JsonObject> raw, Map<String, JsonObject> boards) {
        requireAtMost(raw.size(), MAX_ENTITIES, "개체 종류");
        List<Entity> entities = new ArrayList<>();
        for (Map.Entry<String, JsonObject> entry : raw.entrySet()) {
            String kind = entry.getKey();
            String where = "개체 " + kind;
            if (!KIND_PATTERN.matcher(kind).matches()) {
                throw new IllegalStateException("개체 종류 이름 모양이 다르다: " + kind);
            }
            JsonObject source = entry.getValue();
            String type = text(source, "type", where);
            if (!LITERAL_TYPES.contains(type)) {
                throw new IllegalStateException(where + ": 모르는 리터럴 타입 " + type);
            }
            List<String> fields = texts(source, "fields", where);
            if (fields.isEmpty()) {
                throw new IllegalStateException(where + ": fields가 비었다");
            }
            requireAtMost(fields.size(), MAX_FIELDS, where + ".fields");
            String drawer = text(source, "drawer", where);
            String page = optionalText(source, "page").orElse(drawer);
            requireBoard(boards, drawer, "drawer", where);
            requireBoard(boards, page, "page", where);
            entities.add(new Entity(kind, text(source, "title", where), type, List.copyOf(fields), drawer, page,
                    number(source, "order", where)));
        }
        return new EntityDictionary(entities);
    }

    /** V19·V20: 옆 패널은 {@code drawer} 화면, 전체 화면은 {@code page}(또는 drawer) 화면이어야 한다. */
    private static void requireBoard(Map<String, JsonObject> boards, String id, String role, String where) {
        JsonObject board = boards.get(id);
        if (board == null) {
            throw new IllegalStateException(where + ": " + role + " 화면 " + id + "이(가) 없다");
        }
        String presentation = optionalText(board, "presentation").orElse(ContentBoards.PAGE);
        boolean ok = role.equals("drawer") ? presentation.equals(ContentBoards.DRAWER)
                : presentation.equals(ContentBoards.PAGE) || presentation.equals(ContentBoards.DRAWER);
        if (!ok) {
            throw new IllegalStateException(where + ": " + role + " 화면 " + id + "의 모양이 " + presentation + "이다");
        }
    }

    Optional<Entity> find(String kind) {
        return Optional.ofNullable(byKind.get(kind));
    }

    /** 이 필드의 값이 개체인 종류. */
    Optional<Entity> ofField(String field) {
        return Optional.ofNullable(byField.get(field));
    }

    /** content.yaml {@code EntityListResponse.items} — {@code order} → 종류 순. */
    JsonArray toJson() {
        List<Json> items = new ArrayList<>();
        for (Entity entity : ordered) {
            List<Json> fields = new ArrayList<>();
            entity.fields().forEach(field -> fields.add(Json.of(field)));
            items.add(JsonObject.builder().put("kind", entity.kind()).put("title", entity.title())
                    .put("type", entity.type()).put("fields", JsonArray.of(fields)).put("drawer", entity.drawer())
                    .put("page", entity.page()).put("order", entity.order()).build());
        }
        return JsonArray.of(items);
    }
}
