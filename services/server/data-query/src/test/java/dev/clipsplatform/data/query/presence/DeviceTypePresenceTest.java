package dev.clipsplatform.data.query.presence;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryCaller;
import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * 로그가 있는 장비 유형 (H8). 작은 사전과 기준 엔진(InMemory)으로 규칙을 본다: 날짜 경계로 넓히기, 0 = OTHER,
 * 사전에 없는 코드는 라벨 없이, 정렬, 장비 수, 테넌트·사이트, 결과 상한에 걸렸을 때.
 */
class DeviceTypePresenceTest {

    private static final int TENANT = 0;

    /** sort_order가 코드 순서와 다르다(20이 10보다 앞) — 정렬이 코드가 아니라 sort_order를 따르는지 보려고. */
    private static final DisplayDictionaries DICTIONARIES = DisplayDictionaries.of("""
            {"version": 1, "schema_version": 1, "dictionaries": [
              {"name": "device_type", "version": 4, "key_type": "int64", "description": null, "entries": [
                {"code": 10, "label": "NGFW", "display_name": "방화벽", "sort_order": 20},
                {"code": 20, "label": "IPS", "display_name": "침입방지", "sort_order": 10},
                {"code": 30, "label": "EPP", "display_name": "엔드포인트 보호", "sort_order": 30}
              ]}
            ]}""");

    private static final QueryCaller CALLER = new QueryCaller(TENANT, Set.of(), "req-presence");

    private static Instant at(String text) {
        return Instant.parse(text);
    }

    private static MemoryRecord rec(int tenant, int site, String time, Long deviceType, long deviceId) {
        MemoryRecord.Builder builder = MemoryRecord.builder(tenant, site, at(time)).int64("device_id", deviceId)
                .string("category", "traffic");
        if (deviceType != null) {
            builder.int64("device_type", deviceType);
        }
        return builder.build();
    }

    private static List<MemoryRecord> records() {
        List<MemoryRecord> records = new ArrayList<>();
        // 12-05: NGFW 장비 2대 3건, IPS 1대 1건, 사전에 없는 99 1건, device_type 0 1건, device_type 없음 1건.
        records.add(rec(TENANT, 1, "2026-12-05T01:00:00Z", 10L, 1));
        records.add(rec(TENANT, 1, "2026-12-05T02:00:00Z", 10L, 1));
        records.add(rec(TENANT, 2, "2026-12-05T03:00:00Z", 10L, 2));
        records.add(rec(TENANT, 1, "2026-12-05T04:00:00Z", 20L, 7));
        records.add(rec(TENANT, 1, "2026-12-05T05:00:00Z", 99L, 8));
        records.add(rec(TENANT, 1, "2026-12-05T06:00:00Z", 0L, 0));
        records.add(rec(TENANT, 1, "2026-12-05T07:00:00Z", null, 0));
        // 12-07: EPP. 12-05~12-06 범위 밖.
        records.add(rec(TENANT, 1, "2026-12-07T00:00:00Z", 30L, 5));
        // 다른 테넌트. 어떤 결과에도 나오면 안 된다.
        records.add(rec(1, 1, "2026-12-05T01:00:00Z", 30L, 9));
        return records;
    }

    private static DeviceTypePresence presence(QueryLimits limits) {
        QueryEngineRegistry registry = new QueryEngineRegistry(List.of(new InMemoryQueryEngine("memory", records())));
        return new DeviceTypePresence(new QueryExecutor(registry, SchemaFieldRegistry.load(), limits), DICTIONARIES);
    }

    private static DeviceTypePresence.Item item(long code, String name, String display, String origin, long events,
            long devices) {
        return new DeviceTypePresence.Item(code, Optional.ofNullable(name), Optional.ofNullable(display),
                Optional.ofNullable(origin), events, devices < 0 ? OptionalLong.empty() : OptionalLong.of(devices));
    }

    @Test
    void rangeIsWidenedToUtcDays() {
        assertEquals(TimeRange.of(at("2026-12-05T00:00:00Z"), at("2026-12-07T00:00:00Z")),
                DeviceTypePresence.cover(at("2026-12-05T13:20:00Z"), at("2026-12-06T09:00:00Z")));
        // to가 0시면 그대로 둔다(반열린 구간이라 그 날은 읽지 않는다).
        assertEquals(TimeRange.of(at("2026-12-05T00:00:00Z"), at("2026-12-06T00:00:00Z")),
                DeviceTypePresence.cover(at("2026-12-05T00:00:00Z"), at("2026-12-06T00:00:00Z")));
    }

    @Test
    void typesWithLogsAreCountedLabelledAndOrdered() throws QueryException {
        DeviceTypePresence.Result result = presence(QueryLimits.defaults())
                .find(at("2026-12-05T10:00:00Z"), at("2026-12-06T10:00:00Z"), CALLER);
        assertEquals(TimeRange.of(at("2026-12-05T00:00:00Z"), at("2026-12-07T00:00:00Z")), result.covered());
        // 넓힌 구간(12-05 0시 ~ 12-07 0시)의 건수다 — 요청 범위 밖인 12-05 오전 건도 들어간다(spec).
        // 순서: 사전 sort_order(IPS 10, NGFW 20), 그 뒤 사전에 없는 코드 오름차순(0 OTHER, 99).
        // EPP는 12-07 0시라 구간 밖, 다른 테넌트의 EPP도 나오지 않는다.
        assertEquals(List.of(
                item(20, "IPS", "침입방지", "builtin", 1, 1),
                item(10, "NGFW", "방화벽", "builtin", 3, 2),
                item(0, "OTHER", null, null, 2, 1),
                item(99, null, null, null, 1, 1)), result.items());
    }

    @Test
    void siteRestrictionIsApplied() throws QueryException {
        DeviceTypePresence.Result result = presence(QueryLimits.defaults())
                .find(at("2026-12-05T00:00:00Z"), at("2026-12-06T00:00:00Z"), new QueryCaller(TENANT, Set.of(2), "r"));
        assertEquals(List.of(item(10, "NGFW", "방화벽", "builtin", 1, 1)), result.items());
    }

    @Test
    void whenPairsHitTheRowLimitDeviceCountIsUnknown() throws QueryException {
        // (유형, 장비) 쌍이 6개인데 행 상한 5: 장비 수를 셀 수 없으니 유형으로만 다시 묻고 device_count를 비운다.
        DeviceTypePresence.Result result = presence(QueryLimits.defaults().withMaxRows(5))
                .find(at("2026-12-05T00:00:00Z"), at("2026-12-06T00:00:00Z"), CALLER);
        assertEquals(List.of(
                item(20, "IPS", "침입방지", "builtin", 1, -1),
                item(10, "NGFW", "방화벽", "builtin", 3, -1),
                item(0, "OTHER", null, null, 2, -1),
                item(99, null, null, null, 1, -1)), result.items());
    }

    @Test
    void emptyRangeHasNoItems() throws QueryException {
        assertEquals(List.of(), presence(QueryLimits.defaults())
                .find(at("2026-11-01T00:00:00Z"), at("2026-11-02T00:00:00Z"), CALLER).items());
    }

    @Test
    void invalidRangesAreRejected() {
        DeviceTypePresence presence = presence(QueryLimits.defaults());
        QueryException reversed = assertThrows(QueryException.class,
                () -> presence.find(at("2026-12-05T00:00:00Z"), at("2026-12-05T00:00:00Z"), CALLER));
        assertEquals(ProblemTypes.INVALID_TIME_RANGE, reversed.problemType());
        QueryException tooLong = assertThrows(QueryException.class,
                () -> presence.find(at("2025-01-01T00:00:00Z"), at("2026-01-02T00:00:01Z"), CALLER));
        assertEquals(ProblemTypes.BAD_REQUEST, tooLong.problemType());
        // 366일 정확히는 받는다.
        assertEquals(List.of(), assertDoesNotThrowFind(presence, at("2025-01-01T00:00:00Z"), at("2026-01-02T00:00:00Z")));
    }

    private static List<DeviceTypePresence.Item> assertDoesNotThrowFind(DeviceTypePresence presence, Instant from,
            Instant to) {
        try {
            return presence.find(from, to, CALLER).items();
        } catch (QueryException e) {
            throw new AssertionError("366일 범위는 받아야 한다", e);
        }
    }
}
