package dev.clipsplatform.platform.report;

// PDF 바이트 검증(작업 H38 할 일 5): 한글 글꼴이 부분 내장으로 들어갔나, 글자가 그대로 읽히나, 글꼴에 없는 글자는 □인가,
// 자바스크립트·링크·첨부가 없나, 표가 쪽을 넘기나, 상한을 넘으면 멈추나.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.Set;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class PdfRendererTest {

    private static byte[] render(ReportDocument document, RenderLimits limits) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new PdfRenderer(limits).render(document, out);
        return out.toByteArray();
    }

    @Test
    @DisplayName("한글 글꼴을 부분 내장하고, 글자가 그대로 읽히며, 글꼴에 없는 글자는 □다")
    void embedsKoreanSubset() throws IOException {
        byte[] bytes = render(SampleDocuments.summary(20), RenderLimits.defaults());
        assertTrue(new String(bytes, 0, 5, StandardCharsets.US_ASCII).startsWith("%PDF-"));
        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            Set<String> fonts = new HashSet<>();
            for (PDPage page : pdf.getPages()) {
                for (COSName name : page.getResources().getFontNames()) {
                    PDFont font = page.getResources().getFont(name);
                    assertTrue(font.isEmbedded(), "글꼴은 심어야 한다(폐쇄망 — 보는 쪽에 한글 글꼴이 없을 수 있다)");
                    fonts.add(font.getName());
                }
            }
            // 부분 내장 글꼴 이름은 "ABCDEF+원래이름"(PDF 32000 §9.6.4).
            assertTrue(fonts.stream().anyMatch(name -> name.matches("^[A-Z]{6}\\+NotoSansKR-Regular$")), fonts.toString());
            assertTrue(fonts.stream().anyMatch(name -> name.matches("^[A-Z]{6}\\+NotoSansKR-Bold$")), fonts.toString());

            String text = new PDFTextStripper().getText(pdf);
            assertTrue(text.contains("보안 요약 — 주간"), "제목이 글자로 읽혀야 한다");
            assertTrue(text.contains("상위 공격자"));
            assertTrue(text.contains("이 항목을 만들지 못했다 — 질의 시간 초과"));
            assertTrue(text.contains("공격□이름"), "글꼴에 없는 이모지는 □로 바꾼다");
            assertFalse(text.contains("‮"), "양방향 제어 문자는 그리지 않는다");
            assertTrue(text.contains("1 / "), "쪽 번호");
        }
        // 한글 전체 글꼴(굵기당 약 2.8 MB)을 통째로 심지 않았다 — 쓴 글자만.
        assertTrue(bytes.length < 400_000, "부분 내장이면 작다: " + bytes.length);
    }

    @Test
    @DisplayName("자바스크립트·링크·첨부 파일·열기 동작이 없다(RP-N4), 작성 도구 이름에 제품명이 없다")
    void noActiveContent() throws IOException {
        byte[] bytes = render(SampleDocuments.summary(5), RenderLimits.defaults());
        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            assertNull(pdf.getDocumentCatalog().getNames(), "이름 트리(JavaScript·EmbeddedFiles)가 없다");
            assertNull(pdf.getDocumentCatalog().getOpenAction());
            assertNull(pdf.getDocumentCatalog().getAcroForm());
            for (PDPage page : pdf.getPages()) {
                assertTrue(page.getAnnotations().isEmpty(), "링크·주석이 없다");
            }
            assertEquals("report renderer", pdf.getDocumentInformation().getCreator());
        }
        String raw = new String(bytes, StandardCharsets.ISO_8859_1);
        assertFalse(raw.contains("/JavaScript") || raw.contains("/JS ") || raw.contains("/URI"));
        assertFalse(raw.toLowerCase(java.util.Locale.ROOT).contains("clips"), "제품명을 넣지 않는다(ADR-0008)");
    }

    @Test
    @DisplayName("긴 표는 쪽을 넘기고 머리 행을 되풀이한다")
    void longTableRepeatsHeader() throws IOException {
        byte[] bytes = render(SampleDocuments.summary(300), RenderLimits.defaults());
        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            assertTrue(pdf.getNumberOfPages() >= 3, "300행이면 여러 쪽: " + pdf.getNumberOfPages());
            PDFTextStripper stripper = new PDFTextStripper();
            stripper.setStartPage(3);
            stripper.setEndPage(3);
            assertTrue(stripper.getText(pdf).contains("출발지"), "3쪽에도 표 머리가 있다");
        }
    }

    @Test
    @DisplayName("표 행 상한을 넘으면 잘라 그리고 잘림을 적는다")
    void rowLimit() throws IOException {
        RenderLimits limits = new RenderLimits(RenderLimits.DEFAULT_MAX_FILE_BYTES, 10, 32_767, 512, 64);
        byte[] bytes = render(SampleDocuments.summary(50), limits);
        try (PDDocument pdf = Loader.loadPDF(bytes)) {
            String text = new PDFTextStripper().getText(pdf);
            assertTrue(text.contains("잘림"));
            assertFalse(text.contains("10.0.0.40"), "상한 뒤 행은 그리지 않는다");
        }
    }

    @Test
    @DisplayName("파일 크기 상한을 넘으면 ReportTooLargeException")
    void fileLimit() {
        RenderLimits limits = new RenderLimits(4096, 10_000, 32_767, 512, 64);
        assertThrows(ReportTooLargeException.class, () -> render(SampleDocuments.summary(20), limits));
    }

    @Test
    @DisplayName("눈금 위 끝: 1·2·5 × 10ⁿ")
    void niceMax() {
        assertEquals(1, PdfRenderer.niceMax(0));
        assertEquals(200, PdfRenderer.niceMax(130));
        assertEquals(500, PdfRenderer.niceMax(500));
        assertEquals(10_000, PdfRenderer.niceMax(5_001));
        assertEquals("1.5k", PdfRenderer.compact(1500));
    }
}
