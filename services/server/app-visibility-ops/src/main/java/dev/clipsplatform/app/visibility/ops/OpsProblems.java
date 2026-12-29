package dev.clipsplatform.app.visibility.ops;

// 운영 API의 오류 본문(RFC 9457)과 요청 추적 ID. 등록부는 spec/openapi/common.yaml §1이다.
//
// 요청 ID 정하기는 app-visibility-search의 RequestIds와 같은 규칙이다. 그 클래스가 패키지 내부라 가져다 쓸 수
// 없어 같은 규칙을 여기 둔다(H6 결과 절 남은 문제: 공개로 바꿀지).

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.app.visibility.search.Problem;
import dev.clipsplatform.app.visibility.search.ProblemItem;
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
    static final String PAYLOAD_TOO_LARGE = "urn:problem:common.payload-too-large";
    // S5 수신 설정(H9). 문장은 spec/openapi/common.yaml §1 등록부의 설명을 줄인 것이다.
    static final String LISTENER_PORT_IN_USE = "urn:problem:data.ops.listener-port-in-use";
    static final String LISTENER_REJECTED = "urn:problem:data.ingest.listener-rejected";
    static final String TEST_LOGS_BUSY = "urn:problem:data.ops.test-logs-busy";
    static final String TEST_LOGS_REJECTED = "urn:problem:data.ops.test-logs-rejected";
    static final String DEVICE_NAME_CONFLICT = "urn:problem:device.registry.name-conflict";
    static final String DEVICE_KEY_CONFLICT = "urn:problem:device.registry.key-conflict";
    static final String DEVICE_TOO_MANY_KEYS = "urn:problem:device.registry.too-many-keys";
    static final String DEVICE_IDENT_INCOMPLETE = "urn:problem:device.registry.ident-mode-incomplete";
    static final String DEVICE_UNKNOWN_REFERENCE = "urn:problem:device.registry.unknown-reference";
    static final String DEVICE_LIMIT_EXCEEDED = "urn:problem:device.registry.limit-exceeded";
    static final String DEVICE_DELETED = "urn:problem:device.registry.deleted";
    static final String DEVICE_TYPE_NAME_CONFLICT = "urn:problem:data.ingest.device-type-name-conflict";
    static final String DEVICE_TYPE_BUILTIN = "urn:problem:data.ingest.device-type-builtin";
    static final String DEVICE_TYPE_RETIRED = "urn:problem:data.ingest.device-type-retired";
    static final String DEVICE_TYPE_IN_USE = "urn:problem:data.ingest.device-type-in-use";
    static final String DEVICE_TYPE_REJECTED = "urn:problem:data.ingest.device-type-rejected";
    static final String REPROCESS_NOT_READY = "urn:problem:data.ingest.reprocess-not-ready";
    static final String REPROCESS_BUSY = "urn:problem:data.ingest.reprocess-busy";
    static final String REPROCESS_DONE = "urn:problem:data.ingest.reprocess-done";
    // 로그 유형 등록(H11, log-onboarding.yaml).
    static final String CONFLICT = "urn:problem:common.conflict";
    static final String MAPPING_INVALID = "urn:problem:data.ingest.mapping-invalid";
    // 로그 유형 목록(S33·H40, ingest-config.md §4.12 R5). common.yaml §1 등록부에는 아직 없다(H40 남은 문제 — spec PR로 더한다).
    static final String SELECTION_CONFLICT = "urn:problem:data.ingest.selection-conflict";

    /** 같은 type이면 같은 상태·문장이다. 공통 유형의 문장은 app-visibility-search의 등록부와 같다. */
    private static final Map<String, Entry> REGISTRY = Map.ofEntries(
            Map.entry(BAD_REQUEST, new Entry(400, "요청 모양이 명세와 다르다")),
            Map.entry(NOT_FOUND, new Entry(404, "리소스가 없다")),
            Map.entry(INTERNAL_ERROR, new Entry(500, "서버 오류")),
            Map.entry(SERVICE_UNAVAILABLE, new Entry(503, "하위 구성요소를 쓸 수 없다")),
            Map.entry(LOADGEN_UNAVAILABLE, new Entry(503, "부하 생성기에 닿을 수 없다")),
            Map.entry(PAYLOAD_TOO_LARGE, new Entry(413, "요청 본문이 크기 상한을 넘었다")),
            Map.entry(LISTENER_PORT_IN_USE, new Entry(409, "그 포트에 이미 리스너가 있다")),
            Map.entry(LISTENER_REJECTED, new Entry(422, "리스너를 저장할 수 없다")),
            Map.entry(TEST_LOGS_BUSY, new Entry(409, "그 리스너의 테스트 로그가 보내지는 중이다")),
            Map.entry(TEST_LOGS_REJECTED, new Entry(422, "테스트 로그를 보낼 수 없다")),
            Map.entry(DEVICE_NAME_CONFLICT, new Entry(409, "같은 이름의 장비가 있다")),
            Map.entry(DEVICE_KEY_CONFLICT, new Entry(409, "다른 장비가 가진 식별 키다")),
            Map.entry(DEVICE_TOO_MANY_KEYS, new Entry(422, "식별 키가 장비당 상한을 넘는다")),
            Map.entry(DEVICE_IDENT_INCOMPLETE, new Entry(422, "식별 방법에 필요한 키·허용 출발지가 없다")),
            Map.entry(DEVICE_UNKNOWN_REFERENCE, new Entry(422, "모르는 참조가 있다")),
            Map.entry(DEVICE_LIMIT_EXCEEDED, new Entry(422, "장비 수 또는 토큰 수 상한이다")),
            Map.entry(DEVICE_DELETED, new Entry(409, "삭제된 장비다")),
            Map.entry(DEVICE_TYPE_NAME_CONFLICT, new Entry(409, "같은 이름의 장비 유형이 있다")),
            Map.entry(DEVICE_TYPE_BUILTIN, new Entry(409, "내장 장비 유형이다")),
            Map.entry(DEVICE_TYPE_RETIRED, new Entry(409, "폐기된 장비 유형이다")),
            Map.entry(DEVICE_TYPE_IN_USE, new Entry(409, "장비가 쓰는 장비 유형이다")),
            Map.entry(DEVICE_TYPE_REJECTED, new Entry(422, "장비 유형을 저장할 수 없다")),
            Map.entry(REPROCESS_NOT_READY, new Entry(409, "재처리할 수 없다")),
            Map.entry(REPROCESS_BUSY, new Entry(409, "재처리가 도는 중이다")),
            Map.entry(REPROCESS_DONE, new Entry(409, "이미 재처리했다")),
            Map.entry(CONFLICT, new Entry(409, "현재 상태와 충돌한다")),
            Map.entry(MAPPING_INVALID, new Entry(422, "매핑에 오류가 있어 적용할 수 없다")),
            Map.entry(SELECTION_CONFLICT, new Entry(409, "로그 유형 목록이 겹친다")));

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
        return problem(type, detail, requestId, List.of());
    }

    /** 위치가 있는 세부 오류({@code errors[]})를 단 오류 응답. */
    static ApiResponse problem(String type, String detail, String requestId, List<ProblemItem> items) {
        Entry entry = REGISTRY.getOrDefault(type, REGISTRY.get(INTERNAL_ERROR));
        Problem problem = new Problem(type, entry.title(), entry.status(), detail, requestId, items);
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
