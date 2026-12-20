package dev.clipsplatform.data.lucene;

// 대조·강제 사항 테스트의 데이터. spec/ir/examples의 예제 16개가 모두 결과를 내도록 그 시간대(2026-11~12)에
// 둔다(data-query의 SampleRecords와 같은 모양). 타입은 스키마 타입을 따른다(proto·port는 int32 등).

import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.memory.MemoryRecord;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.store.FieldType;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 테스트 데이터. */
final class Dataset {

    static final int TENANT = 0;
    static final int OTHER_TENANT = 1;
    static final int SITE_HQ = 1;
    static final int SITE_BRANCH = 2;

    /** 테스트가 더한 필드: 스키마 공통 필드에 double·bool이 없어 그 타입의 의미 규칙을 보려고 둔다. */
    static final int SCORE_ID = 900_001;
    static final int FLAG_ID = 900_002;
    /** 같은 이름이 모듈마다 다른 타입인 경우(schema/README.md §7). 정렬·집계는 미지원이어야 한다. */
    static final int DUAL_STRING_ID = 900_003;
    static final int DUAL_INT_ID = 900_004;
    /** 목록 필드(문자열·정수). 필터·행 출력은 기준 구현과 같아야 하고, 정렬·집계는 미지원이어야 한다. */
    static final int TAGS_ID = 900_005;
    static final int CODES_ID = 900_006;

    private Dataset() {
    }

    /** 스키마 공통·카테고리 필드 + 테스트 필드. */
    static FieldCatalog catalog() {
        FieldCatalog schema = FieldCatalog.fromSchema();
        Map<Integer, FieldCatalog.FieldSpec> fields = new HashMap<>();
        for (FieldIds.FieldMeta meta : FieldIds.MODEL_FIELDS) {
            if (!meta.inHeader()) {
                fields.put(meta.id(), schema.byId(meta.id()).orElseThrow());
            }
        }
        fields.put(SCORE_ID, new FieldCatalog.FieldSpec("score", FieldValueType.DOUBLE));
        fields.put(FLAG_ID, new FieldCatalog.FieldSpec("flag", FieldValueType.BOOL));
        fields.put(DUAL_STRING_ID, new FieldCatalog.FieldSpec("dual", FieldValueType.STRING));
        fields.put(DUAL_INT_ID, new FieldCatalog.FieldSpec("dual", FieldValueType.INT64));
        fields.put(TAGS_ID, new FieldCatalog.FieldSpec("tags", FieldValueType.STRING_LIST));
        fields.put(CODES_ID, new FieldCatalog.FieldSpec("codes", FieldValueType.INT64_LIST));
        return FieldCatalog.of(fields);
    }

    /** offset 순서대로의 레코드. */
    static List<TestRecord> records(FieldCatalog c) {
        List<TestRecord> records = new ArrayList<>();
        long offset = 0;
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_HQ, "2026-11-30T23:10:00Z")
                .recvTime("2026-11-30T23:10:02Z").device(11)
                .set("category", "traffic").set("action", "deny").set("severity", 5)
                .set("src_ip", "203.0.113.45").set("src_port", 51234).set("src_country", "CN")
                .set("dst_ip", "198.51.100.10").set("dst_port", 445).set("proto", 6).set("user", "alice")
                .set("policy", "wan-to-dmz").set("bytes", 1500L).set("pkts", 12L)
                .set("session_id", "0f3a9c21-7b64-4e88-9a0d-5c1e2f7b8a44").set("score", 0.5).set("flag", true)
                .set("tags", List.of("Scan", "lateral", "scan")).set("codes", List.of(89L, -1L))
                .raw("deny tcp 203.0.113.45:51234 -> 198.51.100.10:445").build());
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_HQ, "2026-11-30T23:20:00Z")
                .recvTime("2026-11-30T23:20:01Z").device(12)
                .set("category", "traffic").set("action", "allow").set("severity", 2)
                .set("src_ip", "203.0.113.45").set("src_port", 51235).set("src_country", "CN")
                .set("dst_ip", "198.51.100.11").set("dst_port", 443).set("proto", 6).set("user", "alice")
                .set("policy", "wan-to-dmz").set("bytes", 8000L).set("pkts", 40L)
                .set("session_id", "0f3a9c21-7b64-4e88-9a0d-5c1e2f7b8a44").set("score", 2.0).set("flag", false)
                // 빈 목록: 값은 있다(exists 참)지만 어떤 원소와도 같지 않다.
                .set("tags", List.of()).set("codes", List.of())
                .build());
        // user가 없는 레코드. exists와 "없거나 다르다"(not + eq)를 가른다.
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_BRANCH, "2026-11-30T23:30:00Z")
                .recvTime("2026-11-30T23:30:05Z").device(13)
                .set("category", "traffic").set("action", "deny").set("severity", 7)
                .set("src_ip", "198.51.100.77").set("src_port", 40000).set("src_country", "KR")
                .set("dst_ip", "203.0.113.9").set("dst_port", 445).set("proto", 6)
                .set("policy", "wan-to-dmz").set("bytes", 300L).set("pkts", 3L).set("score", -0.0).build());
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_HQ, "2026-11-30T22:05:00Z")
                .recvTime("2026-11-30T22:05:01Z").device(11)
                .set("category", "threat").set("action", "deny").set("severity", 8)
                .set("src_ip", "203.0.113.200").set("src_country", "CN")
                .set("dst_ip", "198.51.100.10").set("dst_port", 80).set("proto", 6)
                .set("signature", "SQL Injection").set("bytes", 900L)
                .set("tags", List.of("T1190", "")).set("codes", List.of(89L)).build());
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_HQ, "2026-11-30T22:35:00Z")
                .recvTime("2026-11-30T22:35:03Z").device(11)
                .set("category", "threat").set("action", "deny").set("severity", 9)
                .set("src_ip", "203.0.113.200").set("src_country", "CN")
                .set("dst_ip", "198.51.100.12").set("dst_port", 443).set("proto", 6)
                .set("signature", "SQL Injection").set("bytes", 1200L).build());
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_BRANCH, "2026-11-29T10:00:00Z")
                .recvTime("2026-11-29T10:00:02Z").device(12)
                .set("category", "threat").set("action", "drop").set("severity", 6)
                .set("src_ip", "198.51.100.200").set("src_country", "US")
                .set("dst_ip", "203.0.113.9").set("signature", "Port Scan").set("bytes", 60L).build());
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_HQ, "2026-11-27T08:00:00Z")
                .recvTime("2026-11-27T08:00:01Z").device(11)
                .set("category", "traffic").set("action", "allow").set("severity", 1)
                .set("src_ip", "198.51.100.5").set("src_country", "KR")
                .set("dst_ip", "203.0.113.80").set("dst_port", 443).set("proto", 6).set("user", "bob")
                .set("url", "https://example.test/Login?next=/home").set("bytes", 2048L).build());
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_HQ, "2026-11-26T09:30:00Z")
                .recvTime("2026-11-26T09:30:01Z").device(11)
                .set("category", "traffic").set("action", "deny").set("severity", 4)
                .set("src_ip", "198.51.100.6").set("src_country", "JP")
                .set("dst_ip", "203.0.113.81").set("dst_port", 8080).set("proto", 6).set("user", "carol")
                .set("url", "https://example.test/admin/login*").set("bytes", 512L).build());
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_HQ, "2026-11-05T01:00:00Z")
                .recvTime("2026-11-05T01:00:01Z").device(11)
                .set("category", "traffic").set("action", "deny").set("severity", 3)
                .set("src_ip", "203.0.113.45").set("src_country", "CN")
                .set("dst_ip", "198.51.100.20").set("dst_port", 22).set("proto", 6).set("bytes", 100L).build());
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_BRANCH, "2026-11-02T12:00:00Z")
                .recvTime("2026-11-02T12:00:01Z").device(13)
                .set("category", "traffic").set("action", "allow").set("severity", 1)
                .set("src_ip", "2001:db8::1").set("src_country", "DE")
                .set("dst_ip", "198.51.100.21").set("dst_port", 53).set("proto", 17).set("bytes", 80L).build());
        // 같은 시각에 둘: 정렬 tiebreaker(offset 오름차순)를 본다.
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_HQ, "2026-11-30T23:10:00Z")
                .recvTime("2026-11-30T23:10:03Z").device(12)
                .set("category", "traffic").set("action", "Deny").set("severity", 5)
                .set("src_ip", "10.0.0.1").set("src_country", "KR").set("dst_port", 445).set("proto", 6)
                .set("user", "Alice").set("bytes", 7L).set("score", 1.5).build());
        // S15 예제 q27(정규식 top_n, 2026-12-08): 값 전체가 맞는 공격명 둘과, 부분만 맞아 빠져야 하는 하나(공백).
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_HQ, "2026-12-08T03:00:00Z")
                .recvTime("2026-12-08T03:00:01Z").device(11)
                .set("category", "threat").set("action", "drop").set("severity", 8)
                .set("src_ip", "203.0.113.66").set("signature", "Trojan/Win32.SmartFortress2012").build());
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_HQ, "2026-12-08T03:05:00Z")
                .recvTime("2026-12-08T03:05:01Z").device(11)
                .set("category", "threat").set("action", "drop").set("severity", 8)
                .set("src_ip", "203.0.113.67").set("signature", "Win32/Agent.x_1").build());
        records.add(TestRecord.builder(c, offset++, TENANT, SITE_HQ, "2026-12-08T03:10:00Z")
                .recvTime("2026-12-08T03:10:01Z").device(11)
                .set("category", "threat").set("action", "drop").set("severity", 8)
                .set("src_ip", "203.0.113.68").set("signature", "Trojan/Win32 dropper").build());
        // 다른 테넌트. 어떤 질의에도 섞여 나오면 안 된다 (ADR-0002).
        records.add(TestRecord.builder(c, offset++, OTHER_TENANT, SITE_HQ, "2026-11-30T23:15:00Z")
                .recvTime("2026-11-30T23:15:01Z").device(11)
                .set("category", "traffic").set("action", "deny").set("severity", 9)
                .set("src_ip", "203.0.113.45").set("dst_port", 445).set("src_country", "CN")
                .set("dst_ip", "198.51.100.10").set("proto", 6).set("user", "intruder")
                .set("policy", "wan-to-dmz").set("session_id", "0f3a9c21-7b64-4e88-9a0d-5c1e2f7b8a44")
                .set("bytes", 999_999L).set("score", 0.5).build());
        return List.copyOf(records);
    }

    /**
     * 이름 하나가 레코드마다 다른 타입인 레코드 둘(같은 이름, string과 int64). 원격 스트림의 한계(타입 재선언 불가)를
     * 보는 테스트가 따로 넣는다.
     */
    static List<TestRecord> dualTypedRecords(FieldCatalog c, long firstOffset) {
        return List.of(
                TestRecord.builder(c, firstOffset, TENANT, SITE_HQ, "2026-11-20T00:00:00Z").device(21)
                        .raw(DUAL_STRING_ID, FieldType.STRING, "text").build(),
                TestRecord.builder(c, firstOffset + 1, TENANT, SITE_HQ, "2026-11-20T00:00:01Z").device(22)
                        .raw(DUAL_INT_ID, FieldType.INT64, 7L).build());
    }

    static List<MemoryRecord> memory(FieldCatalog catalog, List<TestRecord> records) {
        return records.stream().map(record -> record.toMemory(catalog)).toList();
    }
}
