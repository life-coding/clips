package dev.clipsplatform.data.forwarding;

// 전송 규칙 본문 읽기·검증·기본값 채우기 (forwarding.yaml ForwardRuleSpec·ForwardRule·SnapshotForwardRule, forwarding.md §4.2).
//
// 세 모양을 한 곳에서 만든다:
//   요청(ForwardRuleSpec) → 검증 → 저장 값(기본값을 채운 칸, 개인 키 없음)
//   저장 값 → 응답(ForwardRule: client_key_set만) / 스냅샷·초안 명령(SnapshotForwardRule: 개인 키 평문 — 내부 채널로만)
// 거절: 계약 모양이 틀리면 400, 뜻이 틀리면(TLS 자료, udp에 tls·octet, 모르는 stream) 422 data.forwarding.rule-rejected,
// 범위 연산이 FW-D8 밖이면 422 data.forwarding.unsupported-filter.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.security.cert.Certificate;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * 검증을 마친 규칙. 불변이다.
 *
 * @param name 화면 이름(기본값을 채웠다)
 * @param enabled 켜짐
 * @param stored 저장 칸(stream·dest·scope·format·advanced, 기본값을 채운 값). 개인 키는 없다
 * @param clientKeyPem 이번 요청이 준 클라이언트 개인 키(평문). 비면 "주지 않았다" — 고치기면 저장된 키를 그대로 둔다
 */
record RuleSpec(String name, boolean enabled, JsonObject stored, Optional<String> clientKeyPem) {

    /** forwarding.yaml ForwardRuleFields.name. */
    static final int MAX_NAME = 64;
    static final int MAX_HOST = 253;
    static final int MIN_MESSAGE_BYTES = 480;
    static final int MAX_MESSAGE_BYTES = 1_048_576;

    /** forwarding.md §4.2 기본값: UDP 8,192 · TCP/TLS 65,536(FW-N8). */
    static final int UDP_MESSAGE_BYTES = 8_192;
    static final int STREAM_MESSAGE_BYTES = 65_536;

    /** RFC 5424·5426 기본 포트(forwarding.yaml ForwardDestination.port). */
    static final int SYSLOG_PORT = 514;
    static final int SYSLOG_TLS_PORT = 6514;

    /** syslog facility 기본 16(local0). */
    static final int DEFAULT_FACILITY = 16;

    private static final Set<String> TOP = Set.of("name", "enabled", "stream", "dest", "scope", "format", "advanced");
    private static final Set<String> DEST = Set.of("host", "port", "protocol", "tls");
    private static final Set<String> TLS = Set.of("ca_pem", "client_cert_pem", "client_key_pem", "client_key_set",
            "server_name");
    private static final Set<String> FORMAT = Set.of("kind", "syslog", "json");
    private static final Set<String> ADVANCED = Set.of("framing", "max_message_bytes", "catchup_max_eps");

    /**
     * 호스트: IP(v4·v6, 대괄호·zone 포함) 또는 DNS 이름. 공백·제어 문자·경로·사용자 정보(@, /)를 받지 않는다 — 이 값이 감사·로그·
     * 화면에 그대로 나가고, forwarder가 "host:port"로 이어 붙인다.
     */
    private static final Pattern HOST = Pattern.compile("^[A-Za-z0-9._:%\\[\\]-]{1,253}$");

    /** 대상 이름 확인용 server_name: 같은 글자 규칙. */
    private static final Pattern SERVER_NAME = Pattern.compile("^[A-Za-z0-9._:-]{1,253}$");

    /**
     * 대상 주소 규칙(forwarding.yaml ForwardDestination.host): 링크 로컬(클라우드 메타데이터 주소 등)·미지정 주소는 받지 않는다 — 시험 전송의
     * 결과 분류로 장비 안팎의 닿지 말아야 할 주소를 더듬는 데 쓰이지 않게. 루프백은 같은 장비의 수집기로 보내는 쓰임이 있어 받는다.
     * 이름은 지금 푼 결과로 본다. 풀 수 없으면 받는다(내부 DNS가 아직 없을 수 있다 — forwarder가 보낼 때 다시 푼다).
     */
    static void checkAddress(String host) throws ForwardRejection {
        String bare = host.startsWith("[") && host.endsWith("]") ? host.substring(1, host.length() - 1) : host;
        try {
            for (InetAddress address : InetAddress.getAllByName(bare)) {
                if (address.isLinkLocalAddress() || address.isAnyLocalAddress()) {
                    throw ForwardRejection.ruleRejected("/dest/host", "링크 로컬·미지정 주소로는 보내지 않는다");
                }
            }
        } catch (UnknownHostException e) {
            return;
        }
    }

    /**
     * 요청 본문을 읽는다.
     *
     * @param body 요청 JSON
     * @param storedKey 고치기면 저장된 개인 키(평문, 짝 검사용). 만들기면 빈 값
     * @param knownField 범위 조건의 필드 이름 검사
     * @throws ForwardRejection 400·422
     */
    static RuleSpec parse(Json body, Optional<String> storedKey, Predicate<String> knownField)
            throws ForwardRejection {
        JsonObject spec = object(body, "");
        onlyKnown(spec, TOP, "");
        JsonObject dest = spec.find("dest").map(value -> value).filter(JsonObject.class::isInstance)
                .map(JsonObject.class::cast)
                .orElseThrow(() -> ForwardRejection.badRequest("/dest", "dest는 객체다"));
        onlyKnown(dest, DEST, "/dest");
        String host = text(dest, "host", "/dest/host").orElseThrow(
                () -> ForwardRejection.badRequest("/dest/host", "host가 없다"));
        if (host.isEmpty() || host.length() > MAX_HOST) {
            throw ForwardRejection.badRequest("/dest/host", "host는 1~253자다");
        }
        if (!HOST.matcher(host).matches()) {
            throw ForwardRejection.ruleRejected("/dest/host", "host는 IP 또는 이름이다(공백·경로·사용자 정보 없이)");
        }
        checkAddress(host);
        String protocol = text(dest, "protocol", "/dest/protocol").orElse("tcp");
        if (!Set.of("udp", "tcp", "tls").contains(protocol)) {
            throw ForwardRejection.badRequest("/dest/protocol", "protocol은 udp·tcp·tls 중 하나다");
        }
        long port = integer(dest, "port", "/dest/port", 1, 65_535)
                .orElse((long) ("tls".equals(protocol) ? SYSLOG_TLS_PORT : SYSLOG_PORT));
        Optional<JsonObject> tls = tls(dest, protocol, host, storedKey);
        Optional<JsonObject> tlsBody = dest.find("tls").filter(JsonObject.class::isInstance).map(JsonObject.class::cast);
        Optional<String> clientKey = tls.isEmpty() || tlsBody.isEmpty() ? Optional.empty()
                : text(tlsBody.get(), "client_key_pem", "/dest/tls/client_key_pem");

        String name = text(spec, "name", "/name").orElse(clip(host + " 전송", MAX_NAME));
        if (name.isBlank() || name.length() > MAX_NAME || name.chars().anyMatch(Character::isISOControl)) {
            throw ForwardRejection.badRequest("/name", "name은 제어 문자 없는 1~64자다");
        }
        boolean enabled = bool(spec, "enabled", "/enabled").orElse(true);
        String stream = text(spec, "stream", "/stream").orElse("received");
        if (!Set.of("received", "event").contains(stream)) {
            throw ForwardRejection.ruleRejected("/stream", "stream은 received·event 중 하나다");
        }
        Json scope = spec.find("scope").orElse(JsonNull.INSTANCE);
        if (!(scope instanceof JsonNull)) {
            ScopeCheck.check(scope, "/scope", knownField);
        }
        JsonObject format = format(spec);
        JsonObject advanced = advanced(spec, protocol);

        JsonObject.Builder storedDest = JsonObject.builder().put("host", host).put("port", port)
                .put("protocol", protocol);
        tls.ifPresent(value -> storedDest.put("tls", value));
        JsonObject stored = JsonObject.builder().put("stream", stream).put("dest", storedDest.build())
                .put("scope", scope).put("format", format).put("advanced", advanced).build();
        return new RuleSpec(name, enabled, stored, clientKey);
    }

    /** TLS 자료: {@code tls} 프로토콜에서만 저장한다. udp에 tls가 오면 422, tcp에 오면 쓰지 않는다(forwarder도 보지 않는다). */
    private static Optional<JsonObject> tls(JsonObject dest, String protocol, String host, Optional<String> storedKey)
            throws ForwardRejection {
        Optional<Json> value = dest.find("tls").filter(json -> !(json instanceof JsonNull));
        if (value.isPresent() && "udp".equals(protocol)) {
            throw ForwardRejection.ruleRejected("/dest/tls", "udp에는 TLS를 쓸 수 없다");
        }
        if (!"tls".equals(protocol)) {
            return Optional.empty();
        }
        JsonObject tls = value.isPresent() ? object(value.get(), "/dest/tls") : JsonObject.builder().build();
        onlyKnown(tls, TLS, "/dest/tls");
        Optional<String> ca = nullableText(tls, "ca_pem", "/dest/tls/ca_pem");
        Optional<String> cert = nullableText(tls, "client_cert_pem", "/dest/tls/client_cert_pem");
        Optional<String> key = text(tls, "client_key_pem", "/dest/tls/client_key_pem").or(() -> storedKey);
        Optional<String> serverName = nullableText(tls, "server_name", "/dest/tls/server_name");
        if (ca.isPresent()) {
            TlsCheck.certificates(ca.get(), "/dest/tls/ca_pem");
        }
        if (cert.isPresent() != key.isPresent()) {
            throw ForwardRejection.ruleRejected("/dest/tls", "mTLS는 클라이언트 인증서와 개인 키를 함께 준다");
        }
        if (cert.isPresent()) {
            List<Certificate> chain = TlsCheck.certificates(cert.get(), "/dest/tls/client_cert_pem");
            TlsCheck.privateKey(key.get(), chain.get(0), "/dest/tls/client_key_pem");
        }
        if (serverName.isPresent() && !SERVER_NAME.matcher(serverName.get()).matches()) {
            throw ForwardRejection.ruleRejected("/dest/tls/server_name", "server_name은 호스트 이름이다");
        }
        JsonObject.Builder out = JsonObject.builder();
        out.put("ca_pem", ca.<Json>map(JsonString::new).orElse(JsonNull.INSTANCE));
        out.put("client_cert_pem", cert.<Json>map(JsonString::new).orElse(JsonNull.INSTANCE));
        out.put("server_name", serverName.orElse(host));
        return Optional.of(out.build());
    }

    private static JsonObject format(JsonObject spec) throws ForwardRejection {
        Optional<Json> value = spec.find("format");
        if (value.isEmpty()) {
            return JsonObject.builder().put("kind", "raw").build();
        }
        JsonObject format = object(value.get(), "/format");
        onlyKnown(format, FORMAT, "/format");
        String kind = text(format, "kind", "/format/kind")
                .orElseThrow(() -> ForwardRejection.badRequest("/format/kind", "kind가 없다"));
        JsonObject.Builder out = JsonObject.builder().put("kind", kind);
        switch (kind) {
            case "raw" -> {
                // 원본 그대로는 더 고를 칸이 없다(FW-D5).
            }
            case "syslog" -> {
                JsonObject syslog = format.find("syslog").isPresent()
                        ? object(format.find("syslog").get(), "/format/syslog") : JsonObject.builder().build();
                onlyKnown(syslog, Set.of("rfc", "facility"), "/format/syslog");
                String rfc = text(syslog, "rfc", "/format/syslog/rfc").orElse("5424");
                if (!Set.of("5424", "3164").contains(rfc)) {
                    throw ForwardRejection.badRequest("/format/syslog/rfc", "rfc는 5424·3164 중 하나다");
                }
                long facility = integer(syslog, "facility", "/format/syslog/facility", 0, 23).orElse((long) DEFAULT_FACILITY);
                out.put("syslog", JsonObject.builder().put("rfc", rfc).put("facility", facility).build());
            }
            case "json" -> {
                JsonObject json = format.find("json").isPresent()
                        ? object(format.find("json").get(), "/format/json") : JsonObject.builder().build();
                onlyKnown(json, Set.of("include_raw"), "/format/json");
                out.put("json", JsonObject.builder()
                        .put("include_raw", bool(json, "include_raw", "/format/json/include_raw").orElse(false)).build());
            }
            default -> throw ForwardRejection.badRequest("/format/kind", "kind는 raw·json·syslog 중 하나다");
        }
        return out.build();
    }

    private static JsonObject advanced(JsonObject spec, String protocol) throws ForwardRejection {
        JsonObject advanced = spec.find("advanced").isPresent()
                ? object(spec.find("advanced").get(), "/advanced") : JsonObject.builder().build();
        onlyKnown(advanced, ADVANCED, "/advanced");
        Optional<String> framing = text(advanced, "framing", "/advanced/framing");
        if (framing.isPresent() && !Set.of("lf", "octet").contains(framing.get())) {
            throw ForwardRejection.badRequest("/advanced/framing", "framing은 lf·octet 중 하나다");
        }
        boolean udp = "udp".equals(protocol);
        if (udp && framing.filter("octet"::equals).isPresent()) {
            throw ForwardRejection.ruleRejected("/advanced/framing", "udp에는 길이 접두 구분(octet)이 없다");
        }
        long maxBytes = integer(advanced, "max_message_bytes", "/advanced/max_message_bytes", MIN_MESSAGE_BYTES,
                MAX_MESSAGE_BYTES).orElse((long) (udp ? UDP_MESSAGE_BYTES : STREAM_MESSAGE_BYTES));
        long catchup = integer(advanced, "catchup_max_eps", "/advanced/catchup_max_eps", 0, Integer.MAX_VALUE)
                .orElse(0L);
        JsonObject.Builder out = JsonObject.builder();
        if (!udp) {
            // TCP 기본 줄바꿈(RFC 6587), TLS 기본 길이 접두(RFC 5425) — forwarding.md §4.2.
            out.put("framing", framing.orElse("tls".equals(protocol) ? "octet" : "lf"));
        }
        return out.put("max_message_bytes", maxBytes).put("catchup_max_eps", catchup).build();
    }

    // ---------------------------------------------------------------- 저장 값 → 응답·스냅샷

    /**
     * 응답(ForwardRule). 개인 키는 {@code client_key_set}으로만 알린다(FW-N9).
     *
     * @param stored 저장 칸
     */
    static JsonObject response(long ruleId, long tenantId, String name, boolean enabled, JsonObject stored,
            boolean keySet, Stamp stamp) {
        JsonObject dest = (JsonObject) stored.find("dest").orElseThrow();
        JsonObject.Builder outDest = JsonObject.builder();
        dest.members().forEach((key, value) -> {
            if (!"tls".equals(key)) {
                outDest.put(key, value);
            }
        });
        dest.find("tls").filter(JsonObject.class::isInstance).map(JsonObject.class::cast).ifPresent(tls -> {
            JsonObject.Builder outTls = JsonObject.builder();
            tls.members().forEach(outTls::put);
            outTls.put("client_key_set", keySet);
            outDest.put("tls", outTls.build());
        });
        return JsonObject.builder()
                .put("rule_id", ruleId).put("tenant_id", tenantId).put("consumer", "forward-" + ruleId)
                .put("name", name).put("enabled", enabled)
                .put("stream", stored.find("stream").orElseThrow())
                .put("dest", outDest.build())
                .put("scope", stored.find("scope").orElse(JsonNull.INSTANCE))
                .put("format", stored.find("format").orElseThrow())
                .put("advanced", stored.find("advanced").orElseThrow())
                .put("created_at", stamp.createdAt()).put("created_by", stamp.createdBy())
                .put("updated_at", stamp.updatedAt()).put("updated_by", stamp.updatedBy())
                .build();
    }

    /** 만든·고친 기록(RFC 3339 글자). */
    record Stamp(String createdAt, String createdBy, String updatedAt, String updatedBy) {
    }

    /**
     * 스냅샷·초안 명령의 규칙(SnapshotForwardRule). 개인 키는 평문이다 — /internal 채널로만 나간다(forwarding.yaml info "보안").
     *
     * @param ruleId 규칙 번호. 저장 전 초안이면 빈 값(forwarder가 미리 보기·테스트에서 번호를 쓰지 않는다)
     */
    static JsonObject snapshotRule(Optional<Long> ruleId, long tenantId, String name, boolean enabled,
            JsonObject stored, Optional<String> clientKey) {
        JsonObject dest = (JsonObject) stored.find("dest").orElseThrow();
        JsonObject advanced = (JsonObject) stored.find("advanced").orElseThrow();
        Json tls = dest.find("tls").filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                .<Json>map(value -> JsonObject.builder()
                        .put("ca_pem", value.find("ca_pem").orElse(JsonNull.INSTANCE))
                        .put("client_cert_pem", value.find("client_cert_pem").orElse(JsonNull.INSTANCE))
                        .put("client_key_pem", clientKey.<Json>map(JsonString::new).orElse(JsonNull.INSTANCE))
                        .put("server_name", value.find("server_name").orElseThrow())
                        .build())
                .orElse(JsonNull.INSTANCE);
        JsonObject.Builder out = JsonObject.builder();
        ruleId.ifPresent(id -> out.put("rule_id", id));
        return out.put("tenant_id", tenantId).put("name", name).put("enabled", enabled)
                .put("stream", stored.find("stream").orElseThrow())
                .put("dest", JsonObject.builder()
                        .put("host", dest.find("host").orElseThrow())
                        .put("port", dest.find("port").orElseThrow())
                        .put("protocol", dest.find("protocol").orElseThrow())
                        .put("tls", tls).build())
                .put("scope", stored.find("scope").orElse(JsonNull.INSTANCE))
                .put("format", stored.find("format").orElseThrow())
                .put("framing", advanced.find("framing").orElse(JsonNull.INSTANCE))
                .put("max_message_bytes", advanced.find("max_message_bytes").orElseThrow())
                .put("catchup_max_eps", advanced.find("catchup_max_eps").orElseThrow())
                .build();
    }

    /** 감사에 남길 대상 주소 "host:port/protocol"(키 제외 — forwarding.md §4.11). */
    static String destination(JsonObject stored) {
        JsonObject dest = (JsonObject) stored.find("dest").orElseThrow();
        return text(dest, "host") + ":" + dest.find("port").map(Json::toJson).orElse("?") + "/" + text(dest, "protocol");
    }

    /** 테스트 전송 횟수 상한의 키(호스트:포트, forwarding.md §4.10). */
    static String hostPort(JsonObject stored) {
        JsonObject dest = (JsonObject) stored.find("dest").orElseThrow();
        return text(dest, "host") + ":" + dest.find("port").map(Json::toJson).orElse("?");
    }

    // ---------------------------------------------------------------- 칸 읽기

    private static String text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value())
                .orElse("?");
    }

    private static JsonObject object(Json value, String pointer) throws ForwardRejection {
        if (value instanceof JsonObject object) {
            return object;
        }
        throw ForwardRejection.badRequest(pointer.isEmpty() ? "/" : pointer, "객체다");
    }

    private static void onlyKnown(JsonObject object, Set<String> allowed, String pointer) throws ForwardRejection {
        for (String name : object.names()) {
            if (!allowed.contains(name)) {
                // 이름을 되돌리지 않는다(입력 값) — 위치만 알린다.
                throw ForwardRejection.badRequest(pointer.isEmpty() ? "/" : pointer, "모르는 칸이 있다");
            }
        }
    }

    private static Optional<String> text(JsonObject object, String name, String pointer) throws ForwardRejection {
        Optional<Json> value = object.find(name);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (value.get() instanceof JsonString text) {
            return Optional.of(text.value());
        }
        throw ForwardRejection.badRequest(pointer, "문자열이다");
    }

    private static Optional<String> nullableText(JsonObject object, String name, String pointer)
            throws ForwardRejection {
        if (object.find(name).filter(JsonNull.class::isInstance).isPresent()) {
            return Optional.empty();
        }
        return text(object, name, pointer);
    }

    private static Optional<Boolean> bool(JsonObject object, String name, String pointer) throws ForwardRejection {
        Optional<Json> value = object.find(name);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (value.get() instanceof JsonBool bool) {
            return Optional.of(bool.value());
        }
        throw ForwardRejection.badRequest(pointer, "true·false다");
    }

    private static Optional<Long> integer(JsonObject object, String name, String pointer, long min, long max)
            throws ForwardRejection {
        Optional<Json> value = object.find(name);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        if (value.get() instanceof JsonNumber number && number.integral() && number.longValue() >= min
                && number.longValue() <= max) {
            return Optional.of(number.longValue());
        }
        throw ForwardRejection.badRequest(pointer, min + "~" + max + "의 정수다");
    }

    private static String clip(String text, int max) {
        return text.length() <= max ? text : text.substring(0, max);
    }
}
