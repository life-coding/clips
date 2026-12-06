package dev.clipsplatform.data.query.presence;

// 시간 범위 안에 저장된 로그가 있는 장비 유형 (작업 H8). 계약: spec/openapi/data-query.yaml
// GET /api/v1/logs/device-types, DeviceTypePresenceResponse.
//
// 왜 QueryEngine에 메서드를 더하지 않고 집계 IR로 묻는가: 엔진 인터페이스(spec/interfaces/query-engine.md)는
// IR 실행만 정하고 "롤업·원본 테이블 선택은 엔진 구현"이라고 둔다. 범위를 UTC 날짜 경계로 넓힌 group_by
// (device_type, device_id) + count는 ClickHouse가 일 단위 요약(rollup_device_types_1d)으로 답할 수 있는 모양이고,
// 요약이 없는 엔진(InMemory·Lucene)은 같은 IR을 원본으로 실행한다. 그래서 spec을 바꾸지 않고 모든 엔진에서 같은 답이 나온다.

import dev.clipsplatform.data.query.AggregationExecution;
import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.ExecutionOptions;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.ResultColumn;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.catalog.DisplayDictionary;
import dev.clipsplatform.data.query.ir.Aggregation;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.Metric;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;

/**
 * 로그가 있는 장비 유형을 구한다. 불변이고 {@link QueryExecutor}·{@link DisplayDictionaries}가 스레드 안전하므로
 * 스레드 안전하다.
 *
 * <p><b>후보 목록.</b> 장비 관리(device-registry)가 아직 없어 후보는 "요약에 나온 코드 전부"이고, 라벨은 표시용
 * 장비 유형 사전에서 붙인다(spec O10 — 지금은 {@code registry: none}). 장비 관리가 생기면 이 클래스가 등록 여부를
 * 붙이는 자리다.
 */
public final class DeviceTypePresence {

    /** 장비 유형 코드가 든 레코드 헤더 필드이자 표시용 사전 이름(spec/journal/record.proto, data-query.yaml). */
    static final String DEVICE_TYPE = "device_type";

    /** 송신 장비 ID 헤더 필드. {@code device_count}를 센다. */
    static final String DEVICE_ID = "device_id";

    /** spec: 미분류 묶음의 이름. {@code device_type} 0(미지정)에 붙인다. 콘텐츠가 아니라 계약이 정한 이름이다. */
    public static final String OTHER = "OTHER";

    /** spec: 사전 항목의 출처. 표시용 사전에는 콘텐츠 팩(내장) 항목만 있다 — 사용자 정의는 ADR-0010 저장소가 줄 몫이다. */
    public static final String ORIGIN_BUILTIN = "builtin";

    /** spec {@code /api/v1/logs/device-types}: 범위가 366일을 넘으면 400. 요약 표도 일수만큼 행을 읽기 때문이다. */
    public static final Duration MAX_RANGE = Duration.ofDays(366);

    /** spec {@code DeviceTypePresenceResponse.items.maxItems}. */
    public static final int MAX_ITEMS = 10_000;

    /** spec/ir/aggregation.schema.json {@code GroupBy.limit.maximum}. */
    private static final int MAX_GROUP_LIMIT = 100_000;

    private final QueryExecutor executor;
    private final Optional<DisplayDictionary> dictionary;
    private final Map<Long, Integer> rankByCode;

    /**
     * @param executor 질의를 실행하는 유일한 경로. 테넌트·사이트·상한은 여기서 주입된다(ADR-0002)
     * @param dictionaries 표시용 코드값 사전. {@code device_type} 사전이 없으면 모든 코드가 "사전에 없는 코드"가 된다
     */
    public DeviceTypePresence(QueryExecutor executor, DisplayDictionaries dictionaries) {
        this.executor = executor;
        this.dictionary = dictionaries.find(DEVICE_TYPE);
        this.rankByCode = dictionary.map(DeviceTypePresence::ranks).orElse(Map.of());
    }

    /**
     * 요청 범위를 요약 단위(UTC 날짜)로 넓힌다. {@code from}은 그 날 0시로 내리고, {@code to}는 0시가 아니면 다음 날
     * 0시로 올린다(spec "범위와 날짜 경계").
     */
    public static TimeRange cover(Instant from, Instant to) {
        Instant start = from.truncatedTo(ChronoUnit.DAYS);
        Instant endFloor = to.truncatedTo(ChronoUnit.DAYS);
        Instant end = endFloor.equals(to) ? to : endFloor.plus(1, ChronoUnit.DAYS);
        return TimeRange.of(start, end);
    }

    /**
     * 범위 안에 로그가 있는 장비 유형과 건수를 구한다. 기본 엔진에서 실행한다(엔드포인트에 엔진 선택이 없다).
     *
     * @param from 요청 범위 시작(포함)
     * @param to 요청 범위 끝(제외)
     * @param caller 테넌트·사이트·요청 ID. 사이트가 정해져 있으면 그 사이트의 행만 더한다
     * @return 실제로 읽은 구간과 항목. 항목 순서는 사전의 {@code sort_order}, 사전에 없는 코드는 그 뒤에 코드 오름차순
     * @throws QueryException {@code from >= to}면 {@code invalid-time-range}, 범위가 {@link #MAX_RANGE}를 넘으면
     *         {@code bad-request}, 그 밖에 엔진의 거절·실패(상한, 미지원, 엔진 없음)
     */
    public Result find(Instant from, Instant to, QueryCaller caller) throws QueryException {
        if (!from.isBefore(to)) {
            throw new IrException(ProblemTypes.INVALID_TIME_RANGE, "to", "to는 from보다 커야 한다");
        }
        if (Duration.between(from, to).compareTo(MAX_RANGE) > 0) {
            throw new IrException(ProblemTypes.BAD_REQUEST, "to", "범위는 " + MAX_RANGE.toDays() + "일을 넘을 수 없다");
        }
        TimeRange covered = cover(from, to);
        int limit = (int) Math.min(MAX_GROUP_LIMIT, executor.limits().maxRows());
        Optional<Map<Long, Tally>> byDevice = byDevice(covered, caller, limit);
        Map<Long, Tally> tallies = byDevice.isPresent() ? byDevice.get()
                : byTypeOnly(covered, caller, Math.min(MAX_ITEMS, limit));
        return new Result(covered, items(tallies));
    }

    /**
     * (유형, 장비) 쌍으로 묶어 건수와 장비 수를 함께 구한다.
     *
     * @return 유형별 합계. 쌍이 {@code limit}을 넘어 잘렸으면 빈 값 — 장비 수도 건수도 믿을 수 없어서
     *         호출자가 유형만으로 다시 묻는다
     */
    private Optional<Map<Long, Tally>> byDevice(TimeRange covered, QueryCaller caller, int limit) throws QueryException {
        AggregationOutcome outcome = aggregate(covered, List.of(DEVICE_TYPE, DEVICE_ID), caller, limit);
        if (outcome.truncated() || outcome.rows().size() >= limit) {
            return Optional.empty();
        }
        int typeColumn = column(outcome, DEVICE_TYPE);
        int deviceColumn = column(outcome, DEVICE_ID);
        int countColumn = column(outcome, Metric.count().columnName());
        Map<Long, Tally> tallies = new HashMap<>();
        for (List<Object> row : outcome.rows()) {
            Tally tally = tallies.computeIfAbsent(code(row.get(typeColumn)), ignored -> new Tally(new HashSet<>()));
            tally.add(count(row.get(countColumn)));
            // spec: 0인 device_id(미식별 송신)도 하나로 센다. 값이 없는 행(null)도 같은 "미식별"로 묶는다.
            tally.devices().add(row.get(deviceColumn) == null ? Long.valueOf(0) : row.get(deviceColumn));
        }
        return Optional.of(tallies);
    }

    /**
     * 유형으로만 묶는다. 장비 수는 모른다({@code device_count: null}). 유형 수가 {@code limit}을 넘으면 건수가 적은
     * 유형이 빠진다 — 코드는 사전(내장 999개 + 사용자 정의)에서 오므로 응답 상한에 닿을 일이 없다고 보고 거절하지 않는다.
     */
    private Map<Long, Tally> byTypeOnly(TimeRange covered, QueryCaller caller, int limit) throws QueryException {
        AggregationOutcome outcome = aggregate(covered, List.of(DEVICE_TYPE), caller, limit);
        int typeColumn = column(outcome, DEVICE_TYPE);
        int countColumn = column(outcome, Metric.count().columnName());
        Map<Long, Tally> tallies = new HashMap<>();
        for (List<Object> row : outcome.rows()) {
            tallies.computeIfAbsent(code(row.get(typeColumn)), ignored -> new Tally(null)).add(count(row.get(countColumn)));
        }
        return tallies;
    }

    private AggregationOutcome aggregate(TimeRange covered, List<String> dimensions, QueryCaller caller, int limit)
            throws QueryException {
        AggregationQuery query = new AggregationQuery(Optional.empty(), covered, Optional.empty(),
                new Aggregation.GroupBy(dimensions, List.of(Metric.count()), List.of(), limit));
        AggregationExecution execution = executor.aggregate(query, caller, ExecutionOptions.defaults());
        return execution.outcome();
    }

    private List<Item> items(Map<Long, Tally> tallies) {
        List<Item> items = new ArrayList<>();
        for (Map.Entry<Long, Tally> entry : tallies.entrySet()) {
            if (entry.getValue().events() > 0) {
                items.add(item(entry.getKey(), entry.getValue()));
            }
        }
        items.sort(Comparator.comparingInt((Item item) -> rankByCode.getOrDefault(item.deviceType(), Integer.MAX_VALUE))
                .thenComparingLong(Item::deviceType));
        return items.size() > MAX_ITEMS ? List.copyOf(items.subList(0, MAX_ITEMS)) : List.copyOf(items);
    }

    private Item item(long code, Tally tally) {
        OptionalLong devices = tally.devices() == null ? OptionalLong.empty() : OptionalLong.of(tally.devices().size());
        if (code == 0) {
            // spec: 0(미지정)은 사전 항목이 아니라 OTHER 묶음이다. 표시 이름은 콘텐츠에 없어 지어내지 않는다.
            return new Item(0, Optional.of(OTHER), Optional.empty(), Optional.empty(), tally.events(), devices);
        }
        Optional<JsonObject> entry = dictionary.flatMap(d -> d.entry(code));
        if (entry.isEmpty()) {
            // 폐기 코드로 저장된 지난 레코드, 콘텐츠보다 새 장비. 라벨을 지어내지 않는다(spec, 사전 API와 같은 규칙).
            return new Item(code, Optional.empty(), Optional.empty(), Optional.empty(), tally.events(), devices);
        }
        return new Item(code, text(entry.get(), "label"), text(entry.get(), "display_name"),
                Optional.of(ORIGIN_BUILTIN), tally.events(), devices);
    }

    /** 사전 항목 순서: {@code sort_order} 오름차순, 없거나 같으면 코드 오름차순. */
    private static Map<Long, Integer> ranks(DisplayDictionary dictionary) {
        TreeMap<Long, Long> sortOrderByCode = new TreeMap<>();
        for (Json item : dictionary.entries().items()) {
            JsonObject entry = (JsonObject) item;
            long code = ((JsonNumber) entry.find("code").orElseThrow()).longValue();
            long sortOrder = entry.find("sort_order").filter(JsonNumber.class::isInstance)
                    .map(v -> ((JsonNumber) v).longValue()).orElse(Long.MAX_VALUE);
            sortOrderByCode.put(code, sortOrder);
        }
        List<Long> codes = new ArrayList<>(sortOrderByCode.keySet());
        codes.sort(Comparator.comparingLong((Long code) -> sortOrderByCode.get(code)).thenComparingLong(code -> code));
        Map<Long, Integer> ranks = new HashMap<>();
        for (int i = 0; i < codes.size(); i++) {
            ranks.put(codes.get(i), i);
        }
        return Map.copyOf(ranks);
    }

    private static Optional<String> text(JsonObject entry, String name) {
        return entry.find(name).filter(JsonString.class::isInstance).map(v -> ((JsonString) v).value());
    }

    private static int column(AggregationOutcome outcome, String name) {
        List<ResultColumn> columns = outcome.columns();
        for (int i = 0; i < columns.size(); i++) {
            if (columns.get(i).name().equals(name)) {
                return i;
            }
        }
        // 엔진이 IR 계약(spec/ir/README.md §5: 차원은 필드 이름, count 지표는 "count")을 어겼다.
        throw new IllegalStateException("집계 결과에 " + name + " 열이 없다");
    }

    /** 값이 없는 차원(null)은 미지정(0)과 같다 — 헤더에 장비 유형이 없는 레코드다. */
    private static long code(Object value) {
        return value == null ? 0 : ((Number) value).longValue();
    }

    private static long count(Object value) {
        return value == null ? 0 : ((Number) value).longValue();
    }

    /** 유형 하나의 합계. 집계 중에만 쓰는 가변 값이다(요청 하나 안에서만 산다). */
    private static final class Tally {
        private final Set<Object> devices;
        private long events;

        Tally(Set<Object> devices) {
            this.devices = devices;
        }

        void add(long count) {
            events += count;
        }

        long events() {
            return events;
        }

        /** 장비 ID 집합. 유형으로만 묶었으면 {@code null}(장비 수를 모른다). */
        Set<Object> devices() {
            return devices;
        }
    }

    /**
     * 결과.
     *
     * @param covered 실제로 읽은 구간(요청 범위를 UTC 날짜 경계로 넓힌 것)
     * @param items 건수가 1 이상인 장비 유형
     */
    public record Result(TimeRange covered, List<Item> items) {
        public Result {
            items = List.copyOf(items);
        }
    }

    /**
     * 장비 유형 하나.
     *
     * @param deviceType 코드. 0은 OTHER 묶음
     * @param name 사전의 label. 0은 {@link #OTHER}, 사전에 없는 코드는 빈 값
     * @param displayName 사전의 display_name. 없으면 빈 값
     * @param origin 사전 항목의 출처. 사전에 없거나 OTHER면 빈 값
     * @param eventCount 구간의 레코드 수(1 이상)
     * @param deviceCount 구간에 로그를 보낸 장비 수. 셀 수 없었으면(결과가 상한에 걸림) 빈 값
     */
    public record Item(long deviceType, Optional<String> name, Optional<String> displayName, Optional<String> origin,
            long eventCount, OptionalLong deviceCount) {
    }
}
