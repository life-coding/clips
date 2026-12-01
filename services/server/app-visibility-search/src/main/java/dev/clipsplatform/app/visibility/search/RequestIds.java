package dev.clipsplatform.app.visibility.search;

// 요청 추적 ID (ADR-0008, spec/openapi/common.yaml §4).
// 클라이언트가 보낸 값을 그대로 쓰되, 그 값이 응답 헤더와 오류 본문으로 되돌아가므로 걸러 쓴다.

import java.security.SecureRandom;

/** 요청 추적 ID를 정한다. */
final class RequestIds {

    /** 출처: spec/openapi/common.yaml {@code XRequestId} 헤더의 {@code maxLength: 128}. */
    static final int MAX_LENGTH = 128;

    /**
     * 만들어 쓰는 ID의 길이. ULID와 같은 26자 Crockford base32다
     * (spec/openapi/common.yaml {@code Problem.request_id} 예시가 이 모양이다).
     */
    private static final int GENERATED_LENGTH = 26;

    private static final char[] CROCKFORD_BASE32 = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();

    /** 요청 ID는 감사로그의 식별자이므로 추측 가능하면 안 된다 (docs/coding-rules.md §3.6). */
    private static final SecureRandom RANDOM = new SecureRandom();

    private RequestIds() {
    }

    /**
     * 이 요청에 쓸 추적 ID.
     *
     * <p>클라이언트의 {@code X-Request-Id}가 쓸 수 있는 값이면 그대로 쓰고, 없거나 걸러낸 뒤
     * 비면 새로 만든다.
     *
     * @param request 들어온 요청
     * @return 제어문자가 없고 {@link #MAX_LENGTH}자 이하인 ID
     */
    static String of(ApiRequest request) {
        return request.header(ApiRequest.REQUEST_ID_HEADER)
                .map(RequestIds::sanitize)
                .filter(value -> !value.isEmpty())
                .orElseGet(RequestIds::generate);
    }

    /**
     * 클라이언트가 보낸 ID를 쓸 수 있게 만든다.
     *
     * <p><b>이 값은 응답 헤더로 되돌아간다.</b> 줄바꿈이 섞이면 헤더를 주입할 수 있고, 제어문자가
     * 섞이면 감사로그를 위조할 수 있다 (docs/coding-rules.md §3.2). 그래서 거절하는 대신
     * 안전한 문자만 남긴다. ID의 쓸모는 요청을 잇는 것뿐이므로 일부 문자가 빠져도 해가 없다.
     */
    private static String sanitize(String value) {
        int max = Math.min(value.length(), MAX_LENGTH);
        StringBuilder out = new StringBuilder(max);
        for (int i = 0; i < max; i++) {
            char c = value.charAt(i);
            boolean allowed = (c >= '0' && c <= '9') || (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || c == '-' || c == '_' || c == '.';
            if (allowed) {
                out.append(c);
            }
        }
        return out.toString();
    }

    private static String generate() {
        byte[] bytes = new byte[GENERATED_LENGTH];
        RANDOM.nextBytes(bytes);
        StringBuilder out = new StringBuilder(GENERATED_LENGTH);
        for (byte value : bytes) {
            out.append(CROCKFORD_BASE32[value & 0x1f]);
        }
        return out.toString();
    }
}
