package dev.clipsplatform.data.ingestconfig;

// 로그 유형 등록 (log-onboarding.yaml /api/v1/ingest/log-types*, ADR-0011 §9, 작업 H11).
//
// 상태 흐름은 J5 목 서버(web/mock-server/src/onboarding/store.ts)와 같다: 만들면 초안 1, 초안은 고칠 때마다 revision +1
// (다른 관리자와 겹치면 409), 적용 = 그 버전을 활성으로, 되돌리기 = 예전 버전을 다시 활성으로. 다른 점은 적용의 끝이다:
// 목은 시간이 지나면 applied가 되지만, 여기서는 적용하는 순간 활성판이 바뀌고 설정 리비전이 올라 스냅샷 log_types[]에
// 실린다. ingest가 그 리비전을 적용했다고 보고하면 applied, 컴파일에 실패했다고 보고하면 failed이고 앞 활성판으로 되돌린다
// (settle) — 실패한 묶음이 스냅샷에 남으면 그 뒤의 모든 설정 변경(장비·리스너)까지 ingest가 적용하지 못한다.
//
// 내장 로그 유형(origin builtin)은 콘텐츠 팩의 파서 정의다. 장비의 log_type_id가 파서 id를 가리키므로(IC-R6) 같은 단위로
// 보인다. 읽기만 한다 — 바꾸는 길은 콘텐츠 팩 릴리스다.

import dev.clipsplatform.data.ingestconfig.mapping.BundleConverter;
import dev.clipsplatform.data.ingestconfig.mapping.LogSamples;
import dev.clipsplatform.data.ingestconfig.mapping.MappingContent;
import dev.clipsplatform.data.ingestconfig.mapping.MappingDocument;
import dev.clipsplatform.data.ingestconfig.mapping.MappingValidator;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import dev.clipsplatform.device.registry.ConfigChangeLog;
import dev.clipsplatform.device.registry.DeviceRegistry;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import javax.sql.DataSource;

/** 로그 유형 서비스. 스레드 안전하다(상태는 DB와 불변 콘텐츠에만 있다). */
public final class LogTypes {

    private static final String VERSION_COLUMNS = "log_type_id, version, state, edit_revision, based_on_version,"
            + " mapping::text, samples::text, issues::text, created_at, created_by, comment";
    private static final String ACTIVATION_COLUMNS = "id, log_type_id, version, previous_version, kind, status,"
            + " config_revision, requested_at, applied_at, requested_by, comment, detail, attach_scope,"
            + " attach_device_type_code, attach_device_id";

    /** spec Activation.detail·comment 길이. */
    private static final int MAX_TEXT = 512;

    private final DataSource dataSource;
    private final ConfigChangeLog changeLog;
    private final MappingContent content;
    private final MappingValidator validator;
    private final BundleConverter converter;
    private final Clock clock;
    private final List<JsonObject> builtins;
    private final ContentPack pack;
    private final DeviceRegistry registry;
    private final SecureRandom random = new SecureRandom();

    /**
     * @param pack 콘텐츠 팩(기본 제공 묶음 — 붙인 곳·겹침 검사)
     * @param registry 장비 대장(장비에만 붙이기, 영향받는 유효 목록 찾기)
     */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP2", justification = "데이터 소스·서비스는 server 전체가 함께 쓰는 공유 객체다(스레드 안전). 복사할 수 있는 값이 아니다")
    public LogTypes(DataSource dataSource, ConfigChangeLog changeLog, MappingContent content, Clock clock,
            ContentPack pack, DeviceRegistry registry) {
        this.dataSource = dataSource;
        this.changeLog = changeLog;
        this.content = content;
        this.validator = new MappingValidator(content);
        this.converter = new BundleConverter(content);
        this.clock = clock;
        this.builtins = builtins(content);
        this.pack = pack;
        this.registry = registry;
    }

    /**
     * 적용할 때 붙일 곳(log-onboarding.yaml LogTypeAttach, ingest-config.md §4.14).
     *
     * @param scope 붙이는 곳
     * @param deviceTypeCode {@code DEVICE_TYPE}일 때만
     * @param deviceId {@code DEVICE}일 때만
     */
    public record Attach(Scope scope, Optional<Long> deviceTypeCode, Optional<Long> deviceId) {

        /** spec {@code scope}. */
        public enum Scope {
            DEVICE_TYPE("device_type"),
            DEVICE("device"),
            NONE("none");

            private final String wire;

            Scope(String wire) {
                this.wire = wire;
            }

            public String wire() {
                return wire;
            }

            static Optional<Scope> of(String wire) {
                for (Scope scope : values()) {
                    if (scope.wire.equals(wire)) {
                        return Optional.of(scope);
                    }
                }
                return Optional.empty();
            }
        }

        public Attach {
            boolean typeOk = (scope == Scope.DEVICE_TYPE) == deviceTypeCode.isPresent();
            boolean deviceOk = (scope == Scope.DEVICE) == deviceId.isPresent();
            if (!typeOk || !deviceOk) {
                throw new IllegalArgumentException("scope " + scope.wire + "에 맞는 칸만 준다");
            }
        }
    }

    public MappingContent content() {
        return content;
    }

    public MappingValidator validator() {
        return validator;
    }

    // --- 읽기 -------------------------------------------------------------------------------------------

    /**
     * 로그 유형 목록(내장 먼저, 그 뒤 사용자 등록을 ID 순으로).
     *
     * @param origin {@code builtin}·{@code custom}·빈 값
     * @param text 표시 이름·제품·로그 이름 부분 일치(대소문자 무시)
     */
    public List<JsonObject> list(Optional<String> origin, Optional<String> text) {
        List<JsonObject> all = Tx.read(dataSource, "로그 유형 목록", tx -> {
            Attachments attachments = attachments(tx);
            List<JsonObject> out = new ArrayList<>();
            if (origin.isEmpty() || "builtin".equals(origin.get())) {
                builtins.forEach(builtin -> out.add(attachments.decorate(builtin)));
            }
            if (origin.isEmpty() || "custom".equals(origin.get())) {
                for (Row row : rows(tx, Optional.empty(), false)) {
                    out.add(attachments.decorate(logType(row, summaryVersion(tx, row))));
                }
            }
            return out;
        });
        if (text.isEmpty()) {
            return all;
        }
        String needle = text.get().toLowerCase(Locale.ROOT);
        return all.stream().filter(t -> matches(t, needle)).toList();
    }

    /** {@code LogTypeDetail}. 없으면 빈 값. */
    public Optional<JsonObject> detail(String id) {
        Optional<JsonObject> builtin = builtin(id);
        if (builtin.isPresent()) {
            JsonObject decorated = Tx.read(dataSource, "로그 유형 조회", tx -> attachments(tx).decorate(builtin.get()));
            return Optional.of(JsonObject.builder().put("log_type", decorated)
                    .put("active", builtinVersion(builtin.get())).put("draft", Json.ofNull()).build());
        }
        return Tx.read(dataSource, "로그 유형 조회", tx -> detail(tx, id));
    }

    /**
     * 로그 유형마다 붙은 곳(spec LogType.attachments, IC-R29 "어디에 붙었나")과 종류 수(LogType.kinds). 요청 하나 안에서만 산다.
     */
    private final class Attachments {
        private final Map<String, java.util.Set<Long>> types = new LinkedHashMap<>();
        private final Map<String, List<Long>> devices = new LinkedHashMap<>();
        private final Map<String, Integer> counts = new LinkedHashMap<>();

        /** 내장 정의는 그 정의가 든 기본 제공 묶음의 붙은 곳을 보인다(장비 목록은 묶음 ID로 저장된다). */
        JsonObject decorate(JsonObject logType) {
            String id = text(logType, "id");
            boolean builtinType = "builtin".equals(text(logType, "origin"));
            String key = builtinType ? pack.bundleOf(id).map(ContentPack.BuiltinBundle::id).orElse(id) : id;
            Map<String, Json> members = new LinkedHashMap<>(logType.members());
            List<Json> codes = new ArrayList<>();
            types.getOrDefault(key, java.util.Set.of()).stream().sorted().forEach(code -> codes.add(Json.of(code)));
            List<Json> ids = new ArrayList<>();
            devices.getOrDefault(key, List.of()).forEach(device -> ids.add(Json.of(device)));
            members.put("attachments", JsonObject.builder()
                    .put("device_type_codes", new JsonArray(codes))
                    .put("device_ids", new JsonArray(ids))
                    .put("device_count", counts.getOrDefault(key, 0))
                    .build());
            // 사용자 유형은 종류 하나. 내장 정의는 그 정의가 다루는 모듈 수(묶음의 수는 정의들의 합이다).
            members.put("kinds", Json.of(builtinType
                    ? Modules.MODULES.stream().filter(m -> m.parserId().equals(id)).count() : 1L));
            return new JsonObject(members);
        }
    }

    private Attachments attachments(Connection tx) throws SQLException {
        LogTypeLists lists = LogTypeLists.load(tx, pack);
        Attachments out = new Attachments();
        for (DeviceType type : pack.deviceTypes().values()) {
            for (ContentPack.BuiltinBundle bundle : pack.bundlesOf(type.code())) {
                out.types.computeIfAbsent(bundle.id(), k -> new java.util.TreeSet<>()).add(type.code());
            }
        }
        LogTypeLists.attached(tx).forEach((code, ids) -> ids.forEach(id ->
                out.types.computeIfAbsent(id, k -> new java.util.TreeSet<>()).add(code)));
        for (dev.clipsplatform.device.registry.DeviceLogTypes device : registry.logTypeLists(tx, Optional.empty())) {
            device.logTypeIds().forEach(id -> out.devices.computeIfAbsent(id, k -> new ArrayList<>()).add(device.deviceId()));
            for (dev.clipsplatform.device.registry.LogTypeEntry entry : lists.device(device.deviceTypeCode(),
                    device.useDeviceTypeLogTypes(), device.logTypeIds())) {
                out.counts.merge(entry.logTypeId(), 1, Integer::sum);
            }
        }
        return out;
    }

    /** {@code VersionListResponse}(새 것부터). 없으면 빈 값. */
    public Optional<JsonObject> versions(String id) {
        Optional<JsonObject> builtin = builtin(id);
        if (builtin.isPresent()) {
            JsonObject version = builtinVersion(builtin.get());
            return Optional.of(JsonObject.builder().put("log_type_id", id)
                    .put("versions", new JsonArray(List.of(summary(version)))).build());
        }
        return Tx.read(dataSource, "버전 목록", tx -> {
            if (rows(tx, Optional.of(id), false).isEmpty()) {
                return Optional.<JsonObject>empty();
            }
            List<Json> items = new ArrayList<>();
            for (JsonObject version : versionRows(tx, id, "ORDER BY version DESC")) {
                items.add(summary(version));
            }
            return Optional.of(JsonObject.builder().put("log_type_id", id).put("versions", new JsonArray(items)).build());
        });
    }

    /** {@code MappingVersion} 하나. 없으면 빈 값. */
    public Optional<JsonObject> version(String id, int version) {
        Optional<JsonObject> builtin = builtin(id);
        if (builtin.isPresent()) {
            return version == 1 ? Optional.of(builtinVersion(builtin.get())) : Optional.empty();
        }
        return Tx.read(dataSource, "버전 조회", tx -> versionRow(tx, id, version, false));
    }

    /** {@code ActivationListResponse}(새 것부터). 없으면 빈 값. */
    public Optional<JsonObject> activations(String id) {
        if (builtin(id).isPresent()) {
            return Optional.of(JsonObject.builder().put("log_type_id", id).put("activations", new JsonArray(List.of()))
                    .build());
        }
        return Tx.read(dataSource, "적용 이력", tx -> {
            if (rows(tx, Optional.of(id), false).isEmpty()) {
                return Optional.<JsonObject>empty();
            }
            List<Json> items = new ArrayList<>();
            try (PreparedStatement statement = tx.prepareStatement("SELECT " + ACTIVATION_COLUMNS
                    + " FROM data.log_type_activation WHERE log_type_id = ? ORDER BY requested_at DESC, id DESC")) {
                statement.setString(1, id);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        items.add(activation(rows));
                    }
                }
            }
            return Optional.of(JsonObject.builder().put("log_type_id", id).put("activations", new JsonArray(items))
                    .build());
        });
    }

    // --- 쓰기 -------------------------------------------------------------------------------------------

    /**
     * 후보(또는 빈 손)에서 로그 유형을 만든다. 초안 1만 가진다 — 적용하기 전까지 ingest는 모른다.
     *
     * @throws ConfigRejection 409 그 후보에 이미 로그 유형이 있다
     */
    public JsonObject create(String displayName, Optional<String> candidateId, MappingDocument mapping,
            List<LogSamples.Sample> samples, Optional<String> comment, String actor) throws ConfigRejection {
        return Tx.write(dataSource, changeLog, "로그 유형 만들기", tx -> {
            if (candidateId.isPresent() && candidateTaken(tx, candidateId.get())) {
                throw new ConfigRejection(ConfigRejection.Kind.CONFLICT, "그 후보에는 이미 로그 유형이 있다");
            }
            String id = newId(tx, displayName);
            OffsetDateTime now = now();
            try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.log_type (id, display_name,"
                    + " candidate_id, draft_version, created_at, updated_at) VALUES (?, ?, ?, 1, ?, ?)")) {
                statement.setString(1, id);
                statement.setString(2, displayName);
                Tx.setText(statement, 3, candidateId);
                statement.setObject(4, now);
                statement.setObject(5, now);
                statement.executeUpdate();
            }
            insertVersion(tx, id, 1, 1, Optional.empty(), mapping, samples, comment, actor, now);
            // 만들기는 ingest가 볼 것을 바꾸지 않는다(초안만). 그래서 설정 리비전을 올리지 않는다.
            return new Tx.Committed<>(detail(tx, id).orElseThrow(), 0);
        });
    }

    /**
     * 초안을 만들거나 덮어쓴다. 오류가 있는 매핑도 저장한다(issues에 담는다).
     *
     * @param baseRevision 고치기 시작한 초안의 revision. 초안이 없을 때는 빈 값이어야 한다
     * @throws ConfigRejection 404 없다, 409 revision이 다르다·내장 로그 유형이다
     */
    public JsonObject saveDraft(String id, Optional<Integer> baseRevision, Optional<Integer> basedOn,
            MappingDocument mapping, List<LogSamples.Sample> samples, Optional<String> comment, String actor)
            throws ConfigRejection {
        rejectBuiltin(id);
        return Tx.write(dataSource, changeLog, "초안 저장", tx -> {
            Row row = rowForUpdate(tx, id);
            OffsetDateTime now = now();
            Optional<JsonObject> draft = row.draftVersion().isPresent()
                    ? versionRow(tx, id, row.draftVersion().get(), true) : Optional.empty();
            if (draft.isPresent()) {
                int revision = (int) number(draft.get(), "revision");
                if (baseRevision.isEmpty() || baseRevision.get() != revision) {
                    throw new ConfigRejection(ConfigRejection.Kind.CONFLICT, "초안이 revision " + revision
                            + "으로 바뀌었다. 다시 불러온 뒤 고친다");
                }
                try (PreparedStatement statement = tx.prepareStatement("UPDATE data.log_type_version SET"
                        + " edit_revision = edit_revision + 1, mapping = ?::jsonb, samples = ?::jsonb, issues = ?::jsonb,"
                        + " created_at = ?, comment = coalesce(?, comment) WHERE log_type_id = ? AND version = ?")) {
                    statement.setString(1, mapping.json().toJson());
                    statement.setString(2, LogSamples.toJson(samples).toJson());
                    statement.setString(3, issues(validator.validate(mapping)).toJson());
                    statement.setObject(4, now);
                    Tx.setText(statement, 5, comment.map(LogTypes::clip));
                    statement.setString(6, id);
                    statement.setInt(7, row.draftVersion().orElseThrow());
                    statement.executeUpdate();
                }
                touch(tx, id, row.draftVersion(), now);
                return new Tx.Committed<>(versionRow(tx, id, row.draftVersion().orElseThrow(), false).orElseThrow(), 0);
            }
            if (baseRevision.isPresent()) {
                throw new ConfigRejection(ConfigRejection.Kind.CONFLICT, "초안이 없다. base_revision은 null이다");
            }
            int next = maxVersion(tx, id) + 1;
            insertVersion(tx, id, next, 1, basedOn.or(row::activeVersion), mapping, samples, comment, actor, now);
            touch(tx, id, Optional.of(next), now);
            return new Tx.Committed<>(versionRow(tx, id, next, false).orElseThrow(), 0);
        });
    }

    /** 초안을 버린다. 멱등이다. 활성 버전은 그대로다. @throws ConfigRejection 404 없다 */
    public void discardDraft(String id) throws ConfigRejection {
        rejectBuiltin(id);
        Tx.write(dataSource, changeLog, "초안 버리기", tx -> {
            Row row = rowForUpdate(tx, id);
            if (row.draftVersion().isPresent()) {
                try (PreparedStatement statement = tx.prepareStatement(
                        "DELETE FROM data.log_type_version WHERE log_type_id = ? AND version = ? AND state = 'draft'")) {
                    statement.setString(1, id);
                    statement.setInt(2, row.draftVersion().get());
                    statement.executeUpdate();
                }
                touch(tx, id, Optional.empty(), now());
            }
            return new Tx.Committed<>(Boolean.TRUE, 0);
        });
    }

    /**
     * 버전을 적용한다(초안이면 적용, inactive면 되돌리기). 활성판을 바꾸고 묶음을 만들어 저장하고 설정 리비전을 올린다 —
     * 스냅샷 log_types[]로 ingest에 간다. 결과는 {@code pending}이고 {@link #settle}이 ingest 보고로 끝낸다.
     *
     * @throws ConfigRejection 404 없다, 409 진행 중인 적용·이미 활성·내장, 422 매핑 오류(항목마다 위치)
     */
    public JsonObject activate(String id, int version, Optional<String> comment, String actor) throws ConfigRejection {
        return activate(id, version, comment, Optional.empty(), 0, actor);
    }

    /**
     * 버전을 적용하고 붙일 곳에 붙인다(IC-R25): 적용·붙이기·설정 리비전 +1이 <b>한 트랜잭션</b>이다 — 새 판과 붙인 목록이 같은 스냅샷으로
     * ingest에 간다. 붙이기 전에, 이 유형이 든(또는 들게 될) 유효 목록마다 새 판의 고르기 키로 §4.12 R5를 본다. 이미 붙은 곳도 본다 —
     * 새 판이 키를 바꿨을 수 있다(§4.14 되돌리기). 하나라도 어긋나면 적용도 하지 않는다(활성판 그대로).
     *
     * @param attach 붙일 곳. 비거나 {@code NONE}이면 붙이지 않는다(옛 동작, IC-Q41)
     * @param tenantId 호출자 테넌트(장비에만 붙일 때 장비를 찾는 범위, ADR-0002)
     * @throws ConfigRejection 400 되돌리기에 붙일 곳, 404, 409 진행 중·이미 활성·내장·겹침({@code SELECTION_CONFLICT}),
     *     422 매핑 오류·모르는 붙일 곳({@code UNKNOWN_REFERENCE})·상한({@code LIMIT_EXCEEDED})
     */
    public JsonObject activate(String id, int version, Optional<String> comment, Optional<Attach> attach, long tenantId,
            String actor) throws ConfigRejection {
        rejectBuiltin(id);
        Optional<Attach> target = attach.filter(a -> a.scope() != Attach.Scope.NONE);
        return Tx.write(dataSource, changeLog, "매핑 적용", tx -> {
            Row row = rowForUpdate(tx, id);
            JsonObject versionDoc = versionRow(tx, id, version, true)
                    .orElseThrow(() -> new ConfigRejection(ConfigRejection.Kind.NOT_FOUND, "그 버전이 없다"));
            if (hasPending(tx, id)) {
                throw new ConfigRejection(ConfigRejection.Kind.CONFLICT, "이 로그 유형에 진행 중인 적용이 있다");
            }
            String state = text(versionDoc, "state");
            if ("active".equals(state)) {
                throw new ConfigRejection(ConfigRejection.Kind.CONFLICT, "버전 " + version + "은 이미 활성이다");
            }
            if (target.isPresent() && !"draft".equals(state)) {
                // spec: 되돌리기(inactive 판)에서는 attach를 받지 않는다 — 붙인 곳은 그대로다.
                throw new ConfigRejection(ConfigRejection.Kind.INVALID, "되돌리기에는 붙일 곳(attach)을 주지 않는다",
                        List.of(ConfigRejection.Item.at("/attach", "되돌리기(inactive 판)에서는 받지 않는다")));
            }
            MappingDocument mapping = mapping(versionDoc);
            List<MappingValidator.Issue> errors = validator.validate(mapping).stream()
                    .filter(MappingValidator.Issue::error).toList();
            if (!errors.isEmpty()) {
                List<ConfigRejection.Item> items = new ArrayList<>();
                errors.stream().limit(100).forEach(e -> items.add(ConfigRejection.Item.at(e.pointer(), e.message())));
                throw new ConfigRejection(ConfigRejection.Kind.MAPPING_INVALID, "오류 " + errors.size() + "건", items);
            }
            long moduleId = row.moduleId().isPresent() ? row.moduleId().get() : nextModuleId(tx);
            Map<String, long[]> ledger = allocateFields(tx, id, moduleId, mapping);
            JsonObject bundle;
            try {
                bundle = converter.convert(id, version, mapping, new BundleConverter.Ids(moduleId, ledger));
            } catch (BundleConverter.ConversionException e) {
                // 검사를 통과한 문서는 변환된다. 여기 오면 검사와 변환이 어긋난 결함이다 — 적용을 거절한다.
                throw new ConfigRejection(ConfigRejection.Kind.MAPPING_INVALID, "묶음으로 바꿀 수 없다: " + e.getMessage());
            }
            LogTypeLists lists = LogTypeLists.load(tx, pack).withActive(id, row.displayName(), mapping.selection());
            Planned planned = planAttach(tx, lists, id, target, tenantId);
            checkAffected(tx, planned, id, target, mapping);
            long revision = changeLog.record(tx, actor, "로그 유형 " + id + " 버전 " + version + " 적용"
                    + target.map(a -> " + 붙이기(" + a.scope().wire() + ")").orElse(""));
            OffsetDateTime now = now();
            setStates(tx, id, Optional.of(version), row.activeVersion());
            writeAttach(tx, id, target, planned, tenantId, revision, actor);
            try (PreparedStatement statement = tx.prepareStatement(
                    "UPDATE data.log_type_version SET bundle = ?::jsonb WHERE log_type_id = ? AND version = ?")) {
                statement.setString(1, bundle.toJson());
                statement.setString(2, id);
                statement.setInt(3, version);
                statement.executeUpdate();
            }
            try (PreparedStatement statement = tx.prepareStatement("UPDATE data.log_type SET module_id = ?,"
                    + " active_version = ?, draft_version = CASE WHEN draft_version = ? THEN NULL ELSE draft_version END,"
                    + " updated_at = ? WHERE id = ?")) {
                statement.setLong(1, moduleId);
                statement.setInt(2, version);
                statement.setInt(3, version);
                statement.setObject(4, now);
                statement.setString(5, id);
                statement.executeUpdate();
            }
            String activationId = "act-" + HexFormat.of().formatHex(randomBytes());
            try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.log_type_activation ("
                    + ACTIVATION_COLUMNS + ") VALUES (?, ?, ?, ?, ?, 'pending', ?, ?, NULL, ?, ?, NULL, ?, ?, ?)")) {
                statement.setString(1, activationId);
                statement.setString(2, id);
                statement.setInt(3, version);
                setInt(statement, 4, row.activeVersion());
                statement.setString(5, "draft".equals(state) ? "activate" : "rollback");
                statement.setLong(6, revision);
                statement.setObject(7, now);
                statement.setString(8, actor);
                Tx.setText(statement, 9, comment.map(LogTypes::clip));
                Tx.setText(statement, 10, target.map(a -> a.scope().wire()));
                setLong(statement, 11, target.flatMap(Attach::deviceTypeCode));
                setLong(statement, 12, target.flatMap(Attach::deviceId));
                statement.executeUpdate();
            }
            return new Tx.Committed<>(activationById(tx, activationId), revision);
        });
    }

    /**
     * 진행 중인 적용을 ingest 상태로 끝낸다.
     *
     * <ul>
     *   <li>applied: 상태를 아는 ingest가 하나 이상이고 모두 그 리비전 이상을 적용했다</li>
     *   <li>failed: 어느 ingest가 그 리비전 이상을 시도해 실패했고 아직 그 아래로 돈다. 활성판을 앞 버전으로 되돌리고
     *       리비전을 올린다 — 고친 스냅샷을 ingest가 받는다(IC-N9)</li>
     * </ul>
     *
     * @param ingests ingest마다의 적용 상태(보고·지표 중 늦은 것)
     * @param actor 되돌림을 리비전 기록에 남길 이름
     * @throws ConfigStorageException DB 실패
     */
    public void settle(List<ApplyReports.IngestState> ingests, String actor) {
        List<ApplyReports.Observation> known = ingests.stream().flatMap(s -> s.latest().stream()).toList();
        if (known.isEmpty()) {
            return;
        }
        try {
            Tx.write(dataSource, changeLog, "적용 결과 반영", tx -> {
                long revision = 0;
                for (Pending pending : pendings(tx)) {
                    Optional<ApplyReports.Observation> failed = known.stream()
                            .filter(o -> o.failed().orElse(false) && o.appliedRevision() < pending.configRevision()
                                    && o.attemptedRevision().filter(a -> a >= pending.configRevision()).isPresent())
                            .findFirst();
                    if (failed.isPresent()) {
                        revision = Math.max(revision, rollBack(tx, pending, failed.get().error(), actor));
                    } else if (known.stream().allMatch(o -> o.appliedRevision() >= pending.configRevision())) {
                        finish(tx, pending.id(), "applied", Optional.empty());
                    }
                }
                return new Tx.Committed<>(Boolean.TRUE, revision);
            });
        } catch (ConfigRejection e) {
            // 위 일은 거절을 만들지 않는다. 생기면 코드 결함이다.
            throw new IllegalStateException("적용 결과 반영이 거절을 만들었다", e);
        }
    }

    // --- 내부 -------------------------------------------------------------------------------------------

    private record Row(String id, String displayName, Optional<Long> moduleId, Optional<String> candidateId,
            Optional<Integer> activeVersion, Optional<Integer> draftVersion, Instant updatedAt) {
    }

    private record Pending(String id, String logTypeId, int version, Optional<Integer> previousVersion,
            long configRevision) {
    }

    private long rollBack(Connection tx, Pending pending, Optional<String> error, String actor) throws SQLException {
        finish(tx, pending.id(), "failed", Optional.of(error.orElse("ingest가 이 리비전을 적용하지 못했다")));
        Optional<Row> row = lockedRow(tx, pending.logTypeId());
        if (row.isEmpty() || row.get().activeVersion().filter(v -> v == pending.version()).isEmpty()) {
            return 0;
        }
        setStates(tx, pending.logTypeId(), pending.previousVersion(), Optional.of(pending.version()));
        try (PreparedStatement statement = tx.prepareStatement(
                "UPDATE data.log_type SET active_version = ?, updated_at = ? WHERE id = ?")) {
            setInt(statement, 1, pending.previousVersion());
            statement.setObject(2, now());
            statement.setString(3, pending.logTypeId());
            statement.executeUpdate();
        }
        return changeLog.record(tx, actor, "로그 유형 " + pending.logTypeId() + " 적용 실패로 버전 "
                + pending.previousVersion().map(String::valueOf).orElse("없음") + "으로 되돌림");
    }

    /** 활성판을 바꾼다: 새 활성 → active, 예전 활성 → inactive. */
    private static void setStates(Connection tx, String id, Optional<Integer> active, Optional<Integer> previous)
            throws SQLException {
        if (previous.isPresent()) {
            try (PreparedStatement statement = tx.prepareStatement("UPDATE data.log_type_version SET state = 'inactive'"
                    + " WHERE log_type_id = ? AND version = ?")) {
                statement.setString(1, id);
                statement.setInt(2, previous.get());
                statement.executeUpdate();
            }
        }
        if (active.isPresent()) {
            try (PreparedStatement statement = tx.prepareStatement("UPDATE data.log_type_version SET state = 'active'"
                    + " WHERE log_type_id = ? AND version = ?")) {
                statement.setString(1, id);
                statement.setInt(2, active.get());
                statement.executeUpdate();
            }
        }
    }

    private void finish(Connection tx, String activationId, String status, Optional<String> detail)
            throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("UPDATE data.log_type_activation SET status = ?,"
                + " applied_at = ?, detail = ? WHERE id = ? AND status = 'pending'")) {
            statement.setString(1, status);
            if ("applied".equals(status)) {
                statement.setObject(2, now());
            } else {
                statement.setNull(2, Types.TIMESTAMP_WITH_TIMEZONE);
            }
            Tx.setText(statement, 3, detail.map(LogTypes::clip));
            statement.setString(4, activationId);
            statement.executeUpdate();
        }
    }

    private static List<Pending> pendings(Connection tx) throws SQLException {
        List<Pending> out = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT id, log_type_id, version, previous_version,"
                + " config_revision FROM data.log_type_activation WHERE status = 'pending' ORDER BY config_revision");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                int previous = rows.getInt(4);
                Optional<Integer> previousVersion = rows.wasNull() ? Optional.empty() : Optional.of(previous);
                out.add(new Pending(rows.getString(1), rows.getString(2), rows.getInt(3), previousVersion,
                        rows.getLong(5)));
            }
        }
        return out;
    }

    private static boolean hasPending(Connection tx, String id) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT 1 FROM data.log_type_activation WHERE log_type_id = ? AND status = 'pending'")) {
            statement.setString(1, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    /**
     * 칸 번호를 발급한다(없는 칸만). 블록 [base, base+999]에서 원래 이름은 base+k, raw는 base+500+k.
     *
     * @throws ConfigRejection 칸이 500개를 넘는다(블록이 찼다)
     */
    private static Map<String, long[]> allocateFields(Connection tx, String id, long moduleId, MappingDocument mapping)
            throws SQLException, ConfigRejection {
        Map<String, long[]> ledger = new LinkedHashMap<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT column_name, field_id, raw_field_id"
                + " FROM data.log_type_field WHERE log_type_id = ? ORDER BY field_id")) {
            statement.setString(1, id);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    ledger.put(rows.getString(1), new long[] {rows.getLong(2), rows.getLong(3)});
                }
            }
        }
        long base = BundleConverter.Ids.blockBase(moduleId);
        long half = BundleConverter.FIELD_BLOCK_SIZE / 2;
        for (String column : BundleConverter.missingColumns(mapping, ledger)) {
            long k = ledger.size();
            if (k >= half) {
                throw new ConfigRejection(ConfigRejection.Kind.MAPPING_INVALID,
                        "이 로그 유형의 칸 번호 블록이 찼다(버전을 거치며 칸 " + half + "개)");
            }
            long[] pair = {base + k, base + half + k};
            try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.log_type_field"
                    + " (log_type_id, column_name, field_id, raw_field_id) VALUES (?, ?, ?, ?)")) {
                statement.setString(1, id);
                statement.setString(2, column);
                statement.setLong(3, pair[0]);
                statement.setLong(4, pair[1]);
                statement.executeUpdate();
            }
            ledger.put(column, pair);
        }
        return ledger;
    }

    private static long nextModuleId(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT max(module_id) FROM data.log_type");
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            long max = rows.getLong(1);
            return rows.wasNull() ? BundleConverter.USER_ID_FROM : max + 1;
        }
    }

    /** {@code custom-<이름 조각>}. 겹치면 -2, -3…(목 서버 newLogTypeId와 같은 규칙). */
    private static String newId(Connection tx, String displayName) throws SQLException {
        String base = displayName.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]+", "-").replaceAll("^-+|-+$", "");
        base = base.length() > 48 ? base.substring(0, 48) : base;
        String stem = "custom-" + (base.isEmpty() ? "log-type" : base);
        String id = stem;
        for (int n = 2; exists(tx, id) || isBuiltinId(id); n++) {
            id = stem + "-" + n;
        }
        return id;
    }

    private static boolean isBuiltinId(String id) {
        return Parsers.PARSERS.stream().anyMatch(p -> p.id().equals(id));
    }

    private static boolean exists(Connection tx, String id) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT 1 FROM data.log_type WHERE id = ?")) {
            statement.setString(1, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private static boolean candidateTaken(Connection tx, String candidateId) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT 1 FROM data.log_type WHERE candidate_id = ?")) {
            statement.setString(1, candidateId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private void insertVersion(Connection tx, String id, int version, int revision, Optional<Integer> basedOn,
            MappingDocument mapping, List<LogSamples.Sample> samples, Optional<String> comment, String actor,
            OffsetDateTime now) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.log_type_version (log_type_id,"
                + " version, state, edit_revision, based_on_version, mapping, samples, issues, created_at, created_by,"
                + " comment) VALUES (?, ?, 'draft', ?, ?, ?::jsonb, ?::jsonb, ?::jsonb, ?, ?, ?)")) {
            statement.setString(1, id);
            statement.setInt(2, version);
            statement.setInt(3, revision);
            setInt(statement, 4, basedOn);
            statement.setString(5, mapping.json().toJson());
            statement.setString(6, LogSamples.toJson(samples).toJson());
            statement.setString(7, issues(validator.validate(mapping)).toJson());
            statement.setObject(8, now);
            statement.setString(9, actor);
            Tx.setText(statement, 10, comment.map(LogTypes::clip));
            statement.executeUpdate();
        }
    }

    private static void touch(Connection tx, String id, Optional<Integer> draftVersion, OffsetDateTime now)
            throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "UPDATE data.log_type SET draft_version = ?, updated_at = ? WHERE id = ?")) {
            setInt(statement, 1, draftVersion);
            statement.setObject(2, now);
            statement.setString(3, id);
            statement.executeUpdate();
        }
    }

    private static int maxVersion(Connection tx, String id) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT coalesce(max(version), 0) FROM data.log_type_version WHERE log_type_id = ?")) {
            statement.setString(1, id);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return rows.getInt(1);
            }
        }
    }

    private Optional<JsonObject> detail(Connection tx, String id) throws SQLException {
        List<Row> rows = rows(tx, Optional.of(id), false);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        Row row = rows.get(0);
        Optional<JsonObject> active = row.activeVersion().isPresent()
                ? versionRow(tx, id, row.activeVersion().get(), false) : Optional.empty();
        Optional<JsonObject> draft = row.draftVersion().isPresent()
                ? versionRow(tx, id, row.draftVersion().get(), false) : Optional.empty();
        return Optional.of(JsonObject.builder().put("log_type", attachments(tx).decorate(logType(row, active.or(() -> draft))))
                .put("active", active.map(v -> (Json) v).orElse(Json.ofNull()))
                .put("draft", draft.map(v -> (Json) v).orElse(Json.ofNull())).build());
    }

    private Row rowForUpdate(Connection tx, String id) throws SQLException, ConfigRejection {
        return lockedRow(tx, id)
                .orElseThrow(() -> new ConfigRejection(ConfigRejection.Kind.NOT_FOUND, "그런 로그 유형이 없다"));
    }

    private static Optional<Row> lockedRow(Connection tx, String id) throws SQLException {
        List<Row> rows = rows(tx, Optional.of(id), true);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private static List<Row> rows(Connection tx, Optional<String> id, boolean forUpdate) throws SQLException {
        String sql = "SELECT id, display_name, module_id, candidate_id, active_version, draft_version, updated_at"
                + " FROM data.log_type" + (id.isPresent() ? " WHERE id = ?" : "") + " ORDER BY id"
                + (forUpdate ? " FOR UPDATE" : "");
        List<Row> out = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement(sql)) {
            if (id.isPresent()) {
                statement.setString(1, id.get());
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    long module = rows.getLong(3);
                    Optional<Long> moduleId = rows.wasNull() ? Optional.empty() : Optional.of(module);
                    int active = rows.getInt(5);
                    Optional<Integer> activeVersion = rows.wasNull() ? Optional.empty() : Optional.of(active);
                    int draft = rows.getInt(6);
                    Optional<Integer> draftVersion = rows.wasNull() ? Optional.empty() : Optional.of(draft);
                    out.add(new Row(rows.getString(1), rows.getString(2), moduleId,
                            Optional.ofNullable(rows.getString(4)), activeVersion, draftVersion,
                            rows.getObject(7, OffsetDateTime.class).toInstant()));
                }
            }
        }
        return out;
    }

    /** 목록의 요약 칸을 채울 버전: 활성, 없으면 초안. */
    private Optional<JsonObject> summaryVersion(Connection tx, Row row) throws SQLException {
        Optional<Integer> version = row.activeVersion().or(row::draftVersion);
        return version.isPresent() ? versionRow(tx, row.id(), version.get(), false) : Optional.empty();
    }

    private Optional<JsonObject> versionRow(Connection tx, String id, int version, boolean forUpdate)
            throws SQLException {
        List<JsonObject> rows = versionRows(tx, id, "AND version = ?" + (forUpdate ? " FOR UPDATE" : ""), version);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.get(0));
    }

    private List<JsonObject> versionRows(Connection tx, String id, String tail) throws SQLException {
        return versionRows(tx, id, tail, -1);
    }

    /** {@code tail}은 이 클래스가 정한 조각뿐이다(입력이 아니다). 값은 바인딩한다. */
    private static List<JsonObject> versionRows(Connection tx, String id, String tail, int version)
            throws SQLException {
        List<JsonObject> out = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT " + VERSION_COLUMNS
                + " FROM data.log_type_version WHERE log_type_id = ? " + tail)) {
            statement.setString(1, id);
            if (version >= 0) {
                statement.setInt(2, version);
            }
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    int based = rows.getInt(5);
                    Json basedOn = rows.wasNull() ? Json.ofNull() : Json.of(based);
                    out.add(JsonObject.builder()
                            .put("log_type_id", rows.getString(1))
                            .put("version", rows.getInt(2))
                            .put("state", rows.getString(3))
                            .put("revision", rows.getInt(4))
                            .put("based_on_version", basedOn)
                            .put("mapping", parse(rows.getString(6)))
                            .put("samples", parse(rows.getString(7)))
                            .put("issues", parse(rows.getString(8)))
                            .put("created_at", rows.getObject(9, OffsetDateTime.class).toInstant().toString())
                            .put("created_by", rows.getString(10))
                            .put("comment", Optional.ofNullable(rows.getString(11)).map(Json::of).orElse(Json.ofNull()))
                            .build());
                }
            }
        }
        return out;
    }

    private static JsonObject activationById(Connection tx, String activationId) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT " + ACTIVATION_COLUMNS
                + " FROM data.log_type_activation WHERE id = ?")) {
            statement.setString(1, activationId);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return activation(rows);
            }
        }
    }

    private static JsonObject activation(ResultSet rows) throws SQLException {
        int previous = rows.getInt(4);
        Json previousVersion = rows.wasNull() ? Json.ofNull() : Json.of(previous);
        OffsetDateTime appliedAt = rows.getObject(9, OffsetDateTime.class);
        JsonObject out = JsonObject.builder()
                .put("id", rows.getString(1))
                .put("log_type_id", rows.getString(2))
                .put("version", rows.getInt(3))
                .put("previous_version", previousVersion)
                .put("kind", rows.getString(5))
                .put("status", rows.getString(6))
                .put("requested_at", rows.getObject(8, OffsetDateTime.class).toInstant().toString())
                .put("applied_at", appliedAt == null ? Json.ofNull() : Json.of(appliedAt.toInstant().toString()))
                .put("requested_by", rows.getString(10))
                .put("comment", Optional.ofNullable(rows.getString(11)).map(Json::of).orElse(Json.ofNull()))
                .put("detail", Optional.ofNullable(rows.getString(12)).map(Json::of).orElse(Json.ofNull()))
                .build();
        String scope = rows.getString(13);
        if (scope == null) {
            // spec Activation.attach: 붙이지 않았으면 생략.
            return out;
        }
        JsonObject.Builder attach = JsonObject.builder().put("scope", scope);
        long code = rows.getLong(14);
        if (!rows.wasNull()) {
            attach.put("device_type_code", code);
        }
        long device = rows.getLong(15);
        if (!rows.wasNull()) {
            attach.put("device_id", device);
        }
        Map<String, Json> members = new LinkedHashMap<>(out.members());
        members.put("attach", attach.build());
        return new JsonObject(members);
    }

    // --- 붙이기 (v3, ingest-config.md §4.14) ----------------------------------------------------------------

    /**
     * 붙인 뒤의 모습.
     *
     * @param lists 붙인 뒤의 목록 표(새 판이 활성인 것으로 본다)
     * @param device 장비에만 붙일 때 그 장비의 붙인 뒤 목록 칸
     */
    private record Planned(LogTypeLists lists, Optional<dev.clipsplatform.device.registry.DeviceLogTypes> device) {
    }

    /**
     * 붙일 곳을 확인하고 붙인 뒤의 표를 만든다(아직 쓰지 않는다).
     *
     * @throws ConfigRejection 422 없는(폐기된) 장비 유형·없는(삭제된) 장비, 상한
     */
    private Planned planAttach(Connection tx, LogTypeLists lists, String id, Optional<Attach> target, long tenantId)
            throws SQLException, ConfigRejection {
        if (target.isEmpty()) {
            return new Planned(lists, Optional.empty());
        }
        Attach attach = target.get();
        if (attach.scope() == Attach.Scope.DEVICE_TYPE) {
            long code = attach.deviceTypeCode().orElseThrow();
            boolean live = code <= ContentPack.MAX_BUILTIN_CODE
                    ? Optional.ofNullable(pack.deviceTypes().get(code)).filter(t -> !t.retired()).isPresent()
                    : DeviceTypes.custom(tx).stream().anyMatch(t -> t.code() == code && !t.retired());
            if (!live) {
                throw new ConfigRejection(ConfigRejection.Kind.UNKNOWN_REFERENCE, "붙일 장비 유형이 없거나 폐기됐다",
                        List.of(ConfigRejection.Item.at("/attach/device_type_code", "없거나 폐기된 장비 유형이다")));
            }
            List<String> next = new ArrayList<>(lists.attachedTo(code));
            if (!next.contains(id)) {
                next.add(id);
            }
            DeviceTypes.attachable(lists, next, "/attach");
            return new Planned(lists.withAttached(code, next), Optional.empty());
        }
        dev.clipsplatform.device.registry.DeviceLogTypes current;
        try {
            current = registry.logTypeListForUpdate(tx, tenantId, attach.deviceId().orElseThrow());
        } catch (dev.clipsplatform.device.registry.RegistryRejection e) {
            throw new ConfigRejection(ConfigRejection.Kind.UNKNOWN_REFERENCE, "붙일 장비가 없거나 삭제됐다",
                    List.of(ConfigRejection.Item.at("/attach/device_id", "없거나 삭제된 장비다")));
        }
        List<String> next = new ArrayList<>(current.logTypeIds());
        if (!next.contains(id)) {
            next.add(id);
        }
        if (next.size() > DeviceRegistry.MAX_DEVICE_LOG_TYPES) {
            throw new ConfigRejection(ConfigRejection.Kind.LIMIT_EXCEEDED, "장비에만 붙인 로그 유형은 "
                    + DeviceRegistry.MAX_DEVICE_LOG_TYPES + "개까지다(IC-N17)");
        }
        return new Planned(lists, Optional.of(new dev.clipsplatform.device.registry.DeviceLogTypes(current.deviceId(),
                current.tenantId(), current.deviceTypeCode(), current.useDeviceTypeLogTypes(), next)));
    }

    /**
     * 이 유형이 든 유효 목록마다 §4.12 R5(IC-R31): 붙인 뒤의 모든 장비 목록과, 이 유형을 붙인 장비 유형 목록 자체. 같은 목록은 한 번만 본다.
     * 상한도 겹침으로 알린다(spec: 적용의 거절은 {@code 409 data.ingest.selection-conflict}).
     *
     * @throws ConfigRejection {@code SELECTION_CONFLICT}
     */
    private void checkAffected(Connection tx, Planned planned, String id, Optional<Attach> target,
            MappingDocument mapping) throws SQLException, ConfigRejection {
        LogTypeLists lists = planned.lists();
        Map<List<String>, String> distinct = new LinkedHashMap<>();
        Map<Long, List<String>> attached = new LinkedHashMap<>();
        for (DeviceType type : pack.deviceTypes().values()) {
            attached.put(type.code(), lists.attachedTo(type.code()));
        }
        for (DeviceType type : DeviceTypes.custom(tx)) {
            attached.put(type.code(), lists.attachedTo(type.code()));
        }
        attached.forEach((code, ids) -> {
            if (ids.contains(id)) {
                distinct.putIfAbsent(ids(lists.device(code, true, List.of())), "장비 유형 " + code + " 목록");
            }
        });
        for (dev.clipsplatform.device.registry.DeviceLogTypes device : registry.logTypeLists(tx, Optional.empty())) {
            List<String> deviceOnly = planned.device().filter(d -> d.deviceId() == device.deviceId())
                    .map(dev.clipsplatform.device.registry.DeviceLogTypes::logTypeIds).orElse(device.logTypeIds());
            List<String> effective = ids(lists.device(device.deviceTypeCode(), device.useDeviceTypeLogTypes(), deviceOnly));
            if (effective.contains(id)) {
                distinct.putIfAbsent(effective, "장비 " + device.deviceId());
            }
        }
        List<dev.clipsplatform.device.registry.SelectionIssue> issues = new ArrayList<>();
        distinct.forEach((ids, where) -> lists.issues(ids, Map.of(id, mapping.selection()))
                .forEach(issue -> issues.add(issue.in(where))));
        if (!issues.isEmpty()) {
            List<ConfigRejection.Item> items = new ArrayList<>();
            issues.stream().limit(100).forEach(issue -> items.add(ConfigRejection.Item.at(
                    target.isPresent() ? "/attach" : "/version", issue.reason())));
            throw new ConfigRejection(ConfigRejection.Kind.SELECTION_CONFLICT,
                    "이 판을 적용하면 로그 유형 목록이 줄마다 고르는 규칙(ingest-config.md §4.12 R5)과 겹친다 — 적용하지 않았다", items);
        }
    }

    private static List<String> ids(List<dev.clipsplatform.device.registry.LogTypeEntry> entries) {
        return entries.stream().map(dev.clipsplatform.device.registry.LogTypeEntry::logTypeId).toList();
    }

    /** 붙인 곳을 쓴다(같은 트랜잭션, 같은 리비전). */
    private void writeAttach(Connection tx, String id, Optional<Attach> target, Planned planned, long tenantId,
            long revision, String actor) throws SQLException, ConfigRejection {
        if (target.isEmpty()) {
            return;
        }
        Attach attach = target.get();
        if (attach.scope() == Attach.Scope.DEVICE_TYPE) {
            long code = attach.deviceTypeCode().orElseThrow();
            DeviceTypes.writeAttached(tx, code, planned.lists().attachedTo(code), actor, clock);
            if (code > ContentPack.MAX_BUILTIN_CODE) {
                try (PreparedStatement statement = tx.prepareStatement(
                        "UPDATE data.device_type SET revision = ? WHERE code = ?")) {
                    statement.setLong(1, revision);
                    statement.setLong(2, code);
                    statement.executeUpdate();
                }
            }
            return;
        }
        try {
            registry.attachLogType(tx, tenantId, attach.deviceId().orElseThrow(), id, revision);
        } catch (dev.clipsplatform.device.registry.RegistryRejection e) {
            // planAttach가 같은 잠금 안에서 이미 봤다. 여기 오면 검사와 쓰기가 어긋난 결함이다.
            throw new ConfigRejection(ConfigRejection.Kind.UNKNOWN_REFERENCE, "붙일 장비를 쓸 수 없다: " + e.getMessage());
        }
    }

    private static void setLong(PreparedStatement statement, int index, Optional<Long> value) throws SQLException {
        if (value.isPresent()) {
            statement.setLong(index, value.get());
        } else {
            statement.setNull(index, Types.BIGINT);
        }
    }

    /** spec LogType. 요약 칸(출처·class·형식)은 활성(없으면 초안) 매핑에서 온다. */
    private JsonObject logType(Row row, Optional<JsonObject> version) {
        JsonObject mapping = version.flatMap(v -> v.find("mapping")).filter(JsonObject.class::isInstance)
                .map(JsonObject.class::cast).orElse(new JsonObject(Map.of()));
        long classUid = mapping.find("event_class").filter(JsonObject.class::isInstance)
                .flatMap(e -> ((JsonObject) e).find("class_uid")).filter(JsonNumber.class::isInstance)
                .map(n -> ((JsonNumber) n).longValue()).orElse(0L);
        return JsonObject.builder()
                .put("id", row.id())
                .put("display_name", row.displayName())
                .put("origin", "custom")
                .put("module_id", row.moduleId().map(Json::of).orElse(Json.ofNull()))
                .put("source", mapping.find("source").orElse(JsonObject.builder().put("vendor_name", "-")
                        .put("product_name", "-").put("log_name", Json.ofNull()).put("event_code_from", Json.ofNull())
                        .build()))
                .put("class_uid", classUid)
                .put("class_name", content.ocsfClass(classUid).map(MappingContent.OcsfClass::name)
                        .orElse(String.valueOf(classUid)))
                .put("format", mapping.find("format").orElse(Json.of("unknown")))
                .put("active_version", row.activeVersion().map(v -> Json.of(v)).orElse(Json.ofNull()))
                .put("draft_version", row.draftVersion().map(v -> Json.of(v)).orElse(Json.ofNull()))
                .put("updated_at", row.updatedAt().toString())
                .build();
    }

    private static JsonObject summary(JsonObject version) {
        long errors = ((JsonArray) version.find("issues").orElse(new JsonArray(List.of()))).items().stream()
                .filter(i -> i instanceof JsonObject o && "error".equals(text(o, "severity"))).count();
        return JsonObject.builder()
                .put("version", version.find("version").orElseThrow())
                .put("state", version.find("state").orElseThrow())
                .put("created_at", version.find("created_at").orElseThrow())
                .put("created_by", version.find("created_by").orElseThrow())
                .put("comment", version.find("comment").orElse(Json.ofNull()))
                .put("issue_count", errors)
                .build();
    }

    private MappingDocument mapping(JsonObject version) throws ConfigRejection {
        try {
            return MappingDocument.read(version.find("mapping").orElseThrow(), "/mapping");
        } catch (MappingDocument.ShapeException e) {
            // 저장할 때 모양을 검사했다. 콘텐츠가 바뀌어 읽히지 않는 옛 버전이면 적용을 거절한다.
            throw new ConfigRejection(ConfigRejection.Kind.MAPPING_INVALID, "저장된 매핑 문서를 읽을 수 없다");
        }
    }

    /** spec MappingIssue 배열. */
    public static JsonArray issues(List<MappingValidator.Issue> issues) {
        List<Json> items = new ArrayList<>();
        for (MappingValidator.Issue issue : issues) {
            items.add(JsonObject.builder().put("pointer", issue.pointer()).put("severity", issue.severity())
                    .put("message", issue.message()).build());
        }
        return new JsonArray(items);
    }

    // --- 내장 로그 유형 --------------------------------------------------------------------------------

    private void rejectBuiltin(String id) throws ConfigRejection {
        if (builtin(id).isPresent()) {
            throw new ConfigRejection(ConfigRejection.Kind.CONFLICT, "기본 콘텐츠 로그 유형은 콘텐츠 팩 릴리스로만 바꾼다");
        }
    }

    private Optional<JsonObject> builtin(String id) {
        return builtins.stream().filter(t -> id.equals(text(t, "id"))).findFirst();
    }

    /**
     * 콘텐츠 팩의 파서 정의마다 하나. class는 그 파서 모듈의 첫 카테고리에서, module_id는 첫 모듈의 것이다(파서 하나가
     * 모듈 여럿을 다룬다 — spec LogType은 하나만 담는다).
     */
    private static List<JsonObject> builtins(MappingContent content) {
        List<JsonObject> out = new ArrayList<>();
        String updatedAt = Instant.EPOCH.toString();
        for (Parsers.Parser parser : Parsers.PARSERS) {
            Optional<Modules.Module> first = Modules.MODULES.stream().filter(m -> m.parserId().equals(parser.id()))
                    .findFirst();
            long classUid = first.flatMap(m -> content.classForCategory(m.category())).orElse(0L);
            out.add(JsonObject.builder()
                    .put("id", parser.id())
                    .put("display_name", parser.id())
                    .put("origin", "builtin")
                    .put("module_id", first.map(m -> Json.of((long) m.id())).orElse(Json.ofNull()))
                    .put("source", JsonObject.builder().put("vendor_name", "기본 콘텐츠")
                            .put("product_name", String.join(",", parser.deviceTypes()))
                            .put("log_name", Json.ofNull()).put("event_code_from", Json.ofNull()).build())
                    .put("class_uid", classUid)
                    .put("class_name", content.ocsfClass(classUid).map(MappingContent.OcsfClass::name).orElse("Base Event"))
                    .put("format", format(parser.body()))
                    .put("active_version", 1)
                    .put("draft_version", Json.ofNull())
                    .put("updated_at", updatedAt)
                    .build());
        }
        return List.copyOf(out);
    }

    /** 내장 로그 유형의 버전 1(읽기 전용). 필드 매핑은 콘텐츠 팩에 있어 여기에 다시 적지 않는다(목 서버와 같다). */
    private static JsonObject builtinVersion(JsonObject logType) {
        JsonObject mapping = JsonObject.builder()
                .put("ocsf_version", MappingContent.OCSF_VERSION)
                .put("format", logType.find("format").orElseThrow())
                .put("identification", JsonObject.builder().put("conditions", new JsonArray(List.of(JsonObject.builder()
                        .put("kind", "field_equals").put("field", "module_id")
                        .put("value", logType.find("module_id").map(Json::toJson).orElse("")).build())))
                        .put("priority", 500).build())
                .put("source", logType.find("source").orElseThrow())
                .put("event_class", JsonObject.builder().put("class_uid", logType.find("class_uid").orElseThrow())
                        .put("activity", JsonObject.builder().put("mode", "const").put("activity_id", 0)
                                .put("from", Json.ofNull()).put("values", Json.ofNull()).build()).build())
                .put("fields", new JsonArray(List.of()))
                .put("unlisted_fields", "unmapped")
                .build();
        return JsonObject.builder()
                .put("log_type_id", logType.find("id").orElseThrow())
                .put("version", 1)
                .put("state", "active")
                .put("revision", 1)
                .put("based_on_version", Json.ofNull())
                .put("mapping", mapping)
                .put("samples", new JsonArray(List.of()))
                .put("issues", new JsonArray(List.of()))
                .put("created_at", logType.find("updated_at").orElseThrow())
                .put("created_by", "schema")
                .put("comment", "기본 콘텐츠")
                .build();
    }

    private static String format(Parsers.BodyKind kind) {
        return switch (kind) {
            case DELIMITED -> "csv";
            case LEEF -> "leef";
            case CEF -> "cef";
            case KV -> "kv";
            case JSON -> "json";
        };
    }

    private static boolean matches(JsonObject logType, String needle) {
        JsonObject source = logType.find("source").filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                .orElse(new JsonObject(Map.of()));
        for (String text : List.of(text(logType, "display_name"), text(source, "product_name"),
                text(source, "log_name"))) {
            if (text.toLowerCase(Locale.ROOT).contains(needle)) {
                return true;
            }
        }
        return false;
    }

    private static String text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(v -> ((JsonString) v).value()).orElse("");
    }

    private static long number(JsonObject object, String name) {
        return object.find(name).filter(JsonNumber.class::isInstance).map(v -> ((JsonNumber) v).longValue())
                .orElse(0L);
    }

    private static Json parse(String text) {
        try {
            return Json.parse(text);
        } catch (JsonParseException e) {
            // 이 모듈이 쓴 jsonb다. 읽히지 않으면 DB가 깨진 것이다.
            throw new IllegalStateException("저장된 로그 유형 문서가 JSON이 아니다", e);
        }
    }

    private static void setInt(PreparedStatement statement, int index, Optional<Integer> value) throws SQLException {
        if (value.isPresent()) {
            statement.setInt(index, value.get());
        } else {
            statement.setNull(index, Types.INTEGER);
        }
    }

    private static String clip(String text) {
        return text.length() <= MAX_TEXT ? text : text.substring(0, MAX_TEXT);
    }

    private OffsetDateTime now() {
        return OffsetDateTime.ofInstant(clock.instant().truncatedTo(ChronoUnit.MICROS), ZoneOffset.UTC);
    }

    private byte[] randomBytes() {
        byte[] bytes = new byte[8];
        random.nextBytes(bytes);
        return bytes;
    }
}
