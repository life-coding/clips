package dev.clipsplatform.app.visibility.report;

// 항목 결과 → 문서 모델(platform-report) (report.md §4.2 #4, RP-R10·RP-R13). 도메인 글자(제목·근거·비교)는 여기서 정한다.
//
// PDF와 xlsx는 같은 숫자의 다른 모양이다: PDF는 이어진 숫자 타일을 한 줄(최대 4개)로 모으고 시계열 계열을 4개 + "기타"로 접는다(화면과 같다),
// xlsx는 항목마다 시트 하나(RP-R13)에 계열을 접지 않는다(숫자를 다시 쓰는 용도).
// 머리(RP-R10): 기간·날 수·시간대·비교 기간·생성 시각·템플릿 판, 다시 만들면 달라질 수 있다는 안내, 만들지 못한 항목 수.

import dev.clipsplatform.platform.report.ReportDocument;
import dev.clipsplatform.platform.report.ReportDocument.Cell;
import dev.clipsplatform.platform.report.ReportDocument.Fact;
import dev.clipsplatform.platform.report.ReportDocument.Section;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalDouble;

/** 문서 만들기. 상태가 없다(Labels는 불변). */
final class ReportBuilder {

    /** PDF 차트에 색을 줄 계열 수. 넘는 계열은 "기타"로 접는다(화면 palette 상위 4개와 같다). */
    static final int CHART_SERIES = 4;

    private static final DateTimeFormatter DAY_LABEL = DateTimeFormatter.ofPattern("MM-dd");
    private static final DateTimeFormatter TIME_LABEL = DateTimeFormatter.ofPattern("MM-dd HH:mm");
    private static final DateTimeFormatter SECOND = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 자료 기준 시각(H39) — RP-R10 문구 "롤업 기준 hh:mm". 날이 바뀐 보고서도 있어 날짜를 함께 적는다. */
    private static final DateTimeFormatter MINUTE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /**
     * 항목 하나의 결과.
     *
     * @param view 숫자(만들었으면)
     * @param error 만들지 못한 이유(사람이 읽는 문장)
     * @param basis 위젯의 {@code basis}({@code rollup}·{@code raw})
     */
    record ItemResult(String widgetId, String title, String question, Optional<String> basis, Optional<ItemView> view,
            Optional<String> error, Optional<String> rollupInterval, boolean truncated) {
    }

    /**
     * 보고서 한 부의 머리 사정.
     *
     * @param templateVersion 콘텐츠 팩 판
     * @param dataAsOf 자료 기준 시각(생성 시각 − store 소비자 지연, H39). 모르면 빈 값
     * @param outages 기간 안 장비 끊김 합계(H39, RP-R10). 기록을 못 읽으면 빈 값
     */
    record Header(String title, String templateId, String templateVersion, WidgetQuery.Range range,
            WidgetQuery.Range compare, Instant generatedAt, Optional<Instant> dataAsOf,
            Optional<dev.clipsplatform.device.registry.DeviceOutages.Totals> outages) {

        /** 자료 기준 시각·끊김을 모르는 머리. */
        Header(String title, String templateId, String templateVersion, WidgetQuery.Range range,
                WidgetQuery.Range compare, Instant generatedAt) {
            this(title, templateId, templateVersion, range, compare, generatedAt, Optional.empty(), Optional.empty());
        }
    }

    /** 만든 두 문서와 메일 본문의 핵심 숫자 줄. */
    record Built(ReportDocument pdf, ReportDocument xlsx, List<String> keyNumbers) {
    }

    private ReportBuilder() {
    }

    static Built build(Header header, List<ItemResult> items, Labels labels) {
        List<String> headerLines = headerLines(header, items, labels);
        List<Fact> conditions = conditions(header, items, labels);
        List<Section> pdfSections = new ArrayList<>();
        List<Section> xlsxSections = new ArrayList<>();
        List<ReportDocument.Tile> pendingTiles = new ArrayList<>();
        List<String> keyNumbers = new ArrayList<>();
        for (ItemResult item : items) {
            if (item.view().isPresent() && item.view().get() instanceof ItemView.Stat stat) {
                ReportDocument.Tile tile = tile(item, stat, labels);
                pendingTiles.add(tile);
                keyNumbers.add(item.title() + ": " + tile.valueText() + (stat.comparing() ? " (" + tile.comparison() + ")"
                        : ""));
                xlsxSections.add(new Section(item.title(), item.question(), notes(item),
                        new ReportDocument.Tiles(List.of(tile))));
                continue;
            }
            flushTiles(pdfSections, pendingTiles);
            ReportDocument.Body pdfBody;
            ReportDocument.Body xlsxBody;
            if (item.view().isEmpty()) {
                pdfBody = new ReportDocument.Message("이 항목을 만들지 못했다 — " + item.error().orElse("이유를 모른다"));
                xlsxBody = pdfBody;
            } else if (item.view().get() instanceof ItemView.Table table) {
                pdfBody = table(table, labels);
                xlsxBody = pdfBody;
            } else {
                ItemView.Series series = (ItemView.Series) item.view().get();
                pdfBody = chart(series, labels, true);
                xlsxBody = chart(series, labels, false);
            }
            pdfSections.add(new Section(item.title(), item.question(), notes(item), pdfBody));
            xlsxSections.add(new Section(item.title(), item.question(), notes(item), xlsxBody));
        }
        flushTiles(pdfSections, pendingTiles);
        return new Built(new ReportDocument(header.title(), headerLines, conditions, pdfSections),
                new ReportDocument(header.title(), headerLines, conditions, xlsxSections), keyNumbers);
    }

    private static void flushTiles(List<Section> sections, List<ReportDocument.Tile> tiles) {
        if (!tiles.isEmpty()) {
            sections.add(new Section("핵심 숫자", "", List.of(), new ReportDocument.Tiles(List.copyOf(tiles))));
            tiles.clear();
        }
    }

    private static List<String> headerLines(Header header, List<ItemResult> items, Labels labels) {
        List<String> lines = new ArrayList<>();
        lines.add("기간 " + ReportPeriods.describe(header.range(), labels.zone()) + days(header.range(), labels)
                + " · 시간대 " + labels.zone().getId());
        lines.add("비교 기간 " + ReportPeriods.describe(header.compare(), labels.zone()) + days(header.compare(), labels)
                + " — 지난 기간 대비 숫자의 기준");
        lines.add("생성 " + SECOND.format(header.generatedAt().atZone(labels.zone())) + " · 템플릿 " + header.templateId()
                + " 판 " + header.templateVersion());
        lines.add(freshness(header, labels));
        lines.add(outages(header, labels));
        lines.add("숫자는 만든 때의 저장소 기준이다. 늦게 들어온 로그나 보관 기간이 지난 원본 때문에 다시 만들면 달라질 수 있다.");
        // "쓸 수 없는" 항목(필요한 기능·기록이 없는 구성)은 만들다 실패한 것이 아니다 — 생성기의 실패 수와 같게 센다.
        long failed = items.stream().filter(item -> item.view().isEmpty()
                && !item.error().filter(ReportGenerator.UNAVAILABLE::equals).isPresent()).count();
        if (failed > 0) {
            lines.add("만들지 못한 항목 " + failed + "개 — 그 칸에 이유를 적었다.");
        }
        return lines;
    }

    /**
     * 자료 기준 줄(RP-R10, MG PA-5): 롤업은 원본 INSERT 때 함께 채워지므로 롤업·원본 모두 "생성 시각 − 저장 지연"까지 반영돼 있다.
     * 기간 끝이 그보다 이르면 기간 전체가 저장된 뒤 만든 것이다.
     */
    static String freshness(Header header, Labels labels) {
        if (header.dataAsOf().isEmpty()) {
            return "자료 기준 시각을 모른다(저장 지연 지표가 없다) — 기간 끝 무렵 숫자는 모자랄 수 있다.";
        }
        Instant asOf = header.dataAsOf().get();
        String at = MINUTE.format(asOf.atZone(labels.zone()));
        if (!header.range().to().isAfter(asOf)) {
            return "자료 기준 " + at + " — 기간 끝까지 저장된 뒤 만들었다.";
        }
        long seconds = Math.max(0, Duration.between(asOf, header.generatedAt()).toSeconds());
        String delay = seconds < 60 ? "1분 안" : "최대 " + ((seconds + 59) / 60) + "분";
        return "롤업 기준 " + at + "(" + delay + " 지연) — 그 뒤 로그는 숫자에 없다.";
    }

    /**
     * 수신 끊김 줄(RP-R10): "기간 안 n대 수신 끊김(합계 h시간)". 기록을 시작하기 전 구간이 기간에 있으면 그렇다고 적는다 — 그 앞은
     * 모른다(device-registry.yaml recorded_since).
     */
    static String outages(Header header, Labels labels) {
        if (header.outages().isEmpty()) {
            return "수신 끊김 기록을 읽지 못했다.";
        }
        var totals = header.outages().get();
        String since = totals.recordedSince().filter(at -> at.isAfter(header.range().from()))
                .map(at -> " — 끊김 기록은 " + MINUTE.format(at.atZone(labels.zone())) + "부터다").orElse("");
        if (totals.deviceCount() == 0) {
            return "기간 안 수신 끊김 없음" + since + ".";
        }
        return "기간 안 " + totals.deviceCount() + "대 수신 끊김(합계 " + duration(totals.totalSeconds()) + ")" + since + ".";
    }

    /** 끊긴 시간: 1시간 미만은 분, 그 위는 시간(소수 한 자리). */
    static String duration(long seconds) {
        if (seconds < 3600) {
            return Math.max(1, (seconds + 59) / 60) + "분";
        }
        long tenths = Math.round(seconds / 360.0); // 0.1시간 단위
        return (tenths % 10 == 0 ? String.valueOf(tenths / 10) : (tenths / 10) + "." + (tenths % 10)) + "시간";
    }

    private static String days(WidgetQuery.Range range, Labels labels) {
        return ReportPeriods.dayCount(range, labels.zone()).map(n -> " (" + n + "일)").orElse("");
    }

    private static List<Fact> conditions(Header header, List<ItemResult> items, Labels labels) {
        List<Fact> facts = new ArrayList<>();
        facts.add(new Fact("템플릿", header.templateId()));
        facts.add(new Fact("템플릿 판", header.templateVersion()));
        facts.add(new Fact("기간 [시작, 끝)", labels.time(header.range().from()) + " ~ " + labels.time(header.range().to())));
        facts.add(new Fact("시간대", labels.zone().getId()));
        facts.add(new Fact("비교 기간 [시작, 끝)", labels.time(header.compare().from()) + " ~ "
                + labels.time(header.compare().to())));
        facts.add(new Fact("생성 시각", SECOND.format(header.generatedAt().atZone(labels.zone()))));
        facts.add(new Fact("수신 끊김", outages(header, labels)));
        facts.add(new Fact("자료 기준 시각", header.dataAsOf()
                .map(at -> SECOND.format(at.atZone(labels.zone()))).orElse("모른다")));
        for (ItemResult item : items) {
            facts.add(new Fact("항목: " + item.title(), String.join(" · ", notes(item))
                    + item.error().map(reason -> " · 만들지 못함 — " + reason).orElse("")));
        }
        return facts;
    }

    /** 근거 표시(RP-R10): 롤업/원본(+롤업 단위), 잘림. */
    static List<String> notes(ItemResult item) {
        List<String> notes = new ArrayList<>();
        if (item.rollupInterval().isPresent()) {
            notes.add("롤업(" + item.rollupInterval().get() + ")에서 — 가장 최근 구간은 아직 덜 모였을 수 있다");
        } else if (item.basis().filter("raw"::equals).isPresent()) {
            notes.add("원본에서");
        } else if (item.basis().filter("rollup"::equals).isPresent() && item.view().isPresent()) {
            notes.add("롤업 우선 — 이번에는 원본에서 답했다");
        }
        if (item.truncated()) {
            notes.add("잘림 — 상한까지만 담았다");
        }
        return notes;
    }

    private static ReportDocument.Tile tile(ItemResult item, ItemView.Stat stat, Labels labels) {
        String comparison = stat.comparing() ? labels.comparison(stat.value(), stat.previous(), stat.unit()) : "";
        return new ReportDocument.Tile(item.title(), toOptional(stat.value()), labels.number(stat.value(), stat.unit()),
                toOptional(stat.previous()), comparison);
    }

    private static OptionalDouble toOptional(Optional<Double> value) {
        return value.map(OptionalDouble::of).orElse(OptionalDouble.empty());
    }

    private static ReportDocument.Table table(ItemView.Table table, Labels labels) {
        List<ReportDocument.Column> columns = new ArrayList<>();
        for (ItemView.Column column : table.columns()) {
            columns.add(new ReportDocument.Column(column.label(), column.numeric(), column.numeric() ? 1 : 2));
        }
        if (table.rankChanges().isPresent()) {
            columns.add(new ReportDocument.Column("변화", false, 1));
        }
        List<List<Cell>> rows = new ArrayList<>();
        for (int r = 0; r < table.values().size(); r++) {
            List<Object> values = table.values().get(r);
            List<Cell> cells = new ArrayList<>();
            for (int c = 0; c < table.columns().size(); c++) {
                cells.add(cell(table.columns().get(c), values.get(c), labels));
            }
            if (table.rankChanges().isPresent()) {
                cells.add(Cell.text(table.rankChanges().get().get(r).orElse("")));
            }
            rows.add(cells);
        }
        return new ReportDocument.Table(columns, rows, table.truncated());
    }

    /** shape.ts cellOf: 시각 칸, 단위 있는 수 칸, 나머지는 사전 이름 또는 글자. */
    private static Cell cell(ItemView.Column column, Object value, Labels labels) {
        if (column.unit().filter("timestamp"::equals).isPresent()) {
            Optional<Instant> at = Labels.instant(value);
            return at.map(instant -> Cell.time(ReportPeriods.local(instant, labels.zone()), labels.time(instant)))
                    .orElse(Cell.text(value == null ? "" : String.valueOf(value)));
        }
        Optional<Double> number = ItemShaper.numeric(value);
        if (column.numeric() && number.isPresent()) {
            return Cell.number(number.get(), labels.number(number, column.unit().orElseThrow()));
        }
        if (value == null) {
            return Cell.empty();
        }
        return Cell.text(labels.label(column.column(), value));
    }

    private static ReportDocument.TimeChart chart(ItemView.Series series, Labels labels, boolean fold) {
        List<LocalDateTime> buckets = new ArrayList<>();
        List<String> bucketLabels = new ArrayList<>();
        boolean daily = WidgetQuery.intervalMs(series.interval()) >= Duration.ofDays(1).toMillis();
        for (Instant bucket : series.buckets()) {
            LocalDateTime local = ReportPeriods.local(bucket, labels.zone());
            buckets.add(local);
            bucketLabels.add((daily ? DAY_LABEL : TIME_LABEL).format(local));
        }
        List<ReportDocument.Series> lines = new ArrayList<>();
        List<ItemView.Line> sorted = series.lines();
        int keep = fold ? Math.min(CHART_SERIES, sorted.size()) : sorted.size();
        for (int i = 0; i < keep; i++) {
            ItemView.Line line = sorted.get(i);
            String name = series.seriesColumn().map(column -> labels.label(column, line.value()))
                    .orElse(series.measureLabel());
            lines.add(new ReportDocument.Series(name, line.values()));
        }
        if (fold && sorted.size() > keep) {
            List<Double> other = new ArrayList<>();
            for (int b = 0; b < series.buckets().size(); b++) {
                Double sum = null;
                for (ItemView.Line line : sorted.subList(keep, sorted.size())) {
                    Double value = line.values().get(b);
                    if (value != null) {
                        sum = (sum == null ? 0 : sum) + value;
                    }
                }
                other.add(sum);
            }
            lines.add(new ReportDocument.Series("기타", other));
        }
        ReportDocument.ChartKind kind = "stacked_bar".equals(series.kind()) ? ReportDocument.ChartKind.STACKED_BAR
                : ReportDocument.ChartKind.LINE;
        return new ReportDocument.TimeChart(kind, buckets, bucketLabels, lines, unitWord(series.unit()));
    }

    private static String unitWord(String unit) {
        return switch (unit) {
            case "count" -> "건";
            case "bytes" -> "바이트";
            case "percent" -> "%";
            default -> unit;
        };
    }
}
