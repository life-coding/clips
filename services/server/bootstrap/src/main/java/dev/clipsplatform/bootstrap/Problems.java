package dev.clipsplatform.bootstrap;

// 바인딩이 직접 만드는 오류 본문(RFC 9457, spec/openapi/common.yaml §1)과 요청 추적 ID(§4). 인증·권한 필터와 계정 API가
// 처리기(QueryApi)에 닿기 전에 답할 때 쓴다.

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 문제 응답 만들기. 상태가 없다(난수원은 스레드 안전하다). */
final class Problems {

    /** spec/openapi/common.yaml {@code XRequestId}의 {@code maxLength: 128}. */
    static final int MAX_REQUEST_ID = 128;

    /** 요청 ID는 감사로그를 잇는 값이라 추측할 수 없게 만든다(docs/coding-rules.md §3.6). */
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final char[] CROCKFORD = "0123456789ABCDEFGHJKMNPQRSTVWXYZ".toCharArray();

    private Problems() {
    }

    /**
     * 이 요청의 추적 ID: 클라이언트 값이 쓸 만하면(인쇄 가능한 ASCII, 128자 이하) 그대로, 아니면 새로 만든다.
     * app-visibility-search의 RequestIds와 같은 규칙이다(그쪽은 패키지 안 전용).
     */
    static String requestId(ApiRequest request) {
        Optional<String> given = request.header(ApiRequest.REQUEST_ID_HEADER);
        if (given.isPresent() && !given.get().isEmpty() && given.get().length() <= MAX_REQUEST_ID
                && given.get().chars().allMatch(c -> c > 0x20 && c < 0x7f)) {
            return given.get();
        }
        char[] id = new char[26];
        for (int i = 0; i < id.length; i++) {
            id[i] = CROCKFORD[RANDOM.nextInt(CROCKFORD.length)];
        }
        return new String(id);
    }

    /** 문제 응답 하나. */
    static ApiResponse of(int status, String type, String title, String detail, String requestId) {
        return of(status, type, title, detail, requestId, List.of(), Map.of());
    }

    /**
     * @param reasons {@code errors[].reason}으로 붙일 세부 사유
     * @param headers 더 붙일 헤더({@code X-Request-Id}는 이미 붙는다)
     */
    static ApiResponse of(int status, String type, String title, String detail, String requestId,
            List<String> reasons, Map<String, String> headers) {
        JsonObject.Builder body = JsonObject.builder().put("type", type).put("title", title).put("status", status)
                .put("detail", detail).put("request_id", requestId);
        if (!reasons.isEmpty()) {
            List<Json> items = new ArrayList<>();
            for (String reason : reasons) {
                items.add(JsonObject.builder().put("reason", reason).build());
            }
            body.put("errors", JsonArray.of(items));
        }
        Map<String, String> all = new LinkedHashMap<>(headers);
        all.put("X-Request-Id", requestId);
        return new ApiResponse(status, ApiResponse.PROBLEM_JSON, all, body.build().toJson());
    }
}
