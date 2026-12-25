package dev.clipsplatform.platform.report;

// xlsx 바이트 검증(작업 H38 할 일 5): 수식이 하나도 없다, 수식처럼 시작하는 글자는 앞에 '가 붙는다(RP-N4), 칸 32,767자 상한,
// 첫 시트 "조건", 시트 이름 정리(31자·금지 문자·겹침), 수는 수 칸이다. xlsx는 zip + XML이라 표준 라이브러리로 연다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class XlsxRendererTest {

    /**
     * 중앙 디렉터리로 읽는다 — fastexcel(opczip)은 흐름식으로 써서 항목 크기를 뒤(데이터 기술자)에 적는데, ZipInputStream은 그
     * 모양의 압축 안 된 항목을 읽지 못한다. Excel·LibreOffice는 중앙 디렉터리를 읽는다.
     */
    private static Map<String, String> unzip(byte[] bytes) throws IOException {
        Path file = Files.createTempFile("report-test", ".xlsx");
        try {
            Files.write(file, bytes);
            Map<String, String> entries = new LinkedHashMap<>();
            try (ZipFile zip = new ZipFile(file.toFile())) {
                for (ZipEntry entry : java.util.Collections.list(zip.entries())) {
                    try (InputStream in = zip.getInputStream(entry)) {
                        entries.put(entry.getName(), unescape(new String(in.readAllBytes(), StandardCharsets.UTF_8)));
                    }
                }
            }
            return entries;
        } finally {
            Files.deleteIfExists(file);
        }
    }

    /** fastexcel은 ASCII 밖 글자·따옴표를 XML 문자 참조로 쓴다. 비교하려고 푼다(&amp;lt; 등 꺾쇠는 남긴다 — 태그와 섞이지 않게). */
    private static String unescape(String xml) {
        java.util.regex.Matcher m = java.util.regex.Pattern.compile("&#x([0-9a-fA-F]+);").matcher(xml);
        StringBuilder out = new StringBuilder();
        while (m.find()) {
            m.appendReplacement(out, java.util.regex.Matcher.quoteReplacement(
                    new String(Character.toChars(Integer.parseInt(m.group(1), 16)))));
        }
        m.appendTail(out);
        return out.toString().replace("&apos;", "'").replace("&quot;", "\"");
    }

    private static Map<String, String> render() throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        new XlsxRenderer(RenderLimits.defaults()).render(SampleDocuments.summary(20), out);
        return unzip(out.toByteArray());
    }

    @Test
    @DisplayName("수식 칸이 없고, 수식처럼 시작하는 글자는 '로 막는다(RP-N4)")
    void noFormulas() throws IOException {
        Map<String, String> entries = render();
        String all = String.join("\n", entries.values());
        for (Map.Entry<String, String> entry : entries.entrySet()) {
            if (entry.getKey().startsWith("xl/worksheets/")) {
                assertFalse(entry.getValue().contains("<f>") || entry.getValue().contains("<f "), entry.getKey() + "에 수식");
            }
        }
        assertTrue(all.contains("'=HYPERLINK("), "= 앞에 '");
        assertTrue(all.contains("'-cmd|"), "- 앞에 '");
        assertTrue(all.contains("'@SUM(1+1)"), "@ 앞에 '");
        assertTrue(all.contains("'+1"), "+ 앞에 '");
        assertFalse(all.contains(">=HYPERLINK("), "맨 앞이 =인 글자 칸이 없다");
        assertFalse(all.contains("\r\n바꿈"), "칸 안 줄바꿈은 빈칸으로");
    }

    @Test
    @DisplayName("첫 시트는 조건, 칸마다 시트 하나, 이름은 정리된다")
    void sheets() throws IOException {
        String workbook = render().get("xl/workbook.xml");
        int conditions = workbook.indexOf("name=\"조건\"");
        int attackers = workbook.indexOf("name=\"상위 공격자\"");
        assertTrue(conditions >= 0 && attackers > conditions, workbook);
        assertTrue(workbook.contains("name=\"존별 DDoS 통계\""));
    }

    @Test
    @DisplayName("칸 글자는 32,767자에서 자른다, 원래 글자(이모지)는 xlsx에 남는다")
    void cellLimit() throws IOException {
        String all = String.join("\n", render().values());
        assertFalse(all.contains("가".repeat(5001)));
        assertTrue(all.contains("공격🔥이름"), "xlsx에는 원래 글자 그대로(PDF만 □)");
        assertEquals(32_767, XlsxRenderer.safeText("x".repeat(40_000), 32_767).length());
        assertEquals("'=1", XlsxRenderer.safeText("=1", 32_767));
        assertEquals("' x", XlsxRenderer.safeText("\tx", 32_767));
        assertEquals("'공격", XlsxRenderer.safeText("'공격", 32_767), "이미 '로 시작하면 수식이 아니다 — 그대로");
    }

    @Test
    @DisplayName("수는 수 칸(t 없음 또는 n)으로 쓴다")
    void numbersAreNumbers() throws IOException {
        String attackers = render().entrySet().stream().filter(e -> e.getKey().startsWith("xl/worksheets/sheet3"))
                .map(Map.Entry::getValue).findFirst().orElseThrow();
        assertTrue(attackers.matches("(?s).*<c r=\"C\\d+\"[^>]*><v>1234(\\.0)?</v></c>.*"), "건수 1234가 수 칸");
    }

    @Test
    @DisplayName("시트 이름: 금지 문자·31자·겹침·빈 이름")
    void sheetNames() {
        Set<String> used = new HashSet<>();
        assertEquals("a b c", XlsxRenderer.sheetName("a[b]c", used));
        assertEquals("a b c (2)", XlsxRenderer.sheetName("a:b*c", used));
        assertEquals(31, XlsxRenderer.sheetName("가".repeat(40), used).length());
        assertEquals("항목", XlsxRenderer.sheetName("'///'", used));
        assertEquals("항목 (2)", XlsxRenderer.sheetName("History", used));
    }
}
