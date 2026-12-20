package dev.clipsplatform.data.query.export;

// 테넌트별 "저장소가 지금 들고 있는 가장 오래된 이벤트 시각"을 엔진에서 읽어 짧게 기억한다 (SS-D15, H29).

import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.SortKey;
import dev.clipsplatform.data.query.ir.SortOrder;
import dev.clipsplatform.data.query.ir.TimeField;
import dev.clipsplatform.data.query.ir.TimeRange;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/**
 * 보관 시작 시각을 엔진에 묻는다.
 *
 * <h2>어떻게 묻나 — 왜 {@code min} 집계가 아니라 "오래된 순 1건"인가</h2>
 *
 * 이벤트 시각 오름차순 검색을 1건만 받는다. 엔진 중립 IR 경로(검색·정렬·건수 상한)만 쓴다. {@code min(event_time)}
 * 집계도 엔진 중립이지만 ClickHouse에서는 테넌트의 모든 행의 시각 열을 읽는다. 오름차순 1건은 정렬 키
 * ({@code tenant_id, toStartOfHour(event_time), …})를 따라 앞쪽 몇 그래뉼만 읽고 멈출 수 있다.
 *
 * <h2>짧게 기억한다 — {@link #DEFAULT_TTL} 10분</h2>
 *
 * 보관 기간은 하루 단위 파티션이 지워지면서 움직인다. 그래서 가장 오래된 시각은 하루에 한 번 남짓 바뀐다.
 * 10분 묵은 값이 틀릴 수 있는 폭은 "그사이 지워진 파티션 하나"이고, 그 경우 범위를 덜 잘라 앞부분이 빈 채로
 * 나갈 뿐 데이터를 잃지 않는다. 반대로 작업·요청마다 묻으면 내보내기 하나에 질의가 둘 더 붙는다.
 *
 * <h2>모르면 자르지 않는다</h2>
 *
 * 조회가 실패하거나(엔진 오류, 스캔 상한, 시간 초과) 데이터가 하나도 없으면 {@link Long#MIN_VALUE}를 돌려준다.
 * 모르는 것을 "보관 기간 밖"으로 보면 멀쩡한 요청이 빈 결과가 된다. <b>실패는 기억하지 않는다</b> — 엔진이 잠깐
 * 흔들린 것을 10분 동안 "모름"으로 끌고 가지 않는다. 데이터 없음은 기억한다(정상 답이다).
 *
 * <p>스레드 안전하다. 같은 테넌트를 동시에 처음 물으면 질의가 둘 나갈 수 있다 — 내보내기는 드물어서 막지 않는다.
 */
public final class OldestEventProbe implements ExportJobHandler.RetentionWindow {

    /** 모른다. 자르지 않는다. */
    public static final long UNKNOWN = Long.MIN_VALUE;

    /** 기억하는 시간. 근거는 클래스 주석. */
    public static final Duration DEFAULT_TTL = Duration.ofMinutes(10);

    /**
     * 조회 시간 상한 5초. 요청 경로(사전 검사)에서도 불리므로 길면 사용자가 기다린다. 넘기면 "모름"이다.
     */
    public static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(5);

    /**
     * 기기 시계가 조금 앞서 미래 시각으로 찍힌 이벤트도 있다. 조회 범위의 끝은 "지금"보다 넉넉히 뒤로 잡는다 —
     * 끝을 지금으로 자르면 미래 시각뿐인 테넌트를 "데이터 없음"으로 본다(그래도 자르지 않으니 해는 없다).
     */
    private static final Duration FUTURE_SLACK = Duration.ofDays(1);

    private static final System.Logger LOG = System.getLogger(OldestEventProbe.class.getName());

    private final QueryExecutor queries;
    private final Duration ttl;
    private final Duration timeout;
    private final Clock clock;
    private final ConcurrentMap<Integer, Cached> cache = new ConcurrentHashMap<>();

    /**
     * @param queries 질의 경로. 기본 엔진에 묻는다
     * @param ttl 답을 기억하는 시간(양수)
     * @param timeout 한 번 묻는 시간 상한(양수)
     * @param clock 캐시 만료와 "지금"을 정한다. 테스트가 시간을 움직이려고 받는다
     */
    public OldestEventProbe(QueryExecutor queries, Duration ttl, Duration timeout, Clock clock) {
        this.queries = Objects.requireNonNull(queries, "queries");
        this.ttl = positive(ttl, "ttl");
        this.timeout = positive(timeout, "timeout");
        this.clock = Objects.requireNonNull(clock, "clock");
    }

    /** 기본값(10분 기억, 5초 상한, 시스템 시계). */
    public OldestEventProbe(QueryExecutor queries) {
        this(queries, DEFAULT_TTL, DEFAULT_TIMEOUT, Clock.systemUTC());
    }

    /**
     * 이 테넌트에서 저장소가 들고 있는 가장 오래된 이벤트 시각(마이크로초).
     *
     * @param tenantId 테넌트(0 이상)
     * @return 시각, 또는 모르거나 데이터가 없으면 {@link #UNKNOWN}
     */
    @Override
    public long oldestAvailableMicros(int tenantId) {
        Instant now = clock.instant();
        Cached hit = cache.get(tenantId);
        if (hit != null && now.isBefore(hit.expiresAt())) {
            return hit.oldestMicros();
        }
        Optional<Long> found = query(tenantId, now);
        if (found.isEmpty()) {
            return UNKNOWN;
        }
        cache.put(tenantId, new Cached(found.get(), now.plus(ttl)));
        return found.get();
    }

    /** 묻는다. 실패는 빈 값, 데이터 없음은 {@link #UNKNOWN}을 담은 값이다(데이터 없음만 기억하려고 가른다). */
    private Optional<Long> query(int tenantId, Instant now) {
        SearchQuery oldestFirst = new SearchQuery(
                Optional.of("logs.export.retention oldest"),
                new TimeRange(TimeField.EVENT_TIME, Instant.EPOCH, now.plus(FUTURE_SLACK)),
                Optional.empty(),
                List.of(new SortKey(TimeField.EVENT_TIME.wireName(), SortOrder.ASC)),
                Optional.empty(),
                Optional.of(1),
                List.of());
        // 사이트를 비운다 — 보관 기간은 테넌트의 저장소 성질이지 요청자가 볼 수 있는 사이트의 성질이 아니다.
        QueryCaller caller = new QueryCaller(tenantId, Set.of(), "logs.export.retention");
        long[] oldest = {UNKNOWN};
        try {
            queries.search(oldestFirst, caller, ExecutionOptions.defaults().withTimeoutAtMost(timeout), row -> {
                oldest[0] = row.timeMicros();
                return false;
            });
            return Optional.of(oldest[0]);
        } catch (QueryException | RuntimeException e) {
            LOG.log(System.Logger.Level.DEBUG,
                    () -> "보관 시작 시각을 읽지 못했다(자르지 않음): " + e.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    private static Duration positive(Duration value, String name) {
        Objects.requireNonNull(value, name);
        if (value.isZero() || value.isNegative()) {
            throw new IllegalArgumentException(name + "은(는) 양수다: " + value);
        }
        return value;
    }

    private record Cached(long oldestMicros, Instant expiresAt) {
    }
}
