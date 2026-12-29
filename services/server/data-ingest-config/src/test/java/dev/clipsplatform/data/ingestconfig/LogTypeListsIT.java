package dev.clipsplatform.data.ingestconfig;

// 장비·장비 유형의 로그 유형 목록 통합 시험 (작업 H40, docs/spec/ingest-config.md v3 §4.11·§4.14·§4.16, 공유 PostgreSQL).
//
// H40 완료 기준: 이관 넷(null·기본과 같음·기본 아님·사용자 장비 유형 기본)과 다시 돌리기, ATP 묶음, 적용 + 붙이기(리비전 +1, 겹치면 409이고
// 적용도 안 됨), attach 생략, 장비 유형 바꿔도 장비에만 붙인 것 유지(IC-D39), 기본 제공 종류 값 거절(IC-D35), 장비 유형 목록 PUT,
// 붙인 곳·쓰는 장비 수, 옛 백업 복원.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.ingestconfig.mapping.MappingDocument;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.device.registry.Device;
import dev.clipsplatform.device.registry.DeviceSpec;
import dev.clipsplatform.device.registry.IdentMode;
import dev.clipsplatform.device.registry.LogTypeEntry;
import dev.clipsplatform.device.registry.LogTypeRequest;
import dev.clipsplatform.device.registry.MatchKeys;
import dev.clipsplatform.device.registry.RegistryRejection;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("postgres")
class LogTypeListsIT {

    private static final String ACTOR = "test";
    private static final long TENANT = 0;
    private static final long NGFW = 1;
    private static final String XTG = "xtg-syslog-csv-v1";

    private DataSource dataSource;
    private final ContentPack content = ContentPack.load();

    @BeforeEach
    void reset() throws Exception {
        dataSource = PostgresFixture.fresh();
    }

    private IngestConfig start() {
        return IngestConfig.start(dataSource, IngestConfig.Settings.defaults(), Clock.systemUTC());
    }

    private long code(String name) {
        return content.deviceTypes().values().stream().filter(t -> t.name().equals(name) && !t.retired()).findFirst()
                .orElseThrow().code();
    }

    private static int ip = 1;

    private static DeviceSpec device(String name, long type, LogTypeRequest logTypes) {
        return new DeviceSpec(name, type, 0, IdentMode.IP,
                new MatchKeys(List.of("10.40.0." + (ip++)), List.of(), List.of(), List.of()), logTypes, Optional.empty(),
                true);
    }

    /**
     * kv 매핑 문서에 고르기 키를 붙인 것. 원천 칸을 7개 둔다 — 기본 제공 xtg 형식(min_fields 6, 종류 칸 5)을 빌리는 유형은 칸이 그만큼
     * 있어야 ingest가 컴파일한다(server 검사 MappingValidator.checkBuiltinOwnerColumns).
     */
    private static MappingDocument mapping(String selection) throws Exception {
        if (selection.contains("format_of")) {
            return csvMapping(selection);
        }
        String json = """
                {"ocsf_version":"1.10.0","format":"kv","format_options":{"envelope":"auto"},
                 "identification":{"conditions":[{"kind":"listener","field":null,"value":"udp:514"}],"priority":100},
                 %s
                 "source":{"vendor_name":"Example","product_name":"Gateway","log_name":null,"event_code_from":null},
                 "event_class":{"class_uid":4001,"activity":{"mode":"const","activity_id":6,"from":null,"values":null}},
                 "fields":[
                  {"from":["time"],"disposition":"promote","target_path":"time","flat_name":"event_time","transform":"time","time_format":"epoch_s"},
                  {"from":["src"],"disposition":"promote","target_path":"src_endpoint.ip","flat_name":"src_ip","transform":"copy"},
                  {"from":["c3"],"disposition":"unmapped","transform":"copy"},{"from":["c4"],"disposition":"unmapped","transform":"copy"},
                  {"from":["c5"],"disposition":"unmapped","transform":"copy"},{"from":["c6"],"disposition":"unmapped","transform":"copy"},
                  {"from":["c7"],"disposition":"unmapped","transform":"copy"}],
                 "unlisted_fields":"unmapped"}
                """.formatted(selection.isEmpty() ? "" : "\"selection\":" + selection + ",");
        return MappingDocument.read(Json.parse(json), "/mapping");
    }

    /** 기본 제공 xtg CSV 형식을 빌리는 문서: csv, 칸 col_1…col_7(xtg min_fields 6·종류 칸 5를 채운다). */
    private static MappingDocument csvMapping(String selection) throws Exception {
        String json = """
                {"ocsf_version":"1.10.0","format":"csv","format_options":{"envelope":"none","csv_delimiter":",","csv_quote":"none"},
                 "identification":{"conditions":[{"kind":"listener","field":null,"value":"udp:514"}],"priority":100},
                 "selection":%s,
                 "source":{"vendor_name":"Example","product_name":"Gateway","log_name":null,"event_code_from":null},
                 "event_class":{"class_uid":4001,"activity":{"mode":"const","activity_id":6,"from":null,"values":null}},
                 "fields":[
                  {"from":["col_1"],"disposition":"promote","target_path":"time","flat_name":"event_time","transform":"time","time_format":"epoch_s"},
                  {"from":["col_3"],"disposition":"promote","target_path":"src_endpoint.ip","flat_name":"src_ip","transform":"copy"},
                  {"from":["col_7"],"disposition":"unmapped","transform":"copy"}],
                 "unlisted_fields":"unmapped"}
                """.formatted(selection);
        return MappingDocument.read(Json.parse(json), "/mapping");
    }

    /** 사용자 로그 유형을 만들고 ID를 돌려준다(초안 1). */
    private static String create(IngestConfig config, String name, String selection) throws Exception {
        JsonObject detail = config.logTypes().create(name, Optional.empty(), mapping(selection), List.of(),
                Optional.empty(), ACTOR);
        return ((JsonString) ((JsonObject) detail.find("log_type").orElseThrow()).find("id").orElseThrow()).value();
    }

    private static Optional<LogTypes.Attach> toType(long code) {
        return Optional.of(new LogTypes.Attach(LogTypes.Attach.Scope.DEVICE_TYPE, Optional.of(code), Optional.empty()));
    }

    private static Optional<Long> activeVersion(IngestConfig config, String id) {
        JsonObject logType = (JsonObject) config.logTypes().detail(id).orElseThrow().find("log_type").orElseThrow();
        Json value = logType.find("active_version").orElseThrow();
        return value instanceof JsonNumber n ? Optional.of(n.longValue()) : Optional.empty();
    }

    private static List<String> ids(List<LogTypeEntry> entries) {
        return entries.stream().map(LogTypeEntry::logTypeId).toList();
    }

    // --- 이관 (§4.16) ------------------------------------------------------------------------------------

    @Test
    void migrationKeepsWhatIngestReadsAndIsRepeatable() throws Exception {
        try (IngestConfig config = start()) {
            String user = create(config, "사용자 유형", "");
            config.logTypes().activate(user, 1, Optional.empty(), ACTOR);
            DeviceType mail = config.deviceTypes().create(new DeviceTypeSpec("MAILGW", "메일", Optional.empty(),
                    Optional.empty()), ACTOR);
            long nullCase = config.registry().create(TENANT, device("널", NGFW, LogTypeRequest.keep()), ACTOR).id();
            long sameCase = config.registry().create(TENANT, device("기본과 같음", NGFW, LogTypeRequest.keep()), ACTOR).id();
            long otherCase = config.registry().create(TENANT, device("기본 아님", NGFW, LogTypeRequest.keep()), ACTOR).id();
            long customCase = config.registry().create(TENANT, device("사용자 장비 유형", mail.code(), LogTypeRequest.keep()),
                    ACTOR).id();
            // 옛 server가 남긴 모양(이관 전)으로 되돌린다.
            Map<Long, String> legacy = new LinkedHashMap<>();
            legacy.put(nullCase, null);
            legacy.put(sameCase, XTG);
            legacy.put(otherCase, user);
            legacy.put(customCase, null);
            writeLegacy(legacy, Map.of(mail.code(), user));
            long revisionBefore = config.snapshots().storedRevision();
            // 이관 전 규칙(장비 → 장비 유형 기본)으로 ingest가 읽던 것.
            Map<Long, List<String>> before = new LinkedHashMap<>();
            before.put(nullCase, List.of(XTG));
            before.put(sameCase, List.of(XTG));
            before.put(otherCase, List.of(user));
            before.put(customCase, List.of(user));

            LogTypeListMigration.Result first = migrate();
            assertEquals(new LogTypeListMigration.Result(1, 2), first, "장비 유형 하나 + 옛 칸이 있던 장비 둘");

            Device n = config.registry().get(TENANT, nullCase);
            Device s = config.registry().get(TENANT, sameCase);
            Device o = config.registry().get(TENANT, otherCase);
            Device c = config.registry().get(TENANT, customCase);
            assertEquals(List.of(true, true, false, true),
                    List.of(n.useDeviceTypeLogTypes(), s.useDeviceTypeLogTypes(), o.useDeviceTypeLogTypes(),
                            c.useDeviceTypeLogTypes()));
            assertEquals(List.of(List.of(), List.of(), List.of(user), List.of()),
                    List.of(n.logTypeIds(), s.logTypeIds(), o.logTypeIds(), c.logTypeIds()));
            assertEquals(List.of(user), ids(config.deviceTypes().get(mail.code()).orElseThrow().logTypes()),
                    "사용자 장비 유형 기본 → 붙인 목록");
            for (Map.Entry<Long, List<String>> entry : before.entrySet()) {
                Device after = config.registry().get(TENANT, entry.getKey());
                assertEquals(entry.getValue(), after.effectiveLogTypeIds(), "유효 목록 = 이관 전 규칙: " + after.name());
            }
            assertEquals(revisionBefore, config.snapshots().storedRevision(), "읽는 종류가 같아 리비전을 올리지 않는다");
            // 옛 칸만 읽는 ingest(D9 전)가 이관 뒤 스냅샷으로 읽는 것도 같다.
            JsonObject snapshot = snapshot(config);
            for (Map.Entry<Long, List<String>> entry : before.entrySet()) {
                assertEquals(entry.getValue(), List.of(oldRule(snapshot, entry.getKey())), "옛 칸 규칙 " + entry.getKey());
            }
            assertEquals(nullColumns(), List.of(0L, 0L), "옮긴 옛 칸은 비운다");

            String body = config.snapshots().latest(-1, Optional.empty()).body();
            assertEquals(new LogTypeListMigration.Result(0, 0), migrate(), "다시 돌리면 옮길 것이 없다");
            assertEquals(body, config.snapshots().latest(-1, Optional.empty()).body(), "다시 돌려도 같은 결과");
        }
    }

    /** 옛 백업(목록 표가 없던 판)을 복원하면 새 표는 비고 옛 칸만 들어온다 — 복원 끝(afterRestore)이 같은 규칙으로 옮긴다. */
    @Test
    void oldBackupRestoreConvertsWithTheSameRule() throws Exception {
        try (IngestConfig config = start()) {
            String user = create(config, "복원 유형", "");
            config.logTypes().activate(user, 1, Optional.empty(), ACTOR);
            long device = config.registry().create(TENANT, device("복원 장비", NGFW, LogTypeRequest.keep()), ACTOR).id();
            writeLegacy(Map.of(device, user), Map.of());
            long revision = config.snapshots().storedRevision();
            IngestConfigBackupSection section = new IngestConfigBackupSection(Clock.systemUTC(), content);
            assertTrue(section.tables().stream().anyMatch(t -> t.name().equals("data.device_type_log_type")));
            assertTrue(new dev.clipsplatform.device.registry.DeviceBackupSection().tables().stream()
                    .anyMatch(t -> t.name().equals("device.device_log_type")));
            try (Connection tx = dataSource.getConnection()) {
                tx.setAutoCommit(false);
                section.afterRestore(tx);
                tx.commit();
            }
            Device after = config.registry().get(TENANT, device);
            assertEquals(List.of(user), after.effectiveLogTypeIds());
            assertTrue(!after.useDeviceTypeLogTypes());
            assertTrue(config.snapshots().storedRevision() > revision, "복원은 리비전을 올린다(OP-R16)");
        }
    }

    private LogTypeListMigration.Result migrate() throws SQLException {
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            LogTypeListMigration.Result result = LogTypeListMigration.run(tx, content, Clock.systemUTC());
            tx.commit();
            return result;
        }
    }

    private void writeLegacy(Map<Long, String> devices, Map<Long, String> typeDefaults) throws SQLException {
        try (Connection tx = dataSource.getConnection()) {
            for (Map.Entry<Long, String> entry : devices.entrySet()) {
                try (PreparedStatement statement = tx.prepareStatement("UPDATE device.device SET log_type_id = ?,"
                        + " use_device_type_log_types = true WHERE id = ?")) {
                    statement.setString(1, entry.getValue());
                    statement.setLong(2, entry.getKey());
                    statement.executeUpdate();
                }
            }
            try (PreparedStatement statement = tx.prepareStatement("DELETE FROM device.device_log_type")) {
                statement.executeUpdate();
            }
            for (Map.Entry<Long, String> entry : typeDefaults.entrySet()) {
                try (PreparedStatement statement = tx.prepareStatement(
                        "UPDATE data.device_type SET default_log_type_id = ? WHERE code = ?")) {
                    statement.setString(1, entry.getValue());
                    statement.setLong(2, entry.getKey());
                    statement.executeUpdate();
                }
            }
            try (PreparedStatement statement = tx.prepareStatement("DELETE FROM data.device_type_log_type")) {
                statement.executeUpdate();
            }
        }
    }

    private List<Long> nullColumns() throws SQLException {
        List<Long> out = new ArrayList<>();
        try (Connection tx = dataSource.getConnection()) {
            for (String sql : List.of("SELECT count(*) FROM device.device WHERE log_type_id IS NOT NULL",
                    "SELECT count(*) FROM data.device_type WHERE default_log_type_id IS NOT NULL")) {
                try (PreparedStatement statement = tx.prepareStatement(sql); ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    out.add(rows.getLong(1));
                }
            }
        }
        return out;
    }

    private static JsonObject snapshot(IngestConfig config) throws Exception {
        return (JsonObject) Json.parse(config.snapshots().latest(-1, Optional.empty()).body());
    }

    /** 옛 ingest 규칙: 장비 log_type_id → 사용자 장비 유형 default_log_type_id → 콘텐츠 기본. */
    private String oldRule(JsonObject snapshot, long deviceId) {
        JsonObject device = objects(snapshot, "devices").stream()
                .filter(d -> ((JsonNumber) d.find("id").orElseThrow()).longValue() == deviceId).findFirst().orElseThrow();
        Optional<String> own = text(device, "log_type_id");
        if (own.isPresent()) {
            return own.get();
        }
        long type = ((JsonNumber) device.find("device_type_code").orElseThrow()).longValue();
        Optional<String> custom = objects(snapshot, "device_types").stream()
                .filter(t -> ((JsonNumber) t.find("code").orElseThrow()).longValue() == type).findFirst()
                .flatMap(t -> text(t, "default_log_type_id"));
        return custom.orElseGet(() -> content.deviceTypes().get(type).defaultLogTypeId().orElseThrow());
    }

    private static JsonObject snapshotDevice(JsonObject snapshot, long deviceId) {
        return objects(snapshot, "devices").stream()
                .filter(d -> ((JsonNumber) d.find("id").orElseThrow()).longValue() == deviceId).findFirst().orElseThrow();
    }

    private static List<JsonObject> objects(JsonObject object, String name) {
        return ((JsonArray) object.find(name).orElseThrow()).items().stream().map(JsonObject.class::cast).toList();
    }

    private static Optional<String> text(JsonObject object, String name) {
        Json value = object.find(name).orElse(JsonNull.INSTANCE);
        return value instanceof JsonString s ? Optional.of(s.value()) : Optional.empty();
    }

    // --- 기본 제공 묶음 ----------------------------------------------------------------------------------

    @Test
    void atpListIsTheMdsBundle() throws Exception {
        try (IngestConfig config = start()) {
            long atp = code("ATP");
            List<LogTypeEntry> list = config.deviceTypes().get(atp).orElseThrow().logTypes();
            assertEquals(1, list.size());
            assertEquals("mds-csv-v3", list.get(0).logTypeId());
            assertEquals(LogTypeEntry.Via.CONTENT, list.get(0).via());
            assertEquals(content.bundleOf("mds-csv-v3").orElseThrow().kinds(), list.get(0).kinds());
            Device device = config.registry().create(TENANT, device("ATP-1", atp, LogTypeRequest.keep()), ACTOR);
            assertEquals(List.of("mds-csv-v3"), device.effectiveLogTypeIds(), "스냅샷 log_type_ids가 될 목록");
            assertEquals(list.get(0).kinds(), device.logKinds().builtin());
            assertEquals("[\"mds-csv-v3\"]", snapshotDevice(snapshot(config), device.id()).find("log_type_ids").orElseThrow()
                    .toJson(), "스냅샷 log_type_ids = mds 묶음 하나(PR 2)");
        }
    }

    // --- 적용 + 붙이기 (IC-R25) -------------------------------------------------------------------------

    @Test
    void activateAndAttachToDeviceTypeIsOneRevision() throws Exception {
        try (IngestConfig config = start()) {
            long first = config.registry().create(TENANT, device("FW-1", NGFW, LogTypeRequest.keep()), ACTOR).id();
            long second = config.registry().create(TENANT, device("FW-2", NGFW, LogTypeRequest.keep()), ACTOR).id();
            String kind = create(config, "펌웨어 5 세션", "{\"format_of\":\"" + XTG + "\",\"kind_value\":\"9999\"}");
            long before = config.snapshots().storedRevision();
            JsonObject activation = config.logTypes().activate(kind, 1, Optional.empty(), toType(NGFW), TENANT, ACTOR);
            long after = config.snapshots().storedRevision();
            assertEquals(before + 1, after, "적용·붙이기·리비전이 한 번");
            assertEquals("device_type", text((JsonObject) activation.find("attach").orElseThrow(), "scope").orElseThrow());
            for (long id : List.of(first, second)) {
                Device device = config.registry().get(TENANT, id);
                assertEquals(List.of(XTG, kind), device.effectiveLogTypeIds());
                assertEquals(1, device.logKinds().custom());
            }
            JsonObject snapshot = snapshot(config);
            // H40_SNAPSHOT_DUMP에 파일 경로를 주면 이 스냅샷을 남긴다 — ingest(D9) confsync.Decode·Build로 손 검증할 때 쓴다.
            String dump = System.getenv("H40_SNAPSHOT_DUMP");
            if (dump != null && !dump.isBlank()) {
                java.nio.file.Files.writeString(java.nio.file.Path.of(dump), config.snapshots().latest(-1, Optional.empty()).body());
            }
            assertEquals(after, ((JsonNumber) snapshot.find("revision").orElseThrow()).longValue());
            assertTrue(objects(snapshot, "log_types").stream().anyMatch(t -> text(t, "log_type_id").orElse("").equals(kind)),
                    "그 리비전의 스냅샷에 새 판이 있다");
            for (long id : List.of(first, second)) {
                assertEquals("[\"" + XTG + "\",\"" + kind + "\"]", snapshotDevice(snapshot, id).find("log_type_ids")
                        .orElseThrow().toJson(), "같은 스냅샷에 그 유형의 모든 장비의 새 목록(PR 2)");
            }
            JsonObject parser = (JsonObject) objects(snapshot, "log_types").stream()
                    .filter(t -> text(t, "log_type_id").orElse("").equals(kind)).findFirst().orElseThrow()
                    .find("parser").orElseThrow();
            assertEquals("\"" + XTG + "\"", parser.find("format_of").orElseThrow().toJson(), "묶음은 주인 형식을 가리킨다");
            // LogType.attachments: 장비 유형 NGFW, 쓰는 장비 둘.
            JsonObject logType = (JsonObject) config.logTypes().detail(kind).orElseThrow().find("log_type").orElseThrow();
            JsonObject attachments = (JsonObject) logType.find("attachments").orElseThrow();
            assertEquals("[" + NGFW + "]", attachments.find("device_type_codes").orElseThrow().toJson());
            assertEquals(2L, ((JsonNumber) attachments.find("device_count").orElseThrow()).longValue());

            // 같은 종류 값(9999)을 또 붙이면 409 — 적용도 되지 않는다(활성판 그대로).
            String twin = create(config, "겹치는 유형", "{\"format_of\":\"" + XTG + "\",\"kind_value\":\"9999\"}");
            ConfigRejection conflict = assertThrows(ConfigRejection.class,
                    () -> config.logTypes().activate(twin, 1, Optional.empty(), toType(NGFW), TENANT, ACTOR));
            assertEquals(ConfigRejection.Kind.SELECTION_CONFLICT, conflict.kind());
            assertTrue(conflict.items().stream().anyMatch(i -> i.reason().contains("9999")), conflict.items().toString());
            assertEquals(Optional.empty(), activeVersion(config, twin));
            assertEquals(after, config.snapshots().storedRevision());

            // IC-D35: 기본 제공 종류와 같은 종류 칸 값(2101)은 거절.
            String overwrite = create(config, "덮어쓰기", "{\"format_of\":\"" + XTG + "\",\"kind_value\":\"2101\"}");
            assertEquals(ConfigRejection.Kind.SELECTION_CONFLICT, assertThrows(ConfigRejection.class,
                    () -> config.logTypes().activate(overwrite, 1, Optional.empty(), toType(NGFW), TENANT, ACTOR)).kind());

            // attach 생략 = 붙이지 않음(IC-D41) — 조건 없는 형식이라 붙이면 겹칠 유형도 적용은 된다.
            String loose = create(config, "붙이지 않음", "");
            config.logTypes().activate(loose, 1, Optional.empty(), ACTOR);
            assertEquals(Optional.of(1L), activeVersion(config, loose));
            assertEquals(List.of(XTG, kind), config.registry().get(TENANT, first).effectiveLogTypeIds());
            JsonObject looseType = (JsonObject) config.logTypes().detail(loose).orElseThrow().find("log_type").orElseThrow();
            assertEquals(0L, ((JsonNumber) ((JsonObject) looseType.find("attachments").orElseThrow()).find("device_count")
                    .orElseThrow()).longValue());
        }
    }

    @Test
    void attachToOneDeviceAndRollbackRejectsAttach() throws Exception {
        try (IngestConfig config = start()) {
            long fw = config.registry().create(TENANT, device("FW-A", NGFW, LogTypeRequest.keep()), ACTOR).id();
            long other = config.registry().create(TENANT, device("FW-B", NGFW, LogTypeRequest.keep()), ACTOR).id();
            String cef = create(config, "본사 전용 CEF", "{\"when\":[{\"contains\":\"CEF:\",\"within\":512}]}");
            long before = config.snapshots().storedRevision();
            config.logTypes().activate(cef, 1, Optional.empty(), Optional.of(new LogTypes.Attach(
                    LogTypes.Attach.Scope.DEVICE, Optional.empty(), Optional.of(fw))), TENANT, ACTOR);
            assertEquals(before + 1, config.snapshots().storedRevision());
            assertEquals(List.of(XTG, cef), config.registry().get(TENANT, fw).effectiveLogTypeIds());
            assertEquals(List.of(XTG), config.registry().get(TENANT, other).effectiveLogTypeIds());
            // ingest가 적용했다고 보고해 진행 중인 적용을 끝낸다. 그 뒤 새 초안을 없는 장비에 붙이려 하면 422,
            // 되돌리기(inactive 판)에 붙일 곳을 주면 400.
            settle(config);
            config.logTypes().saveDraft(cef, Optional.empty(), Optional.empty(), mapping("{\"when\":[{\"contains\":\"CEF:\",\"within\":256}]}"),
                    List.of(), Optional.empty(), ACTOR);
            assertEquals(ConfigRejection.Kind.UNKNOWN_REFERENCE, assertThrows(ConfigRejection.class,
                    () -> config.logTypes().activate(cef, 2, Optional.empty(), Optional.of(new LogTypes.Attach(
                            LogTypes.Attach.Scope.DEVICE, Optional.empty(), Optional.of(999_999L))), TENANT, ACTOR)).kind());
            config.logTypes().activate(cef, 2, Optional.empty(), ACTOR);
            settle(config);
            assertEquals(ConfigRejection.Kind.INVALID, assertThrows(ConfigRejection.class,
                    () -> config.logTypes().activate(cef, 1, Optional.empty(), toType(NGFW), TENANT, ACTOR)).kind());
        }
    }

    /** 모든 ingest가 지금 리비전을 적용했다고 보고한다(진행 중인 적용을 applied로). */
    private static void settle(IngestConfig config) {
        long revision = config.snapshots().storedRevision();
        config.logTypes().settle(List.of(new ApplyReports.IngestState(new ApplyReports.Key("ingest", Optional.of("go")),
                "unknown", Optional.of(new ApplyReports.Observation(revision, Optional.of("server"), Optional.of(revision),
                        Optional.of(false), Optional.empty(), Map.of(), java.time.Instant.now())), Optional.empty())), ACTOR);
    }

    // --- 장비 유형 목록 PUT (§4.14) ----------------------------------------------------------------------

    @Test
    void putDeviceTypeLogTypesOnBuiltinAndCustom() throws Exception {
        try (IngestConfig config = start()) {
            long fw = config.registry().create(TENANT, device("FW-P", NGFW, LogTypeRequest.keep()), ACTOR).id();
            String kind = create(config, "종류 하나", "{\"format_of\":\"" + XTG + "\",\"kind_value\":\"8888\"}");
            config.logTypes().activate(kind, 1, Optional.empty(), ACTOR);
            long r0 = config.snapshots().storedRevision();
            DeviceTypes.Change put = config.deviceTypes().putLogTypes(NGFW, List.of(kind), ACTOR);
            assertEquals(r0 + 1, config.snapshots().storedRevision());
            assertEquals(List.of(XTG), ids(put.before().logTypes()), "전 목록");
            assertEquals(List.of(XTG, kind), ids(put.after().logTypes()), "후 목록");
            assertEquals(List.of(XTG, kind), config.registry().get(TENANT, fw).effectiveLogTypeIds());
            config.deviceTypes().putLogTypes(NGFW, List.of(kind), ACTOR);
            assertEquals(r0 + 1, config.snapshots().storedRevision(), "같은 목록은 리비전을 올리지 않는다");
            config.deviceTypes().putLogTypes(NGFW, List.of(), ACTOR);
            assertEquals(List.of(XTG), config.registry().get(TENANT, fw).effectiveLogTypeIds(), "떼기");

            DeviceType waf = config.deviceTypes().create(new DeviceTypeSpec("WAF", "웹 방화벽", Optional.of(99L),
                    Optional.empty()), ACTOR);
            String own = create(config, "WAF 로그", "");
            config.logTypes().activate(own, 1, Optional.empty(), ACTOR);
            DeviceTypes.Change custom = config.deviceTypes().putLogTypes(waf.code(), List.of(own), ACTOR);
            assertEquals(List.of(own), ids(custom.after().logTypes()));
            assertEquals(Optional.of(own), custom.after().defaultLogTypeId(), "이관 중 옛 칸 = 붙인 첫 유형");

            assertEquals(ConfigRejection.Kind.UNKNOWN_REFERENCE, assertThrows(ConfigRejection.class,
                    () -> config.deviceTypes().putLogTypes(NGFW, List.of(XTG), ACTOR)).kind(), "기본 제공 묶음은 넣지 않는다");
            assertEquals(ConfigRejection.Kind.UNKNOWN_REFERENCE, assertThrows(ConfigRejection.class,
                    () -> config.deviceTypes().putLogTypes(NGFW, List.of("no-such"), ACTOR)).kind());
            assertEquals(ConfigRejection.Kind.NOT_FOUND, assertThrows(ConfigRejection.class,
                    () -> config.deviceTypes().putLogTypes(4_000_000L, List.of(), ACTOR)).kind());
            // 조건 없는 사용자 유형을 NGFW에 붙이면 xtg와 겹친다(R5-a) — 장비가 없어도 장비 유형 목록 자체를 본다.
            assertEquals(ConfigRejection.Kind.SELECTION_CONFLICT, assertThrows(ConfigRejection.class,
                    () -> config.deviceTypes().putLogTypes(NGFW, List.of(own), ACTOR)).kind());
            config.deviceTypes().putLogTypes(waf.code(), List.of(), ACTOR);
            config.deviceTypes().retire(waf.code(), ACTOR);
            assertEquals(ConfigRejection.Kind.DEVICE_TYPE_RETIRED, assertThrows(ConfigRejection.class,
                    () -> config.deviceTypes().putLogTypes(waf.code(), List.of(), ACTOR)).kind());
        }
    }

    // --- 장비의 목록 (IC-R22·IC-D39) ----------------------------------------------------------------------

    @Test
    void deviceListsCheckOverlapAndSurviveTypeChange() throws Exception {
        try (IngestConfig config = start()) {
            String cef = create(config, "CEF 종류", "{\"when\":[{\"contains\":\"CEF:\",\"within\":512}]}");
            config.logTypes().activate(cef, 1, Optional.empty(), ACTOR);
            String nine = create(config, "xtg 9999", "{\"format_of\":\"" + XTG + "\",\"kind_value\":\"9999\"}");
            config.logTypes().activate(nine, 1, Optional.empty(), ACTOR);
            Device fw = config.registry().create(TENANT, device("FW-L", NGFW,
                    LogTypeRequest.list(Optional.empty(), Optional.of(List.of(cef)))), ACTOR);
            assertEquals(List.of(XTG, cef), fw.effectiveLogTypeIds());
            assertEquals(LogTypeEntry.Via.DEVICE, fw.effectiveLogTypes().get(1).via());

            long ips = code("IPS");
            Device moved = config.registry().update(TENANT, fw.id(), new DeviceSpec(fw.name(), ips, 0, IdentMode.IP,
                    fw.match(), LogTypeRequest.keep(), Optional.empty(), true), ACTOR).after();
            assertEquals(List.of(cef), moved.logTypeIds(), "장비 유형을 바꿔도 장비에만 붙인 것은 남는다(IC-D39)");
            assertEquals(cef, moved.effectiveLogTypeIds().get(moved.effectiveLogTypeIds().size() - 1));

            // xtg 형식을 빌리는 유형은 IPS 목록에서 주인이 없다(R5-e) → 409.
            RegistryRejection orphan = assertThrows(RegistryRejection.class, () -> config.registry().update(TENANT,
                    fw.id(), new DeviceSpec(fw.name(), ips, 0, IdentMode.IP, fw.match(),
                            LogTypeRequest.list(Optional.empty(), Optional.of(List.of(cef, nine))), Optional.empty(), true),
                    ACTOR));
            assertEquals(RegistryRejection.Kind.SELECTION_CONFLICT, orphan.kind());

            assertEquals(RegistryRejection.Kind.INVALID, assertThrows(RegistryRejection.class,
                    () -> config.registry().create(TENANT, device("옛+새", NGFW, new LogTypeRequest(true,
                            Optional.of(XTG), Optional.empty(), Optional.of(List.of()))), ACTOR)).kind(),
                    "옛 칸과 새 칸을 함께 보내면 400");
            List<String> tooMany = new ArrayList<>();
            for (int i = 0; i < 9; i++) {
                tooMany.add("x" + i);
            }
            assertEquals(RegistryRejection.Kind.LIMIT_EXCEEDED, assertThrows(RegistryRejection.class,
                    () -> config.registry().create(TENANT, device("많음", NGFW,
                            LogTypeRequest.list(Optional.empty(), Optional.of(tooMany))), ACTOR)).kind());
            assertEquals(RegistryRejection.Kind.UNKNOWN_REFERENCE, assertThrows(RegistryRejection.class,
                    () -> config.registry().create(TENANT, device("없는 유형", NGFW,
                            LogTypeRequest.list(Optional.empty(), Optional.of(List.of("no-such")))), ACTOR)).kind());

            // 옛 칸(이관 중): 기본 아닌 유형 하나 → 장비 유형 목록을 쓰지 않음 + [그 유형].
            Device legacy = config.registry().create(TENANT, device("옛 칸", NGFW,
                    LogTypeRequest.legacy(Optional.of(cef))), ACTOR);
            assertEquals(List.of(cef), legacy.effectiveLogTypeIds());
            assertEquals(Optional.of(cef), legacy.logTypeId(), "응답의 옛 칸은 그 유형");
            Device legacyDefault = config.registry().create(TENANT, device("옛 칸 기본", NGFW,
                    LogTypeRequest.legacy(Optional.of(XTG))), ACTOR);
            assertTrue(legacyDefault.useDeviceTypeLogTypes());
            assertEquals(Optional.empty(), legacyDefault.logTypeId());
        }
    }
}
