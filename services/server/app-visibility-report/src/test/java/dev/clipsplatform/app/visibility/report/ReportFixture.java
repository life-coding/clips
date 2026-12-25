package dev.clipsplatform.app.visibility.report;

// 테스트 공용: 실제 콘텐츠 팩(report.summary 포함)을 펼친 화면, 표시 사전·필드 레지스트리, 기록하는 가짜 질의.

import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.catalog.DisplayDictionaries;
import dev.clipsplatform.data.query.content.ContentBoards;
import dev.clipsplatform.data.query.content.ContentPack;
import dev.clipsplatform.data.query.content.RegisteredDeviceTypes;
import dev.clipsplatform.data.query.fields.FieldRegistry;
import dev.clipsplatform.data.query.fields.SchemaFieldRegistry;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;

final class ReportFixture {

    static final long TENANT = 0;
    static final ZoneId SEOUL = ZoneId.of("Asia/Seoul");

    static final FieldRegistry FIELDS = SchemaFieldRegistry.load();
    static final DisplayDictionaries DICTIONARIES = DisplayDictionaries.load();
    static final ContentBoards BOARDS = new ContentBoards(ContentPack.load(), DICTIONARIES, FIELDS,
            new InMemoryQueryEngine(List.of()).capabilities(), Optional.empty(), RegisteredDeviceTypes.UNKNOWN);

    private ReportFixture() {
    }

    static ReportTemplates templates() {
        return new ReportTemplates(BOARDS::board);
    }

    static ReportTemplates.Template summary() {
        return templates().find("report.summary", TENANT).orElseThrow();
    }

    /** 콘텐츠 화면 ID(구역을 주면 그 구역만). */
    static List<String> boardIds(Optional<String> section) {
        List<String> ids = new ArrayList<>();
        for (var item : Js.array(BOARDS.list(section, TENANT), "items")) {
            Js.text((JsonObject) item, "id").ifPresent(ids::add);
        }
        return ids;
    }

    /** 보고서 구역의 탭 보드들(J39 — report.summary 통합 탭 + 장비 유형 탭). */
    static List<ReportTemplates.Template> reportTemplates() {
        return boardIds(Optional.of("report")).stream().map(id -> templates().find(id, TENANT).orElseThrow()).toList();
    }

    /** 위젯 하나를 펼친 모양: 보고서 탭 보드에서 먼저, 없으면(보고서에서 빠진 위젯) 아무 화면에서. */
    static JsonObject widget(String id) {
        List<String> order = new ArrayList<>(boardIds(Optional.of("report")));
        order.addAll(boardIds(Optional.empty()));
        for (String board : order) {
            Optional<JsonObject> found = BOARDS.board(board, TENANT).flatMap(b -> Js.optionalObject(b, "widgets"))
                    .flatMap(widgets -> Js.optionalObject(widgets, id));
            if (found.isPresent()) {
                return found.get();
            }
        }
        throw new AssertionError("어느 화면에도 위젯이 없다: " + id);
    }

    static Labels labels() {
        return new Labels(FIELDS, DICTIONARIES, SEOUL);
    }

    /** 수식 주입 표본 — 장비가 보낸 공격명 자리에 넣는다(RP-N4). */
    static final String FORMULA = "=HYPERLINK(\"http://attacker.invalid\",\"x\")";

    /**
     * IR 모양에 맞춰 그럴듯한 결과를 만든다: count → 42, group_by → 행 둘(첫 차원에 수식 표본·한글), time_series → 첫 버킷에 행 하나.
     * 지표 칸 이름은 alias 또는 op(IR 결과 칸 규칙).
     */
    static WidgetData.StatsResult sample(JsonObject ir) {
        JsonObject aggregation = Js.object(ir, "aggregation");
        String kind = Js.text(aggregation, "kind").orElseThrow();
        List<String> dimensions = new ArrayList<>(Js.texts(aggregation, "fields"));
        dimensions.addAll(Js.texts(aggregation, "group_by"));
        List<String> metrics = new ArrayList<>();
        List<String> metricFields = new ArrayList<>();
        for (var metric : Js.array(aggregation, "metrics")) {
            JsonObject object = (JsonObject) metric;
            metrics.add(Js.text(object, "alias").orElse(Js.text(object, "op").orElseThrow()));
            metricFields.add(Js.text(object, "field").orElse(""));
        }
        if ("count".equals(kind)) {
            return new WidgetData.StatsResult(List.of("count"), List.of(List.of(42L)), false, Optional.of("1h"));
        }
        List<String> columns = new ArrayList<>();
        if ("time_series".equals(kind)) {
            columns.add("bucket_start");
        }
        columns.addAll(dimensions);
        columns.addAll(metrics);
        String from = Js.text(Js.object(ir, "time_range"), "from").orElseThrow();
        java.time.Instant start = java.time.Instant.parse(from);
        long step = WidgetQuery.intervalMs(Js.text(aggregation, "interval").orElse("1h"));
        String bucket = java.time.Instant.ofEpochMilli(Math.floorDiv(start.toEpochMilli(), step) * step).toString();
        List<List<Object>> rows = new ArrayList<>();
        for (int r = 0; r < 2; r++) {
            List<Object> row = new ArrayList<>();
            if ("time_series".equals(kind)) {
                row.add(bucket);
            }
            for (int d = 0; d < dimensions.size(); d++) {
                row.add(d == 0 ? (r == 0 ? FORMULA : "한글공격") : "값" + r);
            }
            for (int m = 0; m < metrics.size(); m++) {
                String field = metricFields.get(m);
                row.add(field.endsWith("_at") || field.endsWith("_seen") ? from : (Object) (long) (100 - r * 10));
            }
            rows.add(row);
        }
        return new WidgetData.StatsResult(columns, rows, false, Optional.empty());
    }

    /** 부른 IR을 기록하고 정해진 답을 차례로 주는 가짜 질의. 스레드 안전하다(동시 항목 계산이 부른다). */
    static final class RecordingStats implements WidgetRunner.Stats {
        final List<JsonObject> requests = new ArrayList<>();
        private final Function<JsonObject, WidgetData.StatsResult> answer;

        RecordingStats(Function<JsonObject, WidgetData.StatsResult> answer) {
            this.answer = answer;
        }

        @Override
        public synchronized WidgetData.StatsResult run(JsonObject ir) throws QueryException {
            requests.add(ir);
            WidgetData.StatsResult result = answer.apply(ir);
            if (result == null) {
                throw new QueryException("urn:problem:data.query.query-timeout", "가짜 질의 시간 초과");
            }
            return result;
        }
    }
}
