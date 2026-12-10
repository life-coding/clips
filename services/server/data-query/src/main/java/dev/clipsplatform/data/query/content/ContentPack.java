package dev.clipsplatform.data.query.content;

// 보안 콘텐츠 팩 묶음 생성물 (작업 H14). 원천: :schema:model의 schema/gen/json/content-pack.json (A13 생성물).
// 모양: spec/content/README.md §7 — schema_version, pack_version, constants, widgets, boards(키 = id, 원천 그대로).
// S11-IA(H16): 선택 멤버 entities(constants.json의 entities 그대로, 키 = 개체 종류). README §7은 아직 이 칸을 적지 않았다 —
// 생성기(A18)가 개체 사전을 묶음에 넣을 자리로 server가 먼저 받는다(없으면 빈 사전).
// S11(H17): 선택 멤버 scores(constants.json의 scores 그대로, 키 = 점수 모델 이름, README §4.23). 없으면 빈 모델 목록 —
// 그때 viz.score를 쓰는 위젯이 있으면 ContentBoards가 기동을 막는다. 생성기가 아직 이 멤버를 내지 않는다(A17b).
//
// 생성물은 생성기가 spec/content 스키마와 뜻 규칙(V0~V11)으로 이미 검사했다. 여기서는 이 코드가 기대는 모양만 다시 보고,
// 다르면 기동 때 실패한다 — 콘텐츠가 빠진 채로 server가 뜨면 화면이 조용히 비기 때문이다(catalog.ContentReader와 같은 방침).
// 이 클래스에는 장비·카테고리 이름이 하나도 없다(ADR-0009).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.schema.SchemaResources;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Pattern;

/**
 * 콘텐츠 팩 묶음. 불변이므로 스레드 안전하다.
 *
 * <p>값은 원천 JSON 객체 그대로다. 펼치기(이름 → 코드, 상수, 조건 합치기)는 {@link ContentBoards}가 한다.
 */
public final class ContentPack {

    /** spec/content/common.schema.json {@code WidgetId}·{@code BoardId}, content.yaml {@code ContentId}. */
    public static final Pattern ID_PATTERN = Pattern.compile("^[a-z][a-z0-9_]{0,31}(\\.[a-z][a-z0-9_]{0,47}){1,3}$");

    /** content.yaml {@code ContentId.maxLength}. */
    public static final int ID_MAX_LENGTH = 128;

    /** content.yaml {@code PackVersion.maxLength}. 더 길면 ETag·응답 모양을 지킬 수 없다. */
    static final int PACK_VERSION_MAX_LENGTH = 128;

    /** content.yaml {@code BoardListResponse.items.maxItems}. 목록을 페이징하지 않는 근거다. */
    static final int MAX_BOARDS = 64;

    private static final Set<String> MEMBERS =
            Set.of("$comment", "schema_version", "pack_version", "constants", "entities", "scores", "widgets",
                    "boards");

    private final String packVersion;
    private final Map<String, JsonObject> constants;
    private final Map<String, JsonObject> widgets;
    private final Map<String, JsonObject> boards;
    private final Map<String, JsonObject> entities;
    private final Map<String, JsonObject> scores;

    private ContentPack(String packVersion, Map<String, JsonObject> constants, Map<String, JsonObject> entities,
            Map<String, JsonObject> scores, Map<String, JsonObject> widgets, Map<String, JsonObject> boards) {
        this.packVersion = packVersion;
        this.constants = Collections.unmodifiableMap(constants);
        this.entities = Collections.unmodifiableMap(entities);
        this.scores = Collections.unmodifiableMap(scores);
        this.widgets = Collections.unmodifiableMap(widgets);
        this.boards = Collections.unmodifiableMap(boards);
    }

    /**
     * {@code :schema:model}의 생성물을 읽는다.
     *
     * @throws IllegalStateException 생성물이 없거나 모양이 다르다
     */
    public static ContentPack load() {
        try (InputStream in = SchemaResources.open(SchemaResources.CONTENT_PACK)) {
            return of(new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new UncheckedIOException("콘텐츠 팩을 읽을 수 없다: " + SchemaResources.CONTENT_PACK, e);
        }
    }

    /**
     * 생성물 텍스트에서 만든다. 테스트가 작은 팩을 넣을 때 쓴다.
     *
     * @throws IllegalStateException 모양이 다르다
     */
    public static ContentPack of(String generated) {
        JsonObject root;
        try {
            root = object(Json.parse(generated), "content-pack.json");
        } catch (JsonParseException e) {
            throw new IllegalStateException("content-pack.json을 JSON으로 읽을 수 없다 (" + e.line() + "행 "
                    + e.column() + "열)", e);
        }
        for (String name : root.names()) {
            if (!MEMBERS.contains(name)) {
                throw new IllegalStateException("content-pack.json에 모르는 멤버가 있다: " + name);
            }
        }
        String version = root.find("pack_version").filter(JsonString.class::isInstance)
                .map(v -> ((JsonString) v).value())
                .orElseThrow(() -> new IllegalStateException("content-pack.json에 pack_version이 없다"));
        if (version.isEmpty() || version.length() > PACK_VERSION_MAX_LENGTH || !etagSafe(version)) {
            throw new IllegalStateException("content-pack.json의 pack_version 모양이 다르다");
        }
        Map<String, JsonObject> constants = members(root, "constants", false);
        Map<String, JsonObject> entities = root.has("entities") ? members(root, "entities", false) : new TreeMap<>();
        Map<String, JsonObject> scores = root.has("scores") ? members(root, "scores", false) : new TreeMap<>();
        Map<String, JsonObject> widgets = members(root, "widgets", true);
        Map<String, JsonObject> boards = members(root, "boards", true);
        if (boards.size() > MAX_BOARDS) {
            throw new IllegalStateException("화면이 " + MAX_BOARDS + "개를 넘는다: " + boards.size());
        }
        return new ContentPack(version, constants, entities, scores, widgets, boards);
    }

    /** 콘텐츠 팩 버전(불투명 값). content.yaml {@code pack_version}. */
    public String packVersion() {
        return packVersion;
    }

    /** 상수 이름 → 원천 객체({@code title}, {@code description}, {@code filter}). 이름 순. */
    public Map<String, JsonObject> constants() {
        return constants;
    }

    /** 개체 종류 → 원천 객체(README §4.19). 종류 순. 묶음에 {@code entities}가 없으면 비었다. */
    public Map<String, JsonObject> entities() {
        return entities;
    }

    /** 점수 모델 이름 → 원천 객체(README §4.23 — {@code title}, {@code max}, {@code factors}). 이름 순. 없으면 비었다. */
    public Map<String, JsonObject> scores() {
        return scores;
    }

    /** 위젯 ID → 원천 객체. ID 순. */
    public Map<String, JsonObject> widgets() {
        return widgets;
    }

    /** 화면 ID → 원천 객체. ID 순. */
    public Map<String, JsonObject> boards() {
        return boards;
    }

    private static Map<String, JsonObject> members(JsonObject root, String name, boolean ids) {
        JsonObject container = object(root.find(name)
                .orElseThrow(() -> new IllegalStateException("content-pack.json에 " + name + "이(가) 없다")), name);
        Map<String, JsonObject> out = new TreeMap<>();
        for (String key : container.names()) {
            JsonObject item = object(container.find(key).orElseThrow(), name + "." + key);
            if (ids) {
                if (key.length() > ID_MAX_LENGTH || !ID_PATTERN.matcher(key).matches()) {
                    throw new IllegalStateException(name + "의 ID 모양이 다르다: " + key);
                }
                String id = item.find("id").filter(JsonString.class::isInstance).map(v -> ((JsonString) v).value())
                        .orElse("");
                if (!id.equals(key)) {
                    throw new IllegalStateException(name + "." + key + "의 id가 키와 다르다");
                }
            }
            out.put(key, item);
        }
        return out;
    }

    private static JsonObject object(Json value, String what) {
        if (value instanceof JsonObject object) {
            return object;
        }
        throw new IllegalStateException(what + "은(는) 객체여야 한다");
    }

    /** RFC 9110 {@code etagc}: 따옴표·공백·제어 문자가 없는 보이는 ASCII. ETag 원천이 되므로 미리 본다. */
    private static boolean etagSafe(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c <= 0x20 || c == '"' || c >= 0x7f) {
                return false;
            }
        }
        return true;
    }
}
