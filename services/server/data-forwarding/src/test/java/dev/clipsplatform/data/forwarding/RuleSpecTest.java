package dev.clipsplatform.data.forwarding;

// 전송 규칙 본문 검증·기본값 (forwarding.yaml ForwardRuleSpec 거절 표, forwarding.md §4.2 기본값, FW-D8 범위 연산). DB 없이 돈다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.Optional;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

class RuleSpecTest {

    /** 시험 필드 목록: 헤더 칸과 흔한 본문 칸만 안다. */
    private static final Predicate<String> FIELDS = name -> name.equals("device_id") || name.equals("device_type")
            || name.equals("module_id") || name.equals("src_ip") || name.equals("action") || name.equals("tenant_id");

    private static RuleSpec parse(String json) throws Exception {
        return RuleSpec.parse(Json.parse(json), Optional.empty(), FIELDS);
    }

    private static ForwardRejection reject(String json) {
        return assertThrows(ForwardRejection.class, () -> parse(json));
    }

    @Test
    void refusesLinkLocalAndUnspecifiedTargets() throws Exception {
        // 링크 로컬(메타데이터 주소)·미지정 주소는 대상이 될 수 없다. 루프백은 같은 장비의 수집기라 받는다.
        for (String host : new String[] {"169.254.169.254", "0.0.0.0", "fe80::1", "[fe80::1]", "::"}) {
            ForwardRejection rejected = reject("{\"dest\":{\"host\":\"" + host + "\"}}");
            assertEquals("data.forwarding.rule-rejected", rejected.type(), host);
            assertEquals("/dest/host", rejected.items().get(0).pointer(), host);
        }
        parse("{\"dest\":{\"host\":\"127.0.0.1\"}}");
        parse("{\"dest\":{\"host\":\"10.20.30.40\"}}");
    }

    @Test
    void fillsDefaultsForTcp() throws Exception {
        RuleSpec spec = parse("{\"dest\":{\"host\":\"siem.example.test\"}}");
        assertEquals("siem.example.test 전송", spec.name());
        assertTrue(spec.enabled());
        JsonObject dest = (JsonObject) spec.stored().find("dest").orElseThrow();
        assertEquals("{\"host\":\"siem.example.test\",\"port\":514,\"protocol\":\"tcp\"}", dest.toJson());
        assertEquals("{\"kind\":\"raw\"}", spec.stored().find("format").orElseThrow().toJson());
        assertEquals("{\"framing\":\"lf\",\"max_message_bytes\":65536,\"catchup_max_eps\":0}",
                spec.stored().find("advanced").orElseThrow().toJson());
        assertEquals("received", ((dev.clipsplatform.data.query.json.JsonString) spec.stored().find("stream")
                .orElseThrow()).value());
        assertTrue(spec.stored().find("scope").orElseThrow() instanceof JsonNull, "범위 없음 = 전체(FW-D10)");
    }

    @Test
    void tlsDefaultsPortFramingAndServerName() throws Exception {
        RuleSpec spec = parse("{\"dest\":{\"host\":\"10.0.0.9\",\"protocol\":\"tls\"},\"format\":{\"kind\":\"syslog\"}}");
        JsonObject dest = (JsonObject) spec.stored().find("dest").orElseThrow();
        assertEquals("6514", dest.find("port").orElseThrow().toJson());
        assertEquals("{\"ca_pem\":null,\"client_cert_pem\":null,\"server_name\":\"10.0.0.9\"}",
                dest.find("tls").orElseThrow().toJson());
        assertEquals("{\"kind\":\"syslog\",\"syslog\":{\"rfc\":\"5424\",\"facility\":16}}",
                spec.stored().find("format").orElseThrow().toJson());
        assertTrue(spec.stored().find("advanced").orElseThrow().toJson().contains("\"framing\":\"octet\""));
    }

    @Test
    void udpHasNoFramingAndSmallerMessages() throws Exception {
        RuleSpec spec = parse("{\"dest\":{\"host\":\"10.0.0.9\",\"protocol\":\"udp\"}}");
        assertEquals("{\"max_message_bytes\":8192,\"catchup_max_eps\":0}",
                spec.stored().find("advanced").orElseThrow().toJson());
        JsonObject snapshot = RuleSpec.snapshotRule(Optional.of(3L), 0, spec.name(), true, spec.stored(),
                Optional.empty());
        assertTrue(snapshot.find("framing").orElseThrow() instanceof JsonNull);
        assertTrue(((JsonObject) snapshot.find("dest").orElseThrow()).find("tls").orElseThrow() instanceof JsonNull);
    }

    @Test
    void rejectsContractViolations() {
        assertEquals("data.forwarding.rule-rejected",
                reject("{\"dest\":{\"host\":\"h\",\"protocol\":\"udp\",\"tls\":{}}}").type(), "udp에 tls");
        assertEquals("data.forwarding.rule-rejected",
                reject("{\"dest\":{\"host\":\"h\",\"protocol\":\"udp\"},\"advanced\":{\"framing\":\"octet\"}}").type(),
                "udp에 octet");
        assertEquals("data.forwarding.rule-rejected", reject("{\"dest\":{\"host\":\"h\"},\"stream\":\"x\"}").type());
        assertEquals("data.forwarding.rule-rejected", reject("{\"dest\":{\"host\":\"user@h/x\"}}").type(),
                "사용자 정보·경로가 든 호스트");
        assertEquals(400, reject("{\"dest\":{\"host\":\"h\"},\"surprise\":1}").status(), "모르는 칸");
        assertEquals(400, reject("{\"dest\":{\"host\":\"h\",\"port\":70000}}").status());
        assertEquals(400, reject("{\"dest\":{\"host\":\"h\"},\"advanced\":{\"max_message_bytes\":10}}").status());
        assertEquals(400, reject("{\"name\":\"a\\nb\",\"dest\":{\"host\":\"h\"}}").status(), "이름의 줄바꿈");
        assertEquals("data.forwarding.rule-rejected", reject("{\"dest\":{\"host\":\"h\",\"protocol\":\"tls\","
                + "\"tls\":{\"ca_pem\":\"-----BEGIN CERTIFICATE-----\\nnot-base64\\n-----END CERTIFICATE-----\"}}}")
                .type(), "읽을 수 없는 CA");
        assertEquals("data.forwarding.rule-rejected", reject("{\"dest\":{\"host\":\"h\",\"protocol\":\"tls\","
                + "\"tls\":{\"client_key_pem\":\"not a pem\"}}}").type(), "인증서 없는 키");
    }

    @Test
    void scopeOnlyAllowsFwD8Operators() throws Exception {
        RuleSpec ok = parse("{\"dest\":{\"host\":\"h\"},\"scope\":{\"op\":\"and\",\"nodes\":["
                + "{\"op\":\"in\",\"field\":\"device_type\",\"values\":[{\"type\":\"int64\",\"value\":3}]},"
                + "{\"op\":\"not\",\"node\":{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\",\"value\":\"allow\"}}},"
                + "{\"op\":\"range\",\"field\":\"src_ip\",\"from\":{\"type\":\"ip\",\"value\":\"10.0.0.0\"},"
                + "\"to\":{\"type\":\"ip\",\"value\":\"10.255.255.255\"}}]}}");
        assertFalse(ok.stored().find("scope").orElseThrow() instanceof JsonNull);
        RuleSpec cidr = parse("{\"dest\":{\"host\":\"h\"},\"scope\":{\"op\":\"in\",\"field\":\"src_ip\",\"values\":["
                + "{\"type\":\"cidr\",\"value\":\"10.0.0.0/8\"},{\"type\":\"cidr\",\"value\":\"2001:db8::/32\"}]}}");
        assertTrue(cidr.stored().find("scope").orElseThrow().toJson().contains("\"cidr\""), "저장 값은 cidr 그대로");
        assertEquals("data.forwarding.unsupported-filter", reject("{\"dest\":{\"host\":\"h\"},\"scope\":{\"op\":\"range\","
                + "\"field\":\"src_ip\",\"from\":{\"type\":\"cidr\",\"value\":\"10.0.0.0/8\"}}}").type(),
                "cidr에는 순서 비교가 없다(§3.50)");
        assertEquals("data.query.literal-type-mismatch", reject("{\"dest\":{\"host\":\"h\"},\"scope\":{\"op\":\"in\","
                + "\"field\":\"src_ip\",\"values\":[{\"type\":\"cidr\",\"value\":\"10.0.0.0/8\"},"
                + "{\"type\":\"ip\",\"value\":\"10.0.0.1\"}]}}").type(), "in은 모두 cidr(§3.53)");
        assertEquals(400, reject("{\"dest\":{\"host\":\"h\"},\"scope\":{\"op\":\"eq\",\"field\":\"src_ip\","
                + "\"value\":{\"type\":\"cidr\",\"value\":\"10.0.0.0/33\"}}}").status(), "틀린 대역");
        ForwardRejection regex = reject("{\"dest\":{\"host\":\"h\"},\"scope\":{\"op\":\"regex\",\"field\":\"action\","
                + "\"pattern\":\"a.*\"}}");
        assertEquals("data.forwarding.unsupported-filter", regex.type());
        assertEquals("/scope/op", regex.items().get(0).pointer());
        assertEquals("data.forwarding.unsupported-filter", reject("{\"dest\":{\"host\":\"h\"},\"scope\":{\"op\":"
                + "\"contains\",\"field\":\"action\",\"value\":\"x\"}}").type());
        assertEquals("data.query.unknown-field", reject("{\"dest\":{\"host\":\"h\"},\"scope\":{\"op\":\"exists\","
                + "\"field\":\"nope\"}}").type());
        assertEquals("data.query.unknown-field", reject("{\"dest\":{\"host\":\"h\"},\"scope\":{\"op\":\"eq\","
                + "\"field\":\"tenant_id\",\"value\":{\"type\":\"int64\",\"value\":1}}}").type(),
                "테넌트는 조건으로 고를 수 없다");
    }

    @Test
    void scopeNodeLimit() {
        StringBuilder nodes = new StringBuilder();
        for (int i = 0; i < ScopeCheck.MAX_NODES; i++) {
            nodes.append(i == 0 ? "" : ",").append("{\"op\":\"exists\",\"field\":\"action\"}");
        }
        ForwardRejection rejection = reject("{\"dest\":{\"host\":\"h\"},\"scope\":{\"op\":\"or\",\"nodes\":[" + nodes
                + "]}}");
        assertEquals("data.forwarding.unsupported-filter", rejection.type(), "or 하나 + 잎 64 = 65 노드");
    }

    @Test
    void responseHidesKeyAndSnapshotCarriesIt() throws Exception {
        RuleSpec spec = parse("{\"dest\":{\"host\":\"h\",\"protocol\":\"tls\"}}");
        JsonObject response = RuleSpec.response(7, 0, spec.name(), true, spec.stored(), true,
                new RuleSpec.Stamp("2026-12-21T00:00:00Z", "a", "2026-12-21T00:00:00Z", "a"));
        assertEquals("forward-7", ((dev.clipsplatform.data.query.json.JsonString) response.find("consumer")
                .orElseThrow()).value());
        assertTrue(response.toJson().contains("\"client_key_set\":true"));
        assertFalse(response.toJson().contains("client_key_pem"));
        JsonObject snapshot = RuleSpec.snapshotRule(Optional.of(7L), 0, spec.name(), true, spec.stored(),
                Optional.of("KEY-PLACEHOLDER"));
        assertTrue(snapshot.toJson().contains("\"client_key_pem\":\"KEY-PLACEHOLDER\""));
    }
}
