package dev.clipsplatform.app.visibility.ops;

// GET /api/v1/ops/storage/daily (작업 H39 할 일 5, ST-K6, ops-metrics.yaml StorageDailyUsage).
// 창의 날마다 한 줄(없는 날은 0), 끝난 날(오늘 UTC 제외)의 평균·최대. 지금 사용량·남은 일수(IoMetrics)로는 "하루에 얼마씩
// 쌓이는가"의 이력을 모른다 — 그 이력이다.

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 상태가 없다(원천은 스레드 안전해야 한다). */
final class StorageDailyEndpoint {

    static final String PATH = OpsApi.PREFIX + "/storage/daily";
    /** spec 기본 창(일, 오늘 포함)과 상한. */
    static final int DEFAULT_DAYS = 30;
    static final int MAX_DAYS = 400;

    private static final System.Logger LOG = System.getLogger(StorageDailyEndpoint.class.getName());

    private StorageDailyEndpoint() {
    }

    static ApiResponse handle(ApiRequest request, Optional<StorageUsage> usage, Clock clock, String requestId) {
        List<String> problems = new ArrayList<>();
        int days = Parameters.integer(request, "days", 1, MAX_DAYS, problems).orElse((long) DEFAULT_DAYS).intValue();
        if (!problems.isEmpty()) {
            return Parameters.badRequest(problems, requestId);
        }
        if (usage.isEmpty()) {
            return OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE,
                    "일별 저장 사용량은 ClickHouse 저장소에서만 잰다", requestId);
        }
        Instant now = clock.instant();
        LocalDate today = LocalDate.ofInstant(now, ZoneOffset.UTC);
        LocalDate from = today.minusDays(days - 1L);
        StorageUsage.Measured measured;
        try {
            measured = usage.get().since(from);
        } catch (IOException e) {
            // 원인 메시지에 접속 정보가 섞일 수 있어 종류만 남긴다(coding-rules §3.4).
            LOG.log(System.Logger.Level.WARNING, "일별 저장 사용량을 읽지 못했다: {0}", e.getClass().getName());
            return OpsProblems.problem(OpsProblems.SERVICE_UNAVAILABLE, "저장소에 묻지 못했다. 잠시 뒤 다시 부른다",
                    requestId);
        }
        return OpsProblems.json(200, body(measured, from, today, now).toJson(), requestId);
    }

    /** 응답 본문. 끝난 날 = 오늘 전의 날(0인 날 포함 — 그날 지웠거나 받지 않았다). */
    static JsonObject body(StorageUsage.Measured measured, LocalDate from, LocalDate today, Instant now) {
        Map<LocalDate, StorageUsage.Day> byDay = new HashMap<>();
        measured.days().forEach(day -> byDay.put(day.day(), day));
        List<Json> rows = new ArrayList<>();
        long sum = 0;
        int closed = 0;
        long max = -1;
        LocalDate maxDay = null;
        for (LocalDate day = from; !day.isAfter(today); day = day.plusDays(1)) {
            StorageUsage.Day value = byDay.getOrDefault(day, new StorageUsage.Day(day, 0, 0));
            rows.add(JsonObject.builder().put("day", day.toString()).put("bytes", value.bytes())
                    .put("rows", value.rows()).build());
            if (day.isBefore(today)) {
                sum += value.bytes();
                closed++;
                if (value.bytes() > max) {
                    max = value.bytes();
                    maxDay = day;
                }
            }
        }
        return JsonObject.builder()
                .put("measured_at", now.toString())
                .put("days", new JsonArray(rows))
                .put("rollup_bytes", measured.rollupBytes())
                .put("average_bytes", closed == 0 ? Json.ofNull() : Json.of((double) sum / closed))
                .put("max_bytes", maxDay == null ? Json.ofNull() : Json.of(max))
                .put("max_day", maxDay == null ? Json.ofNull() : Json.of(maxDay.toString()))
                .build();
    }
}
