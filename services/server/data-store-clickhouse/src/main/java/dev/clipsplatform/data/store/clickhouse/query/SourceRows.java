package dev.clipsplatform.data.store.clickhouse.query;

// 레코드가 아닌 IR 원천(attacks §3.3, entities §3.4)의 행 집합. 엔진의 집계·검색·건수 경로가 원천마다 다른 것은 이 인터페이스 뒤로만 둔다.

import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.store.clickhouse.query.FieldLocator.Location;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 원천 행 집합의 SQL과 필드 자리.
 *
 * <p>{@link #rows}는 테넌트·site·기간을 건 행을 IR 타입의 칸으로 내는 부분 질의다. 필터는 그 위에서 {@link #compiler}로 건다 —
 * 기간과 필터의 순서가 기준 구현과 같다. 구현은 불변이고 스레드 안전해야 한다.
 */
interface SourceRows {

    /** 행의 tiebreaker 칸 별칭(검색 정렬·커서). 값은 {@link #keyExpression}. */
    String KEY = "__k";

    /** 이 행 집합이 답하는 원천. */
    Source source();

    /** 이 원천의 IR 필드 이름(sources.json 순서). */
    List<String> fields();

    /** IR 필드 → 칸. 모르는 이름이면 빈 값(검증기가 이미 4.12로 거절했다). */
    Optional<Location> locate(String field);

    /** 필터 컴파일러. 이름은 이 원천의 칸으로만 푼다. */
    FilterCompiler compiler(SqlParams params);

    /** 테넌트·site·기간을 건 행. 칸 이름은 {@link #locate}의 {@code column}이고, {@link #keyExpression}이 읽는 칸이 함께 있다. */
    String rows(TimeRange range, ExecutionContext ctx, SqlParams params);

    /**
     * 행 키를 한 글자열로 — 검색 tiebreaker·커서. 코드 포인트 순서가 기준 구현의 행 순서와 같아야 한다(커서가 같은 결과를 내게).
     */
    String keyExpression();

    /** 결과 행의 시각({@code ResultRow.timeMicros})과 집계 원천의 {@code __t}로 쓰는 timestamp 칸. */
    String rowTimeField();

    /** 검색 행의 fields에 투영과 무관하게 늘 넣는 칸(data-query.yaml {@code LogRow}). */
    Set<String> alwaysFields();

    /** 검색 커서 형식 머리. 원천마다 달라 다른 원천의 커서를 받지 않는다. */
    String cursorFormat();
}
