# `QueryEngine` v0 — 조회 인터페이스

> 상태: **v0** (작업 F4). 여기서는 **시그니처와 규약만** 정한다.
> 인터페이스 선언: H 흐름(`services/server/data-query`). 구현: F 흐름(`ClickHouseEngine`), G 흐름(`LuceneEngine`).
> 기준 문서: docs/architecture.md §5.2(Query Service 강제 사항), §5.3(저장소 교체 구조), §13.1(Q1~Q12) · spec/ir/ · spec/openapi/data-query.yaml

```
POST /api/v1/logs/search ─▶ app-visibility-search ─▶ data-query
                                                       │  DSL 파서 → IR
                                                       ▼
                                                  QueryEngine
                                                       ├─ ClickHouseEngine (F)
                                                       ├─ LuceneEngine (G, 원격 어댑터 — §9)
                                                       └─ InMemoryQueryEngine (H, 기준 구현·테스트용)
```

`QueryEngine`은 **IR을 실행하는 것만** 한다. DSL 파싱, 권한, 응답 직렬화는 위 계층의 일이다.
SQL·Lucene 문법은 **구현 안에만** 있다. 인터페이스에 새면 두 저장소를 같은 조건으로 비교할 수 없다.

---

## 1. 누가 무엇을 하는가

| 일 | 누가 |
|---|---|
| DSL 문자열 → IR | `data-query`의 파서 (H) |
| IR 스키마 검증 (`spec/ir/*.schema.json`) | `data-query` (H). 엔진은 유효한 IR만 받는다 |
| `tenant_id`·`site_id` 결정 | `app-visibility-search` (H). 인증 주체에서 끌어온다 |
| 행 수·메모리·시간 상한 결정 | `data-query` (H). 설정값 |
| 테넌트 필터를 **실제로 거는 것** | **엔진 구현**. `ExecutionContext`를 무시하면 안 된다 (§3) |
| 롤업·원본 테이블 선택 | **엔진 구현**. 선택 결과를 `from_rollup`으로 알린다 |
| 커서 만들기·해석하기 | **엔진 구현**. 커서는 엔진마다 다르다 |
| 응답 JSON 만들기 | `app-visibility-search` (H) |

---

## 2. Java 시그니처

패키지 루트 `dev.clipsplatform`는 **임시값**이다(AGENTS.md §2).

Go 쪽 시그니처를 두지 않는 이유: v0의 두 엔진이 모두 Java 프로세스 안에 있다
(`services/server/data-query`와 `services/store-lucene/`은 Java, ClickHouse는 Java 클라이언트로 붙는다).
Go 구현이 필요해지면 그때 `StoreWriter`처럼 함께 적는다.

```java
package dev.clipsplatform.data.query;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * IR을 실행한다.
 *
 * <p>구현은 **스레드 안전해야 한다.** 여러 요청이 동시에 들어온다.
 */
public interface QueryEngine {

    /**
     * 엔진 이름. {@code "clickhouse"}, {@code "lucene"}.
     *
     * <p>요청의 {@code engine} 값과 이 이름으로 구현을 고른다
     * (spec/openapi/data-query.yaml의 {@code EngineName}).
     * {@code StoreWriterInfo.name}과 같은 값을 쓴다.
     */
    String name();

    /** 지원 여부를 미리 알려준다. 미지원 질의를 실행 전에 거절하는 근거다 (§5). */
    Capabilities capabilities();

    /** 지금 질의를 받을 수 있는가. 저장소가 죽어 있으면 false. */
    boolean available();

    /**
     * 검색을 실행한다.
     *
     * <p>결과를 힙에 모두 올리지 않는다. 행이 준비되는 대로 {@code sink}에 넘긴다 (§4).
     *
     * @param query spec/ir/query.schema.json을 통과한 IR
     * @param ctx   테넌트와 상한. 엔진이 반드시 적용한다 (§3)
     * @param sink  행을 받는 쪽. false를 돌려주면 엔진이 읽기를 멈춘다
     * @return 실행 정보와 다음 커서
     */
    SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink)
            throws QueryException;

    /**
     * 집계를 실행한다.
     *
     * <p>집계 결과는 상한 안에 들어오므로(차원 × limit) 표 하나로 돌려준다.
     * 상한을 넘으면 {@link QueryException}으로 거절한다.
     *
     * @param query spec/ir/aggregation.schema.json을 통과한 IR
     */
    AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx)
            throws QueryException;

    /**
     * 조건에 맞는 건수만 센다.
     *
     * <p>{@code aggregate}에 {@code kind: count}를 주는 것과 같은 결과지만, 엔진이
     * 더 빠른 경로를 쓸 수 있도록 따로 둔다.
     */
    CountOutcome count(CountQuery query, ExecutionContext ctx) throws QueryException;
}

/**
 * 질의에 담을 수 없고 실행 계층이 주입하는 값.
 *
 * <p>**테넌트를 IR에 넣지 않는 이유가 이것이다.** 질의를 만드는 쪽이 테넌트를 고를 수 없게 하고,
 * 엔진이 이 객체에서만 읽게 한다 (ADR-0002, docs/architecture.md §5.2).
 */
public record ExecutionContext(
        /** 데이터 격리 단위. 온프레미스 기본값은 0 (ADR-0002). */
        int tenantId,
        /**
         * 이 요청이 볼 수 있는 사이트. 비어 있으면 테넌트 전체다.
         * 권한 모델(ADR-0003)이 채운다. v0에서는 비어 있어도 된다.
         */
        Set<Integer> siteIds,
        /** 돌려줄 수 있는 최대 행 수. 질의의 limit보다 작으면 이 값이 이긴다. */
        long maxRows,
        /** 훑을 수 있는 최대 행 수. 넘으면 거절한다. 0이면 제한 없음. */
        long maxScannedRows,
        /** 쓸 수 있는 메모리 상한(바이트). 0이면 엔진 기본값. */
        long maxBytes,
        /** 실행 시간 상한. 넘으면 거절한다. */
        Duration timeout,
        /** 요청 추적 ID (ADR-0008). 엔진은 저장소에 전달해 느린 질의를 잇는다. */
        String requestId) {
}

/** 행 하나씩 받는 쪽. */
public interface RowSink {
    /**
     * 행 하나를 받는다.
     *
     * @return 계속 받겠으면 true. false면 엔진이 읽기를 멈추고
     *         {@code SearchOutcome.truncated = true}로 돌려준다
     */
    boolean accept(ResultRow row);
}

/**
 * 결과 행 하나.
 *
 * <p>**호출이 돌아간 뒤 이 객체를 들고 있지 않는다.** 엔진이 재사용할 수 있다.
 * 보관해야 하면 복사한다.
 */
public interface ResultRow {
    /** 질의의 {@code time_range.field}에 해당하는 시각. 항상 있다. */
    long timeMicros();

    /** 이 행이 가진 필드를 훑는다. 값이 없는 필드는 들어 있지 않다. */
    ResultFieldCursor fields();

    /** 원본 바이트. 저장소가 원본을 보관하지 않으면 {@code Optional.empty()}. */
    Optional<byte[]> raw();
}

public interface ResultFieldCursor {
    boolean next();
    String name();
    FieldValueType type();
    CharSequence stringValue();
    long longValue();
    double doubleValue();
    boolean boolValue();
    byte[] ipValue();
    long timestampMicrosValue();
    List<? extends CharSequence> stringListValue();
    long[] longListValue();
}

public enum FieldValueType {
    STRING, INT32, INT64, DOUBLE, BOOL, IP, COUNTRY, TIMESTAMP, STRING_LIST, INT64_LIST
}

/** 검색 실행 결과. 행은 sink로 이미 넘어갔다. */
public record SearchOutcome(
        long tookMillis,
        /** 훑은 행 수. 엔진이 알 수 없으면 {@code OptionalLong.empty()}. 0과 다르다 */
        java.util.OptionalLong scannedRows,
        long returnedRows,
        /** 상한에 걸려 잘렸으면 true. */
        boolean truncated,
        /** 다음 페이지 커서. 더 없으면 {@code Optional.empty()}. */
        Optional<String> nextCursor,
        /** 거절은 아니지만 알려야 하는 사항 (예: 근사 집계를 썼다). */
        List<String> warnings) {
}

/**
 * 집계 실행 결과.
 *
 * <p>표 형태와 컬럼 이름 규칙은 spec/ir/README.md §5가 정한다.
 * 비어 있는 시계열 버킷은 넣지 않는다.
 */
public record AggregationOutcome(
        long tookMillis,
        java.util.OptionalLong scannedRows,
        List<ResultColumn> columns,
        /** 행마다 {@code columns}와 같은 길이. 값은 스칼라 또는 null. */
        List<List<Object>> rows,
        /** 롤업에서 답했으면 {@code Optional.of(true)}. 롤업 개념이 없는 엔진은 empty. */
        Optional<Boolean> fromRollup,
        /** 쓴 롤업 단위 ({@code "1m"}, {@code "1h"}, {@code "1d"}). 안 썼으면 empty. */
        Optional<String> rollupInterval,
        boolean truncated,
        List<String> warnings) {
}

public record ResultColumn(String name, ColumnRole role, FieldValueType type, boolean approximate) {}

public enum ColumnRole { BUCKET, DIMENSION, METRIC }

public record CountOutcome(
        long tookMillis,
        java.util.OptionalLong scannedRows,
        long count,
        boolean approximate) {
}

/** 엔진이 질의를 거절하거나 실행에 실패했다. */
public class QueryException extends Exception {

    /** RFC 9457의 {@code type}으로 바로 쓸 수 있는 값 (spec/openapi/common.yaml §1). */
    public String problemType() { return problemType; }

    private final String problemType;

    public QueryException(String problemType, String message) {
        super(message);
        this.problemType = problemType;
    }

    public QueryException(String problemType, String message, Throwable cause) {
        super(message, cause);
        this.problemType = problemType;
    }
}
```

`SearchQuery`, `AggregationQuery`, `CountQuery`는 `spec/ir`의 IR을 그대로 옮긴 모델이다.
**모델 클래스는 H1이 만든다.** F4는 IR(JSON)과 이 인터페이스의 경계만 정한다.
`CountQuery`는 `SearchQuery`에서 `sort`·`page`·`limit`·`fields`를 뺀 것이다.

---

## 3. 강제 사항 (엔진이 반드시 지킨다)

docs/architecture.md §5.2의 강제 사항을 인터페이스 수준으로 옮긴 것이다.
**이 중 하나라도 빠지면 엔진 구현이 잘못된 것이다.** 테스트로 증명한다(H1 완료 기준).

| # | 규칙 |
|---|---|
| 3.1 | **테넌트 필터를 반드시 건다.** `ctx.tenantId()`를 모든 질의에 적용한다. IR에는 테넌트가 없으므로 이 값이 유일한 출처다 |
| 3.2 | `ctx.siteIds()`가 비어 있지 않으면 그 사이트로도 좁힌다 |
| 3.3 | **시간 범위 없는 질의를 실행하지 않는다.** IR 스키마가 이미 막지만, 엔진도 확인하고 `urn:problem:data.query.time-range-required`로 거절한다 |
| 3.4 | `ctx.maxRows()`를 넘겨 돌려주지 않는다. 걸리면 `truncated: true`로 알린다. 조용히 자르지 않는다 |
| 3.5 | `ctx.maxScannedRows()`가 0이 아니고 그보다 많이 훑게 되면 `urn:problem:data.query.limit-exceeded`로 **거절한다.** 부분 결과를 성공으로 돌려주지 않는다 |
| 3.6 | `ctx.timeout()`을 넘기면 저장소 쪽 실행을 **취소하고** 거절한다. 커넥션을 붙잡아 두지 않는다 |
| 3.7 | 결과를 힙에 모두 올리지 않는다 (§4) |
| 3.8 | 지원하지 않는 기능은 **명확한 오류로 거절한다.** 비슷한 것으로 바꿔 실행하지 않는다 (§5) |
| 3.9 | 측정값(`tookMillis`, `scannedRows`, `returnedRows`)을 채운다. 모르는 값은 **`empty`로 두고 0으로 채우지 않는다** |
| 3.10 | 개인정보 마스킹이 필요한 필드는 **엔진이 아니라 위 계층**이 처리한다. 엔진은 저장된 값을 그대로 돌려준다 |
| 3.11 | 문자열 비교와 집계 차원은 **필드 collation**을 따른다(spec/ir/README.md §3 3.13~3.19, §3.1 — S4). 순서 비교·`range`도 비교 키로, 집계는 비교 키가 같은 값을 한 행으로 묶고 대표값은 정규화 값의 코드 포인트 최소다. 원래 값으로 따로 세면 기준 구현과 결과가 다르다 |

---

## 4. 결과 스트리밍 규약

대량 내보내기(Q6: 1일 결과 10만 건)와 동시 부하(Q11)에서 힙이 터지지 않게 하는 규약이다.

| 규칙 | 내용 |
|---|---|
| 4.1 | `search`는 행을 모아서 돌려주지 않는다. 준비되는 대로 `RowSink.accept`에 넘긴다 |
| 4.2 | `accept`가 `false`를 돌려주면 엔진은 **즉시 읽기를 멈추고** 자원을 닫고 `truncated: true`로 돌아간다 |
| 4.3 | `ResultRow`와 그 커서는 **호출 중에만 유효하다.** 엔진이 재사용한다. 보관하려면 복사한다 |
| 4.4 | `search`가 돌아오면 엔진 쪽 자원(커서, 커넥션, 임시 파일)은 모두 닫혀 있다 |
| 4.5 | `accept`에서 예외가 나면 엔진은 자원을 닫고 그 예외를 그대로 올린다 |
| 4.6 | 커서 페이징은 **정렬 키 기준 이어 읽기**다. offset 건너뛰기를 쓰지 않는다. 마지막 정렬 키가 유일하지 않으면 엔진이 내부 tiebreaker를 뒤에 붙인다 |
| 4.7 | 커서를 만든 질의와 `time_range`·`filter`·`sort`가 다르면 `urn:problem:data.query.invalid-cursor`로 거절한다. 커서에 그 지문을 넣어 둔다 |
| 4.8 | `aggregate`는 표 하나를 돌려준다. 차원 × `limit`이 `ctx.maxRows()`를 넘으면 실행 전에 거절한다 |

---

## 5. 미지원 기능 신고 (capability)

같은 IR을 두 저장소에 보내므로, **엔진마다 못 하는 것이 생긴다.** 그때 비슷한 것으로
바꿔 실행하면 비교가 무의미해진다. 그래서 두 단계로 막는다.

1. `capabilities()`로 **미리** 알린다. 위 계층이 실행 전에 거절할 수 있다.
2. 그래도 실행 중에 걸리면 `urn:problem:data.query.unsupported-capability`로 거절한다.

```java
/**
 * 엔진이 할 수 있는 것.
 *
 * <p>값 집합은 spec/ir의 열거를 그대로 쓴다. 새 IR 연산이 생기면 엔진은 그것을
 * 집합에 넣지 않는 것으로 "못 한다"를 표현한다.
 */
public record Capabilities(
        /** 지원하는 필터 op 이름 ({@code "eq"}, {@code "contains"} ...). */
        Set<String> filterOps,
        /** 지원하는 집계 kind ({@code "top_n"}, {@code "time_series"} ...). */
        Set<String> aggregationKinds,
        /**
         * 지원하는 지표 op ({@code "count"}, {@code "sum"}, {@code "distinct_count"}, S7부터 {@code "min"}, {@code "max"}, {@code "avg"}).
         * S7 지표를 아직 구현하지 않은 엔진은 넣지 않는다 — 위 계층이 실행 전에 거절한다.
         */
        Set<String> metricOps,
        /** 지원하는 시계열 간격 ({@code "1m"}, {@code "5m"}, {@code "1h"}, {@code "1d"} ...). */
        Set<String> intervals,
        /** 차원 개수 상한 (group_by.fields). */
        int maxGroupByFields,
        /** 정렬 키 개수 상한. */
        int maxSortKeys,
        /** {@code approximate: false}인 distinct_count를 할 수 있는가. */
        boolean exactDistinctCount,
        /** {@code case_sensitive: true}인 부분 일치를 할 수 있는가. */
        boolean caseSensitiveMatch,
        /** {@code scannedRows}를 실제 값으로 채울 수 있는가. */
        boolean reportsScannedRows,
        /** 롤업을 쓰는 엔진인가. false면 {@code fromRollup}은 항상 empty다. */
        boolean hasRollups,
        /** 원본 바이트({@code raw})를 보관하는가. */
        boolean storesRaw,
        /** 커서 페이징을 할 수 있는가. false면 첫 페이지만 된다. */
        boolean cursorPaging,
        /**
         * 필드별로 못 하는 쓰임 (S3 추가, §5.6~5.9). 키는 IR 필드 이름, 값은 {@link FieldUse}
         * 이름({@code "sort"}, {@code "dimension"}, {@code "metric"})의 집합.
         * 키가 없는 필드는 필드 단위 제약이 없다. 빈 맵 = 필드 단위 제약을 알리지 않는다.
         */
        Map<String, Set<String>> unsupportedFieldUses,
        /**
         * 읽을 수 있는 IR 원천 (S8 추가, spec/ir/common.schema.json {@code Source}). 언제나 {@code "records"}를 담는다.
         * 공격 단위 행(spec/ir/README.md §3.3)을 읽으면 {@code "attacks"}도. 없는 원천의 질의는 위 계층이 실행 전에 거절한다.
         */
        Set<String> sources) {

    /**
     * S8 이전의 구성요소만 받는 생성자. {@code sources}는 {@code {"records"}}다 — 옛 엔진은 레코드만 읽는다.
     */
    public Capabilities(Set<String> filterOps, Set<String> aggregationKinds, Set<String> metricOps,
            Set<String> intervals, int maxGroupByFields, int maxSortKeys, boolean exactDistinctCount,
            boolean caseSensitiveMatch, boolean reportsScannedRows, boolean hasRollups,
            boolean storesRaw, boolean cursorPaging, Map<String, Set<String>> unsupportedFieldUses) {
        this(filterOps, aggregationKinds, metricOps, intervals, maxGroupByFields, maxSortKeys,
                exactDistinctCount, caseSensitiveMatch, reportsScannedRows, hasRollups,
                storesRaw, cursorPaging, unsupportedFieldUses, Set.of("records"));
    }

    /**
     * S3 이전의 구성요소만 받는 생성자. {@code unsupportedFieldUses}는 빈 맵이다.
     * 기존 엔진 코드가 바뀌지 않게 남긴다(§7, §9.3과 같은 방식).
     */
    public Capabilities(Set<String> filterOps, Set<String> aggregationKinds, Set<String> metricOps,
            Set<String> intervals, int maxGroupByFields, int maxSortKeys, boolean exactDistinctCount,
            boolean caseSensitiveMatch, boolean reportsScannedRows, boolean hasRollups,
            boolean storesRaw, boolean cursorPaging) {
        this(filterOps, aggregationKinds, metricOps, intervals, maxGroupByFields, maxSortKeys,
                exactDistinctCount, caseSensitiveMatch, reportsScannedRows, hasRollups,
                storesRaw, cursorPaging, Map.of(), Set.of("records"));
    }

    /** 이 필드를 이 쓰임으로 쓸 수 있으면 true. 필드 단위 제약만 본다(다른 항목은 따로 본다). */
    public boolean supportsFieldUse(String field, FieldUse use) {
        Set<String> denied = unsupportedFieldUses.get(field);
        return denied == null || !denied.contains(use.irName());
    }
}

/** IR에서 필드가 쓰이는 자리 가운데 엔진이 필드별로 못 할 수 있는 것. 값 추가는 §7 허용. */
public enum FieldUse {
    /** 검색 {@code sort[].field}. */
    SORT("sort"),
    /** {@code top_n.field}, {@code time_series.group_by[]}, {@code group_by.fields[]}. */
    DIMENSION("dimension"),
    /** 지표의 {@code field}({@code sum}, {@code distinct_count}, {@code min}, {@code max}, {@code avg}), {@code distinct_count.field}. */
    METRIC("metric");

    private final String irName;
    FieldUse(String irName) { this.irName = irName; }
    public String irName() { return irName; }
}
```

| 규칙 | 내용 |
|---|---|
| 5.1 | `capabilities()`는 **호출마다 같은 값**을 돌려준다(설정이 바뀌면 다를 수 있지만 요청 처리 중에는 고정이다) |
| 5.2 | 엔진은 **부분 일치를 전체 스캔으로 바꿔 실행해도 된다.** 느린 것은 미지원이 아니다. 다만 `warnings`에 적는다 |
| 5.3 | 엔진은 **정확 집계를 근사 집계로 바꿔 실행하면 안 된다.** 그것은 미지원이다 |
| 5.4 | v0에는 capability를 조회하는 HTTP 엔드포인트가 없다. 미지원은 요청 시점의 오류로만 드러난다 (미결정 Q1) |
| 5.5 | PoC 비교 리포트(I)는 **엔진별 capability 차이를 함께 적는다.** 응답 시간만으로 비교하면 "못 해서 빨랐던" 경우를 놓친다. `unsupportedFieldUses`도 포함한다 |
| 5.6 | **필드별 제약 (S3).** 엔진은 특정 필드로만 못 하는 정렬·차원·지표를 `unsupportedFieldUses`에 적는다. 예: 모듈마다 타입이 다른 장비 칸(schema field-index의 다중 타입 칸)으로 정렬·집계. (목록 칸 `string[]`·`int64[]`을 차원·정렬·지표로 쓰는 것은 엔진 능력이 아니라 IR 규칙으로 모든 엔진이 거절한다 — spec/ir/README.md §4 4.15, S11-IA. 엔진이 맵에 적어도 해롭지 않다.) 위 계층(data-query)은 실행 **전에** IR의 정렬 키·차원·지표 필드를 이 맵과 대조해 걸리면 `urn:problem:data.query.unsupported-capability`(422)로 거절한다. `detail`에 필드 이름과 쓰임을 적는다 |
| 5.7 | 맵에 없는 필드라도 실행 중에 못 하게 되면 엔진은 여전히 `unsupported-capability`로 거절한다(위 두 번째 단계). 맵은 "미리 알릴 수 있는 것"이고 모든 경우의 보장이 아니다. 반대로 맵에 적은 쓰임을 엔진이 다른 방법으로 바꿔 실행하지 않는다(예: 다중 타입 칸을 문자열로 바꿔 정렬) — §5 첫 문단의 이유 |
| 5.8 | 키는 IR이 쓰는 필드 이름 그대로다(`dev.<이름>` 포함, schema A5). 별칭이나 내부 컬럼 이름을 쓰지 않는다. 필드 단위로 적는 것은 예외뿐이므로 크기가 작다(원격 상한 4096 필드) |
| 5.9 | 하위 호환: S3 이전 생성자는 빈 맵을 채운다. 빈 맵은 "필드별 제약을 알리지 않음"이며 S3 이전과 똑같이 실행 시점에만 거절된다. 이 항목만은 "없으면 못 한다"로 읽지 않는다(제약 목록이므로, remote-query.yaml `RemoteCapabilities`) |
| 5.10 | **원천 (S8).** `sources`에 없는 원천(`source: "attacks"` 등, spec/ir/README.md §3.3)의 질의는 위 계층(data-query)이 실행 **전에** `unsupported-capability`(422)로 거절한다. 원천마다 필드 이름 공간이 다르므로 §5.6 `unsupportedFieldUses`의 키는 **`records` 원천의 필드**만 가리킨다. 원천 `attacks`를 지원하는 엔진은 그 원천의 모든 필드·연산(README §3.3 표)을 지원해야 한다 — 일부만 하는 상태를 알릴 칸은 두지 않는다(못 하면 원천 전체를 빼고 알린다) |
| 5.11 | **집계 뒤 조건·백분위·공격 시계열 (S13).** `group_by`를 지원하는 엔진은 `having`(spec/ir/README.md §3.6)도 지원해야 한다 — 따로 알리는 칸이 없다(그룹 표를 만든 뒤 거르는 일이라 어느 엔진이든 된다). `percentile`은 `metricOps`에 `"percentile"`을 넣어 알리고, 정확 계산(`approximate: false`)을 못 하면 그 질의를 4.10으로 거절한다. 원천 `attacks`의 `time_series`(버킷 = 시작 시각)는 `sources`에 `attacks`를 알린 엔진이 해야 한다(§5.10 "그 원천의 모든 연산") — 구현 전까지 위 계층이 거절한다 |
| 5.12 | **끝 일치·와일드카드·정규식 (S15).** `ends_with`·`wildcard`·`regex`(spec/ir/README.md §3.7)는 `filterOps`에 그 이름을 넣어 알린다. 알리지 않은 연산을 쓴 질의는 위 계층이 실행 **전에** `unsupported-capability`(422)로 거절한다(4.10). 무늬 문법·상한(4.18 `invalid-pattern`·4.19 `query-too-complex`)은 엔진 능력이 아니라 IR 규칙이라 위 계층이 엔진보다 먼저 본다 — 엔진은 검사를 통과한 무늬만 받는다. 엔진은 **선형 시간 실행기**만 쓴다(RE2·RE2/J·자동자 — 역추적 `java.util.regex`·PCRE 금지). 자동자가 엔진 한도를 넘으면 그 질의를 `query-too-complex`로 거절한다. 색인 없이 훑어도 미지원이 아니다(5.2) — 앞이 `*`·`.*`인 무늬처럼 비싼 질의는 `warnings`에 적는다 |

### Q1~Q12 지원 여부

각 엔진이 Q1~Q12를 지원하는지의 표는 **모듈 README에 둔다**(H1 완료 기준).
여기서 미리 단정하지 않는다. F4는 "표를 어디에 두고 무엇을 적을지"만 정한다.

| 칸 | 적을 내용 |
|---|---|
| 질의 ID | Q1~Q12 |
| v0 DSL로 표현 가능한가 | H가 적는다 |
| 엔진별 지원 | F·G가 각자 적는다. 미지원이면 `capabilities()`의 어느 항목 때문인지 |

---

## 6. 기준 구현 (`InMemoryQueryEngine`)

H1이 만드는 테스트용 구현이다. 작은 레코드 목록에 IR을 그대로 적용한다.

| 역할 | 내용 |
|---|---|
| 6.1 | `spec/ir/README.md` §3의 **의미 규칙의 기준**이다. ClickHouse·Lucene 구현이 여기와 다른 결과를 내면 그 구현이 틀린 것이다 |
| 6.2 | `spec/ir/examples/`의 모든 예제를 실행할 수 있어야 한다 (H1 완료 기준) |
| 6.3 | 성능은 목표가 아니다. **정답을 내는 것**이 목표다 |
| 6.4 | `capabilities()`에서 v0의 모든 연산을 지원한다고 알린다(S7의 `min`·`max`·`avg` 포함 — H14가 기준 구현에 더한다. S8의 원천 `attacks` 포함 — `sources` = `{records, attacks}`, S8 후속 H). 지원하지 못하는 항목이 생기면 그것은 IR 설계 문제다. `unsupportedFieldUses`는 빈 맵이다(다중 타입 칸은 실제 값의 타입으로 비교한다) |

---

## 7. 버전과 변경 규칙

- 버전: **v0**.
- 변경 기록: **S7 (2026-12-09)** — IR에 지표 `min`·`max`·`avg`(spec/ir/README.md §3.2). 이 인터페이스의 모양은 그대로이고 `metricOps` 집합의 값과 `METRIC` 쓰임의 대상만 늘었다. 결과 컬럼 타입: `min`·`max`는 필드 타입, `avg`는 `DOUBLE`, 입력 값이 없으면 `null`(§3.2 3.22·3.23).
- 변경 기록: **S8 (2026-12-09)** — `Capabilities`에 구성요소 `sources`(§5.10)를 끝에 더했다. S8 이전 생성자 두 개는 `{"records"}`를 채운다. 원격 저장소는 remote-query.yaml `RemoteCapabilities.sources`(선택, 없으면 `["records"]`).
- 변경 기록: **S15 (2026-12-10)** — `filterOps`의 값에 `ends_with`·`wildcard`·`regex`가 더해졌다(§5.12). 인터페이스 모양은 그대로다. 기준 구현(§6.4 "v0의 모든 연산")은 H가 S15 후속으로 셋을 더하고, 그때까지 위 계층이 4.10으로 거절한다.
- 같은 메이저 버전에서 **허용**: 새 메서드 추가(기본 구현을 함께 제공), `Capabilities`에 항목 추가, `Outcome` 레코드에 필드 추가, `FieldValueType` 값 추가.
- 같은 메이저 버전에서 **금지**: 메서드 시그니처 변경, §3 강제 사항 삭제·완화, §4 스트리밍 규약 변경, `ExecutionContext`에 필수 항목 추가.
- 바꿔야 하면 구현을 멈추고 `spec/` 단독 PR로 먼저 제안한다(AGENTS.md §5.4).

## 8. 미결정

| # | 항목 | 결정 시점 |
|---|---|---|
| Q1 | capability를 조회하는 엔드포인트(`GET /api/v1/query/engines`)를 둘지 | H1·J1 착수 후. v0는 J가 `clickhouse`·`lucene` 두 이름을 안다고 가정한다 |
| Q2 | 개인정보 마스킹을 어느 계층에서 할지의 구체안 (엔진이 아니라는 것만 정했다) | 단계 2 권한·감사 흐름 |
| Q3 | 롤업·원본 선택을 엔진에 맡길지, 위 계층이 지시할 수 있게 할지 | F 흐름이 ClickHouse 롤업을 만든 뒤 |
| Q4 | 대량 내보내기(Q6)의 전송 형식 (청크 JSON, NDJSON, CSV 스트림) | H1·J1에서 내보내기 화면을 만들 때 |
| Q5 | Live Tail(실시간 흐름)을 이 인터페이스로 둘지 별도로 둘지 | 단계 2 realtime |
| Q6 | 느린 질의 로그와 질의 취소 API | 단계 2 |

---

## 9. 원격 구현 (저장소 프로세스가 조회 API를 여는 엔진)

> 작업 S2. 형식 원본: [spec/openapi/remote-query.yaml](../openapi/remote-query.yaml).

**결정(2026-12-02, 사람):** server는 Lucene 색인을 직접 열지 않는다. store-lucene 프로세스가 조회 API를 열고,
server의 `LuceneEngine`은 IR을 그 API로 보내는 **얇은 원격 어댑터**다. ClickHouse도 "server → 네트워크 →
저장소 프로세스"이므로 두 저장소가 같은 경로로 조회되어 비교가 공정하다.

```
data-query ─ QueryEngine ─┬─ ClickHouseEngine ─── ClickHouse 자체 프로토콜 (F9)
                          └─ 원격 어댑터 ─── HTTP /internal/query/* ───▶ 저장소 프로세스
                             (name = "lucene")                          (store-lucene, 자기 색인을 직접 읽는다)
```

이 프로토콜은 저장소 이름에 묶지 않는다("원격 QueryEngine 프로토콜"). 같은 꼴의 저장소 프로세스가 또 생기면
같은 어댑터를 이름만 바꿔 등록한다.

### 9.1 대응

| `QueryEngine` | 원격 |
|---|---|
| `search` | `POST /internal/query/search` → `200` + NDJSON 스트림(`types`·`row` 줄, 마지막에 `end` 또는 `error`). 어댑터는 헤더 `X-Query-Stream-Features: retype`을 보낸다(§9.7) |
| `aggregate` | `POST /internal/query/aggregate` → JSON 하나 |
| `count` | `POST /internal/query/count` → JSON 하나 |
| `name`·`capabilities`·`available` | `GET /internal/query/engine`. `unsupportedFieldUses` ↔ `capabilities.unsupported_field_uses`(선택, 없으면 빈 맵) |
| `ExecutionContext` | 요청 본문 `context`(`tenant_id`, `site_ids`, `max_rows`, `max_scanned_rows`, `max_bytes`, `timeout_ms`) + 헤더 `X-Request-Id`(`requestId`). **모두 필수** |
| `QueryException.problemType` | 오류 응답(`application/problem+json`)·`error` 줄의 `type`을 **그대로** |

### 9.2 누가 무엇을 하는가 (§1에 더해)

| 일 | 누가 |
|---|---|
| §3 강제 사항 전부(테넌트 필터, 상한, 시간 상한·취소, 측정값) | **원격 쪽(저장소 프로세스).** 받은 `context`를 그대로 적용한다. 어댑터가 대신 걸러 주지 않는다 |
| IR 검증 | 어댑터 앞(data-query)이 이미 했고, **원격 쪽도 다시 한다**(내부 입력도 믿지 않는다) |
| 커서 만들기·해석하기, §4.7 지문 검사 | 원격 쪽. 어댑터는 문자열을 그대로 왕복한다 |
| §4.2 중간 중단 | 어댑터는 응답 스트림을 닫는다. 원격 쪽은 끊김을 알아챈 즉시 읽기를 멈춘다(remote-query.yaml S.5) |
| §4.3 행 재사용 | 어댑터. 줄을 읽어 같은 `ResultRow` 객체에 채워 sink에 넘긴다 |
| `available()` | 어댑터. `GET /internal/query/engine`의 결과와 연결 상태로 정한다 |
| 왕복 시간 측정 | 어댑터 (`tookMillis`) |
| 원격 실행 시간 측정 | 원격 쪽 (`took_ms` → `storeTookMillis`) |

### 9.3 측정값: `storeTookMillis` 추가

비교 리포트(I1)가 **네트워크 포함/제외**를 고를 수 있도록 결과 레코드에 선택 값을 더한다(§7 "`Outcome` 레코드에 필드 추가"):

```java
/** 저장소 프로세스 안에서 잰 실행 시간. 네트워크 제외. 모르면 empty. 0과 다르다. */
java.util.OptionalLong storeTookMillis
```

- 대상: `SearchOutcome`, `AggregationOutcome`, `CountOutcome`. 레코드의 **마지막 구성요소**로 더하고,
  **기존 구성요소만 받는 생성자를 남겨** `storeTookMillis = empty`로 채운다. 기존 엔진(`InMemoryQueryEngine` 등) 코드는 바뀌지 않는다.
- `tookMillis`의 뜻은 바뀌지 않는다: "server(엔진 구현)에서 잰 실행 시간". 원격 어댑터에서는 **왕복 시간**이다.
- 원격 어댑터: `storeTookMillis` = 응답의 `took_ms`. 중간 중단(§4.2)으로 `end` 줄을 받지 못하면 empty.
- `ClickHouseEngine`: ClickHouse 쿼리 통계의 elapsed를 채울 수 있으면 채운다. 못 채우면 empty.
- 위 계층은 이 값을 응답 `meta.store_took_ms`(spec/openapi/data-query.yaml)로 내보낸다.

### 9.4 오류 매핑 (어댑터)

| 원격에서 받은 것 | 어댑터가 던지는 것 |
|---|---|
| `application/problem+json` 또는 `error` 줄 | 같은 `type`의 `QueryException`. `limit-exceeded` + `limit: "timeout"`이면 시간 초과로 구분한다(H1 `QueryTimeoutException`) |
| 연결 거부·연결 끊김·응답이 명세와 다름(`end` 없이 끝난 스트림 포함) | `urn:problem:data.query.engine-unavailable` |
| 어댑터 쪽 마감(`timeout` + 여유) 초과 | 연결을 끊고 시간 초과 |
| 줄 크기 상한(1 MiB) 초과, 선언되지 않은 필드, `retype`을 보내지 않았는데 받은 재선언 | 연결을 끊고 `urn:problem:common.internal-error` |

### 9.5 보안

원격 쪽은 테넌트를 **요청 본문으로 받아 믿는다.** 이 API에 server 말고 다른 누가 닿으면 **테넌트 위조**가 된다
(아무 `tenant_id`, 빈 `site_ids` = 테넌트 전체). 그래서:

- v0: 저장소 프로세스는 **루프백에만 바인딩**한다(기본값). 루프백이 아닌 주소면 시작 로그에 경고.
- 단계 2: 같은 호스트가 아니면 mTLS(server 인증서만) 또는 Unix socket (ADR-0008 `/internal/...`).
- 원격 쪽은 `context`가 빠진 요청을 기본값으로 채워 실행하지 않는다(`400`).

### 9.6 범위 밖

- ClickHouse는 이 프로토콜을 쓰지 않는다. 자체 프로토콜로 붙는다(F9).
- 엔진 목록 조회 API(외부, §8 Q1 / openapi O1)는 이 결정과 별개다. `GET /internal/query/engine`은
  **어댑터 한 개가 자기 저장소 하나**를 묻는 내부 API이고 §5.4의 "capability 조회 HTTP 엔드포인트"(화면용)가 아니다.

### 9.7 필드 타입 재선언 (S3)

> 형식 원본: remote-query.yaml info.description "타입 재선언"(R.1~R.7), 헤더 `QueryStreamFeatures`.

같은 이름이 모듈마다 타입이 다르면(다중 타입 칸) 한 검색 결과 안에서 행마다 값의 타입이 다를 수 있다.
0.0 스트림은 타입을 다시 선언할 수 없어서 원격 쪽이 앞 행과 다른 타입의 값을 빼고 `warnings`에 적었다(G1).
**재선언을 허용한다.** 타입이 바뀌는 행 앞에 `types` 줄을 다시 보내고, 어댑터는 행마다 그 시점의 선언을 따른다.

| 쪽 | 할 일 |
|---|---|
| 어댑터(새) | 검색 요청마다 `X-Query-Stream-Features: retype`을 보낸다. 값마다 "그 필드의 가장 최근 선언"으로 해석하고 `ResultFieldCursor.type()`도 그 타입을 돌려준다. 인터페이스(§2)는 바뀌지 않는다 — `type()`은 원래 행·필드마다 묻는 메서드다 |
| 원격 쪽(새) | 헤더에 `retype`이 있으면 재선언한다. 없으면(옛 어댑터) 0.0처럼 재선언하지 않고 다른 타입의 값을 빼고 `warnings`에 적는다. `protocol_version`은 `"0.1"` |
| 어댑터(옛, 0.0) | 헤더를 보내지 않으므로 재선언을 받지 않는다. 동작은 S3 이전과 같다(값이 빠지고 `warnings`). 만약 재선언을 받으면 스트림을 끊고 `internal-error` — 그래서 원격 쪽은 협상 없이 재선언하지 않는다 |
| 원격 쪽(옛, 0.0) | 헤더를 무시한다. 새 어댑터는 재선언 없는 스트림을 그대로 읽는다 |
| 위 계층(data-query) | 결과 행을 응답으로 옮길 때 필드 타입을 **행 단위로** 다룬다. 스트림 첫 선언을 결과 전체의 타입으로 가정하지 않는다 |

재선언은 **값의 해석**만 다룬다. 다중 타입 칸의 정렬·차원·지표는 §5.6의 `unsupportedFieldUses`로 미리 거절한다.
