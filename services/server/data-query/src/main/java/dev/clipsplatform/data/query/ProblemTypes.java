package dev.clipsplatform.data.query;

/**
 * 문제 유형 URN. spec/openapi/common.yaml §1의 등록부를 한 곳에 옮긴 것이다.
 *
 * <p>문자열을 코드 여기저기에 적지 않기 위해 상수로 둔다. HTTP 상태코드 대응은 API 계층이 가진다
 * (이 모듈은 HTTP를 모른다).
 */
public final class ProblemTypes {

    /** 요청 모양이 명세와 다르다. */
    public static final String BAD_REQUEST = "urn:problem:common.bad-request";
    /** 리소스가 없다. */
    public static final String NOT_FOUND = "urn:problem:common.not-found";

    /** 권한이 없다 — 경로 분류는 통과했지만 처리기가 더 본 권한(공유 저장 검색의 {@code change}, J42)이 없다. */
    public static final String FORBIDDEN = "urn:problem:common.forbidden";
    /** 서버 오류. */
    public static final String INTERNAL_ERROR = "urn:problem:common.internal-error";
    /** 요청 본문이 그 API의 크기 상한을 넘었다 (common.yaml §7, S4). {@code detail}에 상한을 바이트로 적는다. */
    public static final String PAYLOAD_TOO_LARGE = "urn:problem:common.payload-too-large";

    /** 503. 하위 구성요소를 쓸 수 없다 (common.yaml §1). */
    public static final String SERVICE_UNAVAILABLE = "urn:problem:common.service-unavailable";
    /** DSL 파싱 실패. {@code errors[].column}에 열 번호를 담는다. */
    public static final String DSL_PARSE_ERROR = "urn:problem:data.query.dsl-parse-error";
    /** 시간 범위가 없다. */
    public static final String TIME_RANGE_REQUIRED = "urn:problem:data.query.time-range-required";
    /** {@code from >= to}. */
    public static final String INVALID_TIME_RANGE = "urn:problem:data.query.invalid-time-range";
    /** 모르는 필드 이름. */
    public static final String UNKNOWN_FIELD = "urn:problem:data.query.unknown-field";
    /** 연산·리터럴이 필드 타입과 맞지 않는다. */
    public static final String FIELD_TYPE_MISMATCH = "urn:problem:data.query.field-type-mismatch";
    /** {@code in}·{@code range}의 리터럴 타입이 섞였다. */
    public static final String LITERAL_TYPE_MISMATCH = "urn:problem:data.query.literal-type-mismatch";
    /** 정렬 키가 차원·지표 어느 쪽도 아니다. */
    public static final String UNKNOWN_SORT_KEY = "urn:problem:data.query.unknown-sort-key";
    /** 필터 깊이·노드 수 상한 초과. */
    public static final String QUERY_TOO_COMPLEX = "urn:problem:data.query.query-too-complex";
    /** {@code wildcard}·{@code regex} 무늬가 문법에 맞지 않는다(S15, spec/ir/README.md §4 4.18). */
    public static final String INVALID_PATTERN = "urn:problem:data.query.invalid-pattern";
    /** 커서가 손상되었거나 질의가 바뀌었다. */
    public static final String INVALID_CURSOR = "urn:problem:data.query.invalid-cursor";
    /** 실행 계층의 행 수·메모리 상한 초과. */
    public static final String LIMIT_EXCEEDED = "urn:problem:data.query.limit-exceeded";
    /** 엔진이 지원하지 않는 기능. */
    public static final String UNSUPPORTED_CAPABILITY = "urn:problem:data.query.unsupported-capability";
    /** 요청한 엔진이 등록되지 않았거나 응답하지 않는다. */
    public static final String ENGINE_UNAVAILABLE = "urn:problem:data.query.engine-unavailable";

    /** 저장된 검색 상한(사람마다 100, 테넌트 공유 500) 초과 (J42). */
    public static final String SAVED_SEARCH_LIMIT = "urn:problem:data.query.saved-search-limit";

    private ProblemTypes() {
    }
}
