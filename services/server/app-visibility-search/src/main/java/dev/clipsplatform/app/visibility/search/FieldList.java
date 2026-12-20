package dev.clipsplatform.app.visibility.search;

// GET /api/v1/logs/fields. 출처: spec/openapi/data-query.yaml의 FieldListResponse·FieldDescriptor.
//
// 내용의 원천은 스키마 레지스트리(A 흐름)다. 이 모듈은 FieldRegistry가 주는 것을 그대로 노출한다.

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.SafeText;
import dev.clipsplatform.data.query.fields.FieldDefinition;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.FieldScope;
import dev.clipsplatform.data.query.fields.FieldScopeException;
import dev.clipsplatform.data.query.fields.FieldTier;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.json.JsonWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * 검색에 쓸 수 있는 필드 목록을 돌려준다.
 *
 * <p>불변이고 {@link FieldRegistry}가 스레드 안전하므로 이 클래스도 스레드 안전하다.
 */
final class FieldList {

    /** 출처: spec/openapi/common.yaml {@code Limit} 파라미터의 {@code default}. */
    private static final int DEFAULT_LIMIT = 100;

    /** 출처: 같은 파라미터의 {@code maximum}. */
    private static final int MAX_LIMIT = 1000;

    /** 출처: spec/openapi/data-query.yaml {@code q} 파라미터의 {@code maxLength}. */
    private static final int MAX_QUERY_LENGTH = 128;

    private final FieldRegistry fields;

    FieldList(FieldRegistry fields) {
        this.fields = fields;
    }

    /**
     * 목록을 JSON으로 쓴다.
     *
     * @param out 응답 본문이 쌓이는 곳
     * @param request 들어온 요청. 질의 파라미터로 목록을 좁힌다
     * @throws QueryException 파라미터가 명세와 다르거나 v0가 지원하지 않는 필터다
     */
    void write(Appendable out, ApiRequest request) throws QueryException {
        FieldScope scope = readScope(request);
        Optional<FieldTier> tier = readTier(request);
        Optional<String> prefix = readPrefix(request);
        int limit = readLimit(request);
        Optional<String> after = readCursor(request);

        List<FieldDefinition> matched = new ArrayList<>();
        for (FieldDefinition field : fields.all()) {
            if (!scope.contains(field) || !matches(field, tier, prefix)) {
                continue;
            }
            // 목록은 이름 오름차순이다(FieldRegistry.all). 커서는 "이 이름 뒤부터"를 뜻한다.
            if (after.isPresent() && field.name().compareTo(after.get()) <= 0) {
                continue;
            }
            matched.add(field);
        }
        boolean hasMore = matched.size() > limit;
        List<FieldDefinition> page = hasMore ? matched.subList(0, limit) : matched;

        JsonWriter writer = new JsonWriter(out);
        writer.beginObject();
        if (fields.schemaVersion().isPresent()) {
            writer.name("schema_version").writeNumber(fields.schemaVersion().get());
        } else {
            // 버전을 모르는 레지스트리다. 모르는 값을 0으로 채우지 않는다.
            writer.name("schema_version").writeNull();
        }
        writer.name("fields").beginArray();
        for (FieldDefinition field : page) {
            writeField(writer, field);
        }
        writer.endArray();
        writer.name("page").beginObject();
        if (hasMore) {
            writer.name("next_cursor").writeString(encodeCursor(page.get(page.size() - 1).name()));
        } else {
            writer.name("next_cursor").writeNull();
        }
        writer.name("has_more").writeBool(hasMore);
        writer.endObject();
        writer.endObject();
    }

    /**
     * {@code category}·{@code device_type}·{@code module_id}를 범위로 푼다. 해석은 레지스트리(사전 데이터)가 한다.
     *
     * <p>두 거절을 가른다. 사전에 <b>없는</b> 값은 요청이 틀린 것이라 400({@code bad-request})이다.
     * 사전에는 <b>있지만</b> 필드 매핑이 아직 없는 값(PoC 밖 모듈, 그런 모듈만 내는 장비 유형)은
     * 422({@code unsupported-capability})다 — 알아는 듣지만 아직 답할 수 없다. 공통 필드만 돌려주면
     * 클라이언트가 걸러졌다고 믿으므로 조용히 좁히지 않는다.
     */
    private FieldScope readScope(ApiRequest request) throws QueryException {
        Optional<String> category = request.queryParameter("category");
        Optional<Long> deviceType = readCode(request, "device_type");
        Optional<Long> moduleId = readCode(request, "module_id");
        try {
            return fields.scope(category, deviceType, moduleId);
        } catch (FieldScopeException e) {
            String type = e.reason() == FieldScopeException.Reason.UNMAPPED
                    ? ProblemTypes.UNSUPPORTED_CAPABILITY
                    : ProblemTypes.BAD_REQUEST;
            throw new IrException(type, e.parameter(), e.getMessage());
        }
    }

    /** 출처: spec/openapi/data-query.yaml의 {@code device_type}·{@code module_id} — {@code integer}, {@code minimum: 0}. */
    private static Optional<Long> readCode(ApiRequest request, String name) throws QueryException {
        Optional<String> value = request.queryParameter(name);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        long code;
        try {
            code = Long.parseLong(value.get());
        } catch (NumberFormatException e) {
            throw JsonRequests.badRequest(name, name + "은(는) 정수다");
        }
        if (code < 0) {
            throw JsonRequests.badRequest(name, name + "은(는) 0 이상이다: " + code);
        }
        return Optional.of(code);
    }

    private static boolean matches(FieldDefinition field, Optional<FieldTier> tier, Optional<String> prefix) {
        if (tier.isPresent() && tier.get() != field.tier()) {
            return false;
        }
        if (prefix.isEmpty()) {
            return true;
        }
        // 이름과 별칭 모두 접두어로 본다. 사용자는 장비 고유 이름으로도 찾는다 (A1 별칭 표).
        String needle = prefix.get();
        if (field.name().toLowerCase(Locale.ROOT).startsWith(needle)) {
            return true;
        }
        for (String alias : field.aliases()) {
            if (alias.toLowerCase(Locale.ROOT).startsWith(needle)) {
                return true;
            }
        }
        return false;
    }

    private static void writeField(JsonWriter writer, FieldDefinition field) {
        writer.beginObject();
        writer.name("name").writeString(field.name());
        writer.name("type").writeString(field.type().wireName());
        writer.name("tier").writeString(field.tier().wireName());
        writeNullable(writer, "category", field.category());
        if (field.fieldId().isPresent()) {
            writer.name("field_id").writeNumber(field.fieldId().get());
        } else {
            writer.name("field_id").writeNull();
        }
        writer.name("aliases").beginArray();
        for (String alias : field.aliases()) {
            writer.writeString(alias);
        }
        writer.endArray();
        writer.name("searchable").writeBool(field.searchable());
        writer.name("aggregatable").writeBool(field.aggregatable());
        writeNullable(writer, "description", field.description());
        writeNullable(writer, "label_dictionary", field.labelDictionary());
        writer.endObject();
    }

    private static void writeNullable(JsonWriter writer, String name, Optional<String> value) {
        if (value.isPresent()) {
            writer.name(name).writeString(value.get());
        } else {
            writer.name(name).writeNull();
        }
    }

    private static Optional<FieldTier> readTier(ApiRequest request) throws QueryException {
        Optional<String> value = request.queryParameter("tier");
        if (value.isEmpty()) {
            return Optional.empty();
        }
        for (FieldTier tier : FieldTier.values()) {
            if (tier.wireName().equals(value.get())) {
                return Optional.of(tier);
            }
        }
        throw JsonRequests.badRequest("tier",
                "계층은 common, category, device 중 하나다: " + SafeText.safe(value.get()));
    }

    private static Optional<String> readPrefix(ApiRequest request) throws QueryException {
        Optional<String> value = request.queryParameter("q");
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (value.get().length() > MAX_QUERY_LENGTH) {
            throw JsonRequests.badRequest("q", "q는 " + MAX_QUERY_LENGTH + "자 이내다");
        }
        // 접두어 비교는 대소문자를 가리지 않는다. 필드 이름은 소문자지만 사용자가 그렇게 치지 않는다.
        return Optional.of(value.get().toLowerCase(Locale.ROOT));
    }

    private static int readLimit(ApiRequest request) throws QueryException {
        Optional<String> value = request.queryParameter("limit");
        if (value.isEmpty()) {
            return DEFAULT_LIMIT;
        }
        int limit;
        try {
            limit = Integer.parseInt(value.get());
        } catch (NumberFormatException e) {
            // 입력이 숫자가 아닌 것은 일상이다. 예외의 내용은 응답에 담지 않는다.
            throw JsonRequests.badRequest("limit", "limit은 정수다");
        }
        if (limit < 1 || limit > MAX_LIMIT) {
            throw JsonRequests.badRequest("limit", "limit은 1에서 " + MAX_LIMIT + " 사이다: " + limit);
        }
        return limit;
    }

    /**
     * 커서를 푼다.
     *
     * <p>커서는 불투명하다(spec/openapi/common.yaml §2). 클라이언트가 만들거나 고친 값이 오면
     * 손상된 것으로 보고 거절한다. 푼 값을 그대로 쓰지 않고 필드 이름 비교에만 쓴다.
     */
    private static Optional<String> readCursor(ApiRequest request) throws QueryException {
        Optional<String> value = request.queryParameter("cursor");
        if (value.isEmpty()) {
            return Optional.empty();
        }
        try {
            byte[] decoded = Base64.getUrlDecoder().decode(value.get());
            String name = new String(decoded, StandardCharsets.UTF_8);
            if (name.isBlank()) {
                throw new IllegalArgumentException("빈 커서");
            }
            return Optional.of(name);
        } catch (IllegalArgumentException e) {
            throw new IrException(ProblemTypes.INVALID_CURSOR, "cursor", "커서를 쓸 수 없다");
        }
    }

    private static String encodeCursor(String name) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(name.getBytes(StandardCharsets.UTF_8));
    }
}
