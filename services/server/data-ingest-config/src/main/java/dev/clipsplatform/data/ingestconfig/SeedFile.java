package dev.clipsplatform.data.ingestconfig;

// 첫 기동 씨앗 (docs/spec/ingest-config.md IC-D10, §4.7 5단계): ingest 설정 파일의 listeners·devices를 DB가 비었을 때 한 번 넣는다.
//
// 형식은 ingest 설정 파일 그대로다(services/ingest/go/ingest.example.json, config.go File) — 장비 칸은 id·source_ips(B8 전에는
// 옛 칸 device_id·addr만 읽어 예 파일의 장비가 모두 빠졌다. 지금은 둘 다 받는다). 옛 칸(리스너의 device_type·
// format_version)은 리스너에는 쓰지 않고(IC-R1), 장비 유형을 적지 않은 장비의 유형을 짐작하는 데만 쓴다.
// 파일은 운영자가 둔 것이지만 형식이 틀릴 수 있다 — 틀린 행은 건너뛰고 경고하며 server 기동은 멈추지 않는다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonBool;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.device.registry.DeviceRegistry;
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
     * DB가 처음일 때 씨앗을 넣는 일({@link ConfigRevisions#initialize}의 한 단계).
     *
     * @return 넣은 것의 요약. 넣은 것이 없으면 빈 값
     */
    ConfigRevisions.SeedStep step(Listeners store, DeviceRegistry registry) {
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
            int deviceCount = 0;
            for (SeedDevice device : devices) {
                if (insertDevice(tx, registry, device, revision)) {
                    deviceCount++;
                }
            }
            return listenerCount + deviceCount == 0 ? Optional.empty()
                    : Optional.of("씨앗 리스너 " + listenerCount + ", 장비 " + deviceCount);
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
            LOG.log(System.Logger.Level.WARNING, "씨앗 장비 {0}을(를) 넣지 못했다: {1}", device.id(), e.getMessage());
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
     * 장비 한 행. 칸 이름은 계약(device-registry.yaml {@code DeviceSpec}, ingest config.go {@code Device})의 {@code id}·{@code source_ips}다.
     * S4까지의 옛 칸 {@code device_id}·{@code addr}도 같은 뜻으로 받는다 — ingest도 둘 다 읽는다(config.go). 둘 다 있으면 IP는 합친다.
     *
     * @return 장비, 또는 건너뛸 이유(경고에 그대로 쓴다 — 무엇이 빠졌는지 알려야 운영자가 고친다, B8)
     */
    static Result device(JsonObject row, Optional<String> sharedType, ContentPack content) {
        Optional<Long> id = number(row, "id").or(() -> number(row, "device_id"));
        List<String> addresses = new ArrayList<>();
        row.find("source_ips").filter(JsonArray.class::isInstance).map(JsonArray.class::cast).ifPresent(array -> {
            for (Json item : array.items()) {
                if (item instanceof JsonString ip && !ip.value().isEmpty() && !addresses.contains(ip.value())) {
                    addresses.add(ip.value());
                }
            }
        });
        text(row, "addr").filter(a -> !a.isEmpty() && !addresses.contains(a)).ifPresent(addresses::add);
        Optional<String> typeName = text(row, "device_type").filter(name -> !name.isEmpty()).or(() -> sharedType);
        Optional<Long> typeCode = typeName.flatMap(name -> content.deviceTypes().values().stream()
                .filter(type -> !type.retired() && type.name().equals(name)).map(DeviceType::code).findFirst());
        if (id.isEmpty() || id.get() < 1) {
            return Result.skip("장비 번호 id(정수 ≥ 1)가 없다");
        }
        if (addresses.isEmpty()) {
            return Result.skip("출발지 IP source_ips가 없다");
        }
        if (typeCode.isEmpty()) {
            return Result.skip(typeName.isEmpty() ? "장비 유형 device_type이 없다"
                    : "모르는 장비 유형이다(장비 유형 사전의 name이어야 한다)");
        }
        long tenant = number(row, "tenant_id").orElse(0L);
        long site = number(row, "site_id").orElse(0L);
        // 이름이 없으면 장비 번호로 겹치지 않는 이름을 짓는다 — 화면에서 고친다.
        String name = text(row, "name").filter(n -> !n.isBlank()).orElse("seed-device-" + id.get());
        // 시간대 이름은 대장이 넣을 때 검사한다(checkReferences — 모르는 이름이면 그 장비만 경고와 함께 빠진다).
        Optional<String> timezone = text(row, "timezone").filter(tz -> !tz.isBlank() && tz.length() <= 64);
        return new Result(Optional.of(new SeedDevice(id.get(), tenant, site, name, typeCode.get(), addresses, timezone)),
                "");
    }

    /** 장비 한 행을 읽은 결과: 장비 또는 건너뛴 이유. */
    record Result(Optional<SeedDevice> device, String reason) {
        static Result skip(String reason) {
            return new Result(Optional.empty(), reason);
        }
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
