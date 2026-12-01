package dev.clipsplatform.app.visibility.search;

// API 테스트의 조립. 네트워크와 외부 서비스에 의존하지 않는다 (AGENTS.md §6).
//
// 엔진을 두 개 등록하는 이유: 요청의 engine으로 구현을 고르는 것과, 비교 엔드포인트가 엔진별
// 측정값을 돌려주는 것을 증명해야 한다 (H1 완료 기준).

import dev.clipsplatform.data.query.QueryEngineRegistry;
import dev.clipsplatform.data.query.QueryExecutor;
import dev.clipsplatform.data.query.QueryLimits;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.StaticFieldRegistry;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/** 테스트용 {@link QueryApi}와 표본 데이터. */
final class ApiFixture {

    /** 온프레미스 기본 테넌트 (ADR-0002). {@link RequestIdentity#development()}가 쓰는 값이다. */
    static final int TENANT = 0;

    /** 격리 검증용 다른 테넌트. 이 테넌트의 레코드는 어떤 응답에도 나와서는 안 된다. */
    static final int OTHER_TENANT = 1;

    /** 기본 엔진. 등록 순서의 첫 번째다. */
    static final String PRIMARY_ENGINE = "memory";

    /** 두 번째 엔진. 이름으로 고르는 것과 비교를 검증한다. */
    static final String SECONDARY_ENGINE = "memory-two";

    /** 다른 테넌트에만 있는 사용자 이름. 응답에 이 값이 보이면 격리가 깨진 것이다. */
    static final String INTRUDER = "intruder";

    static final String DAY_FROM = "2026-11-30T00:00:00Z";
    static final String DAY_TO = "2026-12-01T00:00:00Z";

    private ApiFixture() {
    }

    /** 기본 상한으로 조립한 API. */
    static QueryApi api() {
        return api(QueryLimits.defaults());
    }

    /** 상한을 바꿔 조립한 API. 행 수·스캔 상한에 걸리는 길을 테스트하는 데 쓴다. */
    static QueryApi api(QueryLimits limits) {
        List<MemoryRecord> records = records();
        QueryEngineRegistry registry = new QueryEngineRegistry(List.of(
                new InMemoryQueryEngine(PRIMARY_ENGINE, records),
                new InMemoryQueryEngine(SECONDARY_ENGINE, records)));
        FieldRegistry fields = StaticFieldRegistry.provisional();
        return new QueryApi(new QueryExecutor(registry, fields, limits), fields,
                RequestIdentity.development());
    }

    /** 엔진 하나만 등록한 API. 비교에서 "그 엔진이 없다"를 검증한다. */
    static QueryApi apiWithOneEngine() {
        List<MemoryRecord> records = records();
        QueryEngineRegistry registry =
                new QueryEngineRegistry(List.of(new InMemoryQueryEngine(PRIMARY_ENGINE, records)));
        FieldRegistry fields = StaticFieldRegistry.provisional();
        return new QueryApi(new QueryExecutor(registry, fields, QueryLimits.defaults()), fields,
                RequestIdentity.development());
    }

    /**
     * 표본 레코드.
     *
     * <p>실제 고객 로그를 쓰지 않는다 (AGENTS.md §8). 주소는 문서용으로 예약된 대역
     * (RFC 5737 TEST-NET)에서 만든다.
     */
    static List<MemoryRecord> records() {
        List<MemoryRecord> records = new ArrayList<>();
        records.add(MemoryRecord.builder(TENANT, 1, at("2026-11-30T23:10:00Z"))
                .recvTime(at("2026-11-30T23:10:02Z"))
                .int64("device_id", 11)
                .string("category", "traffic")
                .string("action", "deny")
                .int64("severity", 5)
                .ip("src_ip", "203.0.113.45")
                .int64("dst_port", 445)
                .string("proto", "tcp")
                .string("user", "alice")
                .country("src_country", "CN")
                .int64("bytes", 1500)
                .raw("deny tcp 203.0.113.45 -> 445".getBytes(StandardCharsets.UTF_8))
                .build());
        records.add(MemoryRecord.builder(TENANT, 1, at("2026-11-30T23:20:00Z"))
                .recvTime(at("2026-11-30T23:20:01Z"))
                .int64("device_id", 12)
                .string("category", "traffic")
                .string("action", "allow")
                .int64("severity", 2)
                .ip("src_ip", "203.0.113.45")
                .int64("dst_port", 443)
                .string("proto", "tcp")
                .string("user", "alice")
                .country("src_country", "CN")
                .int64("bytes", 8000)
                .build());
        // user 필드가 없는 레코드. 집계의 null 차원과 _exists_를 가른다.
        records.add(MemoryRecord.builder(TENANT, 2, at("2026-11-30T22:30:00Z"))
                .recvTime(at("2026-11-30T22:30:05Z"))
                .int64("device_id", 13)
                .string("category", "threat")
                .string("action", "deny")
                .int64("severity", 9)
                .ip("src_ip", "198.51.100.77")
                .int64("dst_port", 80)
                .string("proto", "tcp")
                .string("signature", "SQL Injection")
                .country("src_country", "KR")
                .int64("bytes", 300)
                .build());
        // 다른 테넌트. 어떤 질의에도 나오지 않아야 한다 (ADR-0002).
        records.add(MemoryRecord.builder(OTHER_TENANT, 1, at("2026-11-30T23:30:00Z"))
                .recvTime(at("2026-11-30T23:30:01Z"))
                .int64("device_id", 99)
                .string("category", "traffic")
                .string("action", "deny")
                .int64("severity", 1)
                .ip("src_ip", "203.0.113.200")
                .int64("dst_port", 445)
                .string("proto", "tcp")
                .string("user", INTRUDER)
                .country("src_country", "CN")
                .int64("bytes", 10)
                .build());
        return records;
    }

    /** 요청 하나를 보내고 본문을 JSON으로 읽는다. */
    static JsonObject post(QueryApi api, String path, String body) {
        ApiResponse response = api.handle(ApiRequest.post(path, body));
        return parse(response.body());
    }

    static JsonObject parse(String json) {
        try {
            return (JsonObject) Json.parse(json);
        } catch (JsonParseException e) {
            throw new IllegalStateException("응답이 JSON이 아니다: " + json, e);
        }
    }

    /** 하루 범위의 시간 범위 JSON 조각. */
    static String dayRange() {
        return "{\"from\":\"" + DAY_FROM + "\",\"to\":\"" + DAY_TO + "\"}";
    }

    private static Instant at(String text) {
        return Instant.parse(text);
    }
}
