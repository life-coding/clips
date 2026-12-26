package dev.clipsplatform.app.visibility.report;

// 위젯 해석 골든(RP-D2, spec/content/report-goldens.json): 보고서 화면 report.summary의 위젯마다, 부른 질의(기간·간격·차례)와
// 결과 모양(타일 값·표 행·순위 변화·시계열 버킷)이 웹과 같은 규칙인지 본다. 웹도 같은 파일을 읽는다(J 후속 — 지금은 server만).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

class ReportGoldenTest {

    static JsonObject goldens() throws IOException, dev.clipsplatform.data.query.json.JsonParseException {
        Path file = Path.of(System.getProperty("spec.dir"), "content", "report-goldens.json");
        return (JsonObject) Json.parse(Files.readString(file));
    }

    @Test
    void everySummaryWidgetHasAGolden() throws Exception {
        Set<String> covered = new HashSet<>();
        for (Json item : Js.array(goldens(), "cases")) {
            covered.add(Js.text((JsonObject) item, "widget").orElseThrow());
        }
        // 보고서 구역의 모든 탭 보드(J39: report.summary 통합 + report.ddos …)의 위젯마다 사례가 있다. 보고서에서 빠진 위젯의
        // 사례(예: J39 뒤 대시보드로 간 dashboard.ddos_attack_count)는 남아 있어도 된다 — 같은 규칙을 계속 본다.
        Set<String> widgets = new HashSet<>();
        for (ReportTemplates.Template template : ReportFixture.reportTemplates()) {
            // 골든은 통계 질의의 해석(기간·간격·차례)을 고정한다 — IR이 아닌 원천(H39 장비 끊긴 시간 device_outages)은 질의를 해석하지
            // 않아 사례가 없다. 그 값은 끊김 기록 합계 그대로다(DeviceOutagesIT·ReportFreshnessTest가 본다).
            template.widgets().stream()
                    .filter(widget -> Js.optionalObject(widget, "source").flatMap(source -> Js.text(source, "kind"))
                            .filter("stats"::equals).isPresent())
                    .forEach(widget -> widgets.add(Js.text(widget, "id").orElseThrow()));
        }
        Set<String> missing = new HashSet<>(widgets);
        missing.removeAll(covered);
        assertTrue(missing.isEmpty(), "골든 사례가 없는 보고서 위젯(RP-D2): " + missing);
    }

    @TestFactory
    Stream<DynamicTest> goldenCases() throws Exception {
        List<DynamicTest> tests = new ArrayList<>();
        for (Json item : Js.array(goldens(), "cases")) {
            JsonObject golden = (JsonObject) item;
            tests.add(DynamicTest.dynamicTest(Js.text(golden, "name").orElseThrow(), () -> check(golden)));
        }
        return tests.stream();
    }

    private static void check(JsonObject golden) throws Exception {
        JsonObject widget = ReportFixture.widget(Js.text(golden, "widget").orElseThrow());
        JsonObject rangeJson = Js.object(golden, "range");
        WidgetQuery.Range range = new WidgetQuery.Range(Instant.parse(Js.text(rangeJson, "from").orElseThrow()),
                Instant.parse(Js.text(rangeJson, "to").orElseThrow()));
        List<Json> results = Js.array(golden, "results");
        if (Js.optionalObject(widget, "source").flatMap(source -> Js.text(source, "kind"))
                .filter(ReportGenerator.ALERT_SUMMARY::equals).isPresent()) {
            checkAlertSummary(golden, widget, range, results);
            return;
        }
        List<JsonObject> requests = new ArrayList<>();
        WidgetRunner.Stats stats = ir -> {
            JsonObject result = (JsonObject) results.get(requests.size());
            requests.add(ir);
            Optional<String> error = Js.text(result, "error");
            if (error.isPresent()) {
                throw new QueryException(error.get(), "골든 실패 결과");
            }
            List<List<Object>> rows = new ArrayList<>();
            for (Json row : Js.array(result, "rows")) {
                List<Object> cells = new ArrayList<>();
                for (Json cell : ((JsonArray) row).items()) {
                    cells.add(Js.value(cell));
                }
                rows.add(cells);
            }
            return new WidgetData.StatsResult(Js.texts(result, "columns"), rows, false, Optional.empty());
        };
        WidgetData data = WidgetRunner.run(widget, range, ReportPeriods.compare(range, ReportFixture.SEOUL),
                ReportFixture.SEOUL, stats);
        JsonObject expect = Js.object(golden, "expect");
        JsonObject request = Js.object(Js.object(widget, "source"), "request");
        List<Json> expectedRequests = Js.array(expect, "requests");
        assertEquals(expectedRequests.size(), requests.size(), "부른 질의 수");
        for (int i = 0; i < requests.size(); i++) {
            checkRequest(request, (JsonObject) expectedRequests.get(i), requests.get(i));
        }
        assertEquals(Js.object(expect, "view"), view(ItemShaper.shape(widget, data)));
    }

    /**
     * FX12 기간 알람 요약(원천 alert_summary): 통계 질의가 아니라 알람 요약 API다. 부른 기간(지금 → 비교)과 타일 값이 화면과 같은지 본다 —
     * 같은 결과로 화면(j40-report-goldens)과 PDF·Excel이 같은 숫자를 낸다(RP-R12).
     */
    private static void checkAlertSummary(JsonObject golden, JsonObject widget, WidgetQuery.Range range, List<Json> results)
            throws Exception {
        List<WidgetQuery.Range> asked = new ArrayList<>();
        ReportGenerator.AlertSummaries summaries = summaryRange -> {
            JsonObject result = (JsonObject) results.get(asked.size());
            asked.add(summaryRange);
            if (Js.text(result, "error").isPresent()) {
                throw new dev.clipsplatform.data.alerting.AlertingStorageException("골든 실패 결과", new IllegalStateException());
            }
            JsonObject summary = Js.object(result, "summary");
            Optional<Json> mean = summary.find("mean_resolve_seconds").filter(value -> !(value instanceof JsonNull));
            return new dev.clipsplatform.data.alerting.AlertPeriodSummary(summaryRange.from(), summaryRange.to(),
                    ((dev.clipsplatform.data.query.json.JsonNumber) summary.find("raised").orElseThrow()).longValue(),
                    ((dev.clipsplatform.data.query.json.JsonNumber) summary.find("resolved").orElseThrow()).longValue(),
                    ((dev.clipsplatform.data.query.json.JsonNumber) summary.find("open_at_end").orElseThrow()).longValue(),
                    mean.isPresent() ? java.util.OptionalDouble.of(
                            ((dev.clipsplatform.data.query.json.JsonNumber) mean.get()).doubleValue())
                            : java.util.OptionalDouble.empty());
        };
        WidgetData data = ReportGenerator.alertSummaryData(widget, range, ReportPeriods.compare(range, ReportFixture.SEOUL),
                summaries, ReportFixture.SEOUL);
        JsonObject expect = Js.object(golden, "expect");
        List<Json> expectedRequests = Js.array(expect, "requests");
        assertEquals(expectedRequests.size(), asked.size(), "부른 요약 수");
        for (int i = 0; i < asked.size(); i++) {
            JsonObject time = Js.object((JsonObject) expectedRequests.get(i), "time_range");
            assertEquals(Instant.parse(Js.text(time, "from").orElseThrow()), asked.get(i).from(), "요약 " + (i + 1) + " 시작");
            assertEquals(Instant.parse(Js.text(time, "to").orElseThrow()), asked.get(i).to(), "요약 " + (i + 1) + " 끝");
        }
        assertEquals(Js.object(expect, "view"), view(ItemShaper.shape(widget, data)));
    }

    /** time_range·간격만 다르고 나머지는 펼친 request 그대로(filter·source·집계의 다른 칸). */
    private static void checkRequest(JsonObject request, JsonObject expected, JsonObject actual) {
        JsonObject time = Js.object(expected, "time_range");
        assertEquals(JsonObject.builder().put("from", Js.text(time, "from").orElseThrow())
                .put("to", Js.text(time, "to").orElseThrow()).put("field", "event_time").build(),
                actual.find("time_range").orElseThrow(), "time_range");
        JsonObject aggregation = Js.object(actual, "aggregation");
        Json interval = expected.find("interval").orElse(JsonNull.INSTANCE);
        assertEquals(interval, aggregation.find("interval").filter(ignored -> WidgetQuery.isTimeSeries(aggregation))
                .orElse(JsonNull.INSTANCE), "간격");
        // FX12: 시계열이면 시스템 시간대를 버킷 원점으로 넣는다(spec/content README §4.3 "버킷 시간대").
        assertEquals(expected.find("time_zone").orElse(JsonNull.INSTANCE), aggregation.find("time_zone")
                .orElse(JsonNull.INSTANCE), "버킷 시간대");
        Map<String, Json> rest = new LinkedHashMap<>(actual.members());
        rest.remove("time_range");
        Map<String, Json> original = new LinkedHashMap<>(request.members());
        assertEquals(original.keySet(), rest.keySet(), "IR 칸");
        for (String name : original.keySet()) {
            if (!"aggregation".equals(name)) {
                assertEquals(original.get(name), rest.get(name), name);
            }
        }
        Map<String, Json> sentAggregation = new LinkedHashMap<>(aggregation.members());
        Map<String, Json> writtenAggregation = new LinkedHashMap<>(Js.object(request, "aggregation").members());
        sentAggregation.remove("interval");
        writtenAggregation.remove("interval");
        sentAggregation.remove("time_zone");
        assertEquals(writtenAggregation, sentAggregation, "집계의 간격 밖 칸");
    }

    /** ItemView → 골든 모양. */
    static JsonObject view(ItemView view) {
        return switch (view) {
            case ItemView.Stat stat -> JsonObject.builder().put("kind", "stat").put("value", number(stat.value()))
                    .put("previous", number(stat.previous())).build();
            case ItemView.Table table -> JsonObject.builder().put("kind", "table")
                    .put("columns", Js.strings(table.columns().stream().map(ItemView.Column::column).toList()))
                    .put("rows", JsonArray.of(table.values().stream().<Json>map(row -> JsonArray.of(row.stream()
                            .map(Js::scalar).toList())).toList()))
                    .put("rank_changes", table.rankChanges().<Json>map(changes -> JsonArray.of(changes.stream()
                            .map(Js::nullable).toList())).orElse(JsonNull.INSTANCE))
                    .build();
            case ItemView.Series series -> {
                List<Json> lines = new ArrayList<>();
                int last = series.buckets().size() - 1;
                boolean openTail = false;
                for (ItemView.Line line : series.lines()) {
                    JsonObject.Builder nonzero = JsonObject.builder();
                    for (int i = 0; i < series.buckets().size(); i++) {
                        Double value = line.values().get(i);
                        if (value == null) {
                            assertEquals(last, i, "null은 마지막 열린 버킷뿐");
                            openTail = true;
                        } else if (value != 0) {
                            nonzero.put(series.buckets().get(i).toString(), Js.scalar(whole(value)));
                        }
                    }
                    lines.add(JsonObject.builder().put("value", Js.scalar(line.value()))
                            .put("total", Js.scalar(whole(line.total()))).put("nonzero", nonzero.build()).build());
                }
                assertTrue(series.buckets().size() > 0);
                yield JsonObject.builder().put("kind", "series").put("interval", series.interval())
                        .put("bucket_count", series.buckets().size())
                        .put("first_bucket", series.buckets().get(0).toString())
                        .put("last_bucket", series.buckets().get(last).toString())
                        .put("open_tail", openTail).put("lines", JsonArray.of(lines)).build();
            }
        };
    }

    private static Json number(Optional<Double> value) {
        return value.<Json>map(v -> Js.scalar(whole(v))).orElse(JsonNull.INSTANCE);
    }

    /** 골든은 정수로 적는다 — 정수인 수는 long으로 비교한다. */
    private static Object whole(double value) {
        return value == Math.rint(value) ? (Object) (long) value : (Object) value;
    }
}
