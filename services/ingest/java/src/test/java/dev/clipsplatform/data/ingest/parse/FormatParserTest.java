package dev.clipsplatform.data.ingest.parse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import dev.clipsplatform.data.journal.JournalRecordView;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.stream.Stream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * 새 형식(작업 A10)을 LineParser 전체 경로로 본다: 모듈 고르기(header·key·const·column), 봉투 칸 매핑, 중복 키 정책,
 * 사전에 없는 키의 PARTIAL. <b>Go formats_test.go의 TestFormatParser와 같은 사례·같은 기대값이다.</b>
 */
class FormatParserTest {

    /** 사용자 등록 번호 범위(ADR-0011 결정 7)의 시험용 field_id: 모듈 m의 칸 i = base + m*1000 + i, raw는 +500. */
    private static final int BASE = 1_000_000_000;

    record TestModule(String key, String logId, List<String> columns) {
    }

    private static TestModule mod(String key, String logId, String... columns) {
        return new TestModule(key, logId, List.of(columns));
    }

    private static Parsers.Parser parser(String id, Parsers.BodyKind body, Parsers.Framing framing, boolean required,
                                         Parsers.ModuleSource src, String name, Parsers.DuplicateKey dup) {
        List<String> header = List.of();
        byte headerSep = 0;
        int pairSepHeader = -1;
        byte pairSep = ' ';
        int minFields = 1;
        byte delimiter = 0;
        byte quote = 0;
        int column = -1;
        switch (body) {
            case CEF -> {
                header = List.of("cef_version", "device_vendor", "device_product", "device_version", "signature_id", "name",
                        "severity");
                headerSep = '|';
                minFields = 7;
            }
            case LEEF -> {
                header = List.of("leefversion", "vendor", "product", "version", "eventid", "delimiter");
                headerSep = '|';
                pairSepHeader = 5;
                pairSep = '\t';
                minFields = 5;
            }
            case DELIMITED -> {
                delimiter = ',';
                quote = '"';
                column = 0;
            }
            default -> {
                // kv·json은 기본값.
            }
        }
        return new Parsers.Parser(id, List.of("NGFW"), id, framing, required, body, src, column, name, minFields,
                new Parsers.Limits(65536, 512, 8192), "UTC", dup, delimiter, quote, header, headerSep, pairSepHeader, pairSep,
                (byte) '=', "\"'", true, Parsers.ArrayMode.INDEX, 8);
    }

    private static Parsers.Parser parser(String id, Parsers.BodyKind body, Parsers.Framing framing,
                                         Parsers.ModuleSource src, String name) {
        return parser(id, body, framing, false, src, name, Parsers.DuplicateKey.LAST);
    }

    static Catalog catalog(Parsers.Parser p, List<TestModule> mods) {
        List<Modules.Module> modules = new ArrayList<>();
        Map<Integer, List<Parsers.Column>> columns = new HashMap<>();
        for (int m = 0; m < mods.size(); m++) {
            TestModule tm = mods.get(m);
            int id = BASE + m;
            modules.add(new Modules.Module(id, tm.key(), "test", p.id(), p.deviceTypes(), tm.columns().size(), tm.logId()));
            List<Parsers.Column> cols = new ArrayList<>();
            for (int i = 0; i < tm.columns().size(); i++) {
                int fid = BASE + m * 1000 + i;
                String name = tm.columns().get(i);
                cols.add(new Parsers.Column(name, fid, fid + 500, FieldIds.FieldType.STRING, false, "", name, "ci", ""));
            }
            columns.put(id, cols);
        }
        return Catalog.build(new Catalog.Tables(1, n -> n.equals("NGFW") ? OptionalInt.of(1) : OptionalInt.empty(),
                List.of(p), modules, columns, Map.of()));
    }

    static Stream<Arguments> cases() {
        Parsers.Parser cef = parser("cef", Parsers.BodyKind.CEF, Parsers.Framing.SYSLOG, Parsers.ModuleSource.HEADER,
                "signature_id");
        List<TestModule> cefMods = List.of(mod("port_scan", "100", "device_vendor", "src", "msg", "syslog.hostname", "act"),
                mod("allowed", "200", "src"));
        List<TestModule> kvMods = List.of(mod("vpn", "13", "logid", "user", "ip"));
        Parsers.Parser json = parser("json", Parsers.BodyKind.JSON, Parsers.Framing.NONE, Parsers.ModuleSource.CONST,
                "audit");
        List<TestModule> jsonMods = List.of(mod("audit", "audit", "user.name", "src.ip", "tags.0", "tags.1"));
        Parsers.Parser ssh = parser("ssh", Parsers.BodyKind.KV, Parsers.Framing.SYSLOG_RFC3164, true,
                Parsers.ModuleSource.HEADER, "syslog.app_name", Parsers.DuplicateKey.LAST);
        List<TestModule> sshMods = List.of(mod("sshd", "sshd", "syslog.timestamp", "syslog.procid", "user"));
        Parsers.Parser leef = parser("leef", Parsers.BodyKind.LEEF, Parsers.Framing.SYSLOG, Parsers.ModuleSource.HEADER,
                "eventid");
        List<TestModule> leefMods = List.of(mod("ev", "event", "vendor", "src"));
        Parsers.Parser csv = parser("csv", Parsers.BodyKind.DELIMITED, Parsers.Framing.NONE, Parsers.ModuleSource.COLUMN,
                "");
        List<TestModule> csvMods = List.of(mod("t", "T", "type", "msg"));
        return Stream.of(
                Arguments.of("CEF 헤더로 모듈 + 봉투 칸 + 모르는 키", cef, cefMods,
                        "<134>Dec  6 10:00:00 fw01 CEF:0|Clips|Firewall|1.0|100|Port scan|7|src=192.0.2.10 msg=Port scan from host act=blocked extra=1",
                        -1, "port_scan", Map.of("device_vendor", "Clips", "src", "192.0.2.10", "msg", "Port scan from host",
                                "syslog.hostname", "fw01", "act", "blocked"), true),
                Arguments.of("CEF 다른 모듈", cef, cefMods, "CEF:0|Clips|Firewall|1.0|200|Allowed|1|src=a", -1, "allowed",
                        Map.of("src", "a"), false),
                Arguments.of("CEF 모르는 모듈", cef, cefMods, "CEF:0|Clips|Firewall|1.0|300|X|1|src=a",
                        Catalog.REJECT_UNKNOWN_MODULE, "", Map.of(), false),
                Arguments.of("kv 키로 모듈, 중복은 뒤", kv(Parsers.DuplicateKey.LAST), kvMods,
                        "logid=13 user=alice user=bob ip=198.51.100.9", -1, "vpn",
                        Map.of("logid", "13", "user", "bob", "ip", "198.51.100.9"), false),
                Arguments.of("kv 중복은 앞", kv(Parsers.DuplicateKey.FIRST), kvMods, "logid=13 user=alice user=bob", -1, "vpn",
                        Map.of("logid", "13", "user", "alice"), false),
                Arguments.of("kv 중복 거절", kv(Parsers.DuplicateKey.REJECT), kvMods, "logid=13 user=alice user=bob",
                        Catalog.REJECT_DUPLICATE_KEY, "", Map.of(), false),
                Arguments.of("kv 칸 없는 키의 중복은 상관없다", kv(Parsers.DuplicateKey.REJECT), kvMods, "logid=13 x=1 x=2", -1,
                        "vpn", Map.of("logid", "13"), true),
                Arguments.of("kv 모듈 키 없음", kv(Parsers.DuplicateKey.LAST), kvMods, "user=alice",
                        Catalog.REJECT_UNKNOWN_MODULE, "", Map.of(), false),
                Arguments.of("JSON const 모듈, 점 경로", json, jsonMods,
                        "{\"user\":{\"name\":\"alice\"},\"src\":{\"ip\":\"192.0.2.1\"},\"tags\":[\"a\",\"b\"]}", -1, "audit",
                        Map.of("user.name", "alice", "src.ip", "192.0.2.1", "tags.0", "a", "tags.1", "b"), false),
                Arguments.of("JSON null·빈 문자열은 값 없음", json, jsonMods, "{\"user\":{\"name\":null},\"src\":{\"ip\":\"\"}}",
                        -1, "audit", Map.of(), false),
                Arguments.of("3164 TAG로 모듈", ssh, sshMods, "<38>Dec  6 10:00:00 host01 sshd[42]: user=root", -1, "sshd",
                        Map.of("syslog.timestamp", "Dec  6 10:00:00", "syslog.procid", "42", "user", "root"), false),
                Arguments.of("3164 다른 TAG", ssh, sshMods, "<38>Dec  6 10:00:00 host01 cron[1]: user=root",
                        Catalog.REJECT_UNKNOWN_MODULE, "", Map.of(), false),
                Arguments.of("3164 TAG 없음", ssh, sshMods, "<38>Dec  6 10:00:00 host01 user=root",
                        Catalog.REJECT_TOO_FEW_FIELDS, "", Map.of(), false),
                Arguments.of("LEEF 1.0", leef, leefMods, "LEEF:1.0|Clips|IPS|1.0|event|src=192.0.2.1", -1, "ev",
                        Map.of("vendor", "Clips", "src", "192.0.2.1"), false),
                Arguments.of("CSV 따옴표", csv, csvMods, "T,\"hello, \"\"world\"\"\"", -1, "t",
                        Map.of("type", "T", "msg", "hello, \"world\""), false),
                Arguments.of("제어문자는 지우고 PARTIAL", kv(Parsers.DuplicateKey.LAST), kvMods, "logid=13 user=al\u0001ice", -1,
                        "vpn", Map.of("logid", "13", "user", "alice"), true));
    }

    private static Parsers.Parser kv(Parsers.DuplicateKey dup) {
        return parser("kv", Parsers.BodyKind.KV, Parsers.Framing.SYSLOG, false, Parsers.ModuleSource.KEY, "logid", dup);
    }

    @ParameterizedTest(name = "{0}")
    @MethodSource("cases")
    void formatParser(String name, Parsers.Parser p, List<TestModule> mods, String line, int reason, String module,
                      Map<String, String> want, boolean partial) {
        Catalog cat = catalog(p, mods);
        LineParser lp = new LineParser(cat, 1 << 20);
        Source src = new Source(cat.parsers().get(0), 0, 0, 0, 1, 0);
        ParseTestSupport.Parsed r = ParseTestSupport.parse(lp, line.getBytes(StandardCharsets.UTF_8), src, 1);
        Outcome out = r.outcome();
        if (reason >= 0) {
            assertEquals(true, out.failed(), "거절해야 한다");
            assertEquals(reason, out.reason(), "거절 이유");
            return;
        }
        assertEquals(false, out.failed(), "거절 이유 " + out.reason());
        Catalog.ModuleDef m = out.module();
        assertEquals(module, m.key());
        JournalRecordView rec = r.record();
        assertEquals(partial, (out.flags() & RecordFlags.PARSE_PARTIAL) != 0, "PARTIAL");
        for (int i = 0; i < m.columnCount(); i++) {
            String col = m.columnName(i);
            String v = ParseTestSupport.str(rec, m.columnFieldId(i));
            if (want.containsKey(col)) {
                assertNotNull(v, "칸 " + col);
                assertEquals(want.get(col), v, "칸 " + col);
            } else {
                assertNull(v, "칸 " + col + "은 비어야 한다");
            }
        }
    }

    static Stream<Arguments> badTables() {
        Parsers.Parser json0 = parser("b", Parsers.BodyKind.JSON, Parsers.Framing.NONE, Parsers.ModuleSource.KEY, "k");
        json0 = new Parsers.Parser(json0.id(), json0.deviceTypes(), json0.formatVersion(), json0.framing(),
                json0.framingRequired(), json0.body(), json0.moduleSource(), json0.moduleColumn(), json0.moduleName(),
                json0.minFields(), json0.limits(), json0.defaultTimezone(), json0.duplicateKey(), json0.delimiter(),
                json0.quote(), json0.header(), json0.headerSep(), json0.pairSepHeader(), json0.pairSep(), json0.kvSep(),
                json0.quoteChars(), json0.backslashEscape(), json0.arrays(), 0);
        Parsers.Parser constKv = parser("c", Parsers.BodyKind.KV, Parsers.Framing.NONE, Parsers.ModuleSource.CONST, "x");
        return Stream.of(
                Arguments.of("헤더에 없는 모듈 칸",
                        parser("a", Parsers.BodyKind.CEF, Parsers.Framing.NONE, Parsers.ModuleSource.HEADER, "nope"),
                        List.of()),
                Arguments.of("JSON 깊이 0", json0, List.of()),
                Arguments.of("const 모듈이 둘", constKv, List.of(mod("x", "x", "a"), mod("y", "y", "a"))),
                Arguments.of("const 모듈이 없다", constKv, List.of()),
                Arguments.of("kv에 칸 번호",
                        parser("e", Parsers.BodyKind.KV, Parsers.Framing.NONE, Parsers.ModuleSource.COLUMN, ""), List.of()));
    }

    /** 실행 중 표(D3)가 생성기 검사를 건너뛰어도 Catalog가 막는다. Go TestBuildFromRejectsBadTables와 같다. */
    @ParameterizedTest(name = "{0}")
    @MethodSource("badTables")
    void buildRejectsBadTables(String name, Parsers.Parser p, List<TestModule> mods) {
        assertThrows(IllegalStateException.class, () -> catalog(p, mods));
    }
}
