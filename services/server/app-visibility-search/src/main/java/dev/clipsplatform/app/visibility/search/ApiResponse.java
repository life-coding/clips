package dev.clipsplatform.app.visibility.search;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 돌려줄 응답.
 *
 * @param status HTTP 상태코드
 * @param contentType {@code Content-Type} 값
 * @param headers 추가 헤더
 * @param body 본문(문자열). {@code file}이 있으면 빈 문자열이다
 * @param file 파일 본문. 있으면 HTTP 계층이 바이트 그대로 흘려보낸다({@link ResponseSink#sendFile})
 */
public record ApiResponse(int status, String contentType, Map<String, String> headers, String body,
        Optional<FileBody> file) {

    /** 성공 응답의 Content-Type. */
    public static final String JSON = "application/json";

    /** 오류 응답의 Content-Type (RFC 9457, spec/openapi/common.yaml §1). */
    public static final String PROBLEM_JSON = "application/problem+json";

    public ApiResponse {
        headers = Map.copyOf(headers);
        java.util.Objects.requireNonNull(body, "body");
        java.util.Objects.requireNonNull(file, "file");
        if (file.isPresent() && !body.isEmpty()) {
            // 본문이 둘이면 어느 쪽을 보낼지 모호하다. 만드는 쪽의 결함이다.
            throw new IllegalArgumentException("파일 본문과 문자열 본문을 함께 둘 수 없다");
        }
    }

    /** 문자열 본문 응답. */
    public ApiResponse(int status, String contentType, Map<String, String> headers, String body) {
        this(status, contentType, headers, body, Optional.empty());
    }

    /**
     * 파일을 본문으로 하는 응답.
     *
     * <p>왜 문자열이 아닌가: 내보내기 결과는 1 GiB까지 크고(힙에 올리면 SS-N8 위반), 장비 원본이라 UTF-8이 아닐 수
     * 있다(문자열로 읽으면 깨지거나 실패한다). 그래서 경로만 들고 다니고 HTTP 계층이 바이트를 복사한다.
     *
     * @param path 보낼 파일
     * @param length 보낼 바이트 수. {@code Content-Length}가 된다
     */
    public record FileBody(Path path, long length) {

        public FileBody {
            java.util.Objects.requireNonNull(path, "path");
            if (length < 0) {
                throw new IllegalArgumentException("길이는 음수일 수 없다: " + length);
            }
        }
    }

    /** 파일 본문 응답(200). */
    static ApiResponse file(String contentType, Map<String, String> headers, FileBody file) {
        return new ApiResponse(200, contentType, headers, "", Optional.of(file));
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
