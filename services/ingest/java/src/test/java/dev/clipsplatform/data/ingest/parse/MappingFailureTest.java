package dev.clipsplatform.data.ingest.parse;

import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.CATALOG;
import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.goldenLine;
import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.module;
import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.parse;
import static dev.clipsplatform.data.ingest.parse.ParseTestSupport.str;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.journal.JournalRecordView;
import dev.clipsplatform.data.schema.FieldIds;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 정규화 실패 경로. 성공 경로(10개 모듈의 공통·카테고리·장비 고유 필드 전부)는 {@link GoldenTest}가 본다. 여기서는
 * schema/README.md §11의 보존 규칙(keep_raw)과 D1 중 결정(event_time을 모르면 recv_time, 범위 밖 날짜는 변환 실패)을
 * 본다. <b>Go 구현의 mapping_test.go와 같은 시나리오다.</b>
 */
class MappingFailureTest {

    private static String text(byte[] b) {
        return new String(b, StandardCharsets.UTF_8);
    }

    private static byte[] bytes(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    private static byte[] setColumn(String moduleKey, String column, String value) {
        Catalog.ModuleDef mod = module(moduleKey);
        String[] cols = text(goldenLine(moduleKey)).split("`", -1);
        cols[mod.columnIndex(column).orElseThrow()] = value;
        return bytes(String.join("`", cols));
    }

    @Test
    void mappingFailureKeepsRaw() {
        Catalog.ModuleDef mod = module("Aips_Event");
        String line = text(goldenLine("Aips_Event"))
                .replace("priority=Very_HIGH", "priority=EXTREME")
                .replace("stime=20190528T111400.671", "stime=20190230T111400.671");
        ParseTestSupport.Parsed r = parse(bytes(line), mod);
        JournalRecordView rec = r.record();
        assertTrue((r.outcome().flags() & RecordFlags.PARSE_PARTIAL) != 0, "변환 실패는 FLAG_PARSE_PARTIAL");
        assertNull(rec.findField(FieldIds.SEVERITY), "사전에 없는 코드는 대상 필드를 비운다");
        for (Map.Entry<String, String> e : Map.of("priority", "EXTREME", "stime", "20190230T111400.671").entrySet()) {
            int col = mod.columnIndex(e.getKey()).orElseThrow();
            assertEquals(e.getValue(), str(rec, mod.columnRawFieldId(col)), "raw." + e.getKey());
        }
        // 시각 변환에 실패하면 event_time은 수신 시각이다(D1 중 결정 ②). 구분은 PARTIAL + raw.stime.
        assertEquals(rec.recvTimeUs(), rec.eventTimeUs(), "없는 날짜(2월 30일)면 event_time = recv_time");
    }

    @Test
    void sumOverflowKeepsRaw() {
        // sum 변환을 쓰던 PoC 모듈(TG tgFirewallAllow)이 A8에서 빠졌다. 변환은 엔진 기능으로 남으므로 이 테스트만의
        // 카탈로그에서 traffic_allow의 bytes 규칙을 tx_bytes + rx_bytes 합계로 바꿔 경로를 지킨다. 공유 CATALOG는
        // 건드리지 않는다(ModuleDef는 만든 뒤 바꾸지 않는다는 계약이 그쪽에는 그대로다).
        Catalog cat = Catalog.build();
        Catalog.ModuleDef mod = cat.modules().stream().filter(m -> m.key().equals("traffic_allow")).findFirst()
                .orElseThrow();
        int sent = mod.columnIndex("tx_bytes").orElseThrow();
        int rcvd = mod.columnIndex("rx_bytes").orElseThrow();
        boolean replaced = false;
        for (int i = 0; i < mod.rules.length; i++) {
            Catalog.Rule old = mod.rules[i];
            if (old.target == FieldIds.BYTES) {
                mod.rules[i] = new Catalog.Rule(old.target, Catalog.T_INT64, false, Catalog.X_SUM, new int[]{sent, rcvd},
                        new int[]{mod.columnRawFieldId(sent), mod.columnRawFieldId(rcvd)}, null, 0, null, Catalog.TF_NONE);
                replaced = true;
            }
        }
        assertTrue(replaced, "traffic_allow에 bytes 규칙이 없다");
        String[] cols = text(goldenLine("traffic_allow")).split("`", -1);
        cols[sent] = "9223372036854775807";
        cols[rcvd] = "1";
        ParseTestSupport.Parsed r = parse(new LineParser(cat, 1 << 20), bytes(String.join("`", cols)),
                ParseTestSupport.sourceFor(mod), 1);
        JournalRecordView rec = r.record();
        assertTrue((r.outcome().flags() & RecordFlags.PARSE_PARTIAL) != 0);
        assertNull(rec.findField(FieldIds.BYTES), "넘친 합계는 필드를 비운다");
        assertEquals("1", str(rec, mod.columnRawFieldId(rcvd)), "넘치게 만든 칸의 원값을 raw로 남긴다");
    }

    @Test
    void outOfRangeDateKeepsRaw() {
        Catalog.ModuleDef mod = module("dpxIps");
        // 월 99: 예외가 아니라 변환 실패다(D1 중 결정 ③, A4가 기준 구현에서 고친 버그).
        ParseTestSupport.Parsed r = parse(setColumn("dpxIps", "date", "20249907"), mod);
        JournalRecordView rec = r.record();
        assertFalse(r.outcome().failed());
        assertTrue((r.outcome().flags() & RecordFlags.PARSE_PARTIAL) != 0, "PARTIAL이어야 한다");
        assertEquals("20249907", str(rec, mod.columnRawFieldId(mod.columnIndex("date").orElseThrow())));
        assertEquals(rec.recvTimeUs(), rec.eventTimeUs(), "event_time = recv_time");
    }

    @Test
    void parseFailedUsesRecvTime() {
        Catalog.ModuleDef mod = module("dpxIps");
        long recv = 1_800_000_000_000_000L;
        Source src = new Source(mod.parser(), 0, 0, 0, 4, 0);
        ParseTestSupport.Parsed r = parse(new LineParser(CATALOG, 1 << 20), bytes("not a dpx line"), src, recv);
        assertTrue(r.outcome().failed());
        assertEquals(recv, r.record().eventTimeUs(), "파싱 실패 레코드의 event_time = recv_time");
        assertEquals(recv, r.outcome().eventTimeUs());
    }
}
