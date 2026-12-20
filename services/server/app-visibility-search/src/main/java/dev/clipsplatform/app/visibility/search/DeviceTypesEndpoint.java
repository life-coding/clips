package dev.clipsplatform.app.visibility.search;

// GET /api/v1/logs/device-types (작업 H8). 출처: spec/openapi/data-query.yaml의 그 엔드포인트와
// DeviceTypePresenceResponse·DeviceTypePresence.
//
// 이 클래스는 HTTP 모양(파라미터 검증, JSON)만 맡는다. 무엇을 셀지와 라벨 붙이기는 data-query의
// DeviceTypePresence가 한다 (ADR-0001).

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.SafeText;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.json.JsonWriter;
import dev.clipsplatform.data.query.presence.DeviceTypePresence;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.Optional;

/**
 * 로그가 있는 장비 유형 엔드포인트. 불변이고 {@link DeviceTypePresence}가 스레드 안전하므로 스레드 안전하다.
 *
 * <p><b>장비 관리(등록 장비)는 아직 없다.</b> 그래서 늘 {@code registry: none}, {@code registered: null}이고
 * {@code registered_only}는 형식만 검사하고 무시한다(spec O10).
 */
final class DeviceTypesEndpoint {

    static final String FROM = "from";
    static final String TO = "to";
    static final String REGISTERED_ONLY = "registered_only";

    /** spec {@code DeviceTypePresenceResponse.registry}: 장비 관리를 반영하지 않았다. */
    static final String REGISTRY_NONE = "none";

    /** 시각 파라미터 길이 상한. RFC 3339 시각은 소수 초 9자리와 오프셋을 붙여도 40자를 넘지 않는다. */
    private static final int MAX_TIMESTAMP_LENGTH = 64;

    /** 응답 버퍼 처음 크기. 유형 수는 사전 크기(현재 6개)라 항목당 200바이트 안팎이다. 어림값이다. */
    private static final int BUFFER_HINT = 2048;

    private final DeviceTypePresence presence;

    DeviceTypesEndpoint(DeviceTypePresence presence) {
        this.presence = presence;
    }

    /**
     * {@code GET /api/v1/logs/device-types}.
     *
     * @throws QueryException {@code from}·{@code to}가 없으면 {@code time-range-required}, 형식이 틀리거나
     *         {@code registered_only}가 불리언이 아니거나 범위가 366일을 넘으면 {@code bad-request},
     *         {@code from >= to}면 {@code invalid-time-range}, 그 밖에 실행 실패
     */
    ApiResponse handle(ApiRequest request, QueryCaller caller) throws QueryException {
        Instant from = readInstant(request, FROM);
        Instant to = readInstant(request, TO);
        readRegisteredOnly(request);
        DeviceTypePresence.Result result = presence.find(from, to, caller);
        StringBuilder out = new StringBuilder(BUFFER_HINT);
        write(new JsonWriter(out), result);
        // spec: 요약은 수집에 따라 계속 바뀌므로 ETag를 주지 않는다.
        return ApiResponse.json(out.toString(), caller.requestId());
    }

    private static void write(JsonWriter writer, DeviceTypePresence.Result result) {
        writer.beginObject();
        writer.name("covered").beginObject();
        writer.name("from").writeString(result.covered().from().toString());
        writer.name("to").writeString(result.covered().to().toString());
        writer.endObject();
        writer.name("registry").writeString(REGISTRY_NONE);
        writer.name("items").beginArray();
        for (DeviceTypePresence.Item item : result.items()) {
            writer.beginObject();
            writer.name("device_type").writeNumber(item.deviceType());
            writeNullable(writer, "name", item.name());
            writeNullable(writer, "display_name", item.displayName());
            writeNullable(writer, "origin", item.origin());
            writer.name("event_count").writeNumber(item.eventCount());
            writer.name("device_count");
            if (item.deviceCount().isPresent()) {
                writer.writeNumber(item.deviceCount().getAsLong());
            } else {
                writer.writeNull();
            }
            writer.name("registered").writeNull();
            writer.endObject();
        }
        writer.endArray();
        writer.endObject();
    }

    private static Instant readInstant(ApiRequest request, String name) throws QueryException {
        String text = request.queryParameter(name).orElseThrow(
                () -> new IrException(ProblemTypes.TIME_RANGE_REQUIRED, name, name + "이(가) 없다"));
        if (text.length() > MAX_TIMESTAMP_LENGTH) {
            throw JsonRequests.badRequest(name, name + "은(는) " + MAX_TIMESTAMP_LENGTH + "자 이내다");
        }
        try {
            // 오프셋이 없는 표기는 거절한다. RFC 3339는 오프셋을 요구한다(IR의 시각 규칙과 같다).
            return OffsetDateTime.parse(text, DateTimeFormatter.ISO_OFFSET_DATE_TIME).toInstant();
        } catch (DateTimeParseException e) {
            // 입력이 시각이 아닌 것은 일상이다. 예외의 내용은 응답에 담지 않는다.
            throw JsonRequests.badRequest(name, name + "은(는) RFC 3339 시각이다(예: 2026-12-01T00:00:00Z): "
                    + SafeText.safe(text));
        }
    }

    /** 형식만 검사한다. 장비 관리가 없는 동안 값은 결과에 영향이 없다(spec O10). */
    private static void readRegisteredOnly(ApiRequest request) throws QueryException {
        Optional<String> value = request.queryParameter(REGISTERED_ONLY);
        if (value.isPresent() && !value.get().equals("true") && !value.get().equals("false")) {
            throw JsonRequests.badRequest(REGISTERED_ONLY, REGISTERED_ONLY + "은(는) true 또는 false다");
        }
    }

    private static void writeNullable(JsonWriter writer, String name, Optional<String> value) {
        if (value.isPresent()) {
            writer.name(name).writeString(value.get());
        } else {
            writer.name(name).writeNull();
        }
    }
}
