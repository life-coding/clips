package dev.clipsplatform.data.ingest.parse;

import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.CATALOG;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import dev.clipsplatform.data.ingest.config.Json;
import dev.clipsplatform.data.journal.FieldView;
import dev.clipsplatform.data.journal.JournalRecordView;
import java.io.IOException;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * 골든 테스트: schema/golden/&lt;모듈&gt;/input.txt → 기대 Journal 레코드(expected.json). Go 구현의 TestGolden과 같은
 * 대조(가른 칸 전부, 헤더, 필드 전부 — 값·타입·field_id 순서)를 한다.
 *
 * <p>레코드는 직접 쓴 protobuf 바이트를 Journal Java 디코더로 다시 읽어 대조한다. 그래서 이 테스트가 "바이트가
 * record.proto와 같은 모양인가"도 함께 지킨다.
 */
class GoldenTest {

    /** 원천 log-schema.json에 시각 칸이 없는 모듈(생성기 GoldenTest.NO_TIME_COLUMN과 같다, 작업 D6). */
    private static final java.util.Set<String> NO_TIME_COLUMN = java.util.Set.of("vmCallback");

    static Stream<String> goldenModules() throws IOException {
        try (Stream<Path> dirs = Files.list(ParseTestSupport.repoRoot().resolve("schema/golden"))) {
            // formats/는 모듈 골든이 아니라 형식 골든이다(작업 A10, FormatGoldenTest가 읽는다).
            // 펼치기 모듈(expanded.json만 있는 골든)은 뺀다: Java ingest는 펼치기를 구현하지 않았다(D5는 Go만 — Java는
            // D4부터 언어 결정 전 스파이크로 멈춰 있다). 펼치기 칸은 매핑된 칸이라 이 엔진은 그 값을 담지 않는다.
            return dirs.filter(Files::isDirectory).filter(p -> Files.exists(p.resolve("expected.json")))
                    .map(p -> p.getFileName().toString())
                    .filter(name -> !name.equals("formats")).sorted().toList().stream();
        }
    }

    @Test
    void coversEveryModule() throws IOException {
        long all;
        try (Stream<Path> dirs = Files.list(ParseTestSupport.repoRoot().resolve("schema/golden"))) {
            all = dirs.filter(Files::isDirectory).filter(p -> !p.getFileName().toString().equals("formats")).count();
        }
        assertEquals(CATALOG.modules().size(), all, "골든 모듈 수와 생성물 모듈 수 — 모두 덮어야 한다");
    }

    @ParameterizedTest
    @MethodSource("goldenModules")
    @SuppressWarnings("unchecked")
    void golden(String dir) throws IOException {
        Path base = ParseTestSupport.repoRoot().resolve("schema/golden").resolve(dir);
        Map<String, Object> want = (Map<String, Object>) Json.parse(
                Files.readString(base.resolve("expected.json"), StandardCharsets.UTF_8));
        byte[] line = ParseTestSupport.goldenLine(dir);
        Catalog.ModuleDef mod = ParseTestSupport.module((String) want.get("module"));

        ParseTestSupport.Parsed parsed = ParseTestSupport.parse(line, mod);
        assertFalse(parsed.outcome().failed() || parsed.outcome().skipped(), "거절됨: 이유 " + parsed.outcome().reason());
        checkParsedColumns(parsed.parser(), mod, (Map<String, Object>) want.get("parsed_columns"));

        JournalRecordView rec = parsed.record();
        checkHeader(rec, (Map<String, Object>) want.get("journal_header"), NO_TIME_COLUMN.contains((String) want.get("module")));
        checkFields(rec, (List<Object>) want.get("fields"));
        assertArrayEquals(line, rec.rawBytes(), "raw가 원문과 다르다");
    }

    private static void checkParsedColumns(LineParser p, Catalog.ModuleDef mod, Map<String, Object> want) {
        Map<String, String> got = new TreeMap<>();
        for (int i = 0; i < mod.columnCount(); i++) {
            if (p.hasValue(i)) {
                got.put(mod.columnName(i), p.valueText(i));
            }
        }
        Map<String, String> expect = new TreeMap<>();
        want.forEach((k, v) -> {
            if (!k.equals("$comment")) {
                expect.put(k, (String) v);
            }
        });
        assertEquals(expect, got, "가른 칸");
    }

    @SuppressWarnings("unchecked")
    private static void checkHeader(JournalRecordView rec, Map<String, Object> h, boolean noTimeColumn) {
        assertEquals(num(h.get("module_id")), rec.moduleId(), "module_id");
        assertEquals(num(h.get("device_type")), rec.deviceType(), "device_type");
        assertEquals(num(h.get("schema_version")), rec.schemaVersion(), "schema_version");
        assertEquals(0, rec.tenantId());
        assertEquals(0, rec.siteId());
        assertEquals(0, rec.deviceId());
        assertEquals(1, rec.recvTimeUs(), "recv_time은 Source 값");
        int flags = 0;
        for (Object f : (List<Object>) h.get("flags")) {
            flags |= switch ((String) f) {
                case "FLAG_PARSE_PARTIAL" -> RecordFlags.PARSE_PARTIAL;
                case "FLAG_PARSE_FAILED" -> RecordFlags.PARSE_FAILED;
                case "FLAG_RAW_TRUNCATED" -> RecordFlags.RAW_TRUNCATED;
                case "FLAG_DEVICE_UNKNOWN" -> RecordFlags.DEVICE_UNKNOWN;
                default -> throw new AssertionError("모르는 플래그 " + f);
            };
        }
        assertEquals(flags, rec.flags(), "flags");
        long wantTime = ((BigDecimal) h.get("event_time_us")).longValueExact();
        if (noTimeColumn) {
            // 원천에 시각 칸이 없는 모듈: 참조 매퍼는 0을 적고 ingest는 수신 시각으로 채운다(parse 규칙).
            assertEquals(0, wantTime, "시각 칸 없는 모듈의 골든 event_time_us");
            wantTime = rec.recvTimeUs();
        }
        assertEquals(wantTime, rec.eventTimeUs(), "event_time_us");
    }

    private static int num(Object o) {
        return ((BigDecimal) o).intValueExact();
    }

    @SuppressWarnings("unchecked")
    private static void checkFields(JournalRecordView rec, List<Object> expect) {
        List<String> got = new ArrayList<>();
        int prev = -1;
        for (int i = 0; i < rec.fieldCount(); i++) {
            FieldView f = rec.field(i);
            if (f.fieldId() < prev) {
                throw new AssertionError("fields가 field_id 오름차순이 아니다");
            }
            prev = f.fieldId();
            got.add(f.fieldId() + "=" + fieldText(f));
        }
        List<String> want = new ArrayList<>();
        for (Object o : expect) {
            Map<String, Object> w = (Map<String, Object>) o;
            want.add(num(w.get("field_id")) + "=" + expectText(w));
        }
        assertEquals(want, got, "필드(값·타입·순서)");
    }

    private static String fieldText(FieldView f) {
        return switch (f.kind()) {
            case STR -> "str:" + f.stringValue();
            case I64 -> "i64:" + f.longValue();
            case F64 -> "f64:" + f.doubleValue();
            case BOOL -> "b:" + f.booleanValue();
            case IP -> "ip:" + ipText(f.ipBytes());
            case TS_US -> "ts:" + f.longValue();
            case STR_LIST -> {
                List<String> v = new ArrayList<>();
                for (int i = 0; i < f.stringListSize(); i++) {
                    v.add(f.stringListValue(i));
                }
                yield "strs:" + v;
            }
            case I64_LIST -> {
                List<Long> v = new ArrayList<>();
                for (int i = 0; i < f.int64ListSize(); i++) {
                    v.add(f.int64ListValue(i));
                }
                yield "i64s:" + v;
            }
            default -> "없음";
        };
    }

    private static String ipText(byte[] b) {
        try {
            return InetAddress.getByAddress(b).getHostAddress() + "/" + b.length;
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    @SuppressWarnings("unchecked")
    private static String expectText(Map<String, Object> w) {
        String type = (String) w.get("type");
        Object v = w.get("value");
        return switch (type) {
            case "string", "country" -> "str:" + v;
            case "int32", "int64" -> "i64:" + ((BigDecimal) v).longValueExact();
            case "double" -> "f64:" + ((BigDecimal) v).doubleValue();
            case "bool" -> "b:" + v;
            case "ip" -> {
                try {
                    // 테스트 기대값의 숫자 주소다(이름 조회 없음).
                    yield "ip:" + ipText(InetAddress.getByName((String) v).getAddress());
                } catch (IOException e) {
                    throw new AssertionError(e);
                }
            }
            case "timestamp" -> "ts:" + ((BigDecimal) w.get("value_us")).longValueExact();
            case "string[]" -> "strs:" + v;
            case "int64[]" -> {
                List<Long> out = new ArrayList<>();
                for (Object x : (List<Object>) v) {
                    out.add(Long.parseLong((String) x));
                }
                yield "i64s:" + out;
            }
            default -> throw new AssertionError("모르는 타입 " + type);
        };
    }
}
