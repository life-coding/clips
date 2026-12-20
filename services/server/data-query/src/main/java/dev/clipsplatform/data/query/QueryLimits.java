package dev.clipsplatform.data.query;

import java.time.Duration;

/**
 * 실행 계층의 상한. 질의가 아니라 <b>설정</b>이다
 * (spec/interfaces/query-engine.md §1: "행 수·메모리·시간 상한 결정 → data-query").
 *
 * <p><b>상한을 끄는 값은 없다.</b> 모든 값이 0보다 커야 하고, 생성 시 검사한다. 질의 쪽에서
 * 상한을 올리거나 없앨 수 있는 경로를 두지 않는다(docs/coding-rules.md §3.1 자원 고갈).
 *
 * @param maxRows 돌려줄 수 있는 최대 행 수
 * @param maxScannedRows 훑을 수 있는 최대 행 수
 * @param maxBytes 질의 하나가 쓸 수 있는 메모리 상한(바이트)
 * @param timeout 실행 시간 상한
 * @param maxFilterDepth 필터 트리 깊이 상한 (미결정 I6)
 * @param maxFilterNodes 필터 트리 노드 수 상한 (미결정 I6)
 * @param maxDslLength DSL 입력 길이 상한
 */
public record QueryLimits(
        long maxRows,
        long maxScannedRows,
        long maxBytes,
        Duration timeout,
        int maxFilterDepth,
        int maxFilterNodes,
        int maxDslLength) {

    /**
     * 기본 행 수 상한. 근거: Q6(대량 내보내기)이 "1일 조건 결과 10만 건"이다
     * (docs/architecture.md §13.1). 이보다 낮게 잡으면 Q6이 항상 잘린다.
     */
    public static final long DEFAULT_MAX_ROWS = 100_000L;

    /**
     * 기본 스캔 행 수 상한. 근거: 넘으면 조건이 사실상 전체 스캔이라는 뜻이므로 거절하고 조건을 좁히게 한다.
     * PoC 측정 데이터가 1일·30일·90일 규모(§13.2)이므로 하루치 전량을 훑는 것은 허용하고
     * 90일 전량 스캔은 막는 자리에 둔다.
     */
    public static final long DEFAULT_MAX_SCANNED_ROWS = 50_000_000L;

    /** 기본 메모리 상한. 질의 하나가 S 프로파일 VM(4c/16G, §13.3)의 힙을 다 쓰지 못하게 한다. */
    public static final long DEFAULT_MAX_BYTES = 256L * 1024 * 1024;

    /**
     * 기본 실행 시간 상한. {@code POST /api/v1/query/compare}의 {@code timeout_ms} 기본값과 같게 둔다
     * (spec/openapi/data-query.yaml).
     */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(60);

    /**
     * 기본 필터 트리 깊이 상한 (미결정 I6).
     *
     * <p>근거: v0 DSL로 사람이 쓸 수 있는 조건은 괄호를 몇 겹 쓰더라도 깊이가 한 자릿수다
     * (가장 복잡한 예제 q05가 깊이 3이다). 32는 그보다 한참 넉넉하면서, 재귀 하강 파서와 재귀적인
     * 필터 평가가 기본 스택에서 안전한 값이다. 사람이 쓴 질의가 이 값에 걸리는 일은 없고, 걸리는 입력은
     * 기계가 만든 것이다.
     */
    public static final int DEFAULT_MAX_FILTER_DEPTH = 32;

    /**
     * 기본 필터 트리 노드 수 상한 (미결정 I6).
     *
     * <p>근거: IR 스키마가 {@code and}·{@code or}의 자식을 256개까지, {@code in.values}를 4096개까지
     * 허용한다. {@code in}을 쓰면 값 4096개가 노드 하나다. 반면 노드 1024개는 "조건 1024개를 OR로
     * 늘어놓은" 질의이고, 그런 질의는 {@code in}으로 써야 한다. 그래서 상한을 노드 수로 두고 값 개수는
     * 스키마에 맡긴다.
     */
    public static final int DEFAULT_MAX_FILTER_NODES = 1024;

    /**
     * 기본 DSL 길이 상한. 출처: spec/openapi/data-query.yaml의 {@code SearchRequestDsl.dsl}
     * {@code maxLength: 8192}. 명세보다 크게 잡으면 명세를 통과한 요청이 파서에서 터진다.
     */
    public static final int DEFAULT_MAX_DSL_LENGTH = 8192;

    public QueryLimits {
        requirePositive(maxRows, "maxRows");
        requirePositive(maxScannedRows, "maxScannedRows");
        requirePositive(maxBytes, "maxBytes");
        requirePositive(maxFilterDepth, "maxFilterDepth");
        requirePositive(maxFilterNodes, "maxFilterNodes");
        requirePositive(maxDslLength, "maxDslLength");
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new IllegalArgumentException("timeout은 0보다 커야 한다: " + timeout);
        }
    }

    /** 단계 1 PoC의 기본 상한. */
    public static QueryLimits defaults() {
        return new QueryLimits(DEFAULT_MAX_ROWS, DEFAULT_MAX_SCANNED_ROWS, DEFAULT_MAX_BYTES,
                DEFAULT_TIMEOUT, DEFAULT_MAX_FILTER_DEPTH, DEFAULT_MAX_FILTER_NODES,
                DEFAULT_MAX_DSL_LENGTH);
    }

    /** 행 수 상한만 바꾼 값. 테스트와 내보내기 경로에서 쓴다. */
    public QueryLimits withMaxRows(long rows) {
        return new QueryLimits(rows, maxScannedRows, maxBytes, timeout, maxFilterDepth, maxFilterNodes,
                maxDslLength);
    }

    /** 스캔 행 수 상한만 바꾼 값. */
    public QueryLimits withMaxScannedRows(long rows) {
        return new QueryLimits(maxRows, rows, maxBytes, timeout, maxFilterDepth, maxFilterNodes,
                maxDslLength);
    }

    /**
     * 질의에 적용할 행 수 상한. 질의가 요청한 값과 설정값 중 작은 쪽이다.
     *
     * <p>질의가 설정값보다 큰 값을 요청해도 올라가지 않는다 (spec/ir/README.md §3.11).
     */
    public long effectiveRowLimit(int requestedLimit) {
        return Math.min(maxRows, requestedLimit);
    }

    private static void requirePositive(long value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + "은(는) 0보다 커야 한다. 상한을 끌 수 없다: " + value);
        }
    }
}
