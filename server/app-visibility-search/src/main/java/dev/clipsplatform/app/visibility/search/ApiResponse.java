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
