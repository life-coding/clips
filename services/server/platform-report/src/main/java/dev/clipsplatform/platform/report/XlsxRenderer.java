package dev.clipsplatform.platform.report;

// 문서 모델 → xlsx (docs/spec/report.md §4.5, RP-R13·RP-D6). Excel은 숫자를 다시 쓰기 위한 표다 — 첫 시트 "조건", 칸마다 시트 하나, 차트 없음.
//
// 안전(RP-N4): 글자 칸은 문자열로 쓰고, `=`·`+`·`-`·`@`·탭·CR로 시작하는 값은 앞에 `'`를 붙여 수식으로 읽히지 않게 한다(CSV·수식 주입 —
// 사용자가 시트를 CSV로 다시 내보내거나 칸을 고칠 때 공격 문자열이 수식이 되는 것을 막는다). 칸 하나는 32,767자(Excel 한도)에서 자른다.
// 수는 수 형식, 시각은 날짜 형식(시스템 시간대의 벽시계 값 — 시간대 이름은 "조건" 시트)이다.

import dev.clipsplatform.platform.report.ReportDocument.Body;
import dev.clipsplatform.platform.report.ReportDocument.Cell;
import dev.clipsplatform.platform.report.ReportDocument.Column;
import dev.clipsplatform.platform.report.ReportDocument.Fact;
import dev.clipsplatform.platform.report.ReportDocument.Message;
import dev.clipsplatform.platform.report.ReportDocument.Section;
import dev.clipsplatform.platform.report.ReportDocument.Series;
import dev.clipsplatform.platform.report.ReportDocument.Table;
import dev.clipsplatform.platform.report.ReportDocument.Tile;
import dev.clipsplatform.platform.report.ReportDocument.Tiles;
import dev.clipsplatform.platform.report.ReportDocument.TimeChart;
import java.io.IOException;
import java.io.OutputStream;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import org.dhatim.fastexcel.Workbook;
import org.dhatim.fastexcel.Worksheet;

/** xlsx 그리기. 상태가 없고 스레드 안전하다. */
public final class XlsxRenderer {

    /** 시트 이름 상한(Excel 31자). */
    static final int MAX_SHEET_NAME = 31;
    /** 첫 시트 이름. */
    static final String CONDITIONS_SHEET = "조건";

    private static final String DATE_FORMAT = "yyyy-mm-dd hh:mm";
    private static final String NUMBER_FORMAT = "#,##0.##";
    private static final String HEADER_FILL = "F6F8FA";

    private final RenderLimits limits;

    public XlsxRenderer(RenderLimits limits) {
        this.limits = limits;
    }

    /**
     * 그려서 쓴다. 출력은 닫지 않는다.
     *
     * @throws ReportTooLargeException 결과가 {@link RenderLimits#maxFileBytes()}를 넘었다
     * @throws IOException 출력에 쓸 수 없다
     */
    public void render(ReportDocument document, OutputStream out) throws IOException {
        if (document.sections().size() > limits.maxSections()) {
            throw new IllegalArgumentException("칸 수가 상한(" + limits.maxSections() + ")을 넘었다");
        }
        BoundedOutputStream bounded = new BoundedOutputStream(new NonClosingOutputStream(out), limits.maxFileBytes());
        // 작성 프로그램 이름에 제품명을 넣지 않는다(ADR-0008). 판은 fastexcel이 "x.y" 모양을 요구한다.
        Workbook workbook = new Workbook(bounded, "report", "1.0");
        Set<String> used = new HashSet<>();
        used.add(CONDITIONS_SHEET.toLowerCase(Locale.ROOT));
        conditions(workbook.newWorksheet(CONDITIONS_SHEET), document);
        for (Section section : document.sections()) {
            Worksheet sheet = workbook.newWorksheet(sheetName(section.title(), used));
            section(sheet, section);
        }
        workbook.finish();
        bounded.flush();
    }

    private void conditions(Worksheet sheet, ReportDocument document) {
        sheet.width(0, 24);
        sheet.width(1, 80);
        text(sheet, 0, 0, "보고서");
        text(sheet, 0, 1, document.title());
        sheet.style(0, 0).bold().set();
        int row = 1;
        for (Fact fact : document.conditions()) {
            text(sheet, row, 0, fact.label());
            text(sheet, row, 1, fact.value());
            row++;
        }
    }

    private void section(Worksheet sheet, Section section) {
        text(sheet, 0, 0, section.title());
        sheet.style(0, 0).bold().set();
        int row = 1;
        if (!section.question().isBlank()) {
            text(sheet, row++, 0, section.question());
        }
        for (String note : section.notes()) {
            text(sheet, row++, 0, note);
        }
        row++;
        body(sheet, row, section.body());
    }

    private void body(Worksheet sheet, int startRow, Body body) {
        switch (body) {
            case Tiles tiles -> tiles(sheet, startRow, tiles.tiles());
            case Table table -> table(sheet, startRow, table);
            case TimeChart chart -> chart(sheet, startRow, chart);
            case Message message -> text(sheet, startRow, 0, message.text());
        }
    }

    private void tiles(Worksheet sheet, int startRow, List<Tile> tiles) {
        header(sheet, startRow, List.of("항목", "값", "비교 기간 값", "비교"));
        sheet.width(0, 24);
        sheet.width(3, 40);
        int row = startRow + 1;
        for (Tile tile : tiles) {
            text(sheet, row, 0, tile.label());
            if (tile.value().isPresent()) {
                number(sheet, row, 1, tile.value().getAsDouble());
            } else {
                text(sheet, row, 1, tile.valueText());
            }
            if (tile.previous().isPresent()) {
                number(sheet, row, 2, tile.previous().getAsDouble());
            }
            text(sheet, row, 3, tile.comparison());
            row++;
        }
    }

    private void table(Worksheet sheet, int startRow, Table table) {
        List<Column> columns = table.columns();
        header(sheet, startRow, columns.stream().map(Column::label).toList());
        for (int c = 0; c < columns.size(); c++) {
            sheet.width(c, Math.min(60, 8 + 4 * Math.max(1, columns.get(c).weight())));
        }
        // 머리 행을 고정한다 — 긴 표를 내려도 칸 이름이 보이게.
        sheet.freezePane(0, startRow + 1);
        int shown = Math.min(table.rows().size(), limits.maxTableRows());
        int row = startRow + 1;
        for (int r = 0; r < shown; r++) {
            List<Cell> cells = table.rows().get(r);
            for (int c = 0; c < Math.min(cells.size(), columns.size()); c++) {
                cell(sheet, row, c, cells.get(c));
            }
            row++;
        }
        if (table.truncated() || table.rows().size() > shown) {
            text(sheet, row, 0, "잘림 — 상한까지만 담았다");
        }
    }

    private void chart(Worksheet sheet, int startRow, TimeChart chart) {
        List<Series> series = chart.series();
        List<String> labels = new java.util.ArrayList<>();
        labels.add("시각");
        series.forEach(one -> labels.add(one.name()));
        header(sheet, startRow, labels);
        sheet.width(0, 18);
        sheet.freezePane(1, startRow + 1);
        int rows = Math.min(chart.buckets().size(), limits.maxTableRows());
        for (int b = 0; b < rows; b++) {
            int row = startRow + 1 + b;
            sheet.value(row, 0, chart.buckets().get(b));
            sheet.style(row, 0).format(DATE_FORMAT).set();
            for (int s = 0; s < series.size(); s++) {
                Double value = series.get(s).values().get(b);
                // null은 "모른다"다 — 0으로 쓰지 않고 칸을 비운다.
                if (value != null && Double.isFinite(value)) {
                    number(sheet, row, s + 1, value);
                }
            }
        }
        if (chart.buckets().size() > rows) {
            text(sheet, startRow + 1 + rows, 0, "잘림 — 상한까지만 담았다");
        }
    }

    private void header(Worksheet sheet, int row, List<String> labels) {
        for (int c = 0; c < labels.size(); c++) {
            text(sheet, row, c, labels.get(c));
            sheet.style(row, c).bold().fillColor(HEADER_FILL).set();
        }
    }

    private void cell(Worksheet sheet, int row, int column, Cell cell) {
        if (cell.number().isPresent()) {
            number(sheet, row, column, cell.number().getAsDouble());
        } else if (cell.time().isPresent()) {
            sheet.value(row, column, cell.time().get());
            sheet.style(row, column).format(DATE_FORMAT).set();
        } else {
            text(sheet, row, column, cell.text());
        }
    }

    private static void number(Worksheet sheet, int row, int column, double value) {
        if (!Double.isFinite(value)) {
            return;
        }
        sheet.value(row, column, value);
        sheet.style(row, column).format(NUMBER_FORMAT).set();
    }

    private void text(Worksheet sheet, int row, int column, String value) {
        sheet.value(row, column, safeText(value, limits.maxCellChars()));
    }

    /**
     * 칸에 쓸 글자(RP-N4). 제어 문자는 빈칸으로(탭·CR·LF 포함 — 칸 안에서 줄을 깨지 않게), 수식으로 읽힐 수 있는 첫 글자 앞에 {@code '},
     * 상한에서 자른다. 정리 전 원래 글자가 {@code '}로 시작해도 그대로 둔다 — 그것은 수식이 아니다.
     */
    static String safeText(String value, int maxChars) {
        if (value == null || value.isEmpty()) {
            return "";
        }
        char first = value.charAt(0);
        boolean formulaLike = first == '=' || first == '+' || first == '-' || first == '@' || first == '\t'
                || first == '\r' || first == '\n';
        StringBuilder out = new StringBuilder(Math.min(value.length() + 1, maxChars));
        if (formulaLike) {
            out.append('\'');
        }
        for (int i = 0; i < value.length() && out.length() < maxChars; ) {
            int cp = value.codePointAt(i);
            int width = Character.charCount(cp);
            if (out.length() + width > maxChars) {
                break;
            }
            // 칸 안 XML에 넣을 수 없는 제어 문자(XML 1.0 금지)와 줄·탭을 빈칸으로.
            if (cp < 0x20 || cp == 0x7f || cp == 0xfffe || cp == 0xffff) {
                out.append(' ');
            } else {
                out.appendCodePoint(cp);
            }
            i += width;
        }
        return out.toString();
    }

    /**
     * 시트 이름(Excel 규칙): 금지 문자 {@code [ ] : * ? / \} 지우기, 앞뒤 {@code '} 지우기, 31자, 비면 "항목", 겹치면 " (2)"….
     * 대소문자를 가리지 않고 겹침을 본다(Excel 규칙).
     */
    static String sheetName(String title, Set<String> used) {
        String clean = PlainText.oneLine(title, 200).replaceAll("[\\[\\]:*?/\\\\]", " ").strip();
        while (clean.startsWith("'")) {
            clean = clean.substring(1).strip();
        }
        while (clean.endsWith("'")) {
            clean = clean.substring(0, clean.length() - 1).strip();
        }
        if (clean.isEmpty() || "history".equalsIgnoreCase(clean)) {
            clean = "항목";
        }
        String base = cut(clean, MAX_SHEET_NAME);
        String name = base;
        for (int n = 2; used.contains(name.toLowerCase(Locale.ROOT)); n++) {
            String suffix = " (" + n + ")";
            name = cut(base, MAX_SHEET_NAME - suffix.length()) + suffix;
        }
        used.add(name.toLowerCase(Locale.ROOT));
        return name;
    }

    /** UTF-16 길이로 자르되 서로게이트 쌍을 반으로 가르지 않는다. */
    private static String cut(String text, int max) {
        if (text.length() <= max) {
            return text;
        }
        int end = max;
        if (Character.isHighSurrogate(text.charAt(end - 1))) {
            end--;
        }
        return text.substring(0, end).strip();
    }
}
