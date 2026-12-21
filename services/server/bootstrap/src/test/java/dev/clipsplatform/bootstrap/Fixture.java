package dev.clipsplatform.bootstrap;

// 테스트 공용: 표본 레코드, 루프백 설정, JSON 포인터. 네트워크는 루프백만 쓴다(AGENTS.md §6).

import dev.clipsplatform.data.query.AggregationOutcome;
import dev.clipsplatform.data.query.Capabilities;
import dev.clipsplatform.data.query.CountOutcome;
import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.QueryEngine;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.RowSink;
import dev.clipsplatform.data.query.SearchOutcome;
import dev.clipsplatform.data.query.ir.AggregationQuery;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

final class Fixture {

    static final String DAY_FROM = "2026-11-30T00:00:00Z";
    static final String DAY_TO = "2026-12-01T00:00:00Z";

    /** 다른 테넌트에만 있는 사용자. 응답에 보이면 격리가 깨진 것이다(ADR-0002). */
    static final String INTRUDER = "intruder";

    private Fixture() {
    }

    /** 루프백·빈 포트 설정. */
    static ServerConfig config(Map<String, String> extra) {
        Map<String, String> values = new HashMap<>();
        values.put(ServerConfig.HTTP_PORT, "0");
        values.put(ServerConfig.HTTP_SHUTDOWN_GRACE, "10s");
        // 운영 API가 개발 PC에 떠 있는 실제 ingest·loggen(기본 주소)을 부르지 않게 비운다. 테스트가 필요하면 덮어쓴다.
        values.put(ServerConfig.OPS_TARGETS, "");
        values.put(ServerConfig.OPS_LOADGEN_URL, "");
        // 이 설정을 쓰는 테스트는 검색·운영 API의 HTTP 모양을 본다. 인증·권한은 AccessHttpIT·AccessGateTest가 따로 본다(작업 P3).
        values.put(ServerConfig.IAM_DEVELOPMENT_NO_AUTH, "true");
        values.putAll(extra);
        return ServerConfig.from(values, Map.of());
    }

    static String dayRange() {
        return "{\"from\":\"" + DAY_FROM + "\",\"to\":\"" + DAY_TO + "\"}";
    }

    /**
     * 테넌트 0의 deny 레코드 {@code count}개와 다른 테넌트의 레코드 1개. 주소는 문서용 예약 대역(RFC 5737)이다.
     * 원본(raw)을 수백 바이트로 채워 행 몇십 개가 쓰기 버퍼를 넘게 한다.
     */
    static List<MemoryRecord> records(int count) {
        List<MemoryRecord> records = new ArrayList<>(count + 1);
        Instant base = Instant.parse("2026-11-30T01:00:00Z");
        String padding = "x".repeat(200);
        for (int i = 0; i < count; i++) {
            records.add(MemoryRecord.builder(0, 1, base.plusSeconds(i))
                    .recvTime(base.plusSeconds(i))
                    .int64("device_id", 11)
                    .string("category", "traffic")
                    .string("action", i % 3 == 0 ? "allow" : "deny")
                    .ip("src_ip", "203.0.113." + (i % 250))
                    .int64("dst_port", 443)
                    .string("user", "user-" + (i % 7))
                    .raw(("deny 203.0.113." + (i % 250) + " " + padding).getBytes(StandardCharsets.UTF_8))
                    .build());
        }
        records.add(MemoryRecord.builder(1, 1, base)
                .recvTime(base)
                .int64("device_id", 99)
                .string("category", "traffic")
                .string("action", "deny")
                .string("user", INTRUDER)
                .build());
        return records;
    }

    static JsonObject parse(String text) {
        try {
            return (JsonObject) Json.parse(text);
        } catch (JsonParseException e) {
            throw new AssertionError("JSON이 아니다: " + text, e);
        }
    }

    static Json at(Json root, String pointer) {
        Json current = root;
        for (String segment : pointer.split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            if (current instanceof JsonArray array) {
                current = array.get(Integer.parseInt(segment));
            } else if (current instanceof JsonObject object) {
                current = object.find(segment).orElseThrow(() -> new AssertionError("없는 위치: " + pointer));
            } else {
                throw new AssertionError("객체도 배열도 아니다: " + pointer);
            }
        }
        return current;
    }

    static String text(Json root, String pointer) {
        return ((JsonString) at(root, pointer)).value();
    }

    static long number(Json root, String pointer) {
        return ((JsonNumber) at(root, pointer)).longValue();
    }

    static int size(Json root, String pointer) {
        return ((JsonArray) at(root, pointer)).size();
    }

    /**
     * 기준 구현을 감싸 행 흐름에 끼어드는 엔진. {@link #afterRow}가 행마다 불린다(엔진이 아직 실행 중인 시점).
     * {@code failAfterRows}가 0 이상이면 그만큼 넘긴 뒤 {@code failureType}으로 실패한다.
     */
    static class InterceptingEngine implements QueryEngine {
        private final InMemoryQueryEngine delegate;
        private final int failAfterRows;
        private final String failureType;

        InterceptingEngine(String name, List<MemoryRecord> records, int failAfterRows, String failureType) {
            this.delegate = new InMemoryQueryEngine(name, records);
            this.failAfterRows = failAfterRows;
            this.failureType = failureType;
        }

        /** 행 하나를 넘긴 직후. 기본은 아무것도 하지 않는다. */
        void afterRow(long rowsPassed) {
        }

        @Override
        public String name() {
            return delegate.name();
        }

        @Override
        public Capabilities capabilities() {
            return delegate.capabilities();
        }

        @Override
        public boolean available() {
            return true;
        }

        @Override
        public SearchOutcome search(SearchQuery query, ExecutionContext ctx, RowSink sink) throws QueryException {
            if (failAfterRows == 0) {
                throw new QueryException(failureType, "시험용 실패");
            }
            long[] passed = new long[1];
            SearchOutcome outcome = delegate.search(query, ctx, row -> {
                boolean more = sink.accept(row);
                passed[0]++;
                afterRow(passed[0]);
                return more && (failAfterRows < 0 || passed[0] < failAfterRows);
            });
            if (failAfterRows > 0) {
                throw new QueryException(failureType, "시험용 실패");
            }
            return outcome;
        }

        @Override
        public AggregationOutcome aggregate(AggregationQuery query, ExecutionContext ctx) throws QueryException {
            return delegate.aggregate(query, ctx);
        }

        @Override
        public CountOutcome count(CountQuery query, ExecutionContext ctx) throws QueryException {
            return delegate.count(query, ctx);
        }
    }
}
