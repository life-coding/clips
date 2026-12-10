package dev.clipsplatform.data.lucene;

// G22: S15 무늬 연산(spec/ir/README.md §3.7)을 Lucene이 기준 구현(InMemoryQueryEngine)과 같게 답하는가.
// H21 ClickHouse 대조(TextMatchParityTest)와 같은 레코드 14건 × 필터 25개, 기대 건수를 손으로 적는다 — 두 엔진이 같이 틀려 통과하지 않게.
// 경계: 한글·이모지(코드 포인트 하나 = UTF-8 여러 바이트), 줄바꿈, ASCII만 접기(é/É), Lucene 연산 글자가 든 값(%·_·.), 목록 칸, 값 없음.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.PatternOp;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.TextPattern;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.memory.InMemoryQueryEngine;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.lucene.util.automaton.RegExp;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class TextMatchParityTest {

    private static final String RANGE =
            "\"time_range\":{\"from\":\"2026-11-20T00:00:00Z\",\"to\":\"2026-11-21T00:00:00Z\"}";

    @TempDir
    Path dir;

    private static List<TestRecord> records(FieldCatalog c) {
        String[][] rows = {
            {"EXPLOIT SMB RCE", "T1190,t1059"},
            {"exploit smb rce", null},
            {"ET SCAN Possible SSH Scan", "T1046,T1595"},
            {"ET POLICY curl", null},
            {"Trojan/Win32.SmartFortress2012", null},
            {"a가c", null},
            {"a가나c", null},
            {"a😀c", null},
            {"멀티\n줄", null},
            {"100%_x", null},
            {"1000x", null},
            {"é", null},
            {"É", null},
            {null, "T1059"},
        };
        List<TestRecord> out = new ArrayList<>();
        for (int i = 0; i < rows.length; i++) {
            TestRecord.Builder b = TestRecord.builder(c, i, Dataset.TENANT, Dataset.SITE_HQ,
                    String.format("2026-11-20T00:00:%02dZ", i)).device(60 + i).set("category", "threat");
            if (rows[i][0] != null) {
                b.set("signature", rows[i][0]);
            }
            if (rows[i][1] != null) {
                b.set("mitre_attack", List.of(rows[i][1].split(",")));
            }
            out.add(b.build());
        }
        return out;
    }

    private static Map<String, Integer> cases() {
        Map<String, Integer> out = new LinkedHashMap<>();
        out.put(match("ends_with", "RCE", false), 2);
        out.put(match("ends_with", "RCE", true), 1);
        out.put(match("ends_with", "가c", false), 1);
        out.put(match("ends_with", "_x", true), 1);
        out.put(pattern("wildcard", "EXPLOIT*SMB*", false), 2);
        out.put(pattern("wildcard", "EXPLOIT*SMB*", true), 1);
        out.put(pattern("wildcard", "a?c", true), 2);
        out.put(pattern("wildcard", "a??c", true), 1);
        out.put(pattern("wildcard", "멀티?줄", true), 1);
        out.put(pattern("wildcard", "100%_x", true), 1);
        out.put(pattern("wildcard", "1*", true), 2);
        out.put(pattern("wildcard", "É", false), 1);
        out.put(pattern("regex", "ET (SCAN|POLICY) .*", true), 2);
        out.put(pattern("regex", "et (scan|policy) .*", false), 2);
        out.put(pattern("regex", "(Trojan|Win32)/[A-Za-z0-9_.\\\\-]+", true), 1);
        out.put(pattern("regex", "a.c", true), 2);
        out.put(pattern("regex", "a.{2}c", true), 1);
        out.put(pattern("regex", "멀티.줄", true), 1);
        out.put(pattern("regex", "[^a-z ]+", false), 3);
        out.put(pattern("regex", "100%_x", true), 1);
        out.put(pattern("regex", "é", false), 1);
        out.put(pattern("regex", ".*", true), 13);
        out.put(patternOn("mitre_attack", "regex", "t1[01].*", false), 3);
        out.put(patternOn("mitre_attack", "wildcard", "T15*", true), 1);
        out.put("{\"op\":\"not\",\"node\":" + pattern("regex", ".*S.*", true) + "}", 11);
        return out;
    }

    @Test
    @DisplayName("끝 일치·와일드카드·정규식 25가지 — 기준 구현 건수를 못 박고 Lucene이 같은 행을 돌려준다 (§3.7)")
    void sameAsReference() throws Exception {
        try (LuceneFixture fixture = new LuceneFixture(dir, FieldCatalog.fromSchema())) {
            List<TestRecord> records = records(fixture.catalog);
            fixture.write(records);
            fixture.writer.flush();
            InMemoryQueryEngine memory = new InMemoryQueryEngine(Dataset.memory(fixture.catalog, records));
            ExecutionContext ctx = Results.context(Dataset.TENANT);
            for (Map.Entry<String, Integer> entry : cases().entrySet()) {
                SearchQuery query = IrReader.readSearchQuery(
                        Json.parse("{\"version\":\"v0\"," + RANGE + ",\"filter\":" + entry.getKey() + "}"), "/ir");
                Results.Search expected = Results.search(memory, query, ctx);
                assertEquals(entry.getValue(), expected.rows().size(), "기준 구현: " + entry.getKey());
                Results.Search actual = Results.search(fixture.engine, query, ctx);
                assertEquals(expected.rows(), actual.rows(), entry.getKey());
                // 무늬·끝 일치는 말 사전을 훑으므로 경고를 단다(query-engine.md §5.2).
                assertEquals(false, actual.outcome().warnings().isEmpty(), "경고: " + entry.getKey());
            }
        }
    }

    @Test
    @DisplayName("결정화 한도를 넘는 무늬는 query-too-complex (4.19 엔진 자동자 한도)")
    void determinizationLimitIsQueryTooComplex() throws Exception {
        try (LuceneFixture fixture = new LuceneFixture(dir, FieldCatalog.fromSchema())) {
            fixture.write(records(fixture.catalog));
            fixture.writer.flush();
            // (.*a.{20}) — NFA는 작지만 결정화하면 2^20 상태로 터지는 고전적 무늬. 기준 구현(NFA)은 받는다.
            SearchQuery query = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\"," + RANGE + ",\"filter\":"
                    + pattern("regex", ".*a.{20}", true) + "}"), "/ir");
            QueryException e = assertThrows(QueryException.class,
                    () -> Results.search(fixture.engine, query, Results.context(Dataset.TENANT)));
            assertEquals(ProblemTypes.QUERY_TOO_COMPLEX, e.problemType());
        }
    }

    @Test
    @DisplayName("Lucene 무늬 글: 영숫자 아닌 글자는 모두 이스케이프(연산 글자 @·\"·<도 글자), ASCII 펼치기, RegExp(NONE)로 읽힌다")
    void luceneRegExpText() throws Exception {
        assertEquals("[aA]\\.[^b-cB-C](\\@|\\<)", lucene(PatternOp.REGEX, "a\\.[^b-c](\\@|\\<)", false));
        assertEquals("100\\%\\_(.)*.", lucene(PatternOp.WILDCARD, "100%_*?", true));
        assertEquals("가(.){2}", lucene(PatternOp.REGEX, "가.{2}", true));
        for (String text : List.of(lucene(PatternOp.REGEX, "ET (SCAN|POLICY) .*", false),
                lucene(PatternOp.REGEX, "\\\"x\\\"\\#\\~\\&", true), lucene(PatternOp.WILDCARD, "a\nb*", false))) {
            new RegExp(text, RegExp.NONE).toAutomaton();
        }
    }

    // ------------------------------------------------------------------ 도우미

    private static String lucene(PatternOp op, String pattern, boolean caseSensitive) throws Exception {
        return TextPattern.compile(op, pattern, "/f").toLuceneRegExp(caseSensitive);
    }

    private static String match(String op, String value, boolean caseSensitive) {
        return "{\"op\":\"" + op + "\",\"field\":\"signature\",\"value\":\"" + value + "\",\"case_sensitive\":"
                + caseSensitive + "}";
    }

    private static String pattern(String op, String pattern, boolean caseSensitive) {
        return patternOn("signature", op, pattern, caseSensitive);
    }

    private static String patternOn(String field, String op, String pattern, boolean caseSensitive) {
        return "{\"op\":\"" + op + "\",\"field\":\"" + field + "\",\"pattern\":\"" + pattern + "\",\"case_sensitive\":"
                + caseSensitive + "}";
    }
}
