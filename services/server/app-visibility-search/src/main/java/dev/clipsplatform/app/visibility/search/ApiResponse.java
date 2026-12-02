package dev.clipsplatform.app.visibility.search;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 돌려줄 응답.
 *
 * @param status HTTP 상태코드
 * @param contentType {@code Content-Type} 값
 * @param headers 추가 헤더
 * @param body 본문
 */
public record ApiResponse(int status, String contentType, Map<String, String> headers, String body) {

    /** 성공 응답의 Content-Type. */
    public static final String JSON = "application/json";

    /** 오류 응답의 Content-Type (RFC 9457, spec/openapi/common.yaml §1). */
    public static final String PROBLEM_JSON = "application/problem+json";

    public ApiResponse {
        headers = Map.copyOf(headers);
    }

    static ApiResponse json(String body, String requestId) {
        return new ApiResponse(200, JSON, requestIdHeader(requestId), body);
    }

    /** 버전 태그가 있는 성공 응답. {@code etag}는 따옴표까지 붙인 값이다({@link EntityTags#quote}). */
    static ApiResponse json(String body, String requestId, String etag) {
        Map<String, String> headers = requestIdHeader(requestId);
        headers.put(EntityTags.ETAG_HEADER, etag);
        return new ApiResponse(200, JSON, headers, body);
    }

    /**
     * {@code 304 Not Modified}. 본문이 없다 (spec/openapi/data-query.yaml {@code NotModified}).
     * 그래도 {@code ETag}·{@code X-Request-Id}는 돌려준다(RFC 9110 §15.4.5).
     */
    static ApiResponse notModified(String requestId, String etag) {
        Map<String, String> headers = requestIdHeader(requestId);
        headers.put(EntityTags.ETAG_HEADER, etag);
        return new ApiResponse(304, JSON, headers, "");
    }

    static ApiResponse problem(Problem problem) {
        return new ApiResponse(problem.status(), PROBLEM_JSON, requestIdHeader(problem.requestId()),
                problem.toJson().toJson());
    }

    private static Map<String, String> requestIdHeader(String requestId) {
        Map<String, String> headers = new LinkedHashMap<>();
        // 성공·오류 모두 X-Request-Id를 돌려준다 (spec/openapi/common.yaml §4).
        headers.put("X-Request-Id", requestId);
        return headers;
    }
}
