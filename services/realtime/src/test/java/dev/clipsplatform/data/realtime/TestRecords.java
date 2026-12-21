package dev.clipsplatform.data.realtime;

// 시험용 레코드·스냅샷 만들기. 값은 schema/log-schema.json example 모양(방화벽 차단 로그)을 따른 가짜 값이다.

import dev.clipsplatform.data.journal.JournalRecordBuilder;
import dev.clipsplatform.data.journal.JournalRecordDecoder;
import dev.clipsplatform.data.journal.JournalRecordView;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.schema.FieldIds;
import java.net.InetAddress;
import java.net.UnknownHostException;

final class TestRecords {

    /** 시험 장비 유형 코드(방화벽). 실제 코드표와 무관한 시험 값이다. */
    static final int FIREWALL = 7;
    static final int OTHER_TYPE = 8;

    private TestRecords() {
    }

    /** 방화벽 로그 하나. */
    static JournalRecordBuilder firewall(JournalRecordBuilder builder, long recvUs, int tenant, String action,
            String srcIp) {
        builder.reset().eventTimeUs(recvUs - 1_000).recvTimeUs(recvUs).tenantId(tenant).siteId(3).deviceId(42)
                .deviceType(FIREWALL).schemaVersion(FieldIds.SCHEMA_VERSION)
                .addString(FieldIds.ACTION, action)
                .addIp(FieldIds.SRC_IP, ip(srcIp), 0, ip(srcIp).length)
                .addInt64(FieldIds.DST_PORT, 445);
        return builder;
    }

    static byte[] ip(String text) {
        try {
            return InetAddress.getByName(text).getAddress();
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** 빌더 → 재사용 뷰(Journal을 거치지 않는 단위 시험용). */
    static JournalRecordView view(JournalRecordBuilder builder) throws Exception {
        byte[] bytes = builder.toByteArray();
        JournalRecordView view = new JournalRecordView();
        new JournalRecordDecoder().decode(bytes, 0, bytes.length, view);
        return view;
    }

    /** 룰 하나 JSON(alerting.yaml RealtimeRule). */
    static String rule(String id, int version, String filter, String window, long countGte, String groupBy,
            long suppressSeconds, String clearFilter, String deviceTypes) {
        return "{\"rule_id\":\"" + id + "\",\"rule_version\":" + version + ",\"tenant_id\":0,\"scope\":\"tenant\","
                + "\"device_type_codes\":" + deviceTypes + ",\"filter\":" + filter + ",\"threshold\":{\"window\":\""
                + window + "\",\"count_gte\":" + countGte + "},\"group_by\":" + groupBy + ",\"clear_filter\":"
                + clearFilter + ",\"suppress_seconds\":" + suppressSeconds + "}";
    }

    /** 스냅샷 본문(digest를 계산해 붙인다 — server와 같은 JCS + SHA-256). */
    static String snapshot(long revision, int keyLimit, String... rules) {
        String withoutDigest = "{\"revision\":" + revision + ",\"created_at\":\"2026-12-21T00:00:00Z\",\"key_limit\":"
                + keyLimit + ",\"rules\":[" + String.join(",", rules) + "]}";
        try {
            JsonObject object = (JsonObject) Json.parse(withoutDigest);
            String digest = CanonicalJson.sha256(CanonicalJson.write(object));
            return withoutDigest.substring(0, withoutDigest.length() - 1) + ",\"digest\":\"" + digest + "\"}";
        } catch (JsonParseException e) {
            throw new IllegalArgumentException(e);
        }
    }

    static String eq(String field, String type, String value) {
        return "{\"op\":\"eq\",\"field\":\"" + field + "\",\"value\":{\"type\":\"" + type + "\",\"value\":\"" + value
                + "\"}}";
    }
}
