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
}
