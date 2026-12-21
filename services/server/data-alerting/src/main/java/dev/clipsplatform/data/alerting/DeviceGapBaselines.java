package dev.clipsplatform.data.alerting;

// 장비 로그 끊김의 평소 수신 간격 학습과 조회 (monitoring.md §4.2 MO-R2·MO-N4 v2, alerting.md §4.4.1 #1 — 작업 H33).
//
// 판정: 누락 = (지금 − 마지막 수신) > max(k × 평소 주기, 바닥값). k = 2(MO-R2 기본안). 바닥값은 룰의 고정 임계 `gap`(기본 5분)을 쓴다 —
// 학습이 알람을 학습 전보다 시끄럽게 만들지 않고, 드문드문 보내는 장비의 오탐만 줄인다(바닥값 수치가 명세에 없어 H33 PR "결정 필요"에 적었다).
// 학습 전(장비를 본 지 1주 미만, MO-R2 "학습 기간 최소 1주")에는 고정 임계로 알람을 낸다(MO-N4 v2, G4).
//
// 평소 주기는 롤업에서 읽는다(MO-N2·MO-D6): 지난 8일의 1시간 버킷 건수 → 그 시간의 평균 수신 간격(3600초 ÷ 건수) → 요일·시각대(168칸)별
// 가운데값. 1분 해상도 한계(MO-D12)보다 거칠지만 IR로 롤업에 닿는 가장 싼 모양이다. 흔들림(MAD)은 판정에 쓰지 않아 두지 않는다.

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ColumnRole;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.DayOfWeek;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalDouble;
import javax.sql.DataSource;

/** 학습(주기 룰 작업 스레드 하나)과 조회(상태 평가기 스레드)를 함께 맡는다. 조회 캐시는 volatile 교체라 스레드 안전하다. */
final class DeviceGapBaselines {

    private static final System.Logger LOG = System.getLogger(DeviceGapBaselines.class.getName());

    /** MO-R2 `k` 기본안 2(Datadog "없음 판정 구간을 평가 창의 2배 이상" — console-ux §4.1). */
    static final double K = 2.0;

    /** 학습 기간(MO-R2 "최소 1주" — 요일 주기 한 바퀴). */
    static final Duration LEARNING_PERIOD = Duration.ofDays(7);

    /** 읽는 구간: 학습 기간 + 하루(첫 버킷이 1주 전보다 앞인지 보려고). */
    static final Duration WINDOW = LEARNING_PERIOD.plusDays(1);

    /** 다시 배우는 간격. 평소 주기는 시간 단위 값이라 더 자주 볼 이유가 없다. */
    static final Duration RELEARN_EVERY = Duration.ofHours(1);

    /** 조회 캐시 수명. 학습이 한 시간마다라 1분이면 충분히 새롭다. */
    static final Duration CACHE_FOR = Duration.ofMinutes(1);

    /** 한 질의의 장비 수. 8일 × 24 버킷 × 300 = 57,600행 — 질의 행 상한(10만) 안. */
    static final int DEVICES_PER_QUERY = 300;

    /** 장비 목록 질의 상한(IR GroupBy.limit 최대, 장비 수 상한 1만과 같다). */
    static final int MAX_DEVICES = 10_000;

    static final int HOURS_PER_WEEK = 168;
    private static final double SECONDS_PER_HOUR = 3600.0;
    private static final double MAX_LEARNED_SECONDS = 86_400.0;
    private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(30);

    /** 장비 하나의 학습 값. */
    record Baseline(Instant firstSeen, double[] typicalSeconds) {

        /** 학습이 끝났나(본 지 1주 이상). */
        boolean learned(Instant now) {
            return !firstSeen.plus(LEARNING_PERIOD).isAfter(now);
        }

        /** 지금 요일·시각대의 평소 간격. 그 시각대에 로그가 없었으면 빈 값. */
        OptionalDouble typicalAt(Instant now) {
            double value = typicalSeconds[hourOfWeek(now)];
            return Double.isNaN(value) ? OptionalDouble.empty() : OptionalDouble.of(value);
        }
    }

    private record Key(long tenantId, long deviceId) {
    }

    private record Cache(Instant loadedAt, Map<Key, Baseline> baselines) {
    }

    private final DataSource dataSource;
    private final Clock clock;
    private volatile Cache cache = new Cache(Instant.MIN, Map.of());
    private Instant learnedAt = Instant.MIN;

    DeviceGapBaselines(DataSource dataSource, Clock clock) {
        this.dataSource = dataSource;
        this.clock = clock;
    }

    /**
     * 로그 끊김 임계(MO-R2). 학습이 끝난 장비면 {@code max(k × 평소 주기, gap)}, 아니면 {@code gap}.
     *
     * @param useLearned 룰 {@code params.learned}
     * @param gap 고정 임계(학습 전 — G4, 학습 뒤 바닥값)
     */
    Duration threshold(long tenantId, long deviceId, boolean useLearned, Duration gap, Instant now) {
        if (!useLearned) {
            return gap;
        }
        Baseline baseline = baselines(now).get(new Key(tenantId, deviceId));
        if (baseline == null || !baseline.learned(now)) {
            return gap;
        }
        // 그 시각대에 평소 로그가 없었다 → 평소 간격은 적어도 한 시간이다.
        double typical = baseline.typicalAt(now).orElse(SECONDS_PER_HOUR);
        // 하루를 넘는 임계는 쓰지 않는다 — 학습 값이 이상해도(건수 1개짜리 시간 등) 끊김을 하루 넘게 놓치지 않게.
        Duration learned = Duration.ofMillis(Math.round(Math.min(K * typical, MAX_LEARNED_SECONDS) * 1000.0));
        return learned.compareTo(gap) > 0 ? learned : gap;
    }

    private Map<Key, Baseline> baselines(Instant now) {
        Cache current = cache;
        if (now.isBefore(current.loadedAt().plus(CACHE_FOR))) {
            return current.baselines();
        }
        try {
            Map<Key, Baseline> loaded = Tx.plain(dataSource, "장비 수신 간격 읽기", DeviceGapBaselines::load);
            cache = new Cache(now, loaded);
            return loaded;
        } catch (AlertingStorageException e) {
            // PostgreSQL을 잠깐 못 쓴다 — 앞 값으로 판정하고(없으면 고정 임계) 1분 뒤 다시 읽는다.
            cache = new Cache(now, current.baselines());
            return current.baselines();
        }
    }

    private static Map<Key, Baseline> load(Connection tx) throws SQLException {
        Map<Key, Baseline> loaded = new HashMap<>();
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT tenant_id, device_id, first_seen, typical_seconds FROM data.device_gap_baseline")) {
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    loaded.put(new Key(rows.getLong(1), rows.getLong(2)),
                            new Baseline(rows.getTimestamp(3).toInstant(), doubles(rows.getArray(4))));
                }
            }
        }
        return loaded;
    }

    private static double[] doubles(Array array) throws SQLException {
        Object[] values = (Object[]) array.getArray();
        double[] out = new double[HOURS_PER_WEEK];
        Arrays.fill(out, Double.NaN);
        for (int i = 0; i < Math.min(values.length, HOURS_PER_WEEK); i++) {
            if (values[i] instanceof Number number) {
                out[i] = number.doubleValue();
            }
        }
        return out;
    }

    // ---------------------------------------------------------------- 학습

    /**
     * 때가 됐으면(한 시간마다) 다시 배운다. 주기 룰 작업이 박자마다 부른다.
     *
     * @return 이번에 배운 장비 수. 때가 아니면 0
     */
    int learnIfDue(PeriodicEvaluator.Queries queries) {
        Instant now = clock.instant();
        if (now.isBefore(learnedAt.plus(RELEARN_EVERY))) {
            return 0;
        }
        learnedAt = now;
        int learned = 0;
        List<Long> tenants = Tx.plain(dataSource, "학습 테넌트 목록", RealtimeRuleSnapshots::tenants);
        for (long tenantId : tenants) {
            try {
                learned += learn(queries, tenantId, now);
            } catch (QueryException e) {
                // 질의 경로를 못 쓴다 — 앞 학습 값을 그대로 두고 한 시간 뒤 다시 배운다(학습 값이 없으면 고정 임계로 판정한다).
                LOG.log(System.Logger.Level.WARNING, "장비 수신 간격을 배우지 못했다: tenant={0}, 원인={1}",
                        String.valueOf(tenantId), e.getClass().getSimpleName());
            }
        }
        return learned;
    }

    private int learn(PeriodicEvaluator.Queries queries, long tenantId, Instant now) throws QueryException {
        Instant to = now.truncatedTo(ChronoUnit.HOURS);
        Instant from = to.minus(WINDOW);
        List<String> devices = devices(queries, tenantId, from, to);
        Map<Long, Baseline> learned = new HashMap<>();
        for (int start = 0; start < devices.size(); start += DEVICES_PER_QUERY) {
            List<String> batch = devices.subList(start, Math.min(devices.size(), start + DEVICES_PER_QUERY));
            learned.putAll(hourly(queries, tenantId, batch, from, to));
        }
        Tx.plain(dataSource, "장비 수신 간격 쓰기", tx -> {
            store(tx, tenantId, learned, now);
            return null;
        });
        return learned.size();
    }

    /** 구간에 로그가 있던 장비(롤업 축 device_id). */
    private static List<String> devices(PeriodicEvaluator.Queries queries, long tenantId, Instant from, Instant to)
            throws QueryException {
        JsonObject aggregation = JsonObject.builder().put("kind", "group_by")
                .put("fields", Fields.textArray(List.of("device_id")))
                .put("metrics", JsonArray.of(List.of(JsonObject.builder().put("op", "count").build())))
                .put("limit", MAX_DEVICES).build();
        AggregationOutcome outcome = queries.aggregate(tenantId, IrReader.readAggregationQuery(query(from, to,
                Optional.empty(), aggregation), ""), QUERY_TIMEOUT);
        int index = column(outcome.columns(), ColumnRole.DIMENSION);
        List<String> devices = new ArrayList<>();
        for (List<Object> row : outcome.rows()) {
            Object value = index < 0 ? null : row.get(index);
            if (value instanceof Number number && number.longValue() >= 1) {
                devices.add(Long.toString(number.longValue()));
            } else if (value instanceof String text && text.matches("^[1-9][0-9]{0,18}$")) {
                devices.add(text);
            }
        }
        return devices;
    }

    /** 장비 한 묶음의 1시간 버킷 건수 → 학습 값. */
    private static Map<Long, Baseline> hourly(PeriodicEvaluator.Queries queries, long tenantId, List<String> devices,
            Instant from, Instant to) throws QueryException {
        List<Json> values = new ArrayList<>(devices.size());
        for (String device : devices) {
            values.add(JsonObject.builder().put("type", "int64").put("value", Long.parseLong(device)).build());
        }
        JsonObject filter = JsonObject.builder().put("op", "in").put("field", "device_id")
                .put("values", JsonArray.of(values)).build();
        JsonObject aggregation = JsonObject.builder().put("kind", "time_series").put("interval", "1h")
                .put("metrics", JsonArray.of(List.of(JsonObject.builder().put("op", "count").build())))
                .put("group_by", Fields.textArray(List.of("device_id")))
                .put("limit", Math.min(1000, devices.size())).build();
        AggregationOutcome outcome = queries.aggregate(tenantId, IrReader.readAggregationQuery(query(from, to,
                Optional.of(filter), aggregation), ""), QUERY_TIMEOUT);
        int bucketIndex = column(outcome.columns(), ColumnRole.BUCKET);
        int deviceIndex = column(outcome.columns(), ColumnRole.DIMENSION);
        int countIndex = column(outcome.columns(), ColumnRole.METRIC);
        Map<Long, Instant> firstSeen = new HashMap<>();
        Map<Long, List<List<Double>>> samples = new HashMap<>();
        for (List<Object> row : outcome.rows()) {
            Optional<Instant> bucket = RuleQueries.instant(row.get(bucketIndex));
            Optional<Long> device = deviceId(row.get(deviceIndex));
            if (bucket.isEmpty() || device.isEmpty() || !(row.get(countIndex) instanceof Number count)
                    || count.longValue() < 1) {
                continue;
            }
            firstSeen.merge(device.get(), bucket.get(), (a, b) -> a.isBefore(b) ? a : b);
            List<List<Double>> byHour = samples.computeIfAbsent(device.get(), id -> emptySamples());
            byHour.get(hourOfWeek(bucket.get())).add(SECONDS_PER_HOUR / count.doubleValue());
        }
        Map<Long, Baseline> learned = new HashMap<>();
        for (Map.Entry<Long, List<List<Double>>> entry : samples.entrySet()) {
            double[] typical = new double[HOURS_PER_WEEK];
            for (int hour = 0; hour < HOURS_PER_WEEK; hour++) {
                typical[hour] = median(entry.getValue().get(hour));
            }
            learned.put(entry.getKey(), new Baseline(firstSeen.get(entry.getKey()), typical));
        }
        return learned;
    }

    /**
     * 학습 값을 쓴다. 처음 본 시각은 앞 값과 이번 값 중 이른 쪽을 지킨다 — 8일 구간이 밀려도 오래 본 장비가 "학습 전"으로 돌아가지 않게.
     * 이번에 로그가 없던 장비의 앞 값은 그대로 둔다(끊긴 장비의 기준을 지우면 끊김 판정이 고정 임계로 돌아간다).
     */
    private static void store(Connection tx, long tenantId, Map<Long, Baseline> learned, Instant now)
            throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.device_gap_baseline (tenant_id, "
                + "device_id, first_seen, typical_seconds, updated_at) VALUES (?, ?, ?, ?, ?) "
                + "ON CONFLICT (tenant_id, device_id) DO UPDATE SET first_seen = LEAST(data.device_gap_baseline"
                + ".first_seen, EXCLUDED.first_seen), typical_seconds = EXCLUDED.typical_seconds, "
                + "updated_at = EXCLUDED.updated_at")) {
            for (Map.Entry<Long, Baseline> entry : learned.entrySet()) {
                Double[] typical = new Double[HOURS_PER_WEEK];
                for (int i = 0; i < HOURS_PER_WEEK; i++) {
                    double value = entry.getValue().typicalSeconds()[i];
                    typical[i] = Double.isNaN(value) ? null : value;
                }
                statement.setLong(1, tenantId);
                statement.setLong(2, entry.getKey());
                statement.setTimestamp(3, Timestamp.from(entry.getValue().firstSeen()));
                statement.setArray(4, tx.createArrayOf("float8", typical));
                statement.setTimestamp(5, Timestamp.from(now));
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static JsonObject query(Instant from, Instant to, Optional<JsonObject> filter, JsonObject aggregation) {
        JsonObject.Builder query = JsonObject.builder().put("version", "v0")
                .put("time_range", JsonObject.builder().put("field", "recv_time").put("from", from.toString())
                        .put("to", to.toString()).build());
        filter.ifPresent(value -> query.put("filter", value));
        return query.put("aggregation", aggregation).build();
    }

    private static int column(List<ResultColumn> columns, ColumnRole role) {
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).role() == role) {
                return i;
            }
        }
        return -1;
    }

    private static Optional<Long> deviceId(Object value) {
        if (value instanceof Number number) {
            return Optional.of(number.longValue());
        }
        if (value instanceof String text && text.matches("^[1-9][0-9]{0,18}$")) {
            return Optional.of(Long.parseLong(text));
        }
        return Optional.empty();
    }

    private static List<List<Double>> emptySamples() {
        List<List<Double>> byHour = new ArrayList<>(HOURS_PER_WEEK);
        for (int i = 0; i < HOURS_PER_WEEK; i++) {
            byHour.add(new ArrayList<>(2));
        }
        return byHour;
    }

    static double median(List<Double> values) {
        if (values.isEmpty()) {
            return Double.NaN;
        }
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compare);
        int middle = sorted.size() / 2;
        return sorted.size() % 2 == 1 ? sorted.get(middle) : (sorted.get(middle - 1) + sorted.get(middle)) / 2.0;
    }

    /** UTC 요일·시각대 0~167(월요일 0시 = 0). */
    static int hourOfWeek(Instant instant) {
        ZonedDateTime time = instant.atZone(ZoneOffset.UTC);
        return (time.getDayOfWeek().getValue() - DayOfWeek.MONDAY.getValue()) * 24 + time.getHour();
    }
}
