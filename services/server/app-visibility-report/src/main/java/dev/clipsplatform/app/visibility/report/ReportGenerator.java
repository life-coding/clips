package dev.clipsplatform.app.visibility.report;

// 보고서 한 부의 숫자 만들기 (report.md §4.2 #3·#4): 켠 항목마다 위젯 질의(동시 4개까지 — RP-N2) → 모양 맞추기 → 문서 모델.
// 항목 하나가 실패하면 그 칸에 이유를 넣고 나머지는 계속한다(일부 성공). 질의가 전부 실패하면 호출자가 실패로 적는다.
// 파일·DB·메일을 모른다 — 테스트가 가짜 질의로 끝까지 돌린다.

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.device.registry.DeviceOutages;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/** 숫자 만들기. 스레드 안전하다(부를 때마다 자기 실행기를 만든다). */
final class ReportGenerator {

    private static final System.Logger LOG = System.getLogger(ReportGenerator.class.getName());

    /**
     * 만든 결과.
     *
     * @param built 두 문서와 메일 핵심 숫자
     * @param items 항목별 결과(만들지 못한 이유 포함)
     * @param attempted 질의한 항목 수(쓸 수 없는 항목·끈 항목 제외). 0보다 크고 모두 실패면 생성 실패다
     */
    record Generated(ReportBuilder.Built built, List<ReportBuilder.ItemResult> items, int attempted, int failed) {

        Generated {
            items = List.copyOf(items);
        }

        boolean allFailed() {
            return attempted > 0 && failed == attempted;
        }
    }

    private final Labels labels;
    private final int parallel;
    private final Clock clock;

    /** store 소비자 지연. 머리의 자료 기준 시각(= 생성 시각 − 지연)을 만든다(H39, RP-R10). */
    private final java.util.function.Supplier<Optional<java.time.Duration>> storeLag;

    ReportGenerator(Labels labels, int parallel, Clock clock) {
        this(labels, parallel, clock, Optional::empty);
    }

    /** 기간 → 장비 끊김 합계(H39, RP-R10). 기록이 없는 구성(PostgreSQL 없음·시험)은 빈 값을 돌려준다. */
    @FunctionalInterface
    interface Outages {
        Optional<DeviceOutages.Totals> totals(WidgetQuery.Range range);
    }

    private final Outages outages;

    ReportGenerator(Labels labels, int parallel, Clock clock,
            java.util.function.Supplier<Optional<java.time.Duration>> storeLag) {
        this(labels, parallel, clock, storeLag, NO_OUTAGES);
    }

    /** 끊김 기록이 없는 구성(PostgreSQL 없음·시험). 그 항목은 실패가 아니라 "쓸 수 없음"이다. */
    static final Outages NO_OUTAGES = range -> Optional.empty();

    ReportGenerator(Labels labels, int parallel, Clock clock,
            java.util.function.Supplier<Optional<java.time.Duration>> storeLag, Outages outages) {
        this(labels, parallel, clock, storeLag, outages, NO_ALERT_SUMMARIES);
    }

    /**
     * 기간 → 기간 알람 요약(FX12, 콘텐츠 원천 alert_summary — 화면의 GET /api/v1/alerts/summary와 같은 계산). 스레드 안전해야 한다.
     * 알람 저장소를 읽지 못하면 {@link dev.clipsplatform.data.alerting.AlertingStorageException}을 던진다.
     */
    @FunctionalInterface
    interface AlertSummaries {
        dev.clipsplatform.data.alerting.AlertPeriodSummary summarize(WidgetQuery.Range range);
    }

    /** 알람 모듈이 없는 구성(시험). 그 항목은 실패가 아니라 "쓸 수 없음"이다. */
    static final AlertSummaries NO_ALERT_SUMMARIES = range -> {
        throw new IllegalStateException("기간 알람 요약이 꽂히지 않았다");
    };

    private final AlertSummaries alertSummaries;

    ReportGenerator(Labels labels, int parallel, Clock clock,
            java.util.function.Supplier<Optional<java.time.Duration>> storeLag, Outages outages,
            AlertSummaries alertSummaries) {
        this.alertSummaries = alertSummaries;
        this.labels = labels;
        this.parallel = parallel;
        this.clock = clock;
        this.storeLag = storeLag;
        this.outages = outages;
    }

    /**
     * @param disabled 끈 항목(위젯 id)
     * @param cancelled 취소를 묻는 함수. 참이면 남은 항목을 묻지 않는다
     * @throws InterruptedException 기다리는 중 끊겼다
     */
    Generated generate(ReportTemplates.Template template, WidgetQuery.Range range, Set<String> disabled,
            WidgetRunner.Stats stats, java.util.function.BooleanSupplier cancelled) throws InterruptedException {
        WidgetQuery.Range compare = ReportPeriods.compare(range, labels.zone());
        Instant generatedAt = clock.instant();
        // 질의 전에 잰다 — 항목들이 읽는 자료는 적어도 이 시각까지 저장된 것이다(질의 중에 더 들어올 수 있어 보수적이다).
        Optional<Instant> dataAsOf = storeLag.get().map(generatedAt::minus);
        // 끊김 합계는 보고서 하나에 한 번 묻는다 — 머리와 device_outages 항목이 같은 값을 쓴다(RP-R12).
        Optional<DeviceOutages.Totals> outageTotals = outageTotals(range);
        List<JsonObject> widgets = template.widgets().stream()
                .filter(widget -> !disabled.contains(Js.text(widget, "id").orElse(""))).toList();
        List<Future<ReportBuilder.ItemResult>> futures = new ArrayList<>();
        // 보고서 하나 안의 동시 질의 상한(RP-N2): 항목 하나가 지금 기간 → 비교 기간을 차례로 묻는다. 스레드 수 = 동시 질의 수다.
        ExecutorService pool = Executors.newFixedThreadPool(parallel, Thread.ofVirtual().name("report-item-", 0).factory());
        try {
            for (JsonObject widget : widgets) {
                futures.add(pool.submit(() -> cancelled.getAsBoolean() ? skipped(widget)
                        : item(widget, range, compare, stats, outageTotals)));
            }
            List<ReportBuilder.ItemResult> items = new ArrayList<>();
            for (Future<ReportBuilder.ItemResult> future : futures) {
                try {
                    items.add(future.get());
                } catch (ExecutionException e) {
                    // item()은 예외를 결과로 바꾼다 — 여기 오는 것은 프로그램 오류다. 그 칸만 실패로 두고 계속한다.
                    LOG.log(System.Logger.Level.WARNING, "보고서 항목 계산 중 예기치 않은 오류: {0}",
                            e.getCause() == null ? "-" : e.getCause().getClass().getName());
                    items.add(new ReportBuilder.ItemResult("unknown", "알 수 없는 항목", "", Optional.empty(),
                            Optional.empty(), Optional.of("내부 오류"), Optional.empty(), false));
                }
            }
            int attempted = (int) items.stream().filter(item -> !item.error().filter(UNAVAILABLE::equals).isPresent())
                    .count();
            int failed = (int) items.stream().filter(item -> item.view().isEmpty()
                    && !item.error().filter(UNAVAILABLE::equals).isPresent()).count();
            ReportBuilder.Header header = new ReportBuilder.Header(template.title(), template.id(), template.version(),
                    range, compare, generatedAt, dataAsOf, outageTotals);
            return new Generated(ReportBuilder.build(header, items, labels), items, attempted, failed);
        } finally {
            pool.shutdownNow();
        }
    }

    /** 쓸 수 없는 항목(콘텐츠 availability unavailable)의 이유. 생성 실패로 세지 않는다. */
    static final String UNAVAILABLE = "이 항목은 지금 쓸 수 없다(필요한 필드·기능이 없다)";

    private Optional<DeviceOutages.Totals> outageTotals(WidgetQuery.Range range) {
        try {
            return outages.totals(range);
        } catch (dev.clipsplatform.device.registry.RegistryStorageException e) {
            // 끊김 기록을 못 읽어도 보고서는 만든다 — 머리에 "모른다"로 적고 그 항목만 실패로 둔다.
            LOG.log(System.Logger.Level.WARNING, "장비 끊김 기록을 읽지 못했다: {0}", e.getClass().getName());
            return Optional.empty();
        }
    }

    private ReportBuilder.ItemResult item(JsonObject widget, WidgetQuery.Range range, WidgetQuery.Range compare,
            WidgetRunner.Stats stats, Optional<DeviceOutages.Totals> outageTotals) {
        String id = Js.text(widget, "id").orElse("unknown");
        String title = Js.text(widget, "title").orElse(id);
        String question = Js.text(widget, "question").orElse("");
        Optional<String> basis = Js.text(widget, "basis");
        boolean available = Js.optionalObject(widget, "availability").flatMap(a -> Js.text(a, "state"))
                .filter("unavailable"::equals).isEmpty();
        if (!available) {
            return new ReportBuilder.ItemResult(id, title, question, basis, Optional.empty(), Optional.of(UNAVAILABLE),
                    Optional.empty(), false);
        }
        boolean alertSummary = sourceKind(widget).filter(ALERT_SUMMARY::equals).isPresent();
        if (isOutages(widget) && outages == NO_OUTAGES || alertSummary && alertSummaries == NO_ALERT_SUMMARIES) {
            return new ReportBuilder.ItemResult(id, title, question, basis, Optional.empty(), Optional.of(UNAVAILABLE),
                    Optional.empty(), false);
        }
        try {
            WidgetData data = isOutages(widget) ? outageData(widget, range, outageTotals)
                    : alertSummary ? alertSummaryData(widget, range, compare, alertSummaries, labels.zone())
                    : WidgetRunner.run(widget, range, compare, labels.zone(), stats);
            ItemView view = ItemShaper.shape(widget, data);
            return new ReportBuilder.ItemResult(id, title, question, basis, Optional.of(view), Optional.empty(),
                    data.rollupInterval(), data.truncated());
        } catch (QueryException e) {
            return new ReportBuilder.ItemResult(id, title, question, basis, Optional.empty(), Optional.of(reason(e)),
                    Optional.empty(), false);
        } catch (WidgetRunner.UnsupportedWidget e) {
            return new ReportBuilder.ItemResult(id, title, question, basis, Optional.empty(),
                    Optional.of(e.getMessage()), Optional.empty(), false);
        } catch (dev.clipsplatform.data.alerting.AlertingStorageException e) {
            // 알람 저장소를 못 읽어도 보고서는 만든다 — 그 칸만 실패(RP-R9 "일부 성공"). 원인 메시지는 넣지 않는다(내부 정보).
            LOG.log(System.Logger.Level.WARNING, "기간 알람 요약을 읽지 못했다: {0}", e.getClass().getName());
            return new ReportBuilder.ItemResult(id, title, question, basis, Optional.empty(),
                    Optional.of("알람 저장소를 읽을 수 없다"), Optional.empty(), false);
        }
    }

    private static Optional<String> sourceKind(JsonObject widget) {
        return Js.optionalObject(widget, "source").flatMap(source -> Js.text(source, "kind"));
    }

    /** 기간 알람 요약 원천 이름(spec/content/widget.schema.json AlertSummarySource). */
    static final String ALERT_SUMMARY = "alert_summary";

    /**
     * 원천 alert_summary → 한 행(칸 이름은 alerting.yaml AlertPeriodSummary — 화면과 같다). {@code compare: previous_period}면 비교 기간도
     * 한 번 더 — 비교가 실패해도 지금 값은 낸다(SC-R2, stats 원천과 같다). 같은 보고서 안 네 타일이 같은 기간을 따로 묻는다 — 알람 표
     * 하나를 색인으로 세는 가벼운 질의라 묶지 않는다.
     */
    static WidgetData alertSummaryData(JsonObject widget, WidgetQuery.Range range, WidgetQuery.Range compare,
            AlertSummaries alertSummaries, java.time.ZoneId zone) {
        List<java.util.Map<String, Object>> rows = List.of(summaryRow(alertSummaries.summarize(range)));
        Optional<List<java.util.Map<String, Object>>> previous = Optional.empty();
        if (Js.optionalObject(widget, "source").flatMap(source -> Js.text(source, "compare"))
                .filter("previous_period"::equals).isPresent()) {
            try {
                previous = Optional.of(List.of(summaryRow(alertSummaries.summarize(compare))));
            } catch (dev.clipsplatform.data.alerting.AlertingStorageException e) {
                // 비교 실패는 지금 값을 막지 않는다 — 칸에 "비교 불가".
                previous = Optional.empty();
            }
        }
        return new WidgetData(rows, previous, Optional.empty(), range, false, Optional.empty(), zone);
    }

    private static java.util.Map<String, Object> summaryRow(dev.clipsplatform.data.alerting.AlertPeriodSummary summary) {
        java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
        row.put("raised", summary.raised());
        row.put("resolved", summary.resolved());
        row.put("open_at_end", summary.openAtEnd());
        row.put("mean_resolve_seconds", summary.meanResolveSeconds().isPresent()
                ? summary.meanResolveSeconds().getAsDouble() : null);
        return row;
    }

    private static boolean isOutages(JsonObject widget) {
        return Js.optionalObject(widget, "source").flatMap(source -> Js.text(source, "kind"))
                .filter(DEVICE_OUTAGES::equals).isPresent();
    }

    /** 원천 device_outages(content.yaml DeviceOutagesWidgetSource) → 표 행. 칸 이름은 device-registry.yaml DeviceOutage. */
    private static WidgetData outageData(JsonObject widget, WidgetQuery.Range range,
            Optional<DeviceOutages.Totals> totals) throws WidgetRunner.UnsupportedWidget {
        if (totals.isEmpty()) {
            throw new WidgetRunner.UnsupportedWidget("장비 끊김 기록을 읽을 수 없다");
        }
        long limit = Js.optionalObject(widget, "source").flatMap(source -> Js.optionalObject(source, "query"))
                .flatMap(query -> query.find("limit")).filter(dev.clipsplatform.data.query.json.JsonNumber.class::isInstance)
                .map(value -> ((dev.clipsplatform.data.query.json.JsonNumber) value).longValue()).orElse(100L);
        List<java.util.Map<String, Object>> rows = new ArrayList<>();
        for (DeviceOutages.DeviceTotal device : totals.get().devices()) {
            if (rows.size() >= limit) {
                break;
            }
            java.util.Map<String, Object> row = new java.util.LinkedHashMap<>();
            row.put("device_id", device.deviceId());
            row.put("name", device.name());
            row.put("device_type_code", device.deviceTypeCode());
            row.put("outage_seconds", device.outageSeconds());
            row.put("outages", (long) device.outages());
            row.put("open", device.open());
            rows.add(row);
        }
        return new WidgetData(rows, Optional.empty(), Optional.empty(), range,
                totals.get().devices().size() > limit, Optional.empty(), java.time.ZoneOffset.UTC);
    }

    /** 장비 끊긴 시간 원천 이름(spec/content/widget.schema.json DeviceOutagesSource). */
    static final String DEVICE_OUTAGES = "device_outages";

    private static ReportBuilder.ItemResult skipped(JsonObject widget) {
        String id = Js.text(widget, "id").orElse("unknown");
        return new ReportBuilder.ItemResult(id, Js.text(widget, "title").orElse(id), "", Js.text(widget, "basis"),
                Optional.empty(), Optional.of("취소했다"), Optional.empty(), false);
    }

    /** 실패 이유(사람이 읽는 문장 — RP-R9). 엔진 메시지는 넣지 않는다(내부 정보·입력이 섞일 수 있다). */
    static String reason(QueryException e) {
        String type = e.problemType();
        if (e instanceof dev.clipsplatform.data.query.QueryTimeoutException || type.endsWith(".query-timeout")
                || type.endsWith("timeout")) {
            return "질의 시간 초과";
        }
        if (ProblemTypes.UNSUPPORTED_CAPABILITY.equals(type)) {
            return "저장소 엔진이 이 질의를 받지 않는다";
        }
        if (type.endsWith("service-unavailable")) {
            return "저장소에 연결할 수 없다";
        }
        int at = type.lastIndexOf(':');
        return "질의 실패(" + (at < 0 ? type : type.substring(at + 1)) + ")";
    }
}
