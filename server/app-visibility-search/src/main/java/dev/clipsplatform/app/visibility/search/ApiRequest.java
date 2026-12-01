package dev.clipsplatform.app.visibility.search;

// 프레임워크에 묶이지 않은 HTTP 요청 값.
// HTTP 서버 선택은 조립 모듈(server/bootstrap)의 일이고, 이 모듈은 요청 값만 받는다.

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 들어온 요청.
 *
 * <p>헤더 이름은 대소문자를 구분하지 않으므로 소문자로 바꿔 보관한다.
 *
 * @param method HTTP 메서드
 * @param path 경로. 질의 문자열은 포함하지 않는다
 * @param queryParameters 질의 문자열 파라미터. 같은 이름이 여러 번 올 수 있다
 * @param headers 헤더 (이름은 소문자)
 * @param body 본문. 없으면 빈 문자열
 */
public record ApiRequest(
        String method,
        String path,
        Map<String, List<String>> queryParameters,
        Map<String, String> headers,
        String body) {

    /** 요청 추적 헤더 이름 (ADR-0008). */
    public static final String REQUEST_ID_HEADER = "x-request-id";

    public ApiRequest {
        method = method.toUpperCase(Locale.ROOT);
        queryParameters = Map.copyOf(queryParameters);
        headers = lowerCaseKeys(headers);
    }

    /** 본문이 있는 POST 요청. */
    public static ApiRequest post(String path, String body) {
        return new ApiRequest("POST", path, Map.of(), Map.of(), body);
    }

    /** 질의 파라미터가 있는 GET 요청. */
    public static ApiRequest get(String path, Map<String, List<String>> queryParameters) {
        return new ApiRequest("GET", path, queryParameters, Map.of(), "");
    }

    /** 헤더를 더한 요청. 요청 ID를 넣을 때 쓴다. */
    public ApiRequest withHeader(String name, String value) {
        Map<String, String> merged = new java.util.LinkedHashMap<>(headers);
        merged.put(name.toLowerCase(Locale.ROOT), value);
        return new ApiRequest(method, path, queryParameters, merged, body);
    }

    public Optional<String> header(String name) {
        return Optional.ofNullable(headers.get(name.toLowerCase(Locale.ROOT)));
    }

    /** 질의 파라미터 하나. 여러 번 왔으면 첫 값을 쓴다. */
    public Optional<String> queryParameter(String name) {
        List<String> values = queryParameters.get(name);
        return values == null || values.isEmpty() ? Optional.empty() : Optional.of(values.get(0));
    }

    private static Map<String, String> lowerCaseKeys(Map<String, String> headers) {
        Map<String, String> copy = new java.util.LinkedHashMap<>();
        headers.forEach((name, value) -> copy.put(name.toLowerCase(Locale.ROOT), value));
        return Map.copyOf(copy);
    }
}
