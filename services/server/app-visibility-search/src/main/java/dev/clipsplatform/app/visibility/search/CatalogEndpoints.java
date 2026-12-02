package dev.clipsplatform.app.visibility.search;

// GET /api/v1/dictionaries, GET /api/v1/dictionaries/{name}, GET /api/v1/logs/presets (작업 H3).
// 출처: spec/openapi/data-query.yaml의 세 엔드포인트와 DictionaryListResponse·Dictionary·SearchPreset.
//
// 내용의 원천은 스키마 콘텐츠(A3 생성물)다. 읽기·고르기는 data-query가 하고, 이 클래스는 HTTP 모양(파라미터 검증,
// ETag/304, JSON)만 맡는다 (ADR-0001). 내용을 만들거나 고치지 않는다.

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.SafeText;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.catalog.DisplayDictionary;
import dev.clipsplatform.data.query.catalog.SearchPresets;
import dev.clipsplatform.data.query.catalog.SelectedPreset;
import dev.clipsplatform.data.query.fields.FieldScopeException;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.json.JsonWriter;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 코드값 사전과 검색 프리셋 엔드포인트.
 *
 * <p>불변이고 data-query의 카탈로그가 불변이므로 스레드 안전하다.
 */
final class CatalogEndpoints {

    /**
     * 사전 하나의 응답 본문 버퍼 처음 크기. 측정값이 아니라 어림값이다. 가장 큰 사전(module_id, 159항목)이
     * 수십 KB라 재할당 몇 번이면 된다.
     */
    private static final int DICTIONARY_BUFFER_HINT = 32 * 1024;

    /** 목록·프리셋 응답 버퍼. 둘 다 1KB 안팎이다. */
    private static final int SMALL_BUFFER_HINT = 1024;

    /** 출처: spec {@code /api/v1/logs/presets}의 {@code category} 파라미터 — {@code maxLength}·{@code pattern}. */
    private static final int CATEGORY_MAX_LENGTH = 64;
    private static final Pattern CATEGORY_PATTERN = Pattern.compile("^[a-z][a-z0-9_]*$");

    /** 출처: 같은 엔드포인트의 {@code device_type}·{@code module_id} — {@code integer}, {@code minimum: 1}. */
    private static final long MIN_CODE = 1;

    private final DisplayDictionaries dictionaries;
    private final SearchPresets presets;

    CatalogEndpoints(DisplayDictionaries dictionaries, SearchPresets presets) {
        this.dictionaries = dictionaries;
        this.presets = presets;
    }

    /** {@code GET /api/v1/dictionaries}. 페이징하지 않는다(사전 수는 콘텐츠가 정하는 작은 수). */
    ApiResponse list(ApiRequest request, String requestId) {
        String etag = EntityTags.quote(dictionaries.listTag());
        if (EntityTags.notModified(request, etag)) {
            return ApiResponse.notModified(requestId, etag);
        }
        StringBuilder out = new StringBuilder(SMALL_BUFFER_HINT);
        JsonWriter writer = new JsonWriter(out);
        writer.beginObject();
        writer.name("dictionaries").beginArray();
        for (DisplayDictionary dictionary : dictionaries.all()) {
            writer.beginObject();
            writer.name("name").writeString(dictionary.name());
            writer.name("version").writeNumber(dictionary.version());
            writer.name("key_type").writeString(dictionary.keyType());
            writer.name("entry_count").writeNumber(dictionary.entryCount());
            writeNullable(writer, "description", dictionary.description());
            writer.endObject();
        }
        writer.endArray();
        writer.endObject();
        return ApiResponse.json(out.toString(), requestId, etag);
    }

    /**
     * {@code GET /api/v1/dictionaries/{name}}.
     *
     * @param name 경로의 사전 이름. 아직 검증하지 않은 외부 입력이다
     * @throws QueryException 이름이 {@code DictionaryName} 규칙과 다르면 400, 그런 사전이 없으면 404
     */
    ApiResponse dictionary(ApiRequest request, String name, String requestId) throws QueryException {
        if (name.length() > DisplayDictionary.NAME_MAX_LENGTH || !DisplayDictionary.NAME_PATTERN.matcher(name).matches()) {
            throw JsonRequests.badRequest("name", "사전 이름은 " + DisplayDictionary.NAME_PATTERN.pattern() + " 꼴, "
                    + DisplayDictionary.NAME_MAX_LENGTH + "자 이내다: " + SafeText.safe(name));
        }
        DisplayDictionary dictionary = dictionaries.find(name).orElseThrow(
                () -> new IrException(ProblemTypes.NOT_FOUND, "name", "그런 사전이 없다: " + name));
        String etag = EntityTags.quote(dictionaries.tagOf(dictionary));
        if (EntityTags.notModified(request, etag)) {
            return ApiResponse.notModified(requestId, etag);
        }
        StringBuilder out = new StringBuilder(DICTIONARY_BUFFER_HINT);
        JsonWriter writer = new JsonWriter(out);
        writer.beginObject();
        writer.name("name").writeString(dictionary.name());
        writer.name("version").writeNumber(dictionary.version());
        writer.name("key_type").writeString(dictionary.keyType());
        writeNullable(writer, "description", dictionary.description());
        // 항목은 생성물 그대로 쓴다. 멤버를 고르거나 채우지 않는다 — server는 내용을 만들지 않는다.
        writer.name("entries");
        dictionary.entries().writeTo(writer);
        writer.endObject();
        return ApiResponse.json(out.toString(), requestId, etag);
    }

    /**
     * {@code GET /api/v1/logs/presets}.
     *
     * @throws QueryException 파라미터가 명세의 형식과 다르거나 사전에 없는 값이면 400
     */
    ApiResponse preset(ApiRequest request, String requestId) throws QueryException {
        Optional<String> category = readCategory(request);
        Optional<Long> deviceType = readCode(request, SearchPresets.DEVICE_TYPE);
        Optional<Long> moduleId = readCode(request, SearchPresets.MODULE_ID);
        SelectedPreset preset;
        try {
            preset = presets.select(category, deviceType, moduleId);
        } catch (FieldScopeException e) {
            // 사전에 없는 값만 여기 온다. 오타가 조용히 공통 프리셋으로 바뀌지 않게 400으로 거절한다(명세).
            throw new IrException(ProblemTypes.BAD_REQUEST, e.parameter(), e.getMessage());
        }
        String etag = EntityTags.quote(preset.tag());
        if (EntityTags.notModified(request, etag)) {
            return ApiResponse.notModified(requestId, etag);
        }
        StringBuilder out = new StringBuilder(SMALL_BUFFER_HINT);
        JsonWriter writer = new JsonWriter(out);
        writer.beginObject();
        writer.name("schema_version").writeNumber(preset.schemaVersion());
        writer.name("scope").beginObject();
        writeNullable(writer, "category", preset.category());
        writeNullableNumber(writer, "device_type", preset.deviceType());
        writeNullableNumber(writer, "module_id", preset.moduleId());
        writer.endObject();
        writeNames(writer, "default_columns", preset.defaultColumns());
        writeNames(writer, "popular_fields", preset.popularFields());
        writeNullable(writer, "histogram_split", preset.histogramSplit());
        writer.name("sources").beginObject();
        writer.name("default_columns").writeString(preset.sources().defaultColumns().wireName());
        writer.name("popular_fields").writeString(preset.sources().popularFields().wireName());
        writer.name("histogram_split").writeString(preset.sources().histogramSplit().wireName());
        writer.endObject();
        writer.endObject();
        return ApiResponse.json(out.toString(), requestId, etag);
    }

    private static Optional<String> readCategory(ApiRequest request) throws QueryException {
        Optional<String> value = request.queryParameter(SearchPresets.CATEGORY);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        String category = value.get();
        if (category.length() > CATEGORY_MAX_LENGTH || !CATEGORY_PATTERN.matcher(category).matches()) {
            throw JsonRequests.badRequest(SearchPresets.CATEGORY, "category는 " + CATEGORY_PATTERN.pattern() + " 꼴, "
                    + CATEGORY_MAX_LENGTH + "자 이내다: " + SafeText.safe(category));
        }
        return value;
    }

    private static Optional<Long> readCode(ApiRequest request, String name) throws QueryException {
        Optional<String> value = request.queryParameter(name);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        long code;
        try {
            code = Long.parseLong(value.get());
        } catch (NumberFormatException e) {
            // 입력이 숫자가 아닌 것은 일상이다. 예외의 내용은 응답에 담지 않는다.
            throw JsonRequests.badRequest(name, name + "은(는) 정수다");
        }
        if (code < MIN_CODE) {
            throw JsonRequests.badRequest(name, name + "은(는) " + MIN_CODE + " 이상이다: " + code);
        }
        return Optional.of(code);
    }

    private static void writeNames(JsonWriter writer, String name, List<String> names) {
        writer.name(name).beginArray();
        for (String field : names) {
            writer.writeString(field);
        }
        writer.endArray();
    }

    private static void writeNullable(JsonWriter writer, String name, Optional<String> value) {
        if (value.isPresent()) {
            writer.name(name).writeString(value.get());
        } else {
            writer.name(name).writeNull();
        }
    }

    private static void writeNullableNumber(JsonWriter writer, String name, Optional<Long> value) {
        if (value.isPresent()) {
            writer.name(name).writeNumber(value.get());
        } else {
            writer.name(name).writeNull();
        }
    }
}
