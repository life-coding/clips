package dev.clipsplatform.app.visibility.ops;

// 장비별 "마지막으로 받은 날" (IC-R10·D8, device-registry.yaml DeviceReceiveStatus.last_received_date).
//
// ClickHouse 일 요약(rollup_device_types_1d)의 device_id로 답한다. 엔진 인터페이스에는 "장비별 마지막 날" 같은 메서드가
// 없고 IR에는 max 지표가 없다. 그래서 data-query의 DeviceTypePresence와 같은 길을 쓴다: UTC 하루 범위의 group_by(device_id)
// + count를 오늘부터 하루씩 거슬러 묻고, 처음 나온 날이 그 장비의 마지막 날이다. 하루 범위 group_by는 ClickHouse가 요약
// 표로 답하는 모양이라 싸다(작은 표, 하루 한 행씩). 찾을 장비를 모두 찾으면 멈춘다.
//
// 결과는 몇 분 캐시한다 — 날짜 단위 값이라 초 단위로 다시 물을 까닭이 없고, 화면이 몇 초마다 부른다.

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.TimeRange;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

/** 장비별 마지막 수신 날짜. 스레드 안전하다(캐시는 불변 값을 바꿔 끼운다). */
final class DeviceHistory {

    /** 거슬러 볼 날 수. 이보다 오래 끊긴 장비는 날짜를 모른다(null) — 화면은 "끊김"으로 그린다. */
    static final int LOOKBACK_DAYS = 31;

    /** 캐시 유지 시간. */
    static final Duration CACHE_FOR = Duration.ofMinutes(5);

    /** spec/ir/aggregation.schema.json GroupBy.limit.maximum. 장비 수 상한(10,000)보다 크다. */
    private static final int GROUP_LIMIT = 100_000;

    private static final String DEVICE_ID = "device_id";

    private final QueryExecutor executor;
    private final Clock clock;
    private final AtomicReference<Cached> cache = new AtomicReference<>();

    DeviceHistory(QueryExecutor executor, Clock clock) {
        this.executor = executor;
        this.clock = clock;
    }

    /**
     * 장비들의 마지막 수신 날짜(UTC).
     *
     * @return 장비 번호 → 날짜(최근 {@value #LOOKBACK_DAYS}일 안에 받은 것만). 저장소를 읽지 못했으면 빈 값
     */
    Optional<Map<Long, LocalDate>> lastDates(int tenantId, Set<Long> deviceIds) {
        Instant now = clock.instant();
        Cached cached = cache.get();
        if (cached != null && cached.tenantId() == tenantId && cached.deviceIds().containsAll(deviceIds)
                && Duration.between(cached.at(), now).compareTo(CACHE_FOR) < 0) {
            return Optional.of(cached.dates());
        }
        Map<Long, LocalDate> found = new HashMap<>();
        Instant today = now.truncatedTo(ChronoUnit.DAYS);
        try {
            for (int back = 0; back < LOOKBACK_DAYS && found.size() < deviceIds.size(); back++) {
                Instant start = today.minus(back, ChronoUnit.DAYS);
                LocalDate day = LocalDate.ofInstant(start, ZoneOffset.UTC);
                for (long id : devicesIn(tenantId, start, start.plus(1, ChronoUnit.DAYS))) {
                    if (deviceIds.contains(id)) {
                        found.putIfAbsent(id, day);
                    }
                }
            }
        } catch (QueryException | RuntimeException e) {
            // 저장소가 없거나 실패했다. spec: history_available: false, 날짜는 모두 null.
            return Optional.empty();
        }
        Map<Long, LocalDate> dates = Map.copyOf(found);
        cache.set(new Cached(tenantId, Set.copyOf(deviceIds), now, dates));
        return Optional.of(dates);
    }

    private List<Long> devicesIn(int tenantId, Instant from, Instant to) throws QueryException {
        AggregationQuery query = new AggregationQuery(Optional.empty(), TimeRange.of(from, to), Optional.empty(),
                new Aggregation.GroupBy(List.of(DEVICE_ID), List.of(Metric.count()), List.of(),
                        (int) Math.min(GROUP_LIMIT, executor.limits().maxRows())));
        AggregationOutcome outcome = executor.aggregate(query, new QueryCaller(tenantId, Set.of(), "device-history"),
                ExecutionOptions.defaults()).outcome();
        int column = -1;
        List<ResultColumn> columns = outcome.columns();
        for (int i = 0; i < columns.size(); i++) {
            if (DEVICE_ID.equals(columns.get(i).name())) {
                column = i;
            }
        }
        if (column < 0) {
            return List.of();
        }
        int index = column;
        return outcome.rows().stream().map(row -> row.get(index)).filter(Number.class::isInstance)
                .map(value -> ((Number) value).longValue()).filter(id -> id > 0).toList();
    }

    private record Cached(int tenantId, Set<Long> deviceIds, Instant at, Map<Long, LocalDate> dates) {
    }
}
