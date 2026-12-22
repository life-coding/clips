package dev.clipsplatform.data.ingestconfig;

// 수신 설정의 통합 테스트(공유 PostgreSQL, DB clips_h9). H9 완료 기준:
//   등록 → 리비전 증가 → long-poll이 깨어남 → 스냅샷 내용 대조, 재기동 뒤 리스너·장비 유지
//   리비전: 시작값·증가만·팩 바닥 건너뜀
//   키 중복·상한 거절, 토큰 원문이 조회·스냅샷에 없음

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.device.registry.Device;
import dev.clipsplatform.device.registry.DeviceRegistry;
import dev.clipsplatform.device.registry.DeviceSpec;
import dev.clipsplatform.device.registry.IdentMode;
import dev.clipsplatform.device.registry.IssuedDeviceToken;
import dev.clipsplatform.device.registry.MatchKeys;
import dev.clipsplatform.device.registry.RegistryRejection;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

@Tag("postgres")
class IngestConfigIT {

    private static final long TENANT = 0;
    private static final long NGFW = 1;
    private static final String ACTOR = "test";

    private DataSource dataSource;

    @BeforeEach
    void reset() throws Exception {
        dataSource = PostgresFixture.fresh();
    }

    private static ContentPack content(int floor) {
        ContentPack real = ContentPack.load();
        return new ContentPack(floor, real.deviceTypes(), real.logTypeIds());
    }

    private IngestConfig start(int floor, IngestConfig.Settings settings) {
        return IngestConfig.start(dataSource, settings, content(floor), Clock.systemUTC());
    }

    private IngestConfig start() {
        return start(3, IngestConfig.Settings.defaults());
    }

    private static DeviceSpec device(String name, List<String> ips) {
        return new DeviceSpec(name, NGFW, 0, IdentMode.IP, new MatchKeys(ips, List.of(), List.of(), List.of()),
                Optional.empty(), Optional.of("Asia/Seoul"), true);
    }

    private static ListenerSpec udp(int port) {
        return new ListenerSpec(Optional.empty(), "udp", ListenerSpec.DEFAULT_BIND, port, Optional.empty(),
                Optional.empty(), true, Optional.empty());
    }

    private static CompletableFuture<InternalConfigApi.Response> poll(IngestConfig config, long since, int wait) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("since", Long.toString(since));
        query.put("wait", Integer.toString(wait));
        query.put("process", "ingest");
        return CompletableFuture.supplyAsync(() -> config.internalApi().handle("GET", InternalConfigApi.SNAPSHOT_PATH,
                query, Optional.empty(), ""), command -> Thread.ofVirtual().start(command));
    }

    @Test
    void registerRaisesRevisionWakesLongPollAndSnapshotCarriesTheDevice() throws Exception {
        try (IngestConfig config = start()) {
            long before = config.serverRevision();
            assertEquals(4, before, "빈 DB의 첫 리비전은 바닥(3) + 1");
            CompletableFuture<InternalConfigApi.Response> waiting = poll(config, before, 20);
            assertTrue(config.signal().hasWaiters(5_000), "long-poll이 대기에 들어가야 한다");
            assertFalse(waiting.isDone());

            Device created = config.registry().create(TENANT, device("본사 FW-1", List.of("10.0.0.1", "::FFFF:10.0.0.2")),
                    ACTOR);
            assertEquals(before + 1, created.revision());

            InternalConfigApi.Response response = waiting.get(5, TimeUnit.SECONDS);
            assertEquals(200, response.status());
            assertEquals("\"" + (before + 1) + "\"", response.headers().get("ETag"));
            JsonObject snapshot = (JsonObject) Json.parse(response.body());
            assertEquals(before + 1, number(snapshot, "revision"));
            assertEquals(3, number(snapshot, "content_schema_version"));
            JsonObject device = (JsonObject) ((JsonArray) snapshot.find("devices").orElseThrow()).get(0);
            assertEquals(created.id(), number(device, "id"));
            assertEquals("본사 FW-1", text(device, "name"));
            assertEquals("ip", text(device, "ident_mode"));
            assertEquals("Asia/Seoul", text(device, "timezone"));
            JsonArray ips = (JsonArray) ((JsonObject) device.find("match").orElseThrow()).find("source_ips")
                    .orElseThrow();
            assertEquals(List.of("10.0.0.1", "10.0.0.2"), ips.items().stream().map(v -> ((JsonString) v).value())
                    .toList(), "IPv4-mapped IPv6는 IPv4로 정규화한다");
            assertDigest(snapshot);
        }
    }

    @Test
    void notifyFromAnotherServerWakesLongPoll() throws Exception {
        try (IngestConfig first = start(); IngestConfig second = start()) {
            long before = first.serverRevision();
            CompletableFuture<InternalConfigApi.Response> waiting = poll(first, before, 20);
            assertTrue(first.signal().hasWaiters(5_000));
            // 두 번째 server의 커밋은 첫 번째의 신호를 직접 올리지 않는다 — LISTEN 알림으로만 깨어난다.
            second.listeners().create(udp(5514), ACTOR);
            InternalConfigApi.Response response = waiting.get(5, TimeUnit.SECONDS);
            assertEquals(200, response.status());
            assertEquals(before + 1, number((JsonObject) Json.parse(response.body()), "revision"));
        }
    }

    @Test
    void noChangeAnswers304AndRollbackAnswersResetHeader() throws Exception {
        try (IngestConfig config = start()) {
            long current = config.serverRevision();
            assertEquals(304, poll(config, current, 0).get(5, TimeUnit.SECONDS).status());
            assertEquals(304, poll(config, current, 1).get(5, TimeUnit.SECONDS).status(), "1초 안에 바뀐 것이 없다");
            InternalConfigApi.Response ahead = poll(config, current + 50, 0).get(5, TimeUnit.SECONDS);
            assertEquals(200, ahead.status());
            assertEquals("true", ahead.headers().get("X-Config-Revision-Reset"));
        }
    }

    @Test
    void restartKeepsListenersAndDevices() throws Exception {
        long deviceId;
        try (IngestConfig config = start()) {
            config.listeners().create(udp(5514), ACTOR);
            deviceId = config.registry().create(TENANT, device("FW", List.of("192.0.2.10")), ACTOR).id();
        }
        try (IngestConfig restarted = start()) {
            assertEquals(List.of("udp-5514"), restarted.listeners().list().listeners().stream()
                    .map(StoredListener::id).toList());
            Device device = restarted.registry().get(TENANT, deviceId);
            assertEquals(List.of("192.0.2.10"), device.match().sourceIps());
            assertEquals(6, restarted.serverRevision(), "재기동은 리비전을 올리지 않는다(4 → 리스너 5 → 장비 6)");
        }
    }

    @Test
    void revisionStartsAboveFloorOnlyIncreasesAndJumpsPastRaisedFloor() throws Exception {
        try (IngestConfig config = start()) {
            assertEquals(4, config.serverRevision());
            config.listeners().create(udp(5514), ACTOR);
            config.listeners().delete("udp-5514", ACTOR);
            config.listeners().delete("udp-5514", ACTOR);
            assertEquals(6, config.serverRevision(), "멱등 삭제(없는 것)는 리비전을 올리지 않는다");
        }
        // 콘텐츠 팩이 올라 바닥(10)이 지금 리비전(6) 이상이 됐다 → 기동 때 바닥 + 1로 건너뛴다.
        try (IngestConfig upgraded = start(10, IngestConfig.Settings.defaults())) {
            assertEquals(11, upgraded.serverRevision());
            upgraded.listeners().create(udp(5515), ACTOR);
            assertEquals(12, upgraded.serverRevision());
        }
        // 팩이 내려가도(되돌린 빌드) 리비전은 줄지 않는다.
        try (IngestConfig downgraded = start(3, IngestConfig.Settings.defaults())) {
            assertEquals(12, downgraded.serverRevision());
            downgraded.listeners().delete("udp-5515", ACTOR);
            assertEquals(13, downgraded.serverRevision());
        }
        List<Long> stored = storedRevisions();
        for (int i = 1; i < stored.size(); i++) {
            assertTrue(stored.get(i) > stored.get(i - 1), "리비전 기록은 증가만 한다: " + stored);
        }
    }

    @Test
    void rejectsKeyAndNameConflictsAndLimits() throws Exception {
        try (IngestConfig config = start(3, new IngestConfig.Settings(2, Listeners.DEFAULT_MAX_LISTENERS,
                Optional.empty()))) {
            DeviceRegistry registry = config.registry();
            Device first = registry.create(TENANT, new DeviceSpec("FW-1", NGFW, 0, IdentMode.HOSTNAME_FIRST,
                    new MatchKeys(List.of("10.0.0.1"), List.of("FW-Host"), List.of(), List.of("10.0.0.0/24")),
                    Optional.empty(), Optional.empty(), true), ACTOR);

            RegistryRejection ipTaken = assertThrows(RegistryRejection.class,
                    () -> registry.create(TENANT, device("FW-2", List.of("10.0.0.9", "10.0.0.1")), ACTOR));
            assertEquals(RegistryRejection.Kind.KEY_CONFLICT, ipTaken.kind());
            assertEquals(Optional.of("/match/source_ips/1"), ipTaken.items().get(0).pointer());
            assertEquals(Long.toString(first.id()), ipTaken.items().get(0).reason(), "가진 장비의 번호를 알린다");

            RegistryRejection hostTaken = assertThrows(RegistryRejection.class, () -> registry.create(TENANT,
                    new DeviceSpec("FW-2", NGFW, 0, IdentMode.HOSTNAME_FIRST, new MatchKeys(List.of(),
                            List.of("fw-host"), List.of(), List.of("10.0.0.0/24")), Optional.empty(),
                            Optional.empty(), true), ACTOR));
            assertEquals(RegistryRejection.Kind.KEY_CONFLICT, hostTaken.kind(), "호스트 이름은 대소문자를 무시한다");

            RegistryRejection nameTaken = assertThrows(RegistryRejection.class,
                    () -> registry.create(TENANT, device("FW-1", List.of("10.0.0.7")), ACTOR));
            assertEquals(RegistryRejection.Kind.NAME_CONFLICT, nameTaken.kind());

            registry.create(TENANT, device("FW-2", List.of("10.0.0.2")), ACTOR);
            RegistryRejection full = assertThrows(RegistryRejection.class,
                    () -> registry.create(TENANT, device("FW-3", List.of("10.0.0.3")), ACTOR));
            assertEquals(RegistryRejection.Kind.LIMIT_EXCEEDED, full.kind(), "장비 수 상한(설정 2)");

            // 삭제는 키·이름을 풀고 상한에서 빠진다. 다시 지워도 같다(멱등).
            assertTrue(registry.delete(TENANT, first.id(), ACTOR).isPresent());
            assertTrue(registry.delete(TENANT, first.id(), ACTOR).isEmpty());
            Device reused = registry.create(TENANT, device("FW-1", List.of("10.0.0.1")), ACTOR);
            assertTrue(reused.id() > first.id(), "번호를 다시 쓰지 않는다");
            Device deleted = registry.get(TENANT, first.id());
            assertTrue(deleted.deletedAt().isPresent(), "삭제된 장비도 조회된다(IC-R19)");
            assertEquals(RegistryRejection.Kind.DELETED, assertThrows(RegistryRejection.class,
                    () -> registry.update(TENANT, first.id(), device("X", List.of()), ACTOR)).kind());
        }
    }

    @Test
    void tokenRawValueIsOnlyInTheIssueResponse() throws Exception {
        try (IngestConfig config = start()) {
            DeviceRegistry registry = config.registry();
            Device device = registry.create(TENANT, device("HTTP 장비", List.of("10.1.0.1")), ACTOR);
            IssuedDeviceToken issued = registry.issueToken(TENANT, device.id(), Optional.of("2026-12 교체"), ACTOR);
            assertEquals(43, issued.token().length());
            assertFalse(issued.toString().contains(issued.token()), "toString이 원문을 가린다");
            registry.issueToken(TENANT, device.id(), Optional.empty(), ACTOR);
            assertEquals(RegistryRejection.Kind.LIMIT_EXCEEDED, assertThrows(RegistryRejection.class,
                    () -> registry.issueToken(TENANT, device.id(), Optional.empty(), ACTOR)).kind());

            Device read = registry.get(TENANT, device.id());
            assertEquals(2, read.tokens().size());
            assertFalse(read.toString().contains(issued.token()), "조회 값에 원문이 없다");

            String body = config.snapshots().latest(RevisionSignal.UNKNOWN, Optional.empty()).body();
            assertFalse(body.contains(issued.token()), "스냅샷에 원문이 없다");
            String expectedHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(issued.token().getBytes(StandardCharsets.US_ASCII)));
            assertTrue(body.contains(expectedHash), "스냅샷에는 SHA-256 해시가 있다");

            assertTrue(registry.revokeToken(TENANT, device.id(), issued.id(), ACTOR));
            assertFalse(registry.revokeToken(TENANT, device.id(), issued.id(), ACTOR), "폐기는 멱등이다");
            assertFalse(config.snapshots().latest(RevisionSignal.UNKNOWN, Optional.empty()).body()
                    .contains(expectedHash), "폐기한 토큰은 스냅샷에서 빠진다");
        }
    }

    @Test
    void listenerRulesAndInstanceFilter() throws Exception {
        try (IngestConfig config = start(3, new IngestConfig.Settings(10, 3, Optional.empty(), false))) {
            Listeners listeners = config.listeners();
            listeners.create(udp(5514), ACTOR);
            assertEquals(ConfigRejection.Kind.LISTENER_PORT_IN_USE, assertThrows(ConfigRejection.class,
                    () -> listeners.create(udp(5514), ACTOR)).kind());
            assertEquals(ConfigRejection.Kind.LISTENER_REJECTED, assertThrows(ConfigRejection.class,
                    () -> listeners.create(new ListenerSpec(Optional.empty(), "tls", "0.0.0.0", 6514, Optional.empty(),
                            Optional.empty(), true, Optional.empty()), ACTOR)).kind(), "tls에는 프로필이 있어야 한다");
            StoredListener goOnly = listeners.create(new ListenerSpec(Optional.of("go 전용"), "tcp", "0.0.0.0", 5515,
                    Optional.empty(), Optional.empty(), true, Optional.of("go")), ACTOR);
            listeners.create(new ListenerSpec(Optional.empty(), "tcp", "0.0.0.0", 5516, Optional.empty(),
                    Optional.empty(), false, Optional.empty()), ACTOR);
            assertEquals(ConfigRejection.Kind.LISTENER_REJECTED, assertThrows(ConfigRejection.class,
                    () -> listeners.create(udp(5600), ACTOR)).kind(), "리스너 수 상한(설정 3)");

            JsonArray forJava = (JsonArray) ((JsonObject) Json.parse(config.snapshots()
                    .latest(RevisionSignal.UNKNOWN, Optional.of("java")).body())).find("listeners").orElseThrow();
            assertEquals(List.of("tcp-5516", "udp-5514"), ids(forJava), "go 전용 리스너는 java ingest에 가지 않는다");
            JsonArray forGo = (JsonArray) ((JsonObject) Json.parse(config.snapshots()
                    .latest(RevisionSignal.UNKNOWN, Optional.of("go")).body())).find("listeners").orElseThrow();
            assertEquals(List.of(goOnly.id(), "tcp-5516", "udp-5514"), ids(forGo));
        }
    }

    @Test
    void customDeviceTypesAndRetireGuard() throws Exception {
        try (IngestConfig config = start()) {
            DeviceTypes types = config.deviceTypes();
            DeviceTypeCodeIndex codes = config.deviceTypeCodes();
            DeviceType mail = types.create(new DeviceTypeSpec("mail-gw", "메일 게이트웨이", Optional.empty(),
                    Optional.of("xtg-syslog-csv-v1")), ACTOR);
            assertEquals(1000, mail.code());
            assertEquals("MAIL-GW", mail.name());
            // H35·H36: 알람 룰 applies_to 풀이 — 내장은 콘텐츠에서, 사용자 정의는 DB를 읽어 둔 캐시에서(같은 프로세스의 커밋이 신호를 올려 무효화). 이름 비교는 유일성 규칙과 같다.
            assertEquals(java.util.OptionalLong.of(NGFW), codes.codeOf("ngfw"));
            assertEquals(java.util.OptionalLong.of(5), codes.codeOf("IPS"), "폐기된 옛 IPS(6)가 아니라 이어받은 코드");
            assertEquals(java.util.OptionalLong.of(1000), codes.codeOf("mail_gw"));
            assertTrue(codes.codeOf("NO-SUCH").isEmpty());
            assertTrue(codes.codeOf("x".repeat(33)).isEmpty(), "이름 길이 규칙 밖");
            assertEquals(ConfigRejection.Kind.DEVICE_TYPE_NAME_CONFLICT, assertThrows(ConfigRejection.class,
                    () -> types.create(new DeviceTypeSpec("MAIL_GW", "x", Optional.empty(), Optional.empty()), ACTOR))
                    .kind(), "-와 _는 같은 글자다");
            assertEquals(ConfigRejection.Kind.DEVICE_TYPE_NAME_CONFLICT, assertThrows(ConfigRejection.class,
                    () -> types.create(new DeviceTypeSpec("ngfw", "x", Optional.empty(), Optional.empty()), ACTOR))
                    .kind(), "내장 이름과도 겹치지 않는다");
            assertEquals(ConfigRejection.Kind.DEVICE_TYPE_REJECTED, assertThrows(ConfigRejection.class,
                    () -> types.create(new DeviceTypeSpec("WAF", "x", Optional.empty(), Optional.of("no-such")),
                            ACTOR)).kind());
            assertEquals(ConfigRejection.Kind.DEVICE_TYPE_BUILTIN, assertThrows(ConfigRejection.class,
                    () -> types.retire(NGFW, ACTOR)).kind());

            Device device = config.registry().create(TENANT, new DeviceSpec("메일 1", mail.code(), 0, IdentMode.IP,
                    new MatchKeys(List.of("10.2.0.1"), List.of(), List.of(), List.of()), Optional.empty(),
                    Optional.empty(), true), ACTOR);
            assertEquals(Optional.of("xtg-syslog-csv-v1"), device.effectiveLogTypeId(), "장비 유형의 기본 로그 유형");
            assertEquals(Optional.of("MAIL-GW"), device.deviceTypeName());
            assertEquals(ConfigRejection.Kind.DEVICE_TYPE_IN_USE, assertThrows(ConfigRejection.class,
                    () -> types.retire(mail.code(), ACTOR)).kind());
            config.registry().delete(TENANT, device.id(), ACTOR);
            assertTrue(types.retire(mail.code(), ACTOR).isPresent());
            assertTrue(types.retire(mail.code(), ACTOR).isEmpty(), "폐기는 멱등이다");
            assertTrue(codes.codeOf("MAIL-GW").isEmpty(), "폐기된 유형은 풀지 않는다");
            assertEquals(RegistryRejection.Kind.UNKNOWN_REFERENCE, assertThrows(RegistryRejection.class,
                    () -> config.registry().create(TENANT, new DeviceSpec("메일 2", mail.code(), 0, IdentMode.IP,
                            MatchKeys.none(), Optional.empty(), Optional.empty(), true), ACTOR)).kind(),
                    "폐기된 장비 유형으로 등록하지 못한다");

            // H27: 온프레미스는 기본 사이트 0만 쓴다. 전에는 범위(uint32)만 봐서 어떤 값이든 통과했고,
            // 오타로 들어간 site_id의 장비 로그가 아무도 보지 않는 사이트에 쌓여 조용히 사라졌다.
            RegistryRejection badSite = assertThrows(RegistryRejection.class,
                    () -> config.registry().create(TENANT, new DeviceSpec("사이트 오타", NGFW, 99999, IdentMode.IP,
                            new MatchKeys(List.of("10.9.9.9"), List.of(), List.of(), List.of()), Optional.empty(),
                            Optional.empty(), true), ACTOR),
                    "없는 사이트로 등록하지 못한다");
            assertEquals(RegistryRejection.Kind.UNKNOWN_REFERENCE, badSite.kind());
            assertTrue(badSite.items().stream().anyMatch(item -> Optional.of("site_id").equals(item.field())),
                    "어느 칸이 틀렸는지 알려준다: " + badSite.items());

            JsonArray snapshotTypes = (JsonArray) ((JsonObject) Json.parse(config.snapshots()
                    .latest(RevisionSignal.UNKNOWN, Optional.empty()).body())).find("device_types").orElseThrow();
            JsonObject retired = (JsonObject) snapshotTypes.get(0);
            assertEquals("true", retired.find("retired").orElseThrow().toJson(), "폐기된 사용자 유형도 스냅샷에 남는다");
        }
    }

    @Test
    void seedGoesInOnceIntoAnEmptyDatabase(@TempDir Path dir) throws Exception {
        Path seed = dir.resolve("ingest.json");
        Files.writeString(seed, """
                {"settings": {},
                 "listeners": [
                   {"id": "ngfw-udp", "protocol": "udp", "port": 5514, "device_type": "NGFW"},
                   {"id": "bad", "protocol": "smtp", "port": 25}
                 ],
                 "devices": [
                   {"addr": "192.0.2.10", "device_id": 7, "site_id": 0, "tenant_id": 0},
                   {"addr": "192.0.2.20", "device_id": 8, "site_id": 1, "tenant_id": 0}
                 ]}
                """);
        IngestConfig.Settings settings = new IngestConfig.Settings(10, 32, Optional.of(seed), false);
        try (IngestConfig config = start(3, settings)) {
            assertEquals(List.of("ngfw-udp"), listenerIds(config), "모양이 틀린 행은 건너뛴다");
            Device device = config.registry().get(TENANT, 7);
            assertEquals(0, device.siteId());
            // H27: 씨앗도 API와 같은 규칙을 탄다. 없는 사이트를 가리키는 장비는 그 장비만 빠진다.
            // 받아 주면 그 장비의 로그가 레코드에 site_id=1로 실려 영구히 아무 데도 가리키지 않는다
            // (ADR-0002 §4 — 과거 로그의 site_id는 바꾸지 않는다).
            assertThrows(RegistryRejection.class, () -> config.registry().get(TENANT, 8),
                    "없는 사이트의 씨앗 장비는 들어가지 않는다");
            assertEquals(NGFW, device.deviceTypeCode(), "장비 유형이 없으면 리스너들의 유형(하나)을 쓴다");
            assertEquals(4, config.serverRevision(), "씨앗과 첫 리비전은 한 트랜잭션이다");
            assertTrue(config.registry().create(TENANT, device("다음", List.of("192.0.2.11")), ACTOR).id() > 7,
                    "씨앗 번호 뒤에서 번호를 발급한다");
            config.listeners().delete("ngfw-udp", ACTOR);
        }
        try (IngestConfig again = start(3, settings)) {
            assertTrue(again.listeners().list().listeners().isEmpty(), "씨앗은 처음 한 번만 — 지운 리스너가 돌아오지 않는다");
        }
    }

    /** H26 결정 1: 빈 DB로 처음 뜨면 syslog UDP·TCP 514가 열리고 TLS 6514는 정의만 되어 꺼져 있다. */
    @Test
    void firstBootCreatesDefaultListenersWithTlsOff() throws Exception {
        try (IngestConfig config = start(3, production(Optional.empty()))) {
            assertEquals(List.of("tcp-514", "tls-6514", "udp-514"), listenerIds(config));
            StoredListener udp = config.listeners().get("udp-514").orElseThrow();
            assertEquals("udp", udp.protocol());
            assertEquals(514, udp.port());
            assertEquals(ListenerSpec.DEFAULT_BIND, udp.bind());
            assertTrue(udp.enabled());
            assertTrue(config.listeners().get("tcp-514").orElseThrow().enabled());
            StoredListener tls = config.listeners().get("tls-6514").orElseThrow();
            assertEquals("tls", tls.protocol());
            assertEquals(6514, tls.port());
            assertFalse(tls.enabled(), "인증서 없이 켤 수 없다 — 정의만 하고 끈다");
            assertEquals(Optional.of(DefaultListeners.TLS_PROFILE), tls.tlsProfile());
            assertEquals(4, config.serverRevision(), "기본 리스너도 첫 리비전과 한 트랜잭션이다");

            JsonArray snapshotListeners = (JsonArray) ((JsonObject) Json.parse(config.snapshots()
                    .latest(RevisionSignal.UNKNOWN, Optional.empty()).body())).find("listeners").orElseThrow();
            assertEquals(List.of("tcp-514", "tls-6514", "udp-514"), ids(snapshotListeners),
                    "꺼진 TLS도 스냅샷에 담긴다(ingest는 열지 않는다)");
        }
    }

    /** H26 결정 2: 관리자가 지운 기본 리스너는 재기동해도 되살아나지 않는다 — 다 지워 표가 비어도 마찬가지다. */
    @Test
    void deletedDefaultListenersStayDeletedAfterRestart() throws Exception {
        try (IngestConfig config = start(3, production(Optional.empty()))) {
            config.listeners().delete("udp-514", ACTOR);
        }
        try (IngestConfig again = start(3, production(Optional.empty()))) {
            assertEquals(List.of("tcp-514", "tls-6514"), listenerIds(again), "지운 udp-514가 돌아오지 않는다");
            again.listeners().delete("tcp-514", ACTOR);
            again.listeners().delete("tls-6514", ACTOR);
        }
        try (IngestConfig third = start(3, production(Optional.empty()))) {
            assertTrue(third.listeners().list().listeners().isEmpty(), "표가 비어도 첫 기동이 아니다");
        }
    }

    /** H26 결정 3: 씨앗이 기본보다 먼저다. 씨앗에 udp/514가 있으면 기본 udp-514는 넣지 않고 409도 없다. */
    @Test
    void seedListenerOnTheDefaultPortWinsWithoutConflict(@TempDir Path dir) throws Exception {
        Path seed = dir.resolve("ingest.json");
        Files.writeString(seed, """
                {"listeners": [
                   {"id": "site-syslog", "name": "현장 syslog", "protocol": "udp", "bind": "127.0.0.1", "port": 514,
                    "recv_buffer_bytes": 8388608}
                 ]}
                """);
        try (IngestConfig config = start(3, production(Optional.of(seed)))) {
            assertEquals(List.of("site-syslog", "tcp-514", "tls-6514"), listenerIds(config),
                    "같은 프로토콜·포트의 기본은 건너뛰고(바인드 주소가 달라도) 나머지 기본은 넣는다");
            StoredListener kept = config.listeners().get("site-syslog").orElseThrow();
            assertEquals("127.0.0.1", kept.bind());
            assertEquals(Optional.of(8_388_608), kept.recvBufferBytes(), "씨앗의 값이 그대로다");
            assertEquals(4, config.serverRevision(), "실패 없이 한 트랜잭션으로 끝났다");
        }
    }

    /** H26 할 일 2·3: 씨앗의 세 식별 방법이 모두 대장에 들어가고, 허용 출발지 없는 호스트 이름 장비는 빠진다. */
    @Test
    void seedDevicesUseEveryIdentMode(@TempDir Path dir) throws Exception {
        Path seed = dir.resolve("ingest.json");
        Files.writeString(seed, """
                {"devices": [
                   {"id": 31, "name": "by-ip", "device_type": "NGFW", "source_ips": ["192.0.2.31"]},
                   {"id": 32, "name": "by-host", "device_type": "NGFW", "ident_mode": "hostname_first",
                    "hostnames": ["FW-32"], "allowed_sources": ["10.0.0.0/24"], "source_ips": [],
                    "timezone": "Asia/Seoul"},
                   {"id": 33, "name": "by-header", "device_type": "NGFW", "ident_mode": "header_id_first",
                    "header_ids": ["hdr-33"], "allowed_sources": ["10.0.1.5"], "enabled": false},
                   {"id": 34, "name": "spoofable", "device_type": "NGFW", "ident_mode": "hostname_first",
                    "hostnames": ["FW-34"], "source_ips": []},
                   {"id": 35, "name": "bad-ip", "device_type": "NGFW", "source_ips": ["10.0.0.999"]}
                 ]}
                """);
        try (IngestConfig config = start(3, new IngestConfig.Settings(10, 32, Optional.of(seed), false))) {
            Device ip = config.registry().get(TENANT, 31);
            assertEquals(IdentMode.IP, ip.identMode());
            assertEquals(List.of("192.0.2.31"), ip.match().sourceIps());

            Device host = config.registry().get(TENANT, 32);
            assertEquals(IdentMode.HOSTNAME_FIRST, host.identMode());
            assertEquals(List.of("FW-32"), host.match().hostnames());
            assertEquals(List.of("10.0.0.0/24"), host.match().allowedSources());
            assertTrue(host.match().sourceIps().isEmpty());
            assertEquals(Optional.of("Asia/Seoul"), host.timezone());

            Device header = config.registry().get(TENANT, 33);
            assertEquals(IdentMode.HEADER_ID_FIRST, header.identMode());
            assertEquals(List.of("hdr-33"), header.match().headerIds());
            assertFalse(header.enabled());

            assertThrows(RegistryRejection.class, () -> config.registry().get(TENANT, 34),
                    "허용 출발지 없는 호스트 이름 장비는 넣지 않는다(IC-N5)");
            assertThrows(RegistryRejection.class, () -> config.registry().get(TENANT, 35),
                    "주소가 아닌 IP는 대장이 API와 같은 규칙으로 거절한다");

            JsonArray devices = (JsonArray) ((JsonObject) Json.parse(config.snapshots()
                    .latest(RevisionSignal.UNKNOWN, Optional.empty()).body())).find("devices").orElseThrow();
            assertEquals(3, devices.items().size(), "스냅샷에도 세 대가 실린다");
        }
    }

    /**
     * H26 재발 방지: 벤치 하네스(tools/bench/package/run-bench.sh write_ingest_conf)가 만드는 설정 그대로를 씨앗으로 넣는다.
     * 파일은 그 함수를 그대로 돌려 만든 것이다(src/test/resources/seed/run-bench-ingest-go.json). NGFW·IPS는 셋 다
     * 127.0.0.1에서 보내 IP로 가를 수 없어 hostname_first + 빈 source_ips다 — H26 전에는 이 둘이 버려졌다.
     */
    @Test
    void benchHarnessConfigSeedsEveryDevice(@TempDir Path dir) throws Exception {
        Path seed = dir.resolve("ingest-go.json");
        try (var in = IngestConfigIT.class.getResourceAsStream("/seed/run-bench-ingest-go.json")) {
            Files.write(seed, java.util.Objects.requireNonNull(in, "시험 자료가 없다").readAllBytes());
        }
        try (IngestConfig config = start(3, production(Optional.of(seed)))) {
            assertEquals(List.of("ddos-tcp", "ips-tcp", "ngfw-tcp", "tcp-514", "tls-6514", "udp-514"),
                    listenerIds(config), "벤치 리스너(127.0.0.1)와 기본 리스너가 함께 있다");
            Device ngfw = config.registry().get(TENANT, 1);
            assertEquals(IdentMode.HOSTNAME_FIRST, ngfw.identMode());
            assertEquals(List.of("NGFW-01", "NGFW-02", "NGFW-03", "NGFW-04"), ngfw.match().hostnames());
            assertEquals(List.of("127.0.0.1"), ngfw.match().allowedSources());
            assertEquals(List.of("127.0.0.1"), config.registry().get(TENANT, 2).match().sourceIps());
            Device ips = config.registry().get(TENANT, 3);
            assertEquals(IdentMode.HOSTNAME_FIRST, ips.identMode());
            assertEquals("bench-ips", ips.name());
        }
    }

    /**
     * V3 올려 받기: H26 전에 첫 기동을 마친 DB에는 부트스트랩 표시가 채워진다 — 올려 받은 설치에 기본 리스너가 갑자기
     * 생기지 않는다(관리자가 일부러 지웠을 수 있다).
     */
    @Test
    void upgradedDatabaseDoesNotGrowDefaultListeners() throws Exception {
        org.flywaydb.core.Flyway.configure(IngestConfigSchema.class.getClassLoader()).dataSource(dataSource)
                .schemas(IngestConfigSchema.SCHEMA).createSchemas(true).table(IngestConfigSchema.HISTORY_TABLE)
                .locations(IngestConfigSchema.LOCATION).target("2").load().migrate();
        try (Connection connection = dataSource.getConnection(); PreparedStatement statement = connection
                .prepareStatement("INSERT INTO data.config_revision_head (singleton, revision, updated_at)"
                        + " VALUES (true, 9, now())")) {
            statement.executeUpdate();
        }
        try (IngestConfig config = start(3, production(Optional.empty()))) {
            assertTrue(config.listeners().list().listeners().isEmpty(), "이미 쓰던 DB는 첫 기동이 아니다");
            assertEquals(9, config.serverRevision());
        }
    }

    private static IngestConfig.Settings production(Optional<Path> seed) {
        return new IngestConfig.Settings(10, 32, seed);
    }

    private static List<String> listenerIds(IngestConfig config) {
        return config.listeners().list().listeners().stream().map(StoredListener::id).toList();
    }

    private List<Long> storedRevisions() throws Exception {
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT revision FROM data.config_revision ORDER BY created_at, revision");
                java.sql.ResultSet rows = statement.executeQuery()) {
            List<Long> out = new java.util.ArrayList<>();
            while (rows.next()) {
                out.add(rows.getLong(1));
            }
            return out;
        }
    }

    private static void assertDigest(JsonObject snapshot) {
        Map<String, Json> members = new LinkedHashMap<>(snapshot.members());
        String digest = ((JsonString) members.remove("digest")).value();
        assertEquals(CanonicalJson.sha256(CanonicalJson.write(new JsonObject(members))), digest);
    }

    private static List<String> ids(JsonArray listeners) {
        return listeners.items().stream().map(item -> text((JsonObject) item, "id")).toList();
    }

    private static long number(JsonObject object, String name) {
        return ((JsonNumber) object.find(name).orElseThrow()).longValue();
    }

    private static String text(JsonObject object, String name) {
        return ((JsonString) object.find(name).orElseThrow()).value();
    }
}
