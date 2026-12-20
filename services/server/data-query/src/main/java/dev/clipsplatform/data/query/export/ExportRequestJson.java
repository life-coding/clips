package dev.clipsplatform.data.query.export;

// 작업의 params(JSON) ↔ ExportRequest. 모듈에 이미 있는 Json을 쓴다(새 의존성을 들이지 않는다).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.Optional;

/**
 * 내보내기 요청의 직렬화.
 *
 * <p>작업 입력은 {@code platform.job.params}(JSONB)에 문자열로 들어간다. platform-job은 그 안을 모르고,
 * 해석은 핸들러가 한다(ADR-0007 §결정 1). 그래서 변환이 이 모듈에 있다.
 */
public final class ExportRequestJson {

    private ExportRequestJson() {
    }

    /** 요청을 작업 입력 JSON으로. */
    public static String toJson(ExportRequest request) {
        JsonObject.Builder json = JsonObject.builder()
                .put("target", new JsonString(request.target().wire()))
                .put("format", new JsonString(request.format().wire()))
                .put("from_micros", JsonNumber.of(request.fromMicros()))
                .put("to_micros", JsonNumber.of(request.toMicros()))
                .put("include_meta_header", JsonBool.of(request.includeMetaHeader()));
        request.dsl().ifPresent(dsl -> json.put("dsl", new JsonString(dsl)));
        request.engine().ifPresent(engine -> json.put("engine", new JsonString(engine)));
        return json.build().toJson();
    }

    /**
     * 작업 입력 JSON을 요청으로.
     *
     * @throws IllegalArgumentException 모양이 틀렸거나 모르는 값. <b>기본값으로 삼키지 않는다</b> —
     *         대상이나 형식을 잘못 읽으면 사용자가 엉뚱한 파일을 받는다
     */
    public static ExportRequest parse(String paramsJson) {
        Json parsed;
        try {
            parsed = Json.parse(paramsJson);
        } catch (JsonParseException e) {
            throw new IllegalArgumentException("작업 입력이 JSON이 아니다", e);
        }
        if (!(parsed instanceof JsonObject object)) {
            throw new IllegalArgumentException("작업 입력이 객체가 아니다");
        }
        return new ExportRequest(
                ExportRequest.Target.of(text(object, "target").orElse(ExportRequest.Target.SEARCH.wire())),
                ExportFormat.of(text(object, "format").orElse(ExportFormat.RAW.wire())),
                text(object, "dsl"),
                number(object, "from_micros").orElseThrow(() -> missing("from_micros")),
                number(object, "to_micros").orElseThrow(() -> missing("to_micros")),
                text(object, "engine"),
                bool(object, "include_meta_header").orElse(true));
    }

    private static IllegalArgumentException missing(String field) {
        return new IllegalArgumentException("작업 입력에 " + field + "가 없다");
    }

    private static Optional<String> text(JsonObject object, String name) {
        return object.find(name)
                .filter(JsonString.class::isInstance)
                .map(value -> ((JsonString) value).value())
                .filter(value -> !value.isBlank());
    }

    private static Optional<Long> number(JsonObject object, String name) {
        return object.find(name)
                .filter(JsonNumber.class::isInstance)
                .map(value -> ((JsonNumber) value).longValue());
    }

    private static Optional<Boolean> bool(JsonObject object, String name) {
        return object.find(name)
                .filter(JsonBool.class::isInstance)
                .map(value -> ((JsonBool) value).value());
    }
}
