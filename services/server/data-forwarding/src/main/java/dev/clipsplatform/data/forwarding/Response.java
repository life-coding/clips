package dev.clipsplatform.data.forwarding;

// 이 모듈의 HTTP 응답 값. HTTP 프레임워크를 모른다 — 바인딩은 bootstrap이 한다(data-ingest-config·data-alerting과 같다).

import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 응답 하나. 불변이다.
 *
 * @param status HTTP 상태
 * @param contentType 본문 형식. 본문이 없으면 의미 없다
 * @param headers 더할 헤더
 * @param body 본문(없으면 빈 글자)
 */
public record Response(int status, String contentType, Map<String, String> headers, String body) {

    static final String JSON = "application/json";
    static final String PROBLEM_JSON = "application/problem+json";

    public Response {
        headers = Map.copyOf(headers);
    }

    static Response json(int status, String requestId, String body) {
        return new Response(status, JSON, Map.of("X-Request-Id", requestId), body);
    }

    static Response empty(int status, String requestId) {
        return new Response(status, JSON, Map.of("X-Request-Id", requestId), "");
    }

    /** RFC 9457 오류 본문(common.yaml Problem). detail은 고정 문장만 — 입력 값을 되돌리지 않는다. */
    static Response problem(int status, String type, String title, String detail, String requestId,
            List<ForwardRejection.Item> items, Map<String, String> extraHeaders) {
        JsonObject.Builder body = JsonObject.builder()
                .put("type", "urn:problem:" + type)
                .put("title", title)
                .put("status", status)
                .put("detail", detail)
                .put("request_id", requestId);
        if (!items.isEmpty()) {
            body.put("errors", JsonArray.of(items.stream().<dev.clipsplatform.data.query.json.Json>map(item ->
                    JsonObject.builder().put("pointer", item.pointer()).put("reason", item.reason()).build()).toList()));
        }
        Map<String, String> headers = new LinkedHashMap<>(extraHeaders);
        headers.put("X-Request-Id", requestId);
        return new Response(status, PROBLEM_JSON, headers, body.build().toJson());
    }

    static Response problem(int status, String type, String title, String detail, String requestId) {
        return problem(status, type, title, detail, requestId, List.of(), Map.of());
    }

    static Response of(ForwardRejection rejection, String requestId) {
        return problem(rejection.status(), rejection.type(), rejection.title(), rejection.getMessage(), requestId,
                rejection.items(), Map.of());
    }
}
