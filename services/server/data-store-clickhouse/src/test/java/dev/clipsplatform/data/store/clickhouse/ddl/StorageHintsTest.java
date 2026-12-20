package dev.clipsplatform.data.store.clickhouse.ddl;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import org.junit.jupiter.api.Test;

/** 힌트 파일이 스키마와 어긋나면 DDL을 만들지 않고 실패하는가. */
class StorageHintsTest {

    private static String committed() throws IOException {
        return Files.readString(DdlUpToDateTest.ddlDir().resolve("storage.properties"), StandardCharsets.UTF_8);
    }

    private static StorageLayout layoutOf(String properties) throws IOException {
        try (InputStream in = new ByteArrayInputStream(properties.getBytes(StandardCharsets.UTF_8))) {
            return StorageLayout.of(StorageHints.read(in));
        }
    }

    private static void assertRejected(String properties, String expectedInMessage) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> layoutOf(properties));
        assertTrue(e.getMessage().contains(expectedInMessage), e.getMessage());
    }

    @Test
    void committedHintsAreValid() throws IOException {
        String properties = committed();
        assertDoesNotThrow(() -> layoutOf(properties));
    }

    @Test
    void unknownKeyIsRejected() throws IOException {
        assertRejected(committed() + "\nindex.blom_filter = src_ip\n", "모르는 키");
    }

    @Test
    void unknownFieldIsRejected() throws IOException {
        assertRejected(committed().replace("index.bloom_filter = src_ip,", "index.bloom_filter = no_such_field,"),
                "no_such_field");
    }

    @Test
    void nonIdentifierIsRejected() throws IOException {
        assertRejected(committed().replace("index.ngram = url,", "index.ngram = url) TYPE x,"), "이름 꼴");
    }

    @Test
    void ngramOnNonStringIsRejected() throws IOException {
        assertRejected(committed().replace("index.ngram = url,", "index.ngram = src_port, url,"), "string");
    }

    @Test
    void lowCardinalityOnHeaderIsRejected() throws IOException {
        assertRejected(committed().replace("low_cardinality = action,", "low_cardinality = device_id, action,"),
                "string");
    }

    @Test
    void rollupDimensionMissingInASourceIsRejected() throws IOException {
        // signature는 threat에만 있다. 카테고리를 가로지르는 stats 롤업의 차원이 될 수 없다.
        assertRejected(committed().replace("rollup.stats.dimensions = category,",
                "rollup.stats.dimensions = signature, category,"), "에 없는 필드: signature");
    }

    @Test
    void sumOfNonNumberIsRejected() throws IOException {
        assertRejected(committed().replace("rollup.stats.sums = bytes, pkts", "rollup.stats.sums = action"),
                "숫자 필드가 아니다");
    }

    @Test
    void missingCategoryOfAMappedModuleIsRejected() throws IOException {
        assertRejected(committed().replace("table.categories = traffic, threat, ddos",
                "table.categories = traffic, threat").replace("retention_days.ddos = 180", "")
                .replace("rollup.stats.sources = traffic, threat, ddos", "rollup.stats.sources = traffic, threat"),
                "모두 덮지 않는다");
    }

    @Test
    void attackLinkIsChecked() throws IOException {
        // F12(S9): 연결된 레코드의 키·최고치 필드는 연결 원본에 있어야 하고, 최고치 타입은 원천과 같아야 한다.
        assertRejected(committed().replace("attack.link.key = threat_attack_id", "attack.link.key = attack_id"),
                "attack.link.key");
        assertRejected(committed().replace("attack.link.peak.rate = threat_rate", "attack.link.peak.rate = signature"),
                "attack.link.peak.rate");
        assertRejected(committed().replace("attack.link.source = threat", "attack.link.source = ddos"), "원천과 같은");
        // 원천 최고치(attack.peaks)에 없는 필드의 짝은 받지 않는다.
        assertRejected(committed().replace("attack.link.peak.rate", "attack.link.peak.bytes"), "attack.link");
    }

    @Test
    void attackLinkDeclaresTheLinkedPeak() throws IOException {
        StorageLayout.AttackLinkView link = layoutOf(committed()).attackState().orElseThrow().link().orElseThrow();
        org.junit.jupiter.api.Assertions.assertEquals("log_threat", link.source());
        org.junit.jupiter.api.Assertions.assertEquals("threat_rate", link.peaks().get("max_rate").field());
        org.junit.jupiter.api.Assertions.assertEquals("mv_ddos_attack_state_threat", link.mv());
    }

    @Test
    void badIntervalIsRejected() throws IOException {
        assertRejected(committed().replace("rollup.intervals = 1m, 1h, 1d", "rollup.intervals = 1m, 1w"), "간격");
    }

    @Test
    void rollupIntervalOutsideGlobalIntervalsIsRejected() throws IOException {
        // A8: 롤업별 간격은 전체 간격의 부분집합이어야 한다. 보관 기간(rollup.retention_days.<간격>)이 거기에만 있다.
        assertRejected(committed().replace("rollup.device_types.intervals = 1d", "rollup.device_types.intervals = 1w"),
                "rollup.intervals에 없는 간격");
        assertRejected(committed().replace("rollup.device_types.intervals = 1d", "rollup.device_types.intervals = 1d, 1d"),
                "두 번");
    }

    @Test
    void statementsSplitOnePerStatementWithoutSemicolons() {
        ClickHouseDdl ddl = new ClickHouseDdl(StorageLayout.load());
        List<String> create = DdlStatements.split(ddl.files().get(ClickHouseDdl.CREATE_FILE));
        org.junit.jupiter.api.Assertions.assertEquals(ddl.createStatements(), create);
        List<String> drop = DdlStatements.split(ddl.files().get(ClickHouseDdl.DROP_FILE));
        org.junit.jupiter.api.Assertions.assertEquals(ddl.dropStatements(), drop);
        for (String statement : create) {
            assertTrue(statement.indexOf(';') < 0, statement);
        }
    }

    @Test
    void entityKindsAreChecked() throws IOException {
        // F13: 종류는 원천 테이블의 공통·카테고리 필드여야 한다. signature는 threat에만 있다.
        assertRejected(committed().replace("traffic.app", "traffic.signature"), "traffic.signature");
        assertRejected(committed().replace("traffic.app", "traffic.no_such_field"), "no_such_field");
        // 헤더 칸·실수는 개체가 아니다.
        assertRejected(committed().replace("traffic.app", "traffic.device_id"), "공통·카테고리 필드가 아니다");
        assertRejected(committed().replace("traffic.app", "metrics.cpu_usage"), "개체로 모을 수 없는 타입");
        assertRejected(committed().replace("traffic.app", "trafic.app"), "원본 테이블이 없는 카테고리");
        assertRejected(committed().replace("traffic.app", "traffic_app"), "<카테고리>.<필드>");
        assertRejected(committed().replace("traffic.app", "traffic.app, traffic.app"), "두 번");
    }

    @Test
    void entityActionsAndRetentionAreChecked() throws IOException {
        // 조치 값은 SQL 상수가 되므로 이름 꼴(소문자)만 받는다 — 비교 키 꼴이 아니면 조건이 조용히 아무것도 고르지 않는다.
        assertRejected(committed().replace("entity.action.traffic.dst_port = allow",
                "entity.action.traffic.dst_port = Allow"), "이름 꼴");
        // 목록에 없는 종류의 조치 조건은 모르는 키다(오타가 조용히 무시되지 않게).
        assertRejected(committed().replace("entity.action.traffic.dst_port", "entity.action.traffic.dst_ip"), "모르는 키");
        assertRejected(committed().replace("entity.retention_days = 90", "entity.retention_days = 30"), "35일");
        // 없으면 기본 90일.
        org.junit.jupiter.api.Assertions.assertEquals(StorageHints.DEFAULT_ENTITY_RETENTION_DAYS,
                layoutOf(committed().replace("entity.retention_days = 90", "")).entitySeen().orElseThrow()
                        .retentionDays());
    }

    @Test
    void entityKindsDeclareShapeAndActionCondition() throws IOException {
        StorageLayout.EntitySeenTable entity = layoutOf(committed()).entitySeen().orElseThrow();
        org.junit.jupiter.api.Assertions.assertEquals("entity_seen_daily", entity.table());
        java.util.Map<String, StorageLayout.EntityKindView> kinds = new java.util.LinkedHashMap<>();
        entity.kinds().forEach(k -> kinds.put(k.category() + "." + k.field(), k));
        org.junit.jupiter.api.Assertions.assertEquals(StorageLayout.EntityValueShape.IP,
                kinds.get("traffic.src_ip").shape());
        org.junit.jupiter.api.Assertions.assertEquals(StorageLayout.EntityValueShape.PORT,
                kinds.get("traffic.dst_port").shape());
        org.junit.jupiter.api.Assertions.assertEquals(StorageLayout.EntityValueShape.TEXT,
                kinds.get("traffic.app").shape());
        // action은 ci라 비교 키 칸이 있다 — 대문자 라벨(Deny)도 같은 값으로 고른다.
        org.junit.jupiter.api.Assertions.assertEquals("ifNull(`action__key`, `action`)",
                kinds.get("traffic.src_ip").actionValue());
        org.junit.jupiter.api.Assertions.assertEquals("", kinds.get("threat.src_ip").actionValue());
        // entity.kinds가 없으면 표를 만들지 않는다.
        String without = committed().replace("entity.kinds = threat.src_ip, threat.dst_ip, threat.signature, "
                + "traffic.src_ip, traffic.dst_port, traffic.app", "")
                .replace("entity.action.traffic.src_ip = deny, reset, rate_limit, quarantine", "")
                .replace("entity.action.traffic.dst_port = allow", "").replace("entity.retention_days = 90", "");
        assertTrue(layoutOf(without).entitySeen().isEmpty());
    }
}
