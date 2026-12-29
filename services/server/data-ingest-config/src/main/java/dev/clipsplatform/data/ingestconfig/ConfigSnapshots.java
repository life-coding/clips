package dev.clipsplatform.data.ingestconfig;

// 수신 설정 스냅샷 만들기 (spec/openapi/ingest-config.yaml ConfigSnapshot, docs/spec/ingest-config.md §4.5 "스냅샷 내용").
//
// 스냅샷은 늘 전체다(차이를 주지 않는다). 리스너·장비·장비 유형·로그 유형을 한 REPEATABLE READ 트랜잭션에서 읽어
// 같은 리비전의 값이 되게 하고, RFC 8785로 정규화한 바이트의 SHA-256을 digest로 붙인다.
// 리비전마다 만든 본문을 캐시한다 — long-poll 여럿이 같은 바이트를 받는다(spec getConfigSnapshot).

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.device.registry.Device;
import dev.clipsplatform.device.registry.DeviceRegistry;
import dev.clipsplatform.device.registry.MatchKeys;
import dev.clipsplatform.device.registry.RegisteredDevice;
import dev.clipsplatform.device.registry.TokenDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;

/** 스냅샷 만들기와 캐시. 스레드 안전하다. */
public final class ConfigSnapshots {

    /** 캐시 키에서 "instance를 보내지 않았다"를 나타내는 값. instance 규칙(공백 없는 글자)에 맞을 수 없는 글자다. */
    private static final String ALL_INSTANCES = " ";

    /** 한 리비전에서 기억하는 instance별 본문 수. ingest 수 상한(ConfigRevisionStatus.ingests 64)에 여유를 둔다. */
    private static final int MAX_CACHED_INSTANCES = 128;

    private static final System.Logger LOG = System.getLogger(ConfigSnapshots.class.getName());

    private final DataSource dataSource;
    private final ConfigRevisions revisions;
    private final Listeners listeners;
    private final DeviceRegistry registry;
    private final Clock clock;
    private final AtomicReference<Cache> cache = new AtomicReference<>(new Cache(-1, new ConcurrentHashMap<>()));

    @SuppressFBWarnings(value = "EI_EXPOSE_REP2", justification = "데이터 소스·서비스는 server 전체가 함께 쓰는 공유 객체다(스레드 안전). 복사할 수 있는 값이 아니다")
    public ConfigSnapshots(DataSource dataSource, ConfigRevisions revisions, Listeners listeners,
            DeviceRegistry registry, Clock clock) {
        this.dataSource = dataSource;
        this.revisions = revisions;
        this.listeners = listeners;
        this.registry = registry;
        this.clock = clock;
    }

    /**
     * 만든 스냅샷.
     *
     * @param revision 리비전
     * @param body 응답 본문(RFC 8785 정규화 글자, digest 포함)
     * @param digest 무결성 값
     */
    public record Snapshot(long revision, String body, String digest) {
    }

    /**
     * 지금 DB의 리비전(아직 머리 행이 없으면 0).
     *
     * @throws ConfigStorageException DB 실패
     */
    public long storedRevision() {
        return Tx.read(dataSource, "리비전 조회", revisions::current);
    }

    /**
     * 최신 스냅샷. {@code known}과 같은 리비전의 본문이 캐시에 있으면 DB를 읽지 않는다.
     *
     * @param known 호출자가 아는 server 리비전({@link RevisionSignal#current()}). 모르면 {@link RevisionSignal#UNKNOWN}
     * @param instance 이 ingest가 열 리스너만 담는다. 비면 모든 리스너
     * @throws ConfigStorageException DB 실패
     */
    public Snapshot latest(long known, Optional<String> instance) {
        String key = instance.orElse(ALL_INSTANCES);
        Cache current = cache.get();
        if (known >= 0 && current.revision() == known) {
            Snapshot cached = current.byInstance().get(key);
            if (cached != null) {
                return cached;
            }
        }
        Snapshot built = Tx.read(dataSource, "설정 스냅샷", tx -> build(tx, instance));
        remember(built, key);
        return built;
    }

    private void remember(Snapshot snapshot, String key) {
        Cache current = cache.get();
        if (snapshot.revision() > current.revision()) {
            Map<String, Snapshot> fresh = new ConcurrentHashMap<>();
            fresh.put(key, snapshot);
            // 다른 스레드가 더 새 리비전을 넣었으면 그것을 둔다(덮지 않는다).
            cache.compareAndSet(current, new Cache(snapshot.revision(), fresh));
        } else if (snapshot.revision() == current.revision()
                && current.byInstance().size() < MAX_CACHED_INSTANCES) {
            current.byInstance().putIfAbsent(key, snapshot);
        }
    }

    private record Cache(long revision, Map<String, Snapshot> byInstance) {
    }

    private Snapshot build(Connection tx, Optional<String> instance) throws SQLException {
        long revision = revisions.current(tx);
        Instant createdAt = revisions.createdAt(tx, revision)
                .orElseGet(() -> clock.instant().truncatedTo(ChronoUnit.SECONDS));
        List<Json> listenerItems = new ArrayList<>();
        for (StoredListener listener : listeners.all(tx)) {
            if (instance.isEmpty() || listener.openedBy(instance)) {
                listenerItems.add(listener(listener));
            }
        }
        List<Json> logTypeItems = new ArrayList<>();
        java.util.Set<String> emitted = new java.util.HashSet<>();
        for (LogTypeStore.ActiveBundle bundle : LogTypeStore.activeBundles(tx)) {
            bundle(bundle).ifPresent(item -> {
                logTypeItems.add(item);
                emitted.add(bundle.logTypeId());
            });
        }
        java.util.Set<String> userIds = LogTypeStore.ids(tx);
        List<Json> deviceItems = new ArrayList<>();
        for (RegisteredDevice device : registry.snapshot(tx)) {
            deviceItems.add(device(device, userIds, emitted));
        }
        List<Json> typeItems = new ArrayList<>();
        Map<Long, List<String>> attached = LogTypeLists.attached(tx);
        for (DeviceType type : DeviceTypes.custom(tx)) {
            // 이관 중 옛 칸(§4.16의 거꾸로): 빌려 쓰는 기본 제공 묶음, 없으면 붙인 첫 유형 = 이관 전 default_log_type_id.
            // D9 전의 ingest가 읽는 값이 바뀌지 않는다.
            typeItems.add(deviceType(type, type.defaultLogTypeId()
                    .or(() -> attached.getOrDefault(type.code(), List.of()).stream().findFirst())));
        }
        JsonObject withoutDigest = JsonObject.builder()
                .put("revision", revision)
                .put("content_schema_version", revisions.floor())
                .put("created_at", createdAt.toString())
                .put("listeners", new JsonArray(listenerItems))
                .put("devices", new JsonArray(deviceItems))
                .put("device_types", new JsonArray(typeItems))
                .put("log_types", new JsonArray(logTypeItems))
                .build();
        String digest = CanonicalJson.sha256(CanonicalJson.write(withoutDigest));
        Map<String, Json> members = new LinkedHashMap<>(withoutDigest.members());
        members.put("digest", Json.of(digest));
        JsonObject full = new JsonObject(members);
        return new Snapshot(revision, CanonicalJson.write(full), digest);
    }

    /** SnapshotListener: ListenerSpec 칸 + id. {@code enabled: false}도 담는다(ingest가 열지 않는다). */
    private static Json listener(StoredListener listener) {
        return JsonObject.builder()
                .put("id", listener.id())
                .put("name", listener.name())
                .put("protocol", listener.protocol())
                .put("bind", listener.bind())
                .put("port", listener.port())
                .put("tls_profile", text(listener.tlsProfile()))
                .put("recv_buffer_bytes", listener.recvBufferBytes().map(v -> Json.of((long) v)).orElse(Json.ofNull()))
                .put("enabled", listener.enabled())
                .put("target_instance", text(listener.targetInstance()))
                .build();
    }

    /**
     * SnapshotDevice: 식별·파서 선택·시간대에 쓰는 칸과 토큰 해시. {@code log_type_ids}(S33)는 server가 푼 유효 목록이다(IC-D31) —
     * ingest(D9)가 이 칸을 읽으면 옛 칸({@code log_type_id}·장비 유형 기본)을 보지 않는다. 이 스냅샷에 묶음이 실리지 않은 사용자 유형(깨진
     * 묶음이라 뺀 것)은 목록에서도 뺀다 — 모르는 ID가 하나라도 있으면 ingest가 스냅샷 전체를 거절한다(IC-N9).
     *
     * @param userIds 사용자 유형 ID 전부(나머지는 기본 제공 묶음 — ingest가 콘텐츠로 안다)
     * @param emitted 이 스냅샷 {@code log_types[]}에 실은 사용자 유형
     */
    private static Json device(RegisteredDevice registered, java.util.Set<String> userIds,
            java.util.Set<String> emitted) {
        Device device = registered.device();
        List<Json> tokens = new ArrayList<>();
        for (TokenDigest token : registered.tokenHashes()) {
            tokens.add(JsonObject.builder().put("id", token.id()).put("sha256", token.sha256()).build());
        }
        return JsonObject.builder()
                .put("id", device.id())
                .put("tenant_id", device.tenantId())
                .put("site_id", device.siteId())
                .put("name", device.name())
                .put("device_type_code", device.deviceTypeCode())
                .put("ident_mode", device.identMode().wire())
                .put("match", match(device.match()))
                .put("log_type_id", text(device.logTypeId()))
                .put("log_type_ids", strings(device.effectiveLogTypeIds().stream()
                        .filter(id -> !userIds.contains(id) || emitted.contains(id)).toList()))
                .put("timezone", text(device.timezone()))
                .put("enabled", device.enabled())
                .put("token_hashes", new JsonArray(tokens))
                .build();
    }

    /** MatchKeys. 장비 사이에서 모양을 같게 하려고 빈 배열도 담는다. */
    public static JsonObject match(MatchKeys keys) {
        return JsonObject.builder()
                .put("source_ips", strings(keys.sourceIps()))
                .put("hostnames", strings(keys.hostnames()))
                .put("header_ids", strings(keys.headerIds()))
                .put("allowed_sources", strings(keys.allowedSources()))
                .build();
    }

    private static Json deviceType(DeviceType type, Optional<String> legacyDefault) {
        return JsonObject.builder()
                .put("code", type.code())
                .put("name", type.name())
                .put("retired", type.retired())
                .put("default_log_type_id", text(legacyDefault))
                .put("ocsf_device_type_id", type.ocsfDeviceTypeId().map(Json::of).orElse(Json.ofNull()))
                .build();
    }

    /**
     * LogTypeBundle. 묶음 문서는 schema/ 형식 그대로 싣는다(spec: 여기서 다시 적지 않는다). 필수 문서가 빠진 묶음은
     * ingest 컴파일이 어차피 거절하므로 싣지 않고 경고를 남긴다 — 그 하나 때문에 다른 설정 반영을 막지 않는다.
     */
    private static Optional<Json> bundle(LogTypeStore.ActiveBundle active) {
        if (!(active.bundle() instanceof JsonObject documents)) {
            LOG.log(System.Logger.Level.WARNING, "로그 유형 {0}의 묶음이 객체가 아니라 스냅샷에서 뺀다", active.logTypeId());
            return Optional.empty();
        }
        Optional<Json> parser = documents.find("parser").filter(JsonObject.class::isInstance);
        Optional<Json> logSchema = documents.find("log_schema").filter(JsonObject.class::isInstance);
        Optional<Json> mappings = documents.find("mappings").filter(JsonArray.class::isInstance);
        Optional<Json> fieldIds = documents.find("field_ids").filter(JsonObject.class::isInstance);
        Optional<Json> moduleIds = documents.find("module_ids").filter(JsonObject.class::isInstance);
        if (parser.isEmpty() || logSchema.isEmpty() || mappings.isEmpty() || fieldIds.isEmpty()
                || moduleIds.isEmpty()) {
            LOG.log(System.Logger.Level.WARNING, "로그 유형 {0}의 묶음에 필수 문서가 없어 스냅샷에서 뺀다",
                    active.logTypeId());
            return Optional.empty();
        }
        return Optional.of(JsonObject.builder()
                .put("log_type_id", active.logTypeId())
                .put("version", active.version())
                .put("name", active.logTypeId() + "@v" + active.version())
                .put("parser", parser.get())
                .put("log_schema", logSchema.get())
                .put("mappings", mappings.get())
                .put("dictionaries", documents.find("dictionaries").filter(JsonArray.class::isInstance)
                        .orElse(new JsonArray(List.of())))
                .put("field_ids", fieldIds.get())
                .put("module_ids", moduleIds.get())
                .build());
    }

    private static Json strings(List<String> values) {
        List<Json> items = new ArrayList<>(values.size());
        values.forEach(value -> items.add(Json.of(value)));
        return new JsonArray(items);
    }

    private static Json text(Optional<String> value) {
        return value.map(Json::of).orElse(Json.ofNull());
    }
}
