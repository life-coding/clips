package dev.clipsplatform.app.visibility.report;

// 생성 e2e(작업 H38 할 일 5): 실제 보고서 화면(report.summary, R2: 장비 유형 탭 보고서) + 가짜 질의 결과 → 문서 → PDF·xlsx 바이트.
// 한글 글꼴이 들어갔나, 장비 문자열의 수식이 xlsx에서 막혔나, 항목 하나가 실패하면 그 칸만 이유로 남나, 동시 질의 4개 이하인가.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.platform.report.PdfRenderer;
import dev.clipsplatform.platform.report.RenderLimits;
import dev.clipsplatform.platform.report.XlsxRenderer;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

class ReportGenerationTest {

    private static final WidgetQuery.Range WEEK = new WidgetQuery.Range(Instant.parse("2026-12-20T15:00:00Z"),
            Instant.parse("2026-12-27T15:00:00Z"));
    private static final Clock CLOCK = Clock.fixed(Instant.parse("2026-12-28T00:00:05Z"), ZoneOffset.UTC);

    @Test
    @DisplayName("보안 요약 한 주: PDF에 한글이 글자로, xlsx에 수식 없이 — 한 항목 실패는 그 칸만")
    void weeklySummary(@TempDir Path dir) throws Exception {
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger peak = new AtomicInteger();
        ReportFixture.RecordingStats stats = new ReportFixture.RecordingStats(ir -> {
            int now = inFlight.incrementAndGet();
            peak.accumulateAndGet(now, Math::max);
            try {
                Thread.sleep(5);
                // 상위 표적만 실패시킨다 — 이유가 그 칸에 남고 나머지는 만든다(일부 성공).
                boolean targets = ir.toJson().contains("\"dst_ip\"");
                return targets ? null : ReportFixture.sample(ir);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            } finally {
                inFlight.decrementAndGet();
            }
        });
        ReportGenerator generator = new ReportGenerator(ReportFixture.labels(), 4, CLOCK, java.util.Optional::empty,
                ReportGenerator.NO_OUTAGES, ALERTS);
        ReportGenerator.Generated generated = generator.generate(ReportFixture.summary(), WEEK, Set.of(), stats,
                () -> false);

        assertTrue(peak.get() <= 4, "보고서 하나 안의 동시 질의 4개 이하(RP-N2): " + peak.get());
        assertEquals(1, generated.failed(), "상위 표적 하나만 실패");
        assertFalse(generated.allFailed());
        ReportBuilder.ItemResult failed = generated.items().stream().filter(item -> item.view().isEmpty()).findFirst()
                .orElseThrow();
        assertEquals("report.top_targets", failed.widgetId());
        assertEquals("질의 시간 초과", failed.error().orElseThrow());
        assertTrue(generated.built().keyNumbers().get(0).startsWith("차단: 42"), generated.built().keyNumbers().toString());

        ByteArrayOutputStream pdf = new ByteArrayOutputStream();
        new PdfRenderer(RenderLimits.defaults()).render(generated.built().pdf(), pdf);
        try (PDDocument document = Loader.loadPDF(pdf.toByteArray())) {
            String text = new PDFTextStripper().getText(document);
            assertTrue(text.contains("보안 요약"), "제목");
            assertTrue(text.contains("기간 2026-12-21 ~ 2026-12-27 (7일) · 시간대 Asia/Seoul"), "머리 기간·시간대(RP-R10)");
            assertTrue(text.contains("비교 기간 2026-12-14 ~ 2026-12-20"), "비교 기간");
            assertTrue(text.contains("이 항목을 만들지 못했다 — 질의 시간 초과"), "실패한 칸의 이유");
            assertTrue(text.contains("한글공격"), "장비 문자열은 글자 그대로");
            assertTrue(text.contains("만들지 못한 항목 1개"));
        }

        ByteArrayOutputStream xlsx = new ByteArrayOutputStream();
        new XlsxRenderer(RenderLimits.defaults()).render(generated.built().xlsx(), xlsx);
        Path file = dir.resolve("r.xlsx");
        Files.write(file, xlsx.toByteArray());
        StringBuilder sheets = new StringBuilder();
        try (var zip = new java.util.zip.ZipFile(file.toFile())) {
            for (var entry : java.util.Collections.list(zip.entries())) {
                try (var in = zip.getInputStream(entry)) {
                    String xml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                    if (entry.getName().startsWith("xl/worksheets/")) {
                        assertFalse(xml.contains("<f>") || xml.contains("<f "), entry.getName() + "에 수식");
                    }
                    // 글자는 시트 또는 공유 문자열 표(sharedStrings.xml)에 있다.
                    sheets.append(xml);
                }
            }
            int sheetCount = (int) java.util.Collections.list(zip.entries()).stream()
                    .filter(entry -> entry.getName().startsWith("xl/worksheets/sheet")).count();
            assertEquals(1 + ReportFixture.summary().widgets().size(), sheetCount, "조건 + 항목마다 시트(RP-R13)");
        }
        // fastexcel은 따옴표를 &quot;, '를 &apos;로 쓴다. 수식 표본이 '로 시작하는 글자로만 들어 있다.
        String all = sheets.toString().replace("&quot;", "\"").replace("&apos;", "'");
        assertTrue(all.contains("'=HYPERLINK("), "수식 주입 방지(RP-N4)");
        assertFalse(all.contains(">=HYPERLINK("));
    }

    /** 기간 알람 요약 가짜(FX12): 이번 주 생김 12·해결 9·끝에 남음 5·평균 5400초, 지난주 생김 8·해결 8·끝에 남음 2·평균 7200초. */
    private static final ReportGenerator.AlertSummaries ALERTS = range -> range.from().equals(WEEK.from())
            ? new dev.clipsplatform.data.alerting.AlertPeriodSummary(range.from(), range.to(), 12, 9, 5,
                    java.util.OptionalDouble.of(5400))
            : new dev.clipsplatform.data.alerting.AlertPeriodSummary(range.from(), range.to(), 8, 8, 2,
                    java.util.OptionalDouble.of(7200));

    @Test
    @DisplayName("FX12 기간 알람 요약: 보안 요약의 네 타일이 PDF와 xlsx에 같은 숫자로 — 생김 12·해결 9·끝에 남음 5·평균 1.5시간(5400초)")
    void alertSummaryTilesInPdfAndXlsx(@TempDir Path dir) throws Exception {
        ReportFixture.RecordingStats stats = new ReportFixture.RecordingStats(ReportFixture::sample);
        ReportGenerator generator = new ReportGenerator(ReportFixture.labels(), 4, CLOCK, java.util.Optional::empty,
                ReportGenerator.NO_OUTAGES, ALERTS);
        ReportGenerator.Generated generated = generator.generate(ReportFixture.summary(), WEEK, Set.of(), stats,
                () -> false);
        java.util.Map<String, ItemView.Stat> tiles = new java.util.HashMap<>();
        for (ReportBuilder.ItemResult item : generated.items()) {
            if (item.widgetId().startsWith("report.alerts_")) {
                tiles.put(item.widgetId(), (ItemView.Stat) item.view().orElseThrow(() -> new AssertionError(item.error())));
            }
        }
        assertEquals(java.util.Optional.of(12.0), tiles.get("report.alerts_raised").value());
        assertEquals(java.util.Optional.of(8.0), tiles.get("report.alerts_raised").previous());
        assertEquals(java.util.Optional.of(9.0), tiles.get("report.alerts_resolved").value());
        assertEquals(java.util.Optional.of(5.0), tiles.get("report.alerts_open_at_end").value());
        assertEquals(java.util.Optional.of(5400.0), tiles.get("report.alerts_mean_resolve").value());

        ByteArrayOutputStream pdf = new ByteArrayOutputStream();
        new PdfRenderer(RenderLimits.defaults()).render(generated.built().pdf(), pdf);
        try (PDDocument document = Loader.loadPDF(pdf.toByteArray())) {
            String text = new PDFTextStripper().getText(document);
            for (String expected : java.util.List.of("생긴 알람", "해결한 알람", "기간 끝 미처리", "평균 처리 시간", "1.5시간")) {
                assertTrue(text.contains(expected), expected + " — PDF: " + text);
            }
        }
        ByteArrayOutputStream xlsx = new ByteArrayOutputStream();
        new XlsxRenderer(RenderLimits.defaults()).render(generated.built().xlsx(), xlsx);
        Path file = dir.resolve("alerts.xlsx");
        Files.write(file, xlsx.toByteArray());
        StringBuilder all = new StringBuilder();
        try (var zip = new java.util.zip.ZipFile(file.toFile())) {
            for (var entry : java.util.Collections.list(zip.entries())) {
                try (var in = zip.getInputStream(entry)) {
                    all.append(new String(in.readAllBytes(), StandardCharsets.UTF_8));
                }
            }
        }
        // Excel은 표 데이터(RP-R13) — 숫자 칸은 화면·PDF와 같은 값이다(처리 시간은 초). 글자는 문자 참조(&#…;)로 쓸 수 있어 풀어서 본다.
        String xml = java.util.regex.Pattern.compile("&#x([0-9a-fA-F]+);").matcher(all).replaceAll(
                match -> new String(Character.toChars(Integer.parseInt(match.group(1), 16))));
        for (String expected : java.util.List.of("생긴 알람", "평균 처리 시간")) {
            assertTrue(xml.contains(expected), expected);
        }
        for (String number : java.util.List.of("12", "9", "5400")) {
            assertTrue(java.util.regex.Pattern.compile("<v>" + number + "(\\.0)?</v>").matcher(xml).find(), number);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"report.firewall", "report.ips", "report.ddos"})
    @DisplayName("장비 유형 탭 보고서(R2): 모든 항목을 보고서 해석기가 그리고 PDF·xlsx로 나온다")
    void typeTabReport(String templateId, @TempDir Path dir) throws Exception {
        ReportTemplates.Template template = ReportFixture.templates().find(templateId, ReportFixture.TENANT)
                .orElseThrow();
        ReportFixture.RecordingStats stats = new ReportFixture.RecordingStats(ReportFixture::sample);
        ReportGenerator.Generated generated = new ReportGenerator(ReportFixture.labels(), 4, CLOCK)
                .generate(template, WEEK, Set.of(), stats, () -> false);
        // 그리지 못하는 위젯(UnsupportedWidget)도 실패 칸으로 센다 — 0이면 탭의 모든 위젯 형태를 보고서가 지원한다.
        assertEquals(0, generated.failed(), generated.items().stream().filter(item -> item.view().isEmpty())
                .map(item -> item.widgetId() + ": " + item.error().orElse("")).toList().toString());
        assertEquals(template.widgets().size(), generated.items().size());

        ByteArrayOutputStream pdf = new ByteArrayOutputStream();
        new PdfRenderer(RenderLimits.defaults()).render(generated.built().pdf(), pdf);
        try (PDDocument document = Loader.loadPDF(pdf.toByteArray())) {
            String text = new PDFTextStripper().getText(document);
            assertTrue(text.contains(template.title()), "제목: " + template.title());
            assertFalse(text.contains("이 항목을 만들지 못했다"), "실패 칸 없음");
        }
        ByteArrayOutputStream xlsx = new ByteArrayOutputStream();
        new XlsxRenderer(RenderLimits.defaults()).render(generated.built().xlsx(), xlsx);
        Path file = dir.resolve("r.xlsx");
        Files.write(file, xlsx.toByteArray());
        try (var zip = new java.util.zip.ZipFile(file.toFile())) {
            long sheetCount = java.util.Collections.list(zip.entries()).stream()
                    .filter(entry -> entry.getName().startsWith("xl/worksheets/sheet")).count();
            assertEquals(1 + template.widgets().size(), sheetCount, "조건 + 항목마다 시트(RP-R13)");
        }
    }

    @Test
    @DisplayName("모든 항목이 실패하면 생성 실패다")
    void allFailed() throws Exception {
        ReportFixture.RecordingStats stats = new ReportFixture.RecordingStats(ir -> null);
        ReportGenerator.Generated generated = new ReportGenerator(ReportFixture.labels(), 4, CLOCK)
                .generate(ReportFixture.summary(), WEEK, Set.of(), stats, () -> false);
        assertTrue(generated.allFailed());
    }

    @Test
    @DisplayName("끈 항목은 묻지도 그리지도 않는다")
    void disabledItems() throws Exception {
        ReportFixture.RecordingStats stats = new ReportFixture.RecordingStats(ReportFixture::sample);
        ReportGenerator.Generated generated = new ReportGenerator(ReportFixture.labels(), 2, CLOCK)
                .generate(ReportFixture.summary(), WEEK, Set.of("report.top_targets", "report.top_countries"), stats,
                        () -> false);
        assertEquals(ReportFixture.summary().widgets().size() - 2, generated.items().size());
        assertTrue(stats.requests.stream().noneMatch(ir -> ir.toJson().contains("\"dst_ip\"")));
    }
}
