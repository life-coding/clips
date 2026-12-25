package dev.clipsplatform.platform.report;

// 그리기 상한 (docs/spec/report.md RP-N4·RP-N6). 문서 모델에는 장비가 보낸 글자가 섞이므로 길이·행 수·파일 크기를 여기서 막는다.

/**
 * 그리기 상한. 불변이다.
 *
 * @param maxFileBytes 결과 파일 하나의 상한(RP-N6 50 MiB). 넘으면 {@link ReportTooLargeException}
 * @param maxTableRows 표 하나의 행 상한(RP-N6 1만 행). 넘는 행은 그리지 않고 "잘림"을 적는다
 * @param maxCellChars xlsx 칸 하나의 글자 상한(Excel 한도 32,767 — RP-N4)
 * @param maxPdfCellChars PDF 칸 하나에 그릴 글자 상한. 칸 너비에 맞춰 다시 자른다 — 이것은 너비 계산 전의 바닥 상한이다
 * @param maxSections 칸 수 상한
 */
public record RenderLimits(long maxFileBytes, int maxTableRows, int maxCellChars, int maxPdfCellChars,
        int maxSections) {

    /** RP-N6 50 MiB. */
    public static final long DEFAULT_MAX_FILE_BYTES = 50L << 20;
    /** RP-N6 표 항목 하나 1만 행. */
    public static final int DEFAULT_MAX_TABLE_ROWS = 10_000;
    /** Excel 칸 하나의 글자 한도(Microsoft "Excel specifications and limits"). */
    public static final int EXCEL_MAX_CELL_CHARS = 32_767;

    public RenderLimits {
        if (maxFileBytes < 1024 || maxTableRows < 1 || maxCellChars < 1 || maxCellChars > EXCEL_MAX_CELL_CHARS
                || maxPdfCellChars < 1 || maxSections < 1) {
            throw new IllegalArgumentException("그리기 상한이 범위 밖이다");
        }
    }

    /** 명세 기본값. */
    public static RenderLimits defaults() {
        return new RenderLimits(DEFAULT_MAX_FILE_BYTES, DEFAULT_MAX_TABLE_ROWS, EXCEL_MAX_CELL_CHARS, 512, 64);
    }
}
