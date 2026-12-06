package dev.clipsplatform.data.ingest.config;

import java.io.IOException;
import java.io.InputStream;
import java.math.BigDecimal;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * ingest 설정 파일. 형식은 Go 구현과 같은 JSON 하나다(같은 파일로 두 구현을 띄운다):
 *
 * <pre>{@code
 * {
 *   "settings": {"data.journal.root": "/var/lib/ingest/journal", "data.ingest.metrics_addr": "127.0.0.1:9102"},
 *   "listeners": [{"id": "ngfw-udp", "protocol": "udp", "port": 5514, "device_type": "NGFW"}],
 *   "devices": [{"addr": "10.0.0.1", "device_id": 12, "site_id": 1}]
 * }
 * }</pre>
 *
 * <p>키 이름은 ADR-0008의 네임스페이스(data.ingest.*, data.journal.*, data.store.*)를 따르는 평평한 settings 맵과,
 * 구조가 있는 listeners·devices 배열로 나눈다. data.journal.*은 {@code WriterConfig.fromSettings}가, data.store.*은
 * F9의 {@code ClickHouseStoreSettings}가 그대로 읽는다. 모르는 칸은 어디서든 오류다(오타를 조용히 넘기지 않는다).
 *
 * <p>Go와 다른 점 하나: ClickHouse 비밀번호는 파일에 적지 않고 {@code data.store.clickhouse.password_env}에 환경 변수
 * 이름만 적는다. 이 키는 ingest가 읽어 {@code data.store.clickhouse.password}로 바꿔 넘긴다(F9는 이 키를 모른다).
 *
 * @param settings  평평한 설정 전부(복사본, 불변)
 * @param ingest    data.ingest.* 을 읽은 값
 * @param listeners 리스너
 * @param devices   등록 장비
 */
public record IngestConfig(Map<String, String> settings, IngestSettings ingest, List<Listener> listeners,
                           List<Device> devices) {

    /** 설정 파일 상한. 장비 수천 대를 적어도 넉넉하다. */
    static final int MAX_CONFIG_BYTES = 16 << 20;

    /** ops-metrics.yaml Listener.id의 패턴. */
    public static final Pattern LISTENER_ID = Pattern.compile("[a-z0-9][a-z0-9_-]{0,63}");

    public IngestConfig {
        settings = Map.copyOf(settings);
        listeners = List.copyOf(listeners);
        devices = List.copyOf(devices);
    }

    /** settings에 비밀번호가 들어 있을 수 있어 키 이름만 찍는다 (docs/coding-rules.md §3.4). */
    @Override
    public String toString() {
        return "IngestConfig[settings=" + new java.util.TreeSet<>(settings.keySet()) + ", ingest=" + ingest
                + ", listeners=" + listeners + ", devices=" + devices.size() + "]";
    }

    /**
     * 수신 리스너 하나. 모양은 ops-metrics.yaml의 ListenerSpec + 장비 식별 칸.
     *
     * @param protocol        udp | tcp | http (tls는 단계 2)
     * @param port            0은 테스트용 임의 포트
     * @param deviceType      이 리스너로 들어오는 장비의 종류 이름. 장비 식별 v0: 리스너 설정 + 송신 주소
     * @param formatVersion   비면 장비 종류를 다루는 파서가 하나일 때 그것
     * @param recvBufferBytes UDP SO_RCVBUF. 0이면 settings 값
     */
    public record Listener(String id, String protocol, String bind, int port, String deviceType, String formatVersion,
                           int recvBufferBytes, boolean enabled) {
    }

    /**
     * 등록 장비 하나. 송신 주소로 찾는다.
     *
     * @param addr       숫자 주소 표기(검사를 통과한 정규형, 이름 조회 없음)
     * @param tenantId   온프레미스 기본 0 (ADR-0002)
     * @param deviceType 비면 받은 리스너의 장비 종류
     */
    public record Device(String addr, long deviceId, int siteId, int tenantId, String deviceType) {
    }

    /**
     * 파일을 읽고 검증한다.
     *
     * @throws IOException 파일을 읽을 수 없을 때
     * @throws IllegalArgumentException 형식·값 오류
     */
    public static IngestConfig load(Path path) throws IOException {
        byte[] data;
        try (InputStream in = Files.newInputStream(path)) {
            data = in.readNBytes(MAX_CONFIG_BYTES + 1);
        }
        if (data.length > MAX_CONFIG_BYTES) {
            throw new IllegalArgumentException("설정 파일이 상한 %d바이트를 넘는다".formatted(MAX_CONFIG_BYTES));
        }
        return parse(new String(data, StandardCharsets.UTF_8));
    }

    /**
     * 설정 JSON을 해석하고 검증한다.
     *
     * @throws IllegalArgumentException 형식·값 오류. 메시지에 칸 위치가 들어간다
     */
    @SuppressWarnings("unchecked")
    public static IngestConfig parse(String json) {
        Object root = Json.parse(json);
        if (!(root instanceof Map)) {
            throw new IllegalArgumentException("설정은 JSON 객체여야 한다");
        }
        Map<String, Object> top = (Map<String, Object>) root;
        onlyKeys("설정", top, Set.of("settings", "listeners", "devices"));

        Map<String, String> settings = new LinkedHashMap<>();
        for (Map.Entry<String, Object> e : asObject("settings", top.getOrDefault("settings", Map.of())).entrySet()) {
            if (!(e.getValue() instanceof String v)) {
                throw new IllegalArgumentException("settings.%s: 값은 문자열이어야 한다".formatted(e.getKey()));
            }
            settings.put(e.getKey(), v);
        }
        resolvePasswordEnv(settings);
        IngestSettings ingest = IngestSettings.from(settings);

        List<Listener> listeners = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        Set<String> ports = new HashSet<>();
        List<Object> ls = asArray("listeners", top.getOrDefault("listeners", List.of()));
        for (int i = 0; i < ls.size(); i++) {
            String at = "listeners[%d]".formatted(i);
            Map<String, Object> o = asObject(at, ls.get(i));
            onlyKeys(at, o, Set.of("id", "protocol", "bind", "port", "device_type", "format_version",
                    "recv_buffer_bytes", "enabled"));
            Listener l = new Listener(str(at, o, "id"), str(at, o, "protocol"), str(at, o, "bind"),
                    integer(at, o, "port"), str(at, o, "device_type"), str(at, o, "format_version"),
                    integer(at, o, "recv_buffer_bytes"), bool(at, o, "enabled", true));
            if (!LISTENER_ID.matcher(l.id()).matches()) {
                throw new IllegalArgumentException("%s: id \"%s\"는 [a-z0-9][a-z0-9_-]{0,63}이어야 한다".formatted(at, l.id()));
            }
            if (!ids.add(l.id())) {
                throw new IllegalArgumentException("%s: id \"%s\"가 겹친다".formatted(at, l.id()));
            }
            switch (l.protocol()) {
                case "udp", "tcp", "http" -> {
                    // 지원한다.
                }
                case "tls" -> throw new IllegalArgumentException(at + ": tls는 단계 2 범위다");
                default -> throw new IllegalArgumentException("%s: 모르는 protocol \"%s\"".formatted(at, l.protocol()));
            }
            if (l.port() < 0 || l.port() > 65535) {
                throw new IllegalArgumentException("%s: port %d".formatted(at, l.port()));
            }
            if (l.deviceType().isEmpty()) {
                throw new IllegalArgumentException(at + ": device_type이 필요하다(파서 선택 키)");
            }
            if (l.port() != 0 && !ports.add(l.protocol() + "/" + l.port())) {
                throw new IllegalArgumentException("%s: %s/%d가 겹친다".formatted(at, l.protocol(), l.port()));
            }
            listeners.add(l);
        }
        long enabled = listeners.stream().filter(Listener::enabled).count();
        if (enabled > ingest.listenersMax()) {
            throw new IllegalArgumentException("켜진 리스너 %d개가 %s=%d를 넘는다".formatted(enabled,
                    IngestSettings.KEY_LISTENERS_MAX, ingest.listenersMax()));
        }

        List<Device> devices = new ArrayList<>();
        Set<InetAddress> addrs = new HashSet<>();
        List<Object> ds = asArray("devices", top.getOrDefault("devices", List.of()));
        for (int i = 0; i < ds.size(); i++) {
            String at = "devices[%d]".formatted(i);
            Map<String, Object> o = asObject(at, ds.get(i));
            onlyKeys(at, o, Set.of("addr", "device_id", "site_id", "tenant_id", "device_type"));
            InetAddress addr = numericAddress(at, str(at, o, "addr"));
            long deviceId = number(at, o, "device_id").longValueExact();
            if (deviceId <= 0) {
                throw new IllegalArgumentException(at + ": device_id는 양수여야 한다(0은 미등록 장비의 값)");
            }
            if (!addrs.add(addr)) {
                throw new IllegalArgumentException("%s: addr %s가 겹친다".formatted(at, addr.getHostAddress()));
            }
            devices.add(new Device(addr.getHostAddress(), deviceId, integer(at, o, "site_id"), integer(at, o, "tenant_id"),
                    str(at, o, "device_type")));
        }
        return new IngestConfig(settings, ingest, listeners, devices);
    }

    /** 숫자 주소만 받는다. IPv4-mapped IPv6은 IPv4로 본다(송신 주소와 같은 키가 되게). */
    public static InetAddress numericAddress(String at, String text) {
        boolean numeric = !text.isEmpty() && text.chars().allMatch(c ->
                c >= '0' && c <= '9' || c >= 'a' && c <= 'f' || c >= 'A' && c <= 'F' || c == '.' || c == ':');
        boolean v4 = text.indexOf(':') < 0;
        if (!numeric || (v4 && (text.chars().filter(c -> c == '.').count() != 3
                || !text.chars().allMatch(c -> c >= '0' && c <= '9' || c == '.')))) {
            throw new IllegalArgumentException("%s: addr \"%s\"는 숫자 주소여야 한다".formatted(at, text));
        }
        try {
            // 숫자만 있는 문자열이라 이름 조회를 하지 않는다.
            return InetAddress.getByName(text);
        } catch (UnknownHostException e) {
            throw new IllegalArgumentException("%s: addr \"%s\": %s".formatted(at, text, e.getMessage()), e);
        }
    }

    /** {@code data.store.clickhouse.password_env}를 환경 변수 값의 {@code .password}로 바꾼다. */
    private static void resolvePasswordEnv(Map<String, String> settings) {
        String key = "data.store.clickhouse.password_env";
        String env = settings.remove(key);
        if (env == null) {
            return;
        }
        if (settings.containsKey("data.store.clickhouse.password")) {
            throw new IllegalArgumentException("password와 password_env를 함께 쓸 수 없다");
        }
        String v = System.getenv(env);
        if (v == null) {
            throw new IllegalArgumentException("%s: 환경 변수 %s가 없다".formatted(key, env));
        }
        settings.put("data.store.clickhouse.password", v);
    }

    private static void onlyKeys(String at, Map<String, Object> o, Set<String> allowed) {
        for (String k : o.keySet()) {
            if (!allowed.contains(k)) {
                throw new IllegalArgumentException("%s: 모르는 칸 \"%s\"".formatted(at, k));
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asObject(String at, Object o) {
        if (!(o instanceof Map)) {
            throw new IllegalArgumentException(at + ": 객체여야 한다");
        }
        return (Map<String, Object>) o;
    }

    @SuppressWarnings("unchecked")
    private static List<Object> asArray(String at, Object o) {
        if (!(o instanceof List)) {
            throw new IllegalArgumentException(at + ": 배열이어야 한다");
        }
        return (List<Object>) o;
    }

    private static String str(String at, Map<String, Object> o, String key) {
        Object v = o.getOrDefault(key, "");
        if (!(v instanceof String s)) {
            throw new IllegalArgumentException("%s.%s: 문자열이어야 한다".formatted(at, key));
        }
        return s;
    }

    private static BigDecimal number(String at, Map<String, Object> o, String key) {
        Object v = o.getOrDefault(key, BigDecimal.ZERO);
        if (!(v instanceof BigDecimal n)) {
            throw new IllegalArgumentException("%s.%s: 수여야 한다".formatted(at, key));
        }
        return n;
    }

    private static int integer(String at, Map<String, Object> o, String key) {
        try {
            return number(at, o, key).intValueExact();
        } catch (ArithmeticException e) {
            throw new IllegalArgumentException("%s.%s: 정수여야 한다".formatted(at, key), e);
        }
    }

    private static boolean bool(String at, Map<String, Object> o, String key, boolean def) {
        Object v = o.get(key);
        if (v == null || v == Json.NULL) {
            return def;
        }
        if (!(v instanceof Boolean b)) {
            throw new IllegalArgumentException("%s.%s: true/false여야 한다".formatted(at, key));
        }
        return b;
    }
}
