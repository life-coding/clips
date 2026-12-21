package dev.clipsplatform.data.ingestconfig;

// 첫 기동 씨앗 (docs/spec/ingest-config.md IC-D10, §4.7 5단계): ingest 설정 파일의 listeners·devices를 DB가 처음일 때 한 번 넣는다.
// 같은 단계에서 기본 리스너(DefaultListeners)도 넣는다 — 씨앗이 먼저다(H26 결정 3).
//
// 형식은 ingest 설정 파일이다(services/ingest/go/ingest.example.json, config.go File). 장비 칸은 등록 API의 DeviceSpec
// (device-registry.yaml)과 같은 뜻이다: id·name·device_type·site_id·tenant_id·ident_mode·source_ips·hostnames·header_ids·
// allowed_sources·log_type_id·timezone·enabled. H26 전에는 id·source_ips·device_type만 읽어 hostname_first 장비(벤치 하네스
// run-bench.sh가 만드는 모양)를 버렸다. S4까지의 옛 칸 device_id·addr도 같은 뜻으로 받는다(B8). 옛 칸(리스너의
// device_type·format_version)은 리스너에는 쓰지 않고(IC-R1), 장비 유형을 적지 않은 장비의 유형을 짐작하는 데만 쓴다.
// HTTP 토큰(token_sha256)은 씨앗으로 넣지 않는다(H26 범위 조정 3 — 토큰은 발급 API로만 만든다).
// 파일은 운영자가 둔 것이지만 형식이 틀릴 수 있다 — 틀린 행은 어느 칸 때문인지 경고하고 건너뛰며 server 기동은 멈추지 않는다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.device.registry.DeviceRegistry;
import dev.clipsplatform.device.registry.DeviceSpec;
import dev.clipsplatform.device.registry.IdentMode;
import dev.clipsplatform.device.registry.MatchKeys;
import dev.clipsplatform.device.registry.RegistryRejection;
import dev.clipsplatform.device.registry.SeedDevice;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 읽은 씨앗. 불변이다.
 *
 * @param listeners 리스너(요청 id와 설정)
 * @param devices 장비
 */
public record SeedFile(List<SeedListener> listeners, List<SeedDevice> devices) {

    /** 설정 파일 상한. 리스너 32개·장비 몇 대면 수 KB다 — 큰 파일을 통째로 읽지 않는다(docs/coding-rules.md §3.1). */
    static final int MAX_FILE_BYTES = 1024 * 1024;

    /** 식별 키 글자 상한. spec MatchKeys에서 가장 긴 것이 호스트 이름 255자다 — 더 긴 것은 읽지도 않는다. */
    static final int MAX_KEY_CHARS = 255;

    /** spec TenantId: uint32. */
    private static final long MAX_UINT32 = 4_294_967_295L;

    private static final System.Logger LOG = System.getLogger(SeedFile.class.getName());

    public SeedFile {
        listeners = List.copyOf(listeners);
        devices = List.copyOf(devices);
    }

    /**
     * 씨앗 리스너 하나.
     *
     * @param id 파일이 적은 id(규칙에 맞고 비어 있으면 그대로 쓴다)
     * @param spec 설정
     */
    public record SeedListener(String id, ListenerSpec spec) {
    }

    /** 씨앗이 없다. */
    public static SeedFile empty() {
        return new SeedFile(List.of(), List.of());
    }

    /**
     * 파일을 읽는다.
     *
     * @throws IOException 읽을 수 없다, 상한을 넘는다, JSON 객체가 아니다
     */
    public static SeedFile read(Path path, ContentPack content) throws IOException {
        byte[] bytes;
        try (InputStream in = Files.newInputStream(path)) {
            bytes = in.readNBytes(MAX_FILE_BYTES + 1);
        }
        if (bytes.length > MAX_FILE_BYTES) {
            throw new IOException("씨앗 파일이 " + MAX_FILE_BYTES + "바이트를 넘는다");
        }
        Json document;
        try {
            document = Json.parse(new String(bytes, StandardCharsets.UTF_8));
        } catch (JsonParseException e) {
            throw new IOException("씨앗 파일이 JSON이 아니다", e);
        }
        if (!(document instanceof JsonObject root)) {
            throw new IOException("씨앗 파일이 JSON 객체가 아니다");
        }
        List<JsonObject> listenerRows = objects(root, "listeners");
        List<SeedListener> listeners = new ArrayList<>();
        Set<String> listenerTypes = new LinkedHashSet<>();
        for (int i = 0; i < listenerRows.size(); i++) {
            JsonObject row = listenerRows.get(i);
            text(row, "device_type").filter(name -> !name.isEmpty()).ifPresent(listenerTypes::add);
            Optional<SeedListener> listener = listener(row);
            if (listener.isEmpty()) {
                LOG.log(System.Logger.Level.WARNING, "씨앗 listeners[{0}]의 모양이 맞지 않아 건너뛴다", i);
                continue;
            }
            listeners.add(listener.get());
        }
        // 장비 유형을 적지 않은 장비: 파일의 리스너가 모두 같은 유형이면 그것이다(S4까지의 "리스너 장비 유형" 뜻 그대로).
        Optional<String> sharedType = listenerTypes.size() == 1 ? listenerTypes.stream().findFirst() : Optional.empty();
        List<SeedDevice> devices = new ArrayList<>();
        List<JsonObject> deviceRows = objects(root, "devices");
        for (int i = 0; i < deviceRows.size(); i++) {
            Result device = device(deviceRows.get(i), sharedType, content);
            if (device.device().isEmpty()) {
                // 조용히 빠지면 장비 로그가 모두 미등록(device_id 0)으로 저장된다 — 무엇이 빠졌는지 적는다(B8).
                LOG.log(System.Logger.Level.WARNING, "씨앗 devices[{0}]를 넣지 않는다: {1}. 이 장비의 로그는 미등록으로 "
                        + "저장된다 — 씨앗 파일을 고치거나 화면에서 등록한다", i, device.reason());
                continue;
            }
            devices.add(device.device().get());
        }
        return new SeedFile(listeners, devices);
    }

    /**
     * DB가 처음일 때 씨앗과 기본 리스너를 넣는 일({@link ConfigRevisions#initialize}의 한 단계).
     *
     * <p>순서(H26 결정 3): 씨앗 리스너 → 기본 리스너 → 장비. 씨앗이 이미 같은 프로토콜·포트를 열면 그 기본 리스너는
     * 건너뛴다(409를 내지 않는다) — 씨앗은 이 설치가 원하는 모습을 적은 것이라 기본보다 강하다.
     *
     * @param defaults 기본 리스너를 넣나({@link IngestConfig.Settings#defaultListeners})
     * @return 넣은 것의 요약. 넣은 것이 없으면 빈 값
     */
    ConfigRevisions.SeedStep step(Listeners store, DeviceRegistry registry, boolean defaults) {
        return (Connection tx, long revision) -> {
            int listenerCount = 0;
            for (SeedListener listener : listeners) {
                if (store.insertSeed(tx, listener.id(), listener.spec(), revision)) {
                    listenerCount++;
                } else {
                    LOG.log(System.Logger.Level.WARNING, "씨앗 리스너 {0}을(를) 넣지 못했다(상한·겹침·TLS 프로필)",
                            safeId(listener.id()));
                }
            }
            int defaultCount = 0;
            for (SeedListener listener : defaults ? DefaultListeners.ALL : List.<SeedListener>of()) {
                ListenerSpec spec = listener.spec();
                if (store.hasProtocolPort(tx, spec.protocol(), spec.port())) {
                    LOG.log(System.Logger.Level.INFO, "기본 리스너 {0}은(는) 씨앗에 같은 {1}/{2,number,#}이 있어 넣지 않는다",
                            listener.id(), spec.protocol(), spec.port());
                } else if (store.insertSeed(tx, listener.id(), spec, revision)) {
                    defaultCount++;
                } else {
                    LOG.log(System.Logger.Level.WARNING, "기본 리스너 {0}을(를) 넣지 못했다(리스너 수 상한)",
                            listener.id());
                }
            }
            int deviceCount = 0;
            for (SeedDevice device : devices) {
                if (insertDevice(tx, registry, device, revision)) {
                    deviceCount++;
                }
            }
            return listenerCount + defaultCount + deviceCount == 0 ? Optional.empty()
                    : Optional.of("씨앗 리스너 " + listenerCount + ", 기본 리스너 " + defaultCount + ", 장비 "
                            + deviceCount);
        };
    }

    private static boolean insertDevice(Connection tx, DeviceRegistry registry, SeedDevice device, long revision)
            throws SQLException {
        // 한 행의 실패가 앞 행까지 되돌리지 않게 저장점을 둔다(PostgreSQL은 문장 하나가 실패하면 트랜잭션 전체가 막힌다).
        java.sql.Savepoint savepoint = tx.setSavepoint();
        try {
            registry.insertSeed(tx, device, revision);
            tx.releaseSavepoint(savepoint);
            return true;
        } catch (RegistryRejection e) {
            tx.rollback(savepoint);
            // 항목은 위치(/match/hostnames/0 같은 고정 글자)와 이유뿐이다 — 파일의 값을 로그에 옮기지 않는다(로그 위조 방지).
            LOG.log(System.Logger.Level.WARNING, "씨앗 장비 {0}을(를) 넣지 못했다: {1} {2}. 이 장비의 로그는 미등록으로 "
                    + "저장된다 — 씨앗 파일을 고치거나 화면에서 등록한다", device.id(), e.getMessage(), items(e));
            return false;
        }
    }

    private static Optional<SeedListener> listener(JsonObject row) {
        Optional<String> protocol = text(row, "protocol").filter(p -> Set.of("udp", "tcp", "tls", "http").contains(p));
        Optional<Long> port = number(row, "port").filter(p -> p >= 1 && p <= 65_535);
        if (protocol.isEmpty() || port.isEmpty()) {
            return Optional.empty();
        }
        String bind = text(row, "bind").filter(b -> !b.isEmpty() && b.length() <= 64).orElse(ListenerSpec.DEFAULT_BIND);
        // 파일의 recv_buffer_bytes 0은 "settings 값"(config.go)이라 비워 둔다.
        Optional<Integer> buffer = number(row, "recv_buffer_bytes").filter(b -> b > 0 && b <= 268_435_456L)
                .map(Long::intValue);
        boolean enabled = row.find("enabled").filter(JsonBool.class::isInstance)
                .map(value -> "true".equals(value.toJson())).orElse(true);
        ListenerSpec spec = new ListenerSpec(text(row, "name").filter(n -> !n.isEmpty() && n.length() <= 64),
                protocol.get(), bind, port.get().intValue(), text(row, "tls_profile").filter(t -> !t.isEmpty()),
                buffer, enabled, Optional.empty());
        return Optional.of(new SeedListener(text(row, "id").orElse(""), spec));
    }

    /**
     * 장비 한 행. 칸 이름은 계약(device-registry.yaml {@code DeviceSpec}, ingest config.go {@code Device})과 같다.
     * S4까지의 옛 칸 {@code device_id}·{@code addr}도 같은 뜻으로 받는다 — ingest도 둘 다 읽는다(config.go). 둘 다 있으면 IP는
     * 합친다.
     *
     * <p>여기서는 "어느 칸이 없나"만 가려 경고를 분명히 한다(H26 할 일 3·4). 값의 모양(IP·CIDR·호스트 이름 글자, 로그 유형
     * 형식)과 참조는 {@link DeviceRegistry#insertSeed}가 API 등록과 같은 규칙으로 본다.
     *
     * @return 장비, 또는 건너뛸 이유(경고에 그대로 쓴다 — 무엇이 빠졌는지 알려야 운영자가 고친다, B8)
     */
    static Result device(JsonObject row, Optional<String> sharedType, ContentPack content) {
        Optional<Long> id = number(row, "id").or(() -> number(row, "device_id"));
        if (id.isEmpty() || id.get() < 1) {
            return Result.skip("장비 번호 id(정수 ≥ 1)가 없다");
        }
        Optional<String> typeName = text(row, "device_type").filter(name -> !name.isEmpty()).or(() -> sharedType);
        Optional<Long> typeCode = typeName.flatMap(name -> content.deviceTypes().values().stream()
                .filter(type -> !type.retired() && type.name().equals(name)).map(DeviceType::code).findFirst());
        if (typeCode.isEmpty()) {
            return Result.skip(typeName.isEmpty() ? "장비 유형 device_type이 없다"
                    : "모르는 장비 유형이다(장비 유형 사전의 name이어야 한다)");
        }
        Optional<String> modeName = text(row, "ident_mode").filter(mode -> !mode.isEmpty());
        Optional<IdentMode> mode = modeName.isEmpty() ? Optional.of(IdentMode.IP) : modeName.flatMap(IdentMode::of);
        if (mode.isEmpty()) {
            return Result.skip("모르는 식별 방법 ident_mode다(ip·hostname_first·header_id_first)");
        }
        Keys sourceIps = strings(row, "source_ips", MAX_KEY_CHARS);
        text(row, "addr").filter(a -> !a.isEmpty()).ifPresent(sourceIps::add);
        Keys hostnames = strings(row, "hostnames", MAX_KEY_CHARS);
        Keys headerIds = strings(row, "header_ids", MAX_KEY_CHARS);
        Keys allowed = strings(row, "allowed_sources", MAX_KEY_CHARS);
        for (Keys keys : List.of(sourceIps, hostnames, headerIds, allowed)) {
            if (keys.problem().isPresent()) {
                return Result.skip(keys.problem().get());
            }
        }
        if (sourceIps.size() + hostnames.size() + headerIds.size() + allowed.size() > MatchKeys.MAX_KEYS) {
            return Result.skip("식별 키와 허용 출발지가 합쳐 " + MatchKeys.MAX_KEYS + "개를 넘는다(IC-N3)");
        }
        if (sourceIps.isEmpty() && hostnames.isEmpty() && headerIds.isEmpty()) {
            // IC-R4: 식별 키가 하나도 없으면 어느 로그도 이 장비로 맞지 않는다.
            return Result.skip(strings(row, "token_sha256", MAX_KEY_CHARS).isEmpty()
                    ? "식별 키가 없다(source_ips·hostnames·header_ids가 모두 비었다)"
                    : "식별 키가 없다(source_ips·hostnames·header_ids가 모두 비었다). HTTP 토큰 token_sha256은 씨앗으로 "
                            + "넣지 않는다 — 화면에서 등록하고 토큰을 발급한다");
        }
        if (mode.get() == IdentMode.HOSTNAME_FIRST && hostnames.isEmpty()) {
            return Result.skip("식별 방법 hostname_first인데 호스트 이름 hostnames가 없다");
        }
        if (mode.get() == IdentMode.HEADER_ID_FIRST && headerIds.isEmpty()) {
            return Result.skip("식별 방법 header_id_first인데 헤더 장비 ID header_ids가 없다");
        }
        if (mode.get() != IdentMode.IP && allowed.isEmpty()) {
            // IC-N5: 호스트 이름·헤더 ID는 보내는 쪽이 꾸밀 수 있다. 허용 출발지 없이 받으면 아무나 이 장비로 들어온다.
            return Result.skip("식별 방법 " + mode.get().wire() + "인데 허용 출발지 allowed_sources가 없다(IC-N5 — "
                    + "호스트 이름·헤더 ID는 위조할 수 있어 허용 출발지 안에서 온 것만 맞춘다)");
        }
        long tenant = number(row, "tenant_id").orElse(0L);
        if (tenant < 0 || tenant > MAX_UINT32) {
            return Result.skip("테넌트 tenant_id가 0~4294967295 밖이다");
        }
        long site = number(row, "site_id").orElse(0L);
        // 이름이 없으면 장비 번호로 겹치지 않는 이름을 짓는다 — 화면에서 고친다.
        String name = text(row, "name").filter(n -> !n.isBlank()).orElse("seed-device-" + id.get());
        // 시간대·로그 유형은 대장이 넣을 때 검사한다(형식·있는 이름인지 — 틀리면 그 장비만 경고와 함께 빠진다).
        Optional<String> timezone = text(row, "timezone").filter(tz -> !tz.isBlank());
        Optional<String> logType = text(row, "log_type_id").filter(lt -> !lt.isBlank());
        boolean enabled = row.find("enabled").filter(JsonBool.class::isInstance)
                .map(value -> "true".equals(value.toJson())).orElse(true);
        DeviceSpec spec = new DeviceSpec(name, typeCode.get(), site, mode.get(),
                new MatchKeys(sourceIps.values(), hostnames.values(), headerIds.values(), allowed.values()), logType,
                timezone, enabled);
        return new Result(Optional.of(new SeedDevice(id.get(), tenant, spec)), "");
    }

    /** 장비 한 행을 읽은 결과: 장비 또는 건너뛴 이유. */
    record Result(Optional<SeedDevice> device, String reason) {
        static Result skip(String reason) {
            return new Result(Optional.empty(), reason);
        }
    }

    /**
     * 문자열 배열 칸. 빈 글자와 같은 글자는 하나로 줄인다. 문자열이 아닌 항목이나 너무 긴 항목은 그 칸의 문제로 돌려준다 —
     * 조용히 빼면 식별 키가 빠진 채 장비가 들어가 로그가 미등록으로 간다.
     */
    private static Keys strings(JsonObject row, String name, int maxChars) {
        Keys keys = new Keys();
        Optional<Json> member = row.find(name);
        if (member.isEmpty() || member.get() instanceof JsonNull) {
            return keys;
        }
        if (!(member.get() instanceof JsonArray array)) {
            keys.fail(name + "가 문자열 배열이 아니다");
            return keys;
        }
        List<Json> items = array.items();
        for (int i = 0; i < items.size(); i++) {
            if (!(items.get(i) instanceof JsonString text)) {
                keys.fail(name + "[" + i + "]가 문자열이 아니다");
                return keys;
            }
            if (text.value().length() > maxChars) {
                keys.fail(name + "[" + i + "]가 " + maxChars + "자를 넘는다");
                return keys;
            }
            keys.add(text.value());
            if (keys.size() > MatchKeys.MAX_KEYS) {
                keys.fail(name + "가 " + MatchKeys.MAX_KEYS + "개를 넘는다(IC-N3)");
                return keys;
            }
        }
        return keys;
    }

    /** 문자열 배열 칸 하나를 읽은 값과, 읽다 만난 문제(있으면 그 장비를 건너뛴다). */
    private static final class Keys {
        private final List<String> values = new ArrayList<>();
        private Optional<String> problem = Optional.empty();

        void add(String value) {
            if (!value.isEmpty() && !values.contains(value)) {
                values.add(value);
            }
        }

        void fail(String reason) {
            problem = Optional.of(reason);
        }

        Optional<String> problem() {
            return problem;
        }

        List<String> values() {
            return values;
        }

        int size() {
            return values.size();
        }

        boolean isEmpty() {
            return values.isEmpty();
        }
    }

    /** 거절 항목을 한 줄로: 위치와 이유. 위치는 대장이 만든 고정 글자다. */
    private static String items(RegistryRejection e) {
        if (e.items().isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("(");
        for (RegistryRejection.Item item : e.items()) {
            if (out.length() > 1) {
                out.append("; ");
            }
            out.append(item.pointer().or(item::field).orElse("?")).append(": ").append(item.reason());
        }
        return out.append(')').toString();
    }

    private static List<JsonObject> objects(JsonObject root, String name) {
        List<JsonObject> out = new ArrayList<>();
        root.find(name).filter(JsonArray.class::isInstance).map(JsonArray.class::cast).ifPresent(array -> {
            for (Json item : array.items()) {
                if (item instanceof JsonObject object) {
                    out.add(object);
                }
            }
        });
        return out;
    }

    private static Optional<String> text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value());
    }

    private static Optional<Long> number(JsonObject object, String name) {
        return object.find(name).filter(JsonNumber.class::isInstance).map(JsonNumber.class::cast)
                .filter(JsonNumber::integral).map(JsonNumber::longValue);
    }

    /** 로그에 쓰는 id: 규칙 밖이면 내용 대신 표시만(로그 위조 방지, docs/coding-rules.md §3.2). */
    private static String safeId(String id) {
        return Listeners.ID.matcher(id).matches() ? id : "<규칙 밖 id>";
    }
}
