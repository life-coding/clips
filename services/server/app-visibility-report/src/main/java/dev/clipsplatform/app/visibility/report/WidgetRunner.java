package dev.clipsplatform.app.visibility.report;

// 위젯 하나를 질의한다(화면 useWidgetData.ts fetchStats와 같은 차례, report.md §4.2 #3·§4.3):
// ① 간격 고르기(auto_interval — 막대 96·그 밖 360 버킷), ② 지금 기간, 엔진이 간격을 거절하면(unsupported-capability) 사다리 다음 칸으로
// 다시, ③ compare: previous_period면 같은 간격으로 비교 기간 한 번 더 — 비교가 실패해도 지금 값은 낸다("비교 불가", SC-R2).
//
// 보고서가 쓰지 않는 것: 보조 질의(source.inputs — 상위 공격의 행 추이 칸)는 그리지 않아 묻지 않는다. 원천 then·bind·time·기준선이 있는
// 위젯, 검색·장비 상태 원천은 보고서에 아직 없다 — 그런 위젯은 이유와 함께 그 칸만 실패로 둔다(report.md §4.3 안 A "보고서 위젯 종류만").

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 위젯 질의. 상태가 없다. */
final class WidgetRunner {

    /** 통계 질의 한 번(IR → 결과 표). 실행 계층(QueryExecutor)이나 테스트의 가짜가 구현한다. 스레드 안전해야 한다. */
    @FunctionalInterface
    interface Stats {
        WidgetData.StatsResult run(JsonObject ir) throws QueryException;
    }

    /** 보고서가 아직 그리지 못하는 위젯(이유는 사람이 읽는 문장). */
    static final class UnsupportedWidget extends Exception {
        private static final long serialVersionUID = 1L;

        UnsupportedWidget(String reason) {
            super(reason, null, false, false);
        }
    }

    private WidgetRunner() {
    }

    /**
     * @param widget 펼친 위젯(content.yaml Widget)
     * @param compare 비교 기간(RP-D4 — 달력 단위 또는 같은 길이 앞, {@link ReportPeriods#compare})
     * @param zone 시스템 시간대(RP-N9). 시계열 버킷의 원점이다(FX12)
     * @throws QueryException 지금 기간 질의가 실패했다(간격 다시 보내기까지)
     * @throws UnsupportedWidget 보고서가 그리지 못하는 원천이다
     */
    static WidgetData run(JsonObject widget, WidgetQuery.Range range, WidgetQuery.Range compare, java.time.ZoneId zone,
            Stats stats)
            throws QueryException, UnsupportedWidget {
        JsonObject source = Js.object(widget, "source");
        String kind = Js.text(source, "kind").orElse("");
        if (!"stats".equals(kind)) {
            throw new UnsupportedWidget("보고서는 아직 이 원천(" + kind + ")을 그리지 못한다");
        }
        for (String multi : List.of("then", "bind")) {
            if (source.find(multi).filter(value -> value instanceof JsonArray array && array.size() > 0).isPresent()) {
                throw new UnsupportedWidget("보고서는 아직 이어 묻는 질의(" + multi + ")를 그리지 못한다");
            }
        }
        if (source.find("time").filter(value -> value instanceof JsonObject).isPresent()) {
            throw new UnsupportedWidget("보고서는 아직 기준 시각 질의(time)를 그리지 못한다");
        }
        JsonObject request = Js.object(source, "request");
        boolean comparing = Js.text(source, "compare").filter("previous_period"::equals).isPresent();
        Optional<String> written = WidgetQuery.writtenInterval(request);
        boolean auto = source.find("auto_interval").filter(value -> value instanceof JsonBool flag && flag.value())
                .isPresent() && written.isPresent();
        int maxBuckets = "stacked_bar".equals(vizKind(widget)) ? WidgetQuery.MAX_BAR_BUCKETS : WidgetQuery.MAX_BUCKETS;
        Set<String> skip = new HashSet<>();
        Optional<String> interval = auto ? Optional.of(WidgetQuery.pickInterval(range.spanMs(), skip, maxBuckets))
                : written;

        for (int attempt = 0; ; attempt++) {
            JsonObject ir = WidgetQuery.statsIr(request, range, interval, zone);
            WidgetData.StatsResult main;
            try {
                main = stats.run(ir);
            } catch (QueryException e) {
                Optional<String> next = interval.flatMap(WidgetQuery::nextInterval);
                if (auto && ProblemTypes.UNSUPPORTED_CAPABILITY.equals(e.problemType()) && next.isPresent()
                        && attempt < WidgetQuery.MAX_INTERVAL_RETRIES) {
                    // README §4.3: 15m·6h를 엔진이 거절하면 다음 칸으로 올린다(화면과 같은 차례).
                    skip.add(interval.orElseThrow());
                    String picked = WidgetQuery.pickInterval(range.spanMs(), skip, maxBuckets);
                    interval = Optional.of(skip.contains(picked) ? next.get() : picked);
                    continue;
                }
                throw e;
            }
            Optional<List<Map<String, Object>>> previous = Optional.empty();
            if (comparing) {
                try {
                    previous = Optional.of(stats.run(WidgetQuery.statsIr(request, compare, interval, zone)).records());
                } catch (QueryException e) {
                    // 비교 질의 실패는 지금 값을 막지 않는다(SC-R2). 칸에 "비교 불가"를 적는다.
                    previous = Optional.empty();
                }
            }
            return new WidgetData(main.records(), previous, interval.filter(ignored -> isTimeSeries(request)), range,
                    main.truncated(), main.rollupInterval(), zone);
        }
    }

    static String vizKind(JsonObject widget) {
        return widget.find("viz").filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                .flatMap(viz -> viz.find("kind")).filter(JsonString.class::isInstance)
                .map(value -> ((JsonString) value).value()).orElse("");
    }

    private static boolean isTimeSeries(JsonObject request) {
        Optional<Json> aggregation = request.find("aggregation");
        return aggregation.isPresent() && aggregation.get() instanceof JsonObject object && WidgetQuery.isTimeSeries(object);
    }
}
