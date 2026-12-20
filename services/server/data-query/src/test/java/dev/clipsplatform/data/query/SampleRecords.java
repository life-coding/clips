package dev.clipsplatform.data.query;

// 테스트용 레코드 묶음. 실제 고객 로그를 쓰지 않는다 (AGENTS.md §8).
// 값은 문서화된 예제 값(RFC 5737 TEST-NET-3 주소, RFC 3849 문서용 IPv6)에서 만든다.

import dev.clipsplatform.data.query.memory.MemoryRecord;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * spec/ir/examples의 예제 16개가 모두 결과를 낼 수 있는 작은 데이터셋.
 *
 * <p>예제의 시간 범위가 2026년 11월~12월이므로 레코드도 그 구간에 둔다. 테넌트 1의 레코드를 하나 섞어
 * 두어 테넌트 격리를 테스트로 증명할 수 있게 한다.
 */
public final class SampleRecords {

    /** 온프레미스 기본 테넌트 (ADR-0002). */
    public static final int TENANT = 0;

    /** 격리 검증용 다른 테넌트. */
    public static final int OTHER_TENANT = 1;

    public static final int SITE_HQ = 1;
    public static final int SITE_BRANCH = 2;

    private SampleRecords() {
    }

    /** Q1~Q12를 돌릴 수 있는 레코드 목록. */
    public static List<MemoryRecord> all() {
        List<MemoryRecord> records = new ArrayList<>();

        // 최근 1시간(Q1) 구간. traffic 카테고리.
        records.add(MemoryRecord.builder(TENANT, SITE_HQ, at("2026-11-30T23:10:00Z"))
                .recvTime(at("2026-11-30T23:10:02Z"))
                .int64("device_id", 11)
                .string("category", "traffic")
                .string("action", "deny")
                .int64("severity", 5)
                .ip("src_ip", "203.0.113.45")
                .int64("src_port", 51234)
                .country("src_country", "CN")
                .ip("dst_ip", "198.51.100.10")
                .int64("dst_port", 445)
                .string("proto", "tcp")
                .string("user", "alice")
                .string("policy", "wan-to-dmz")
                .int64("bytes", 1500)
                .int64("pkts", 12)
                .string("session_id", "0f3a9c21-7b64-4e88-9a0d-5c1e2f7b8a44")
                .raw("deny tcp 203.0.113.45:51234 -> 198.51.100.10:445".getBytes(java.nio.charset.StandardCharsets.UTF_8))
                .build());
        records.add(MemoryRecord.builder(TENANT, SITE_HQ, at("2026-11-30T23:20:00Z"))
                .recvTime(at("2026-11-30T23:20:01Z"))
                .int64("device_id", 12)
                .string("category", "traffic")
                .string("action", "allow")
                .int64("severity", 2)
                .ip("src_ip", "203.0.113.45")
                .int64("src_port", 51235)
                .country("src_country", "CN")
                .ip("dst_ip", "198.51.100.11")
                .int64("dst_port", 443)
                .string("proto", "tcp")
                .string("user", "alice")
                .string("policy", "wan-to-dmz")
                .int64("bytes", 8000)
                .int64("pkts", 40)
                .string("session_id", "0f3a9c21-7b64-4e88-9a0d-5c1e2f7b8a44")
                .build());
        // user 필드가 없는 레코드. exists와 "없거나 다르다"(not + eq)를 가르는 데 쓴다.
        records.add(MemoryRecord.builder(TENANT, SITE_BRANCH, at("2026-11-30T23:30:00Z"))
                .recvTime(at("2026-11-30T23:30:05Z"))
                .int64("device_id", 13)
                .string("category", "traffic")
                .string("action", "deny")
                .int64("severity", 7)
                .ip("src_ip", "198.51.100.77")
                .int64("src_port", 40000)
                .country("src_country", "KR")
                .ip("dst_ip", "203.0.113.9")
                .int64("dst_port", 445)
                .string("proto", "tcp")
                .string("policy", "wan-to-dmz")
                .int64("bytes", 300)
                .int64("pkts", 3)
                .build());
        // threat 카테고리. Q7(공격명 Top-N)·Q9(다차원)에 쓴다.
        records.add(MemoryRecord.builder(TENANT, SITE_HQ, at("2026-11-30T22:05:00Z"))
                .recvTime(at("2026-11-30T22:05:01Z"))
                .int64("device_id", 11)
                .string("category", "threat")
                .string("action", "deny")
                .int64("severity", 8)
                .ip("src_ip", "203.0.113.200")
                .country("src_country", "CN")
                .ip("dst_ip", "198.51.100.10")
                .int64("dst_port", 80)
                .string("proto", "tcp")
                .string("signature", "SQL Injection")
                .int64("bytes", 900)
                .build());
        records.add(MemoryRecord.builder(TENANT, SITE_HQ, at("2026-11-30T22:35:00Z"))
                .recvTime(at("2026-11-30T22:35:03Z"))
                .int64("device_id", 11)
                .string("category", "threat")
                .string("action", "deny")
                .int64("severity", 9)
                .ip("src_ip", "203.0.113.200")
                .country("src_country", "CN")
                .ip("dst_ip", "198.51.100.12")
                .int64("dst_port", 443)
                .string("proto", "tcp")
                .string("signature", "SQL Injection")
                .int64("bytes", 1200)
                .build());
        records.add(MemoryRecord.builder(TENANT, SITE_BRANCH, at("2026-11-29T10:00:00Z"))
                .recvTime(at("2026-11-29T10:00:02Z"))
                .int64("device_id", 12)
                .string("category", "threat")
                .string("action", "drop")
                .int64("severity", 6)
                .ip("src_ip", "198.51.100.200")
                .country("src_country", "US")
                .ip("dst_ip", "203.0.113.9")
                .string("signature", "Port Scan")
                .int64("bytes", 60)
                .build());
        // URL이 있는 레코드. Q4(부분 일치)에 쓴다.
        records.add(MemoryRecord.builder(TENANT, SITE_HQ, at("2026-11-27T08:00:00Z"))
                .recvTime(at("2026-11-27T08:00:01Z"))
                .int64("device_id", 11)
                .string("category", "traffic")
                .string("action", "allow")
                .int64("severity", 1)
                .ip("src_ip", "198.51.100.5")
                .country("src_country", "KR")
                .ip("dst_ip", "203.0.113.80")
                .int64("dst_port", 443)
                .string("proto", "tcp")
                .string("user", "bob")
                .string("url", "https://example.test/Login?next=/home")
                .int64("bytes", 2048)
                .build());
        records.add(MemoryRecord.builder(TENANT, SITE_HQ, at("2026-11-26T09:30:00Z"))
                .recvTime(at("2026-11-26T09:30:01Z"))
                .int64("device_id", 11)
                .string("category", "traffic")
                .string("action", "deny")
                .int64("severity", 4)
                .ip("src_ip", "198.51.100.6")
                .country("src_country", "JP")
                .ip("dst_ip", "203.0.113.81")
                .int64("dst_port", 8080)
                .string("proto", "tcp")
                .string("user", "carol")
                .string("url", "https://example.test/admin/login")
                .int64("bytes", 512)
                .build());
        // 30일 시계열(Q8 일별)에 쓸 과거 레코드.
        records.add(MemoryRecord.builder(TENANT, SITE_HQ, at("2026-11-05T01:00:00Z"))
                .recvTime(at("2026-11-05T01:00:01Z"))
                .int64("device_id", 11)
                .string("category", "traffic")
                .string("action", "deny")
                .int64("severity", 3)
                .ip("src_ip", "203.0.113.45")
                .country("src_country", "CN")
                .ip("dst_ip", "198.51.100.20")
                .int64("dst_port", 22)
                .string("proto", "tcp")
                .int64("bytes", 100)
                .build());
        records.add(MemoryRecord.builder(TENANT, SITE_BRANCH, at("2026-11-02T12:00:00Z"))
                .recvTime(at("2026-11-02T12:00:01Z"))
                .int64("device_id", 13)
                .string("category", "traffic")
                .string("action", "allow")
                .int64("severity", 1)
                .ip("src_ip", "2001:db8::1")
                .country("src_country", "DE")
                .ip("dst_ip", "198.51.100.21")
                .int64("dst_port", 53)
                .string("proto", "udp")
                .int64("bytes", 80)
                .build());
        // 다른 테넌트의 레코드. 어떤 질의에도 섞여 나오면 안 된다 (ADR-0002).
        records.add(MemoryRecord.builder(OTHER_TENANT, SITE_HQ, at("2026-11-30T23:15:00Z"))
                .recvTime(at("2026-11-30T23:15:01Z"))
                .int64("device_id", 11)
                .string("category", "traffic")
                .string("action", "deny")
                .int64("severity", 9)
                .ip("src_ip", "203.0.113.45")
                .int64("dst_port", 445)
                .country("src_country", "CN")
                .ip("dst_ip", "198.51.100.10")
                .string("proto", "tcp")
                .string("user", "intruder")
                .string("policy", "wan-to-dmz")
                .string("session_id", "0f3a9c21-7b64-4e88-9a0d-5c1e2f7b8a44")
                .int64("bytes", 999999)
                .build());
        return List.copyOf(records);
    }

    public static Instant at(String rfc3339) {
        return Instant.parse(rfc3339);
    }
}
