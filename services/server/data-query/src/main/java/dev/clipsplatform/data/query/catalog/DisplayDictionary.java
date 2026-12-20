package dev.clipsplatform.data.query.catalog;

// 표시용 코드값 사전 하나 (작업 H3). 모양은 spec/openapi/data-query.yaml의 Dictionary다.
// 항목은 생성물(schema/gen/json/dictionaries.json)의 것을 고치지 않고 그대로 들고 있다 — server는 내용을 만들지 않는다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 코드값 사전 하나. 만든 뒤에는 불변이므로 스레드 안전하다.
 *
 * <p>항목({@link #entries()})은 생성물 그대로다. 항목 순서(sort_order 또는 code 순)도 생성기가 정한 것을 지킨다.
 */
public final class DisplayDictionary {

    /** spec {@code DictionaryKeyType}. */
    public static final String KEY_INT64 = "int64";

    /** spec {@code DictionaryKeyType}. */
    public static final String KEY_STRING = "string";

    /** spec {@code DictionaryName}: {@code pattern}과 {@code maxLength}. 요청 검증과 생성물 검증이 같은 규칙을 쓴다. */
    public static final Pattern NAME_PATTERN = Pattern.compile("^[a-z][a-z0-9_]*$");

    /** spec {@code DictionaryName.maxLength}. */
    public static final int NAME_MAX_LENGTH = 64;

    /** spec {@code Dictionary.entries.maxItems}. */
    private static final int MAX_ENTRIES = 100_000;

    /** spec {@code Dictionary}의 멤버. */
    private static final Set<String> MEMBERS = Set.of("name", "version", "key_type", "description", "entries");

    /** spec {@code DictionaryEntry}의 멤버. */
    private static final Set<String> ENTRY_MEMBERS =
            Set.of("code", "label", "display_name", "sort_order", "category", "device_types", "source_key");

    private final String name;
    private final long version;
    private final String keyType;
    private final Optional<String> description;
    private final JsonArray entries;
    private final Map<Long, JsonObject> entriesByIntCode;

    private DisplayDictionary(String name, long version, String keyType, Optional<String> description,
            JsonArray entries, Map<Long, JsonObject> entriesByIntCode) {
        this.name = name;
        this.version = version;
        this.keyType = keyType;
        this.description = description;
        this.entries = entries;
        this.entriesByIntCode = Collections.unmodifiableMap(entriesByIntCode);
    }

    /**
     * 생성물의 {@code dictionaries[]} 항목 하나를 읽는다.
     *
     * @throws IllegalStateException 모양이 spec {@code Dictionary}와 다르거나 코드가 겹친다
     */
    static DisplayDictionary read(JsonObject node) {
        String name = ContentReader.text(node, "name", "dictionaries[]");
        String what = "사전 " + name;
        if (name.length() > NAME_MAX_LENGTH || !NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalStateException(what + ": 이름이 DictionaryName 규칙과 다르다");
        }
        ContentReader.allowOnly(node, MEMBERS, what);
        long version = ContentReader.count(node, "version", what);
        String keyType = ContentReader.text(node, "key_type", what);
        if (!keyType.equals(KEY_INT64) && !keyType.equals(KEY_STRING)) {
            throw new IllegalStateException(what + ": key_type을 모른다: " + keyType);
        }
        Optional<String> description = ContentReader.nullableText(node, "description", what);
        JsonArray entries = ContentReader.array(node, "entries", what);
        if (entries.size() > MAX_ENTRIES) {
            throw new IllegalStateException(what + ": 항목이 상한(" + MAX_ENTRIES + ")을 넘는다");
        }
        Map<Long, JsonObject> byIntCode = new HashMap<>();
        Set<String> stringCodes = new HashSet<>();
        for (Json item : entries.items()) {
            JsonObject entry = ContentReader.object(item, what + " entries[]");
            ContentReader.allowOnly(entry, ENTRY_MEMBERS, what + " entries[]");
            if (ContentReader.text(entry, "label", what + " entries[]").isEmpty()) {
                throw new IllegalStateException(what + ": 빈 label이 있다");
            }
            Json code = entry.find("code").orElseThrow(() -> new IllegalStateException(what + ": code가 없는 항목"));
            boolean unique;
            if (keyType.equals(KEY_INT64)) {
                if (!(code instanceof JsonNumber number) || !number.integral()) {
                    throw new IllegalStateException(what + ": key_type이 int64인데 정수가 아닌 code가 있다");
                }
                unique = byIntCode.put(number.longValue(), entry) == null;
            } else {
                if (!(code instanceof JsonString string)) {
                    throw new IllegalStateException(what + ": key_type이 string인데 문자열이 아닌 code가 있다");
                }
                unique = stringCodes.add(string.value());
            }
            if (!unique) {
                throw new IllegalStateException(what + ": code가 겹친다: " + code.toJson());
            }
        }
        return new DisplayDictionary(name, version, keyType, description, entries, byIntCode);
    }

    /** 사전 이름. {@code FieldDescriptor.label_dictionary}가 가리키는 값이다. */
    public String name() {
        return name;
    }

    /** 사전 버전. 콘텐츠를 바꾸면 사람이 올린다 (schema/README.md §10). */
    public long version() {
        return version;
    }

    /** {@link #KEY_INT64} 또는 {@link #KEY_STRING}. */
    public String keyType() {
        return keyType;
    }

    public Optional<String> description() {
        return description;
    }

    /** 항목 전체. 생성물 그대로이고 원소는 spec {@code DictionaryEntry} 모양의 객체다. */
    public JsonArray entries() {
        return entries;
    }

    public int entryCount() {
        return entries.size();
    }

    /**
     * 정수 코드의 항목. 문자열 키 사전이면 언제나 빈 값이다.
     *
     * @param code 저장된 코드값
     * @return 그 코드의 항목. 사전에 없으면 빈 값
     */
    public Optional<JsonObject> entry(long code) {
        return Optional.ofNullable(entriesByIntCode.get(code));
    }
}
