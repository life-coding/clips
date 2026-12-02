package dev.clipsplatform.data.ingest.app;

import com.sun.net.httpserver.HttpExchange;
import dev.clipsplatform.data.ingest.config.IngestConfig;
import dev.clipsplatform.data.ingest.config.Json;
import dev.clipsplatform.data.ingest.metrics.JsonOut;
import dev.clipsplatform.data.ingest.recv.HttpReceiver;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.System.Logger.Level;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 내부 리스너 API {@code /internal/listeners} (spec/openapi/ops-metrics.yaml, S4). clips-server의
 * {@code /api/v1/ops/listeners*}가 이리로 위임한다. 지표와 같은 내부 포트에서 연다.
 *
 * <p>요청 본문은 적대적이라고 본다(coding-rules §3.1): 본문 64 KiB 상한(넘으면 끝까지 읽지 않고 413), 모르는 칸 400,
 * 문자열 길이 상한, 포트·주소 검증. 문제 응답의 {@code detail}에 받은 값을 되돌려 쓰지 않는다.
 *
 * <p>인증은 전송 계층이 한다(루프백, ADR-0008). 루프백이 아닌 주소에서는 {@code IngestApp}이 이 API를 열지 않는다.
 */
final class ListenerApi {

    private static final System.Logger LOG = System.getLogger(ListenerApi.class.getName());

    static final String PATH = "/internal/listeners";

    /** 요청 본문 상한 (ops-metrics.yaml POST /internal/listeners). */
    static final int MAX_BODY_BYTES = 64 << 10;

    /** 문자열 칸 길이 상한 (ListenerSpec maxLength). */
    static final int MAX_STRING = 64;

    /** ListenerSpec.format_version maxLength. */
    static final int MAX_FORMAT_VERSION = 32;

    /** ListenerSpec.device_type pattern. 장비 종류 사전의 name 모양이다. */
    private static final java.util.regex.Pattern DEVICE_TYPE =
            java.util.regex.Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");

    private static final String PROBLEM_BAD_REQUEST = "urn:problem:common.bad-request";
    private static final String PROBLEM_TOO_LARGE = "urn:problem:common.payload-too-large";
    private static final String PROBLEM_NOT_FOUND = "urn:problem:common.not-found";

    /**
     * ListenerSpec 칸. {@code device_type}·{@code format_version}은 S4 보완(#80)에서 더한 파서 선택 칸이다 — 스키마에서는
     * 선택이지만 ingest는 장비 종류를 알아야 파서를 고를 수 있어 {@code device_type}이 없으면 422다.
     */
    private static final Set<String> SPEC_KEYS = Set.of("name", "protocol", "bind", "port", "tls_profile",
            "recv_buffer_bytes", "enabled", "device_type", "format_version");

    private static final Set<String> PROTOCOLS = Set.of("udp", "tcp", "tls", "http");

    private final Listeners listeners;
    private final SecureRandom random = new SecureRandom();

    ListenerApi(Listeners listeners) {
        this.listeners = listeners;
    }

    /** 요청 본문의 모양이 ListenerSpec과 다르다(400). */
    static final class BadRequest extends Exception {
        private static final long serialVersionUID = 1L;

        BadRequest(String detail) {
            super(detail);
        }
    }

    void handle(HttpExchange ex) throws IOException {
        try (ex) {
            String reqId = ex.getRequestHeaders().getFirst("X-Request-Id");
            if (!HttpReceiver.validRequestId(reqId)) {
                byte[] r = new byte[16];
                random.nextBytes(r);
                reqId = HexFormat.of().formatHex(r);
            }
            ex.getResponseHeaders().set("X-Request-Id", reqId);
            String path = ex.getRequestURI().getRawPath();
            String method = ex.getRequestMethod();
            if (PATH.equals(path)) {
                switch (method) {
                    case "GET" -> list(ex);
                    case "POST" -> create(ex, reqId);
                    default -> methodNotAllowed(ex, reqId, "GET, POST");
                }
                return;
            }
            if (!path.startsWith(PATH + "/")) {
                problem(ex, reqId, 404, PROBLEM_NOT_FOUND, "경로가 없다", "");
                return;
            }
            String id = path.substring(PATH.length() + 1);
            // 패턴 밖의 id(퍼센트 인코딩, 슬래시 포함 등)는 어떤 리스너의 것도 아니다.
            boolean valid = IngestConfig.LISTENER_ID.matcher(id).matches();
            switch (method) {
                case "GET" -> {
                    Optional<Listeners.Running> r = valid ? listeners.get(id) : Optional.empty();
                    if (r.isEmpty()) {
                        problem(ex, reqId, 404, PROBLEM_NOT_FOUND, "리스너가 없다", "");
                        return;
                    }
                    JsonOut o = new JsonOut();
                    render(o, r.get());
                    sendJson(ex, 200, o.toString());
                }
                case "DELETE" -> {
                    if (valid) {
                        try {
                            listeners.remove(id, reqId);
                        } catch (IOException e) {
                            // 목록에서는 빠졌다. 소켓 닫기 오류는 운영자가 로그로 본다.
                            LOG.log(Level.WARNING, "리스너 %s를 닫다가 오류: %s (요청 %s)".formatted(id, e.getMessage(),
                                    reqId));
                        }
                    }
                    ex.sendResponseHeaders(204, -1);
                }
                default -> methodNotAllowed(ex, reqId, "GET, DELETE");
            }
        } catch (IOException | RuntimeException e) {
            LOG.log(Level.DEBUG, "리스너 API 요청 처리 실패: " + e.getMessage());
        }
    }

    private void list(HttpExchange ex) throws IOException {
        JsonOut o = new JsonOut();
        o.open().str("collected_at", Instant.now().toString()).str("status", "ok").openArray("listeners");
        for (Listeners.Running r : listeners.list()) {
            render(o, r);
        }
        o.closeArray().close();
        sendJson(ex, 200, o.toString());
    }

    private void create(HttpExchange ex, String reqId) throws IOException {
        Optional<byte[]> body = readBody(ex);
        if (body.isEmpty()) {
            problem(ex, reqId, 413, PROBLEM_TOO_LARGE, "요청 본문이 너무 크다",
                    "본문이 상한 %d바이트를 넘었다".formatted(MAX_BODY_BYTES));
            return;
        }
        Listeners.Spec spec;
        try {
            spec = parseSpec(new String(body.get(), StandardCharsets.UTF_8));
        } catch (BadRequest e) {
            problem(ex, reqId, 400, PROBLEM_BAD_REQUEST, "요청이 올바르지 않다", e.getMessage());
            return;
        }
        Listeners.Running r;
        try {
            r = listeners.add(spec, reqId);
        } catch (Listeners.Rejected e) {
            problem(ex, reqId, e.status, e.type, e.title, e.getMessage());
            return;
        }
        JsonOut o = new JsonOut();
        render(o, r);
        ex.getResponseHeaders().set("Location", PATH + "/" + r.config().id());
        sendJson(ex, 201, o.toString());
    }

    /** 본문을 상한까지만 읽는다. 상한을 넘으면 빈 값 — 길이를 알면 읽기 전에, 모르면 상한 + 1바이트에서 멈춘다. */
    private static Optional<byte[]> readBody(HttpExchange ex) throws IOException {
        String cl = ex.getRequestHeaders().getFirst("Content-Length");
        if (cl != null) {
            try {
                if (Long.parseLong(cl.strip()) > MAX_BODY_BYTES) {
                    return Optional.empty();
                }
            } catch (NumberFormatException e) {
                // JDK 서버가 이미 거절했을 값이다. 아래의 실제 길이 검사에 맡긴다.
            }
        }
        try (InputStream in = ex.getRequestBody()) {
            byte[] b = in.readNBytes(MAX_BODY_BYTES + 1);
            return b.length > MAX_BODY_BYTES ? Optional.empty() : Optional.of(b);
        }
    }

    /**
     * 본문을 ListenerSpec으로 읽는다. 모양 검사만 한다(400). 값의 뜻(특권 포트, 바인드 주소, 장비 종류)은
     * {@link Listeners#add}가 본다(422).
     *
     * @throws BadRequest JSON이 아니거나, 모르는 칸·타입·범위가 ListenerSpec과 다를 때
     */
    @SuppressWarnings("unchecked")
    static Listeners.Spec parseSpec(String json) throws BadRequest {
        Object root;
        try {
            root = Json.parse(json);
        } catch (IllegalArgumentException e) {
            throw new BadRequest("본문이 JSON이 아니다: " + e.getMessage());
        }
        if (!(root instanceof Map)) {
            throw new BadRequest("본문은 JSON 객체여야 한다");
        }
        Map<String, Object> o = (Map<String, Object>) root;
        for (String k : o.keySet()) {
            if (!SPEC_KEYS.contains(k)) {
                // 받은 키 이름을 되돌려 쓰지 않는다(길이·내용을 믿지 않는다).
                throw new BadRequest("ListenerSpec에 없는 칸이 있다");
            }
        }
        String protocol = string(o, "protocol");
        if (protocol.isEmpty()) {
            throw new BadRequest("protocol이 필요하다");
        }
        if (!PROTOCOLS.contains(protocol)) {
            throw new BadRequest("protocol은 udp, tcp, tls, http 중 하나여야 한다");
        }
        if (!o.containsKey("port")) {
            throw new BadRequest("port가 필요하다");
        }
        int port = integer(o, "port", 1, 65535, false);
        if (o.containsKey("enabled") && !(o.get("enabled") instanceof Boolean)) {
            throw new BadRequest("enabled는 true/false여야 한다");
        }
        // device_type은 null을 받지 않는 문자열이다(ListenerSpec). 칸이 없는 것만 422(Listeners.add)로 넘긴다.
        String deviceType = "";
        if (o.containsKey("device_type")) {
            if (!(o.get("device_type") instanceof String dt) || !DEVICE_TYPE.matcher(dt).matches()) {
                throw new BadRequest("device_type은 [A-Za-z0-9][A-Za-z0-9_-]{0,63} 모양의 문자열이어야 한다");
            }
            deviceType = dt;
        }
        String formatVersion = string(o, "format_version");
        if (formatVersion.length() > MAX_FORMAT_VERSION) {
            throw new BadRequest("format_version은 %d자 이하여야 한다".formatted(MAX_FORMAT_VERSION));
        }
        Listeners.Spec spec = new Listeners.Spec(string(o, "name"), protocol, string(o, "bind"), port,
                string(o, "tls_profile"), integer(o, "recv_buffer_bytes", 0, Integer.MAX_VALUE, true),
                deviceType, formatVersion);
        if (Boolean.FALSE.equals(o.get("enabled"))) {
            // 꺼진 채 만들어 두는 리스너는 v0에 없다(설정 파일의 enabled=false도 열지 않고 목록에 없다).
            throw new BadRequest("enabled=false로는 만들 수 없다");
        }
        return spec;
    }

    /** 문자열 칸. 없거나 null이면 빈 문자열. */
    private static String string(Map<String, Object> o, String key) throws BadRequest {
        Object v = o.get(key);
        if (v == null || v == Json.NULL) {
            return "";
        }
        if (!(v instanceof String s)) {
            throw new BadRequest(key + "는 문자열이어야 한다");
        }
        if (s.length() > MAX_STRING) {
            throw new BadRequest("%s는 %d자 이하여야 한다".formatted(key, MAX_STRING));
        }
        return s;
    }

    /** 정수 칸. nullable이면 없거나 null일 때 0. */
    private static int integer(Map<String, Object> o, String key, int min, int max, boolean nullable)
            throws BadRequest {
        Object v = o.get(key);
        if (nullable && (v == null || v == Json.NULL)) {
            return 0;
        }
        if (v instanceof BigDecimal n) {
            try {
                // 큰 값도 지수 표기(1e999999999)로 짧게 올 수 있다. 정수 변환 전에 크기를 본다.
                if (n.precision() - n.scale() <= 12) {
                    long x = n.longValueExact();
                    if (x >= min && x <= max) {
                        return (int) x;
                    }
                }
            } catch (ArithmeticException e) {
                // 소수다. 아래에서 알린다.
            }
        }
        throw new BadRequest("%s는 %d~%d 범위의 정수여야 한다".formatted(key, min, max));
    }

    /** ops-metrics.yaml Listener. 상태는 언제나 listening이다 — 열지 못한 리스너는 목록에 남기지 않는다. */
    private static void render(JsonOut o, Listeners.Running r) {
        IngestConfig.Listener c = r.config();
        o.open().str("id", c.id()).str("name", r.name()).str("protocol", c.protocol()).str("bind", r.bind())
                .count("port", r.address().getPort());
        if (c.recvBufferBytes() > 0) {
            o.count("recv_buffer_bytes", c.recvBufferBytes());
        }
        o.bool("enabled", true).str("status", "listening").str("since", r.since().toString())
                .str("device_type", c.deviceType());
        if (!c.formatVersion().isEmpty()) {
            o.str("format_version", c.formatVersion());
        }
        o.key("counters");
        r.endpoint().counters().render(o);
        o.close();
    }

    private static void methodNotAllowed(HttpExchange ex, String reqId, String allow) throws IOException {
        ex.getResponseHeaders().set("Allow", allow);
        problem(ex, reqId, 405, "", "메서드를 받을 수 없다", allow + "만 받는다");
    }

    private static void problem(HttpExchange ex, String reqId, int status, String type, String title, String detail)
            throws IOException {
        StringBuilder sb = new StringBuilder(160).append("{\"type\":");
        Json.quote(sb, type.isEmpty() ? "about:blank" : type);
        sb.append(",\"title\":");
        Json.quote(sb, title);
        sb.append(",\"status\":").append(status);
        if (!detail.isEmpty()) {
            sb.append(",\"detail\":");
            Json.quote(sb, detail);
        }
        sb.append(",\"request_id\":");
        Json.quote(sb, reqId);
        sb.append('}');
        ex.getResponseHeaders().set("Content-Type", "application/problem+json");
        send(ex, status, sb.toString());
    }

    private static void sendJson(HttpExchange ex, int status, String body) throws IOException {
        ex.getResponseHeaders().set("Content-Type", "application/json");
        send(ex, status, body);
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, b.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(b);
        }
    }
}
