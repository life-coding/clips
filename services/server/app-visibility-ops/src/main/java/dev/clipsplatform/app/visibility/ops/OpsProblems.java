package dev.clipsplatform.app.visibility.ops;

// 운영 API의 오류 본문(RFC 9457)과 요청 추적 ID. 등록부는 spec/openapi/common.yaml §1이다.
//
// 요청 ID 정하기는 app-visibility-search의 RequestIds와 같은 규칙이다. 그 클래스가 패키지 내부라 가져다 쓸 수
// 없어 같은 규칙을 여기 둔다(H6 결과 절 남은 문제: 공개로 바꿀지).

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.app.visibility.search.Problem;
import dev.clipsplatform.data.query.ProblemTypes;
import java.security.SecureRandom;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 운영 API가 쓰는 문제 유형과 응답 만들기. */
final class OpsProblems {

    static final String BAD_REQUEST = ProblemTypes.BAD_REQUEST;
    static final String NOT_FOUND = ProblemTypes.NOT_FOUND;
    static final String INTERNAL_ERROR = ProblemTypes.INTERNAL_ERROR;
    static final String SERVICE_UNAVAILABLE = "urn:problem:common.service-unavailable";
    static final String LOADGEN_UNAVAILABLE = "urn:problem:data.ops.loadgen-unavailable";

    /** 같은 type이면 같은 상태·문장이다. 공통 유형의 문장은 app-visibility-search의 등록부와 같다. */
    private static final Map<String, Entry> REGISTRY = Map.of(
            BAD_REQUEST, new Entry(400, "요청 모양이 명세와 다르다"),
            NOT_FOUND, new Entry(404, "리소스가 없다"),
            INTERNAL_ERROR, new Entry(500, "서버 오류"),
            SERVICE_UNAVAILABLE, new Entry(503, "하위 구성요소를 쓸 수 없다"),
            LOADGEN_UNAVAILABLE, new Entry(503, "부하 생성기에 닿을 수 없다"));

    /** 출처: spec/openapi/common.yaml {@code XRequestId}의 {@code maxLength: 128}. */
    static final int MAX_REQUEST_ID_LENGTH = 128;

    /** ULID와 같은 26자 Crockford base32 (app-visibility-search RequestIds와 같다). */
    private static final int GENERATED_LENGTH = 26;

    private static final char[] CROCKFORD_BASE32 = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();

    /** 요청 ID는 로그를 잇는 식별자이므로 추측 가능하면 안 된다 (docs/coding-rules.md §3.6). */
    private static final SecureRandom RANDOM = new SecureRandom();

    private OpsProblems() {
    }

    /** 오류 응답. {@code detail}에는 고정 문장만 넣는다(외부 입력·내부 정보를 담지 않는다). */
    static ApiResponse problem(String type, String detail, String requestId) {
        Entry entry = REGISTRY.getOrDefault(type, REGISTRY.get(INTERNAL_ERROR));
        Problem problem = new Problem(type, entry.title(), entry.status(), detail, requestId, List.of());
        return new ApiResponse(problem.status(), ApiResponse.PROBLEM_JSON, requestIdHeader(requestId),
                problem.toJson().toJson());
    }

    /** 성공 응답(JSON). */
    static ApiResponse json(int status, String body, String requestId) {
        return new ApiResponse(status, ApiResponse.JSON, requestIdHeader(requestId), body);
    }

    static Map<String, String> requestIdHeader(String requestId) {
        Map<String, String> headers = new LinkedHashMap<>();
        // 성공·오류 모두 X-Request-Id를 돌려준다 (spec/openapi/common.yaml §4).
        headers.put("X-Request-Id", requestId);
        return headers;
    }

    /**
     * 이 요청의 추적 ID. 클라이언트 값은 <b>응답 헤더로 되돌아가므로</b> 안전한 문자만 남긴다(헤더 주입·로그 위조,
     * docs/coding-rules.md §3.2). 없거나 남은 것이 없으면 새로 만든다.
     */
    static String requestId(ApiRequest request) {
        return request.header(ApiRequest.REQUEST_ID_HEADER)
                .map(OpsProblems::sanitize)
                .filter(value -> !value.isEmpty())
                .orElseGet(OpsProblems::generate);
    }

    private static String sanitize(String value) {
        int max = Math.min(value.length(), MAX_REQUEST_ID_LENGTH);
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

    /**
     * 유형 하나의 상태코드와 제목.
     *
     * @param status HTTP 상태코드
     * @param title 사람이 읽는 짧은 요약
     */
    private record Entry(int status, String title) {
    }
}
