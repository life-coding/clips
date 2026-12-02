package dev.clipsplatform.data.lucene;

// G1 후속(C4 병합 후): 목록 칸이 있는 레코드가 Journal → C3 런너 → LuceneStoreWriter 전 구간에서 거절되지 않고
// 저장되며, 원격 조회로 원소 순서 그대로 돌아온다. 레코드는 C4의 Java writer로 쓰고, 필드 번호는 스키마
// 생성물(AIPS 모듈의 cwe·mitre_attack 칸)에서 가져온다 — 숫자를 이 파일에 적지 않는다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.journal.JournalRecordBuilder;
import dev.clipsplatform.data.journal.JournalWriter;
import dev.clipsplatform.data.journal.WriterConfig;
import dev.clipsplatform.data.query.engine.remote.RemoteEngineConfig;
import dev.clipsplatform.data.query.engine.remote.RemoteQueryEngine;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import dev.clipsplatform.data.store.ConsumerRunnerConfig;
import java.net.InetAddress;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class JournalListFieldTest {

    private static final int RECORDS = 3;

    @TempDir
    Path dir;

    @Test
    @DisplayName("목록 칸(str_list·i64_list) 레코드가 PARTIAL 거절 없이 저장되고 원격 조회로 돌아온다")
    void listFieldsEndToEnd() throws Exception {
        Parsers.Column cwe = column(FieldIds.FieldType.INT64_LIST);
        Parsers.Column mitre = column(FieldIds.FieldType.STRING_LIST);
        Path journal = dir.resolve("journal");
        long eventUs = LuceneQueries.micros(Instant.parse("2026-11-30T12:00:00Z"));
        try (JournalWriter writer = JournalWriter.open(WriterConfig.builder(journal, "received")
                // 테스트에는 tmpfs·spill 위치가 없다. 한 위치에만 쓰는 durable 모드다.
                .mode(WriterConfig.Mode.DURABLE).build())) {
            JournalRecordBuilder record = new JournalRecordBuilder();
            for (int i = 0; i < RECORDS; i++) {
                record.reset().eventTimeUs(eventUs + i).recvTimeUs(eventUs + i).tenantId(0).siteId(1)
                        .deviceId(100 + i).moduleId(Modules.MODULE_AIPS_EVENT)
                        .schemaVersion(FieldIds.SCHEMA_VERSION)
                        .addString(FieldIds.ACTION, "deny");
                record.beginInt64List(cwe.fieldId());
                for (int j = 0; j < i; j++) {
                    record.addInt64ListValue(79 + j);
                }
                record.beginStringList(mitre.fieldId()).addStringListValue("T1190").addStringListValue("한글-" + i);
                writer.append(record);
            }
        }
        Files.createDirectories(journal.resolve("received").resolve("consumers"));

        StoreLuceneConfig config = new StoreLuceneConfig(journal, Optional.empty(), dir.resolve("index"),
                InetAddress.getLoopbackAddress(), 0, Duration.ofDays(36_500), Duration.ofMillis(50), 2);
        ConsumerRunnerConfig fast = ConsumerRunnerConfig.builder().maxBatchWait(Duration.ofMillis(50))
                .flushInterval(Duration.ofMillis(50)).commitInterval(Duration.ofMillis(50)).build();
        try (StoreLuceneProcess process = StoreLuceneProcess.start(config, fast)) {
            long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
            while (process.runnerMetrics().committedNextOffset() < RECORDS) {
                assertTrue(System.nanoTime() < deadline, "런너가 15초 안에 커밋하지 못했다");
                Thread.sleep(20);
            }
            assertEquals(0, process.writer().recordsRejected(), "목록 칸 때문에 거절하면 안 된다");
            assertEquals(RECORDS, process.writer().documentsAdded());

            try (RemoteQueryEngine remote = new RemoteQueryEngine(RemoteEngineConfig.of("lucene",
                    URI.create("http://127.0.0.1:" + process.port())))) {
                SearchQuery query = IrReader.readSearchQuery(Json.parse("{\"version\":\"v0\",\"time_range\":{"
                        + "\"from\":\"2026-11-30T00:00:00Z\",\"to\":\"2026-12-01T00:00:00Z\"},"
                        + "\"filter\":{\"op\":\"eq\",\"field\":\"" + cwe.name() + "\","
                        + "\"value\":{\"type\":\"int64\",\"value\":80}},"
                        + "\"sort\":[{\"field\":\"event_time\",\"order\":\"asc\"}]}"), "/ir");
                List<String> rows = new ArrayList<>();
                remote.search(query, Results.context(0), row -> rows.add(Results.describe(row)));
                // cwe에 80이 있는 것은 i=2(원소 79, 80) 하나다.
                assertEquals(1, rows.size(), rows.toString());
                assertTrue(rows.get(0).contains(cwe.name() + "=INT64_LIST:[79, 80]"), rows.get(0));
                assertTrue(rows.get(0).contains(mitre.name() + "=STRING_LIST:[T1190, 한글-2]"), rows.get(0));
            }
        }
    }

    /** AIPS 모듈에서 그 목록 타입인 첫 칸. 정규화 매핑으로 옮겨지는 칸(mapped)은 Journal에 장비 칸으로 오지 않는다. */
    private static Parsers.Column column(FieldIds.FieldType type) {
        return Parsers.columnsOf(Modules.MODULE_AIPS_EVENT).stream()
                .filter(column -> column.type() == type && !column.mapped())
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("AIPS 모듈에 " + type + " 칸이 없다"));
    }
}
