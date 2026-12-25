package dev.clipsplatform.platform.report;

// 문서 모델 → PDF (docs/spec/report.md §4.4, RP-D1). Apache PDFBox로 직접 그린다: A4 세로, 흰 바탕, 머리·칸·표·타일·차트, 쪽 번호.
//
// 글꼴: 패키지 안의 Noto Sans KR(Regular·Bold, SIL OFL)을 **쓴 글자만** 심는다(PDType0Font 부분 내장) — 한글 PDF가 작다. 글꼴에 없는
// 글자(이모지·드문 한자)는 □로 바꾼다 — 글리프 없음 예외로 생성이 죽지 않게(§4.4 "한글 글꼴"). 원래 글자는 xlsx에 그대로 남는다.
// 안전(RP-N4): 글자는 showText로만 쓴다 — 링크·주석·자바스크립트·첨부 파일을 넣지 않는다. 작성 도구 이름에 제품명을 넣지 않는다(ADR-0008).
// 차트는 4종(선·쌓은 막대 + 타일·표)뿐이라 벡터로 직접 그린다 — 차트 라이브러리를 들이지 않는다(§4.4 #8).

import dev.clipsplatform.platform.report.ReportDocument.Body;
import dev.clipsplatform.platform.report.ReportDocument.Cell;
import dev.clipsplatform.platform.report.ReportDocument.ChartKind;
import dev.clipsplatform.platform.report.ReportDocument.Column;
import dev.clipsplatform.platform.report.ReportDocument.Message;
import dev.clipsplatform.platform.report.ReportDocument.Section;
import dev.clipsplatform.platform.report.ReportDocument.Series;
import dev.clipsplatform.platform.report.ReportDocument.Table;
import dev.clipsplatform.platform.report.ReportDocument.Tile;
import dev.clipsplatform.platform.report.ReportDocument.Tiles;
import dev.clipsplatform.platform.report.ReportDocument.TimeChart;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDDocumentInformation;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType0Font;

/** PDF 그리기. 상태가 없고 스레드 안전하다(문서마다 글꼴을 새로 읽는다 — 부분 내장은 문서마다 따로다). */
public final class PdfRenderer {

    /** 글꼴 리소스(클래스패스). */
    static final String FONT_REGULAR = "fonts/NotoSansKR-Regular.ttf";
    static final String FONT_BOLD = "fonts/NotoSansKR-Bold.ttf";

    /** 글꼴에 없는 글자를 대신할 글자(□ U+25A1 — 글꼴 부분 집합에 넣었다). */
    static final int REPLACEMENT = 0x25A1;

    private static final float MARGIN = 40f;
    private static final float PAGE_WIDTH = PDRectangle.A4.getWidth();
    private static final float PAGE_HEIGHT = PDRectangle.A4.getHeight();
    private static final float CONTENT_WIDTH = PAGE_WIDTH - 2 * MARGIN;
    private static final float FOOTER_Y = 22f;
    private static final float BOTTOM = MARGIN + 10f;

    private static final float ROW_HEIGHT = 15f;
    private static final float TABLE_FONT = 8.5f;
    private static final float TILE_HEIGHT = 58f;
    private static final float CHART_HEIGHT = 150f;
    private static final int TILES_PER_ROW = 4;
    /** 차트 계열 색 상한. 넘는 계열은 만드는 쪽이 "기타"로 합친다(화면과 같은 규칙). */
    private static final int MAX_CHART_SERIES = 8;

    // 인쇄 기준 라이트 배색(report.md §4.4 "PDF 모양" — 화면 인쇄 CSS의 라이트 색과 같은 계열).
    private static final float[] TEXT = rgb(0x1f2328);
    private static final float[] MUTED = rgb(0x59636e);
    private static final float[] BORDER = rgb(0xd0d7de);
    private static final float[] HEADER_FILL = rgb(0xf6f8fa);
    private static final float[] ERROR = rgb(0xcf222e);
    private static final float[][] PALETTE = {rgb(0x2f6feb), rgb(0xd4761c), rgb(0x2da44e), rgb(0x8250df),
        rgb(0xbf3989), rgb(0x1b7c83), rgb(0x9a6700), rgb(0x8c959f)};

    private final RenderLimits limits;

    public PdfRenderer(RenderLimits limits) {
        this.limits = limits;
    }

    /**
     * 그려서 쓴다. 출력은 닫지 않는다.
     *
     * @throws ReportTooLargeException 결과가 {@link RenderLimits#maxFileBytes()}를 넘었다(이미 쓴 바이트는 호출자가 버린다)
     * @throws IOException 글꼴을 읽거나 출력에 쓸 수 없다
     */
    public void render(ReportDocument document, OutputStream out) throws IOException {
        if (document.sections().size() > limits.maxSections()) {
            throw new IllegalArgumentException("칸 수가 상한(" + limits.maxSections() + ")을 넘었다");
        }
        try (PDDocument pdf = new PDDocument()) {
            PDType0Font regular = loadFont(pdf, FONT_REGULAR);
            PDType0Font bold = loadFont(pdf, FONT_BOLD);
            Canvas canvas = new Canvas(pdf, new Glyphs(regular), new Glyphs(bold));
            try {
                header(canvas, document);
                for (Section section : document.sections()) {
                    section(canvas, section);
                }
            } finally {
                canvas.close();
            }
            pageNumbers(pdf, regular);
            PDDocumentInformation info = pdf.getDocumentInformation();
            info.setTitle(PlainText.oneLine(document.title(), 200));
            // 작성 도구 이름에 제품명을 넣지 않는다(ADR-0008 — 제품명은 배포물 이름에만).
            info.setCreator("report renderer");
            info.setProducer("report renderer");
            pdf.save(new BoundedOutputStream(new NonClosingOutputStream(out), limits.maxFileBytes()));
        }
    }

    private static PDType0Font loadFont(PDDocument pdf, String resource) throws IOException {
        try (InputStream in = PdfRenderer.class.getResourceAsStream(resource)) {
            if (in == null) {
                throw new IOException("글꼴 리소스가 없다: " + resource);
            }
            // 부분 내장(embedSubset = true): 이 문서가 쓴 글리프만 저장할 때 심는다.
            return PDType0Font.load(pdf, in, true);
        }
    }

    // ------------------------------------------------------------------ 머리

    private void header(Canvas canvas, ReportDocument document) throws IOException {
        canvas.ensure(40);
        canvas.text(canvas.bold, 18, TEXT, MARGIN, canvas.y - 18, fit(canvas.bold, document.title(), 18, CONTENT_WIDTH));
        canvas.y -= 28;
        for (String line : document.headerLines()) {
            for (String wrapped : wrap(canvas.regular, line, 8.5f, CONTENT_WIDTH)) {
                canvas.ensure(12);
                canvas.text(canvas.regular, 8.5f, MUTED, MARGIN, canvas.y - 9, wrapped);
                canvas.y -= 12;
            }
        }
        canvas.y -= 6;
        canvas.line(MARGIN, canvas.y, MARGIN + CONTENT_WIDTH, canvas.y, BORDER, 0.8f);
        canvas.y -= 10;
    }

    // ------------------------------------------------------------------ 칸

    private void section(Canvas canvas, Section section) throws IOException {
        // 제목이 쪽 맨 아래에 홀로 남지 않게 제목 + 내용 첫 줄 높이를 먼저 확보한다.
        canvas.ensure(60);
        canvas.text(canvas.bold, 11.5f, TEXT, MARGIN, canvas.y - 12, fit(canvas.bold, section.title(), 11.5f, CONTENT_WIDTH));
        canvas.y -= 17;
        if (!section.question().isBlank()) {
            canvas.text(canvas.regular, 8.5f, MUTED, MARGIN, canvas.y - 9,
                    fit(canvas.regular, section.question(), 8.5f, CONTENT_WIDTH));
            canvas.y -= 12;
        }
        for (String note : section.notes()) {
            for (String wrapped : wrap(canvas.regular, note, 7.5f, CONTENT_WIDTH)) {
                canvas.ensure(11);
                canvas.text(canvas.regular, 7.5f, MUTED, MARGIN, canvas.y - 8, wrapped);
                canvas.y -= 10;
            }
        }
        canvas.y -= 4;
        body(canvas, section.body());
        canvas.y -= 16;
    }

    private void body(Canvas canvas, Body body) throws IOException {
        switch (body) {
            case Tiles tiles -> tiles(canvas, tiles.tiles());
            case Table table -> table(canvas, table);
            case TimeChart chart -> chart(canvas, chart);
            case Message message -> {
                for (String wrapped : wrap(canvas.regular, message.text(), 9, CONTENT_WIDTH)) {
                    canvas.ensure(13);
                    canvas.text(canvas.regular, 9, ERROR, MARGIN, canvas.y - 10, wrapped);
                    canvas.y -= 13;
                }
            }
        }
    }

    private void tiles(Canvas canvas, List<Tile> tiles) throws IOException {
        float gap = 8;
        float width = (CONTENT_WIDTH - gap * (TILES_PER_ROW - 1)) / TILES_PER_ROW;
        for (int start = 0; start < tiles.size(); start += TILES_PER_ROW) {
            canvas.ensure(TILE_HEIGHT + 4);
            float top = canvas.y;
            for (int i = start; i < Math.min(tiles.size(), start + TILES_PER_ROW); i++) {
                Tile tile = tiles.get(i);
                float x = MARGIN + (i - start) * (width + gap);
                canvas.rect(x, top - TILE_HEIGHT, width, TILE_HEIGHT, null, BORDER);
                canvas.text(canvas.regular, 8, MUTED, x + 8, top - 14, fit(canvas.regular, tile.label(), 8, width - 16));
                canvas.text(canvas.bold, 16, TEXT, x + 8, top - 35, fit(canvas.bold, tile.valueText(), 16, width - 16));
                canvas.text(canvas.regular, 7.5f, MUTED, x + 8, top - 50,
                        fit(canvas.regular, tile.comparison(), 7.5f, width - 16));
            }
            canvas.y = top - TILE_HEIGHT - 6;
        }
    }

    private void table(Canvas canvas, Table table) throws IOException {
        List<Column> columns = table.columns();
        if (columns.isEmpty()) {
            return;
        }
        float[] widths = widths(columns);
        tableHeader(canvas, columns, widths);
        int shown = Math.min(table.rows().size(), limits.maxTableRows());
        for (int r = 0; r < shown; r++) {
            if (canvas.y - ROW_HEIGHT < BOTTOM) {
                canvas.newPage();
                // 쪽을 넘긴 표는 머리 행을 되풀이한다(§4.4 "PDF 모양").
                tableHeader(canvas, columns, widths);
            }
            List<Cell> row = table.rows().get(r);
            float x = MARGIN;
            for (int c = 0; c < columns.size(); c++) {
                String text = c < row.size() ? row.get(c).text() : "";
                cellText(canvas, canvas.regular, text, x, widths[c], columns.get(c).numeric());
                x += widths[c];
            }
            canvas.y -= ROW_HEIGHT;
            canvas.line(MARGIN, canvas.y + 3, MARGIN + CONTENT_WIDTH, canvas.y + 3, BORDER, 0.3f);
        }
        if (table.rows().isEmpty()) {
            canvas.ensure(ROW_HEIGHT);
            canvas.text(canvas.regular, TABLE_FONT, MUTED, MARGIN + 4, canvas.y - 10, "이 기간에 데이터가 없다");
            canvas.y -= ROW_HEIGHT;
        }
        if (table.truncated() || table.rows().size() > shown) {
            canvas.ensure(ROW_HEIGHT);
            canvas.text(canvas.regular, 7.5f, MUTED, MARGIN + 4, canvas.y - 10, "잘림 — 상한까지만 보인다");
            canvas.y -= ROW_HEIGHT;
        }
    }

    private void tableHeader(Canvas canvas, List<Column> columns, float[] widths) throws IOException {
        canvas.ensure(ROW_HEIGHT * 2);
        canvas.rect(MARGIN, canvas.y - ROW_HEIGHT + 3, CONTENT_WIDTH, ROW_HEIGHT, HEADER_FILL, null);
        float x = MARGIN;
        for (int c = 0; c < columns.size(); c++) {
            cellText(canvas, canvas.bold, columns.get(c).label(), x, widths[c], columns.get(c).numeric());
            x += widths[c];
        }
        canvas.y -= ROW_HEIGHT;
    }

    private void cellText(Canvas canvas, Glyphs font, String raw, float x, float width, boolean right)
            throws IOException {
        String text = fit(font, PlainText.oneLine(raw, limits.maxPdfCellChars()), TABLE_FONT, width - 8);
        float textWidth = font.width(text, TABLE_FONT);
        float left = right ? x + width - 4 - textWidth : x + 4;
        canvas.text(font, TABLE_FONT, TEXT, left, canvas.y - 8, text);
    }

    private static float[] widths(List<Column> columns) {
        int total = columns.stream().mapToInt(column -> Math.max(1, column.weight())).sum();
        float[] widths = new float[columns.size()];
        for (int i = 0; i < widths.length; i++) {
            widths[i] = CONTENT_WIDTH * Math.max(1, columns.get(i).weight()) / total;
        }
        return widths;
    }

    // ------------------------------------------------------------------ 차트

    private void chart(Canvas canvas, TimeChart chart) throws IOException {
        int buckets = chart.buckets().size();
        List<Series> series = chart.series().subList(0, Math.min(chart.series().size(), MAX_CHART_SERIES));
        canvas.ensure(CHART_HEIGHT + 30);
        if (buckets == 0 || series.isEmpty()) {
            canvas.text(canvas.regular, 9, MUTED, MARGIN, canvas.y - 10, "이 기간에 데이터가 없다");
            canvas.y -= 16;
            return;
        }
        float plotLeft = MARGIN + 42;
        float plotRight = MARGIN + CONTENT_WIDTH;
        float plotTop = canvas.y - 6;
        float plotBottom = canvas.y - CHART_HEIGHT + 16;
        float plotWidth = plotRight - plotLeft;
        float plotHeight = plotTop - plotBottom;
        double max = niceMax(maxValue(chart.kind(), series, buckets));

        // 눈금 4칸과 값 글자.
        for (int i = 0; i <= 4; i++) {
            float y = plotBottom + plotHeight * i / 4;
            canvas.line(plotLeft, y, plotRight, y, BORDER, i == 0 ? 0.8f : 0.3f);
            String label = compact(max * i / 4);
            canvas.text(canvas.regular, 7, MUTED, plotLeft - 4 - canvas.regular.width(label, 7), y - 2.5f, label);
        }
        float step = plotWidth / buckets;
        if (chart.kind() == ChartKind.STACKED_BAR) {
            float barWidth = Math.max(0.6f, step * 0.7f);
            for (int b = 0; b < buckets; b++) {
                double base = 0;
                for (int s = 0; s < series.size(); s++) {
                    Double value = series.get(s).values().get(b);
                    if (value == null || value <= 0) {
                        continue;
                    }
                    float y0 = (float) (plotBottom + plotHeight * base / max);
                    float h = (float) (plotHeight * value / max);
                    canvas.rect(plotLeft + b * step + (step - barWidth) / 2, y0, barWidth, h, PALETTE[s % PALETTE.length],
                            null);
                    base += value;
                }
            }
        } else {
            for (int s = 0; s < series.size(); s++) {
                canvas.polyline(series.get(s).values(), plotLeft + step / 2, step, plotBottom, plotHeight, max,
                        PALETTE[s % PALETTE.length]);
            }
        }
        // 가로축: 처음·가운데·끝 버킷 글자만(겹치지 않게).
        int[] ticks = buckets == 1 ? new int[] {0} : new int[] {0, buckets / 2, buckets - 1};
        for (int at : ticks) {
            String label = fit(canvas.regular, chart.bucketLabels().get(at), 7, plotWidth / 3);
            float width = canvas.regular.width(label, 7);
            float center = plotLeft + at * step + step / 2;
            float x = Math.max(plotLeft, Math.min(plotRight - width, center - width / 2));
            canvas.text(canvas.regular, 7, MUTED, x, plotBottom - 10, label);
        }
        canvas.y = plotBottom - 18;
        legend(canvas, series, chart.unit());
    }

    private void legend(Canvas canvas, List<Series> series, String unit) throws IOException {
        float x = MARGIN;
        canvas.ensure(12);
        for (int s = 0; s < series.size(); s++) {
            String name = fit(canvas.regular, series.get(s).name(), 7.5f, 140);
            float width = 12 + canvas.regular.width(name, 7.5f) + 12;
            if (x + width > MARGIN + CONTENT_WIDTH) {
                canvas.y -= 11;
                canvas.ensure(12);
                x = MARGIN;
            }
            canvas.rect(x, canvas.y - 7, 7, 7, PALETTE[s % PALETTE.length], null);
            canvas.text(canvas.regular, 7.5f, TEXT, x + 10, canvas.y - 7, name);
            x += width;
        }
        if (!unit.isBlank()) {
            canvas.text(canvas.regular, 7, MUTED, MARGIN + CONTENT_WIDTH - canvas.regular.width("단위: " + unit, 7),
                    canvas.y - 7, fit(canvas.regular, "단위: " + unit, 7, 120));
        }
        canvas.y -= 12;
    }

    private static double maxValue(ChartKind kind, List<Series> series, int buckets) {
        double max = 0;
        for (int b = 0; b < buckets; b++) {
            double stacked = 0;
            for (Series one : series) {
                Double value = one.values().get(b);
                if (value == null || !Double.isFinite(value)) {
                    continue;
                }
                if (kind == ChartKind.STACKED_BAR) {
                    stacked += Math.max(0, value);
                } else {
                    max = Math.max(max, value);
                }
            }
            max = Math.max(max, stacked);
        }
        return max;
    }

    /** 위 끝 눈금: 1·2·5 × 10ⁿ 중 값 이상인 가장 작은 것. 0이면 1. */
    static double niceMax(double value) {
        if (!(value > 0) || !Double.isFinite(value)) {
            return 1;
        }
        double magnitude = Math.pow(10, Math.floor(Math.log10(value)));
        for (double factor : new double[] {1, 2, 5, 10}) {
            if (factor * magnitude >= value) {
                return factor * magnitude;
            }
        }
        return 10 * magnitude;
    }

    /** 축 글자: 1,000 이상은 k·M. */
    static String compact(double value) {
        if (value >= 1_000_000) {
            return trim(value / 1_000_000) + "M";
        }
        if (value >= 1_000) {
            return trim(value / 1_000) + "k";
        }
        return trim(value);
    }

    private static String trim(double value) {
        return value == Math.rint(value) ? String.valueOf((long) value) : String.format(java.util.Locale.ROOT, "%.1f", value);
    }

    // ------------------------------------------------------------------ 쪽 번호

    private static void pageNumbers(PDDocument pdf, PDType0Font font) throws IOException {
        Glyphs glyphs = new Glyphs(font);
        int total = pdf.getNumberOfPages();
        for (int i = 0; i < total; i++) {
            PDPage page = pdf.getPage(i);
            try (PDPageContentStream stream = new PDPageContentStream(pdf, page,
                    PDPageContentStream.AppendMode.APPEND, true, true)) {
                String label = (i + 1) + " / " + total;
                float width = glyphs.width(label, 7.5f);
                stream.beginText();
                stream.setFont(font, 7.5f);
                stream.setNonStrokingColor(MUTED[0], MUTED[1], MUTED[2]);
                stream.newLineAtOffset((PAGE_WIDTH - width) / 2, FOOTER_Y);
                stream.showText(label);
                stream.endText();
            }
        }
    }

    // ------------------------------------------------------------------ 글자 맞추기

    /** 너비에 맞게 자른다(넘치면 끝에 …). 글꼴에 없는 글자는 □로 바꾼 뒤 잰다. */
    static String fit(Glyphs font, String raw, float size, float maxWidth) throws IOException {
        String text = font.printable(PlainText.oneLine(raw, 1000));
        if (font.width(text, size) <= maxWidth) {
            return text;
        }
        int[] points = text.codePoints().toArray();
        int keep = points.length;
        while (keep > 0) {
            keep--;
            String candidate = new String(points, 0, keep) + PlainText.ELLIPSIS;
            if (font.width(candidate, size) <= maxWidth) {
                return candidate;
            }
        }
        return "";
    }

    /** 너비에 맞게 줄을 나눈다(글자 단위 — 한글은 음절 단위로 끊어도 된다, §4.4). 줄 수 상한 20. */
    static List<String> wrap(Glyphs font, String raw, float size, float maxWidth) throws IOException {
        String text = font.printable(PlainText.oneLine(raw, 4000));
        List<String> lines = new ArrayList<>();
        StringBuilder line = new StringBuilder();
        int lastSpace = -1;
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            line.appendCodePoint(cp);
            if (cp == ' ') {
                lastSpace = line.length();
            }
            if (font.width(line.toString(), size) > maxWidth) {
                // 빈칸에서 끊을 수 있으면 거기서(영문 낱말을 가르지 않게), 아니면 이 글자 앞에서.
                int cut = lastSpace > 0 ? lastSpace : line.length() - Character.charCount(cp);
                lines.add(line.substring(0, cut).stripTrailing());
                String rest = line.substring(cut);
                line.setLength(0);
                line.append(rest.stripLeading());
                lastSpace = -1;
                if (lines.size() >= 20) {
                    return lines;
                }
            }
        }
        if (!line.isEmpty()) {
            lines.add(line.toString());
        }
        return lines;
    }

    private static float[] rgb(int hex) {
        return new float[] {((hex >> 16) & 0xff) / 255f, ((hex >> 8) & 0xff) / 255f, (hex & 0xff) / 255f};
    }

    /** 글꼴 하나와 그 글꼴이 그릴 수 있는 글자 표(코드 포인트별로 한 번만 묻는다). */
    static final class Glyphs {
        final PDType0Font font;
        private final BitSet known = new BitSet();
        private final BitSet missing = new BitSet();

        Glyphs(PDType0Font font) {
            this.font = font;
        }

        /** 글꼴에 없는 글자를 □로 바꾼다. */
        String printable(String text) throws IOException {
            StringBuilder out = new StringBuilder(text.length());
            for (int i = 0; i < text.length(); ) {
                int cp = text.codePointAt(i);
                i += Character.charCount(cp);
                out.appendCodePoint(has(cp) ? cp : REPLACEMENT);
            }
            return out.toString();
        }

        private boolean has(int cp) throws IOException {
            if (known.get(cp)) {
                return true;
            }
            if (missing.get(cp)) {
                return false;
            }
            boolean ok;
            try {
                // encode는 그 글자의 글리프가 없으면(.notdef뿐이면) IllegalArgumentException을 던진다(PDFBox PDCIDFontType2.encode).
                ok = font.encode(new String(Character.toChars(cp))).length > 0;
            } catch (IllegalArgumentException e) {
                ok = false;
            }
            (ok ? known : missing).set(cp);
            return ok;
        }

        float width(String text, float size) throws IOException {
            return font.getStringWidth(text) / 1000f * size;
        }
    }

    /** 그리는 자리: 지금 쪽과 세로 위치. 쪽이 모자라면 새 쪽을 연다. */
    private static final class Canvas {
        final PDDocument pdf;
        final Glyphs regular;
        final Glyphs bold;
        PDPageContentStream stream;
        float y;

        Canvas(PDDocument pdf, Glyphs regular, Glyphs bold) throws IOException {
            this.pdf = pdf;
            this.regular = regular;
            this.bold = bold;
            newPage();
        }

        void newPage() throws IOException {
            if (stream != null) {
                stream.close();
            }
            PDPage page = new PDPage(PDRectangle.A4);
            pdf.addPage(page);
            stream = new PDPageContentStream(pdf, page);
            y = PAGE_HEIGHT - MARGIN;
        }

        /** {@code height}만큼 남지 않았으면 새 쪽. */
        void ensure(float height) throws IOException {
            if (y - height < BOTTOM) {
                newPage();
            }
        }

        void text(Glyphs font, float size, float[] color, float x, float baseline, String text) throws IOException {
            if (text.isEmpty()) {
                return;
            }
            stream.beginText();
            stream.setFont(font.font, size);
            stream.setNonStrokingColor(color[0], color[1], color[2]);
            stream.newLineAtOffset(x, baseline);
            stream.showText(font.printable(text));
            stream.endText();
        }

        void line(float x1, float y1, float x2, float y2, float[] color, float width) throws IOException {
            stream.setStrokingColor(color[0], color[1], color[2]);
            stream.setLineWidth(width);
            stream.moveTo(x1, y1);
            stream.lineTo(x2, y2);
            stream.stroke();
        }

        void rect(float x, float y0, float width, float height, float[] fill, float[] border) throws IOException {
            stream.addRect(x, y0, width, height);
            if (fill != null && border != null) {
                stream.setNonStrokingColor(fill[0], fill[1], fill[2]);
                stream.setStrokingColor(border[0], border[1], border[2]);
                stream.fillAndStroke();
            } else if (fill != null) {
                stream.setNonStrokingColor(fill[0], fill[1], fill[2]);
                stream.fill();
            } else if (border != null) {
                stream.setStrokingColor(border[0], border[1], border[2]);
                stream.setLineWidth(0.8f);
                stream.stroke();
            }
        }

        /** 꺾은선. 값이 없는 버킷({@code null})에서 끊는다. */
        void polyline(List<Double> values, float x0, float step, float bottom, float height, double max,
                float[] color) throws IOException {
            stream.setStrokingColor(color[0], color[1], color[2]);
            stream.setLineWidth(1.2f);
            boolean open = false;
            for (int i = 0; i < values.size(); i++) {
                Double value = values.get(i);
                if (value == null || !Double.isFinite(value)) {
                    if (open) {
                        stream.stroke();
                    }
                    open = false;
                    continue;
                }
                float x = x0 + i * step;
                float y0 = (float) (bottom + height * Math.max(0, value) / max);
                if (open) {
                    stream.lineTo(x, y0);
                } else {
                    stream.moveTo(x, y0);
                    open = true;
                }
            }
            if (open) {
                stream.stroke();
            }
        }

        void close() throws IOException {
            if (stream != null) {
                stream.close();
                stream = null;
            }
        }
    }
}
