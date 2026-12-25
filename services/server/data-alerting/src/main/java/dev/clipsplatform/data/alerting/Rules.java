package dev.clipsplatform.data.alerting;

// 알람 룰 저장 (alerting.yaml /api/v1/alert-rules, alerting.md §4.3·§4.4.2·§4.8). 작업 H30 범위는 "저장만" — 평가는 후속
// (realtime #7·#8, 주기 룰 #9). 사용자 룰은 data.alert_rule, 기본 룰 덮어쓰기는 data.alert_rule_override다.
//
// 바꿀 때마다 알람 룰 리비전을 올리고 NOTIFY를 보낸다(realtime-alerting.md §2 — 실시간 룰 스냅샷의 번호). 스냅샷 경로는
// RealtimeRuleSnapshots(작업 R1)다. 바꾼 것은 같은 트랜잭션에 감사로 남긴다(AuditTrail).

import dev.clipsplatform.data.query.ir.FilterNode;
import dev.clipsplatform.data.query.ir.IrError;
import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.IrSchema;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/** 룰 저장소. 스레드 안전하다(상태는 DB에만 있다). */
final class Rules {

    /** PostgreSQL NOTIFY 채널. 실시간 룰 스냅샷 long-poll이 이 알림으로 깬다(realtime-alerting.md §2). */
    static final String REVISION_CHANNEL = "alerting_rule_revision";

    /** 사용자 룰 본문 상한(alerting.yaml AlertRuleSpec "본문 상한 256 KiB"). */
    static final int MAX_SPEC_BYTES = 256 * 1024;

    private static final Set<String> SPEC_FIELDS = Set.of("title", "description", "applies_to", "scope", "filter",
            "threshold", "group_by", "clear_filter", "aggregation", "condition", "evaluate_every", "suppress",
            "severity", "channels", "enabled");

    /** 룰의 뜻을 정하는 칸. 이것이 바뀌면 rule_version이 오른다(alerting.yaml updateAlertRule). */
    private static final List<String> SEMANTIC_FIELDS = List.of("applies_to", "scope", "filter", "threshold",
            "group_by", "clear_filter", "aggregation", "condition", "evaluate_every");

    private static final Set<String> OVERRIDE_FIELDS = Set.of("enabled", "threshold", "health_params",
            "health_levels", "suppress", "channels");

    private static final Pattern FIELD_NAME = Pattern.compile(IrSchema.FIELD_NAME_PATTERN);
    private static final Pattern CHANNEL_ID = Pattern.compile("^[a-z0-9][a-z0-9_-]{0,63}$");
    private static final Pattern DEVICE_TYPE = Pattern.compile("^[A-Za-z0-9][A-Za-z0-9_-]{0,31}$");
    private static final long MAX_COUNT_GTE = 100_000_000L;
    private static final int MAX_GROUP_BY = 4;
    private static final int MAX_CHANNELS = 16;
    private static final int MAX_APPLIES_TO = 32;

    private final DataSource dataSource;
    private final BuiltinRules builtin;
    private final AuditTrail audit;
    private final Clock clock;
    /** 만들기·고치기 때 {@code applies_to} 이름이 코드표에 있는지 본다(H36 lead 결정 ②). */
    private final DeviceTypeCodes deviceTypes;

    Rules(DataSource dataSource, BuiltinRules builtin, AuditTrail audit, DeviceTypeCodes deviceTypes, Clock clock) {
        this.dataSource = dataSource;
        this.builtin = builtin;
        this.audit = audit;
        this.deviceTypes = deviceTypes;
        this.clock = clock;
    }

    /** 기본 룰(덮어쓰기 적용) + 사용자 룰, ID 순. */
    List<RuleDefinition> list(long tenantId) {
        return Tx.plain(dataSource, "알람 룰 목록", tx -> list(tx, tenantId));
    }

    /**
     * 장비 유형 코드에 걸린 룰의 ID(alerting.yaml listAlerts {@code device_type_code}, FC1). 기본 룰(덮어쓰기 적용)·사용자 룰 모두 본다.
     *
     * <p>{@code applies_to}를 실시간 스냅샷·주기 평가와 같은 {@link AppliesTo#resolve}로 푼다 — 평가하는 범위와 화면이 거르는 범위가
     * 어긋나지 않게. {@code "*"} 룰은 어느 유형인지 룰로 알 수 없어 들지 않고, 풀 수 없는 룰(평가하지 않는 룰)도 들지 않는다.
     *
     * @param codes 요청 코드(비지 않았다)
     * @throws AlertingStorageException 룰·코드표를 읽을 수 없다
     */
    Set<String> idsAppliedTo(long tenantId, Set<Long> codes) {
        Set<String> ids = new HashSet<>();
        for (RuleDefinition rule : list(tenantId)) {
            boolean overlaps = AppliesTo.resolve(rule, deviceTypes).flatMap(AppliesTo::codes)
                    .filter(resolved -> resolved.stream().anyMatch(codes::contains)).isPresent();
            if (overlaps) {
                ids.add(rule.id());
            }
        }
        return ids;
    }

    /** 같은 트랜잭션에서 읽는다(실시간 룰 스냅샷이 리비전과 룰을 한 시점으로 묶는다 — RealtimeRuleSnapshots). */
    List<RuleDefinition> list(Connection tx, long tenantId) throws SQLException {
        List<RuleDefinition> rules = new ArrayList<>();
        for (RuleDefinition rule : builtin.all()) {
            rules.add(withOverride(tx, tenantId, rule));
        }
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT * FROM data.alert_rule WHERE tenant_id = ? ORDER BY id")) {
            statement.setLong(1, tenantId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    rules.add(userRule(rows));
                }
            }
        }
        rules.sort((a, b) -> a.id().compareTo(b.id()));
        return rules;
    }

    Optional<RuleDefinition> find(long tenantId, String id) {
        return Tx.plain(dataSource, "알람 룰 조회", tx -> find(tx, tenantId, id));
    }

    /** 발동 처리가 같은 트랜잭션에서 부른다. */
    Optional<RuleDefinition> find(Connection tx, long tenantId, String id) throws SQLException {
        Optional<RuleDefinition> content = builtin.find(id);
        if (content.isPresent()) {
            return Optional.of(withOverride(tx, tenantId, content.get()));
        }
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT * FROM data.alert_rule WHERE tenant_id = ? AND id = ?")) {
            statement.setLong(1, tenantId);
            statement.setString(2, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(userRule(rows)) : Optional.empty();
            }
        }
    }

    /** 사용자 룰 만들기(alerting.yaml createAlertRule). */
    RuleDefinition create(Operator operator, Optional<String> requestId, String body) throws Rejection {
        requireChange(operator);
        JsonObject spec = parseSpec(body);
        return Tx.run(dataSource, "알람 룰 만들기", tx -> {
            Validated validated = validate(tx, operator.tenantId(), spec);
            requireKnownDeviceTypes(validated.spec());
            String id;
            try (PreparedStatement statement = tx.prepareStatement("SELECT nextval('data.alert_rule_user_seq')");
                    ResultSet rows = statement.executeQuery()) {
                rows.next();
                id = "user." + rows.getLong(1);
            }
            Instant now = now();
            try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.alert_rule (id, tenant_id, kind, "
                    + "kind_reasons, rule_version, spec, enabled, created_at, created_by, updated_at, updated_by) "
                    + "VALUES (?, ?, ?, ?::jsonb, 1, ?::jsonb, ?, ?, ?, ?, ?)")) {
                statement.setString(1, id);
                statement.setLong(2, operator.tenantId());
                statement.setString(3, validated.decision().kind().wire());
                statement.setString(4, Fields.textArray(validated.decision().reasons()).toJson());
                statement.setString(5, validated.spec().toJson());
                statement.setBoolean(6, Fields.bool(validated.spec(), "enabled").orElse(true));
                statement.setTimestamp(7, Timestamp.from(now));
                statement.setString(8, operator.id());
                statement.setTimestamp(9, Timestamp.from(now));
                statement.setString(10, operator.id());
                statement.executeUpdate();
            }
            RuleDefinition created = find(tx, operator.tenantId(), id).orElseThrow();
            bumpRevision(tx);
            audit.inTransaction(tx, operator, requestId, new AuditTrail.Change(AuditTrail.RULE_WRITE, "alert_rule", id,
                    created.title(), Optional.empty(), Optional.of(created.toJson(JsonObject.builder().build()).toJson()),
                    List.of()));
            return created;
        });
    }

    /** 사용자 룰 고치기(전체 바꾸기). 뜻이 바뀌면 rule_version +1, 종류를 다시 정한다. */
    RuleDefinition update(Operator operator, Optional<String> requestId, String id, String body) throws Rejection {
        requireChange(operator);
        JsonObject spec = parseSpec(body);
        return Tx.run(dataSource, "알람 룰 고치기", tx -> {
            RuleDefinition before = lockUserRule(tx, operator.tenantId(), id);
            JsonObject storedSpec = storedSpec(tx, id);
            Validated validated = validate(tx, operator.tenantId(), spec);
            requireKnownDeviceTypes(validated.spec());
            boolean semanticChange = SEMANTIC_FIELDS.stream()
                    .anyMatch(name -> !Fields.member(storedSpec, name).equals(Fields.member(validated.spec(), name)));
            try (PreparedStatement statement = tx.prepareStatement("UPDATE data.alert_rule SET kind = ?, "
                    + "kind_reasons = ?::jsonb, rule_version = rule_version + ?, spec = ?::jsonb, enabled = ?, "
                    + "updated_at = ?, updated_by = ? WHERE tenant_id = ? AND id = ?")) {
                statement.setString(1, validated.decision().kind().wire());
                statement.setString(2, Fields.textArray(validated.decision().reasons()).toJson());
                statement.setInt(3, semanticChange ? 1 : 0);
                statement.setString(4, validated.spec().toJson());
                statement.setBoolean(5, Fields.bool(validated.spec(), "enabled").orElse(true));
                statement.setTimestamp(6, Timestamp.from(now()));
                statement.setString(7, operator.id());
                statement.setLong(8, operator.tenantId());
                statement.setString(9, id);
                statement.executeUpdate();
            }
            RuleDefinition after = find(tx, operator.tenantId(), id).orElseThrow();
            bumpRevision(tx);
            JsonObject empty = JsonObject.builder().build();
            audit.inTransaction(tx, operator, requestId, new AuditTrail.Change(AuditTrail.RULE_WRITE, "alert_rule", id,
                    after.title(), Optional.of(before.toJson(empty).toJson()), Optional.of(after.toJson(empty).toJson()),
                    List.of()));
            return after;
        });
    }

    /** 사용자 룰 지우기. 기본 룰은 409(끄기만 한다). 열린 알람은 남는다. */
    void delete(Operator operator, Optional<String> requestId, String id) throws Rejection {
        requireChange(operator);
        Tx.run(dataSource, "알람 룰 지우기", tx -> {
            RuleDefinition before = lockUserRule(tx, operator.tenantId(), id);
            try (PreparedStatement statement = tx.prepareStatement(
                    "DELETE FROM data.alert_rule WHERE tenant_id = ? AND id = ?")) {
                statement.setLong(1, operator.tenantId());
                statement.setString(2, id);
                statement.executeUpdate();
            }
            bumpRevision(tx);
            audit.inTransaction(tx, operator, requestId, new AuditTrail.Change(AuditTrail.RULE_WRITE, "alert_rule", id,
                    before.title(), Optional.of(before.toJson(JsonObject.builder().build()).toJson()), Optional.empty(),
                    List.of()));
            return null;
        });
    }

    /** 기본 룰 덮어쓰기(전체 바꾸기). */
    RuleDefinition putOverride(Operator operator, Optional<String> requestId, String id, String body) throws Rejection {
        requireChange(operator);
        JsonObject override = parseObject(body);
        return Tx.run(dataSource, "기본 룰 덮어쓰기", tx -> {
            RuleDefinition base = builtinOrConflict(tx, operator.tenantId(), id);
            RuleDefinition before = withOverride(tx, operator.tenantId(), base);
            validateOverride(tx, operator.tenantId(), base, override);
            try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.alert_rule_override "
                    + "(content_rule_id, tenant_id, override, updated_at, updated_by) VALUES (?, ?, ?::jsonb, ?, ?) "
                    + "ON CONFLICT (tenant_id, content_rule_id) DO UPDATE SET override = EXCLUDED.override, "
                    + "updated_at = EXCLUDED.updated_at, updated_by = EXCLUDED.updated_by")) {
                statement.setString(1, id);
                statement.setLong(2, operator.tenantId());
                statement.setString(3, override.toJson());
                statement.setTimestamp(4, Timestamp.from(now()));
                statement.setString(5, operator.id());
                statement.executeUpdate();
            }
            RuleDefinition after = withOverride(tx, operator.tenantId(), base);
            bumpRevision(tx);
            JsonObject empty = JsonObject.builder().build();
            audit.inTransaction(tx, operator, requestId, new AuditTrail.Change(AuditTrail.RULE_WRITE, "alert_rule", id,
                    after.title(), Optional.of(before.toJson(empty).toJson()), Optional.of(after.toJson(empty).toJson()),
                    List.of()));
            return after;
        });
    }

    /** 기본 룰 덮어쓰기 지우기(기본값으로). */
    RuleDefinition deleteOverride(Operator operator, Optional<String> requestId, String id) throws Rejection {
        requireChange(operator);
        return Tx.run(dataSource, "기본 룰 덮어쓰기 지우기", tx -> {
            RuleDefinition base = builtinOrConflict(tx, operator.tenantId(), id);
            RuleDefinition before = withOverride(tx, operator.tenantId(), base);
            int removed;
            try (PreparedStatement statement = tx.prepareStatement(
                    "DELETE FROM data.alert_rule_override WHERE tenant_id = ? AND content_rule_id = ?")) {
                statement.setLong(1, operator.tenantId());
                statement.setString(2, id);
                removed = statement.executeUpdate();
            }
            if (removed > 0) {
                bumpRevision(tx);
                JsonObject empty = JsonObject.builder().build();
                audit.inTransaction(tx, operator, requestId, new AuditTrail.Change(AuditTrail.RULE_WRITE, "alert_rule",
                        id, base.title(), Optional.of(before.toJson(empty).toJson()),
                        Optional.of(base.toJson(empty).toJson()), List.of()));
            }
            return base;
        });
    }

    /** 이 채널을 쓰는 룰(사용자 룰·덮어쓰기). 채널 지우기 409의 근거다(alerting.yaml deleteNotificationChannel). */
    static List<String> rulesUsingChannel(Connection tx, long tenantId, String channelId) throws SQLException {
        List<String> users = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT id FROM data.alert_rule WHERE tenant_id = ? "
                + "AND spec->'channels' @> jsonb_build_array(?::text) UNION SELECT content_rule_id "
                + "FROM data.alert_rule_override WHERE tenant_id = ? "
                + "AND override->'channels' @> jsonb_build_array(?::text) ORDER BY 1")) {
            statement.setLong(1, tenantId);
            statement.setString(2, channelId);
            statement.setLong(3, tenantId);
            statement.setString(4, channelId);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    users.add(rows.getString(1));
                }
            }
        }
        return users;
    }

    /** 지금 알람 룰 리비전. */
    long revision() {
        return Tx.plain(dataSource, "알람 룰 리비전", tx -> {
            try (PreparedStatement statement = tx.prepareStatement(
                    "SELECT revision FROM data.alert_rule_revision_head WHERE singleton");
                    ResultSet rows = statement.executeQuery()) {
                return rows.next() ? rows.getLong(1) : 0L;
            }
        });
    }

    /** 켜진 주기 룰 하나와 그 테넌트. */
    record TenantRule(long tenantId, RuleDefinition rule) {
    }

    /**
     * 켜진 사용자 주기 룰, 모든 테넌트(주기 룰 실행 — alerting.yaml "주기 룰 실행", 작업 H33). 기본 룰(콘텐츠)에는 주기 룰이 없다
     * (A24 묶음은 health·realtime뿐) — 생기면 여기서 테넌트 대장과 함께 더한다.
     *
     * @throws AlertingStorageException PostgreSQL을 읽지 못했다
     */
    List<TenantRule> enabledPeriodic() {
        return Tx.plain(dataSource, "주기 룰 목록", tx -> {
            List<TenantRule> found = new ArrayList<>();
            try (PreparedStatement statement = tx.prepareStatement("SELECT * FROM data.alert_rule "
                    + "WHERE kind = 'periodic' AND enabled ORDER BY tenant_id, id")) {
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        found.add(new TenantRule(rows.getLong("tenant_id"), userRule(rows)));
                    }
                }
            }
            return found;
        });
    }

    /**
     * 미리보기 초안(alerting.yaml AlertRulePreviewRequest.rule) → 저장하지 않은 적용 값. 만들기와 같은 검증이다.
     *
     * @throws Rejection 400·413·422(만들기와 같다)
     */
    RuleDefinition draft(Operator operator, JsonObject spec) throws Rejection {
        requireChange(operator);
        return draft(operator.tenantId(), spec);
    }

    /** 권한을 이미 본 초안(미리보기 작업이 저장된 초안을 다시 읽는다 — 그 사이 채널이 지워졌으면 거절된다). */
    RuleDefinition draft(long tenantId, JsonObject spec) throws Rejection {
        if (spec.toJson().length() > MAX_SPEC_BYTES) {
            throw new Rejection(413, "common.payload-too-large", "요청 본문이 너무 크다",
                    "룰 본문 상한은 " + MAX_SPEC_BYTES + "바이트다", List.of());
        }
        Validated validated = Tx.run(dataSource, "알람 룰 초안 검증", tx -> validate(tx, tenantId, spec));
        return fromSpec("draft", validated.decision().kind(), validated.decision().reasons(), 1, validated.spec(),
                true, RuleDefinition.AuditStamp.NONE);
    }

    // ---------------------------------------------------------------- 내부

    private record Validated(JsonObject spec, RuleKindClassifier.Decision decision) {
    }

    private static void requireChange(Operator operator) throws Rejection {
        if (!operator.canChange()) {
            throw Rejection.forbidden();
        }
    }

    private Instant now() {
        return clock.instant().truncatedTo(java.time.temporal.ChronoUnit.MICROS);
    }

    private static JsonObject parseObject(String body) throws Rejection {
        return Fields.requestObject(body);
    }

    private static JsonObject parseSpec(String body) throws Rejection {
        if (body.length() > MAX_SPEC_BYTES) {
            throw new Rejection(413, "common.payload-too-large", "요청 본문이 너무 크다",
                    "룰 본문 상한은 " + MAX_SPEC_BYTES + "바이트다", List.of());
        }
        return parseObject(body);
    }

    /** AlertRuleSpec 검증 → 저장할 본문(기본값을 채운다)과 종류. */
    private static Validated validate(Connection tx, long tenantId, JsonObject spec) throws Rejection, SQLException {
        for (String name : spec.names()) {
            if (!SPEC_FIELDS.contains(name)) {
                throw Rejection.badRequest("/" + name, "모르는 칸이다");
            }
        }
        String title = Fields.text(spec, "title").filter(text -> !text.isBlank() && text.length() <= 64)
                .orElseThrow(() -> Rejection.badRequest("/title", "제목은 1~64자다"));
        if (Fields.member(spec, "description").isPresent()
                && Fields.text(spec, "description").filter(text -> text.length() <= 2048).isEmpty()) {
            throw Rejection.badRequest("/description", "설명은 2048자까지다");
        }
        Json appliesTo = validateAppliesTo(spec);
        String scope = Fields.text(spec, "scope").filter(Wire.USER_SCOPES::contains)
                .orElseThrow(() -> Rejection.badRequest("/scope", "대상은 tenant·site·device다"));
        FilterNode filter = readFilter(spec, "filter").orElseThrow(() -> Rejection.badRequest("/filter", "필터가 없다"));
        Optional<FilterNode> clearFilter = readFilter(spec, "clear_filter");
        Optional<RuleDefinition.Threshold> threshold = readThreshold(spec, "/threshold");
        List<String> groupBy = readGroupBy(spec);
        Optional<JsonObject> aggregation = Fields.object(spec, "aggregation");
        if (aggregation.isPresent()) {
            try {
                IrReader.readAggregation(aggregation.get(), "/aggregation");
            } catch (IrException e) {
                throw irRejection(e);
            }
            if (Fields.object(spec, "condition").isEmpty()) {
                throw Rejection.ruleRejected("/condition", "집계 룰에는 condition이 있어야 한다");
            }
        } else if (Fields.present(spec, "condition")) {
            throw Rejection.ruleRejected("/condition", "condition은 집계 룰에만 뜻이 있다");
        }
        if (aggregation.isEmpty() && threshold.isEmpty()) {
            throw Rejection.ruleRejected("/threshold", "건수 임계(threshold)나 집계(aggregation) 하나는 있어야 한다");
        }
        for (String name : List.of("evaluate_every", "suppress")) {
            if (Fields.member(spec, name).isPresent()
                    && Fields.text(spec, name).flatMap(Durations::parse).isEmpty()) {
                throw Rejection.badRequest("/" + name, "기간 표기가 아니다(예: 15m)");
            }
        }
        if (Fields.text(spec, "evaluate_every").flatMap(Durations::parse)
                .filter(every -> every.compareTo(Durations.MIN_EVALUATE_EVERY) < 0).isPresent()) {
            // 저장이 따라오지 못하는 간격이다(검색 가능 지연 p95 15.7초 — alerting.md §4.2.4 #6).
            throw Rejection.ruleRejected("/evaluate_every", "평가 간격은 10초 이상이다");
        }
        Wire.Severity severity = Fields.text(spec, "severity").flatMap(Wire.Severity::of)
                .orElseThrow(() -> Rejection.badRequest("/severity", "모르는 심각도다"));
        List<String> channels = readChannels(tx, tenantId, spec, "/channels");
        if (Fields.member(spec, "enabled").isPresent() && Fields.bool(spec, "enabled").isEmpty()) {
            throw Rejection.badRequest("/enabled", "참·거짓이어야 한다");
        }
        JsonObject.Builder normalized = JsonObject.builder();
        spec.members().forEach(normalized::put);
        normalized.put("title", title).put("applies_to", appliesTo).put("scope", scope)
                .put("severity", severity.wire()).put("channels", Fields.textArray(channels))
                .put("group_by", Fields.textArray(groupBy))
                .put("suppress", Fields.text(spec, "suppress").orElse(Durations.DEFAULT_SUPPRESS))
                .put("enabled", Fields.bool(spec, "enabled").orElse(true));
        RuleKindClassifier.Decision decision = RuleKindClassifier.classify(filter, clearFilter, threshold,
                groupBy.size(), aggregation.isPresent());
        return new Validated(normalized.build(), decision);
    }

    private static Json validateAppliesTo(JsonObject spec) throws Rejection {
        Json appliesTo = Fields.member(spec, "applies_to")
                .orElseThrow(() -> Rejection.badRequest("/applies_to", "적용 장비 유형이 없다"));
        if (appliesTo instanceof JsonString text && "*".equals(text.value())) {
            return appliesTo;
        }
        if (!(appliesTo instanceof JsonArray array) || array.size() < 1 || array.size() > MAX_APPLIES_TO) {
            throw Rejection.badRequest("/applies_to", "\"*\" 또는 장비 유형 이름 1~32개다");
        }
        for (Json item : array.items()) {
            if (!(item instanceof JsonString name) || !DEVICE_TYPE.matcher(name.value()).matches()) {
                throw Rejection.badRequest("/applies_to", "장비 유형 이름이 틀렸다");
            }
        }
        return appliesTo;
    }

    /**
     * {@code applies_to}의 이름이 모두 코드표(내장·사용자 정의, 폐기 제외)에 있어야 저장한다(H36 lead 결정 ②). 전에는 저장하고
     * 스냅샷·주기 평가에서 조용히 빠졌다(AppliesTo). 미리보기 초안({@link #draft})은 검사하지 않는다 — 저장이 아니고, 풀리지 않는 룰은
     * 발동 0건으로 답한다(alerting.yaml 미리보기). 모양은 {@link #validateAppliesTo}가 먼저 봤다.
     *
     * @throws Rejection 422 {@code data.alerting.rule-rejected}, 위치 {@code /applies_to/<i>}
     * @throws AlertingStorageException 코드표를 읽을 수 없다(API 503)
     */
    private void requireKnownDeviceTypes(JsonObject spec) throws Rejection {
        if (!(Fields.member(spec, "applies_to").orElseThrow() instanceof JsonArray names)) {
            return;
        }
        for (int i = 0; i < names.size(); i++) {
            // 0은 "미지정"이라 장비 유형 코드가 아니다(AppliesTo.resolve와 같은 규칙).
            OptionalLong code = names.items().get(i) instanceof JsonString name
                    ? deviceTypes.codeOf(name.value()) : OptionalLong.empty();
            if (code.isPresent() && code.getAsLong() >= 1) {
                continue;
            }
            throw Rejection.ruleRejected("/applies_to/" + i, "없거나 폐기된 장비 유형이다");
        }
    }

    private static Optional<FilterNode> readFilter(JsonObject spec, String name) throws Rejection {
        Optional<Json> value = Fields.member(spec, name);
        if (value.isEmpty()) {
            return Optional.empty();
        }
        try {
            return Optional.of(IrReader.readFilter(value.get(), "/" + name));
        } catch (IrException e) {
            throw irRejection(e);
        }
    }

    private static Rejection irRejection(IrException e) {
        List<Rejection.Item> items = new ArrayList<>();
        for (IrError error : e.errors()) {
            items.add(new Rejection.Item(error.pointer(), error.reason()));
        }
        String type = e.problemType().startsWith("urn:problem:")
                ? e.problemType().substring("urn:problem:".length()) : "common.bad-request";
        return new Rejection(400, type, "요청 모양이 명세와 다르다", "IR이 스키마에 맞지 않다", items);
    }

    private static Optional<RuleDefinition.Threshold> readThreshold(JsonObject object, String pointer)
            throws Rejection {
        if (Fields.member(object, "threshold").isEmpty()) {
            return Optional.empty();
        }
        JsonObject threshold = Fields.object(object, "threshold")
                .orElseThrow(() -> Rejection.badRequest(pointer, "임계는 객체다"));
        for (String name : threshold.names()) {
            if (!"window".equals(name) && !"count_gte".equals(name)) {
                throw Rejection.badRequest(pointer + "/" + name, "모르는 칸이다");
            }
        }
        String window = Fields.text(threshold, "window").filter(text -> Durations.parse(text).isPresent())
                .orElseThrow(() -> Rejection.badRequest(pointer + "/window", "기간 표기가 아니다(예: 5m)"));
        long count = Fields.integer(threshold, "count_gte").filter(value -> value >= 1 && value <= MAX_COUNT_GTE)
                .orElseThrow(() -> Rejection.badRequest(pointer + "/count_gte", "1~100,000,000이다"));
        return Optional.of(new RuleDefinition.Threshold(window, count));
    }

    private static List<String> readGroupBy(JsonObject spec) throws Rejection {
        if (Fields.member(spec, "group_by").isEmpty()) {
            return List.of();
        }
        List<String> fields = Fields.texts(spec, "group_by")
                .orElseThrow(() -> Rejection.badRequest("/group_by", "필드 이름 배열이다"));
        if (fields.size() > MAX_GROUP_BY || new HashSet<>(fields).size() != fields.size()) {
            throw Rejection.badRequest("/group_by", "겹치지 않는 필드 4개까지다");
        }
        for (String field : fields) {
            if (field.length() > 128 || !FIELD_NAME.matcher(field).matches()) {
                throw Rejection.badRequest("/group_by", "필드 이름 모양이 틀렸다");
            }
        }
        return fields;
    }

    private static List<String> readChannels(Connection tx, long tenantId, JsonObject object, String pointer)
            throws Rejection, SQLException {
        if (Fields.member(object, "channels").isEmpty()) {
            return List.of();
        }
        List<String> channels = Fields.texts(object, "channels")
                .orElseThrow(() -> Rejection.badRequest(pointer, "채널 ID 배열이다"));
        if (channels.size() > MAX_CHANNELS || new LinkedHashSet<>(channels).size() != channels.size()) {
            throw Rejection.badRequest(pointer, "겹치지 않는 채널 16개까지다");
        }
        for (int i = 0; i < channels.size(); i++) {
            String channel = channels.get(i);
            if (!CHANNEL_ID.matcher(channel).matches() || !channelExists(tx, tenantId, channel)) {
                throw Rejection.ruleRejected(pointer + "/" + i, "없는 채널이다");
            }
        }
        return channels;
    }

    private static boolean channelExists(Connection tx, long tenantId, String id) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT 1 FROM data.notification_channel WHERE tenant_id = ? AND id = ?")) {
            statement.setLong(1, tenantId);
            statement.setString(2, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    private static void validateOverride(Connection tx, long tenantId, RuleDefinition base, JsonObject override)
            throws Rejection, SQLException {
        for (String name : override.names()) {
            if (!OVERRIDE_FIELDS.contains(name)) {
                throw Rejection.badRequest("/" + name, "모르는 칸이다");
            }
        }
        if (Fields.member(override, "enabled").isPresent() && Fields.bool(override, "enabled").isEmpty()) {
            throw Rejection.badRequest("/enabled", "참·거짓이어야 한다");
        }
        boolean health = base.kind() == Wire.RuleKind.HEALTH;
        if (Fields.present(override, "threshold")) {
            if (health) {
                throw Rejection.ruleRejected("/threshold", "장애 룰에는 건수 임계가 없다");
            }
            readThreshold(override, "/threshold");
        }
        for (String name : List.of("health_params", "health_levels")) {
            if (Fields.present(override, name) && !health) {
                throw Rejection.ruleRejected("/" + name, "장애 룰에만 뜻이 있다");
            }
        }
        if (Fields.present(override, "health_params") && Fields.object(override, "health_params").isEmpty()) {
            throw Rejection.badRequest("/health_params", "객체다");
        }
        if (Fields.present(override, "health_levels") && Fields.array(override, "health_levels").isEmpty()) {
            throw Rejection.badRequest("/health_levels", "배열이다");
        }
        if (Fields.present(override, "suppress") && Fields.text(override, "suppress").flatMap(Durations::parse).isEmpty()) {
            throw Rejection.badRequest("/suppress", "기간 표기가 아니다(예: 15m)");
        }
        readChannels(tx, tenantId, override, "/channels");
    }

    private RuleDefinition builtinOrConflict(Connection tx, long tenantId, String id) throws Rejection, SQLException {
        Optional<RuleDefinition> content = builtin.find(id);
        if (content.isPresent()) {
            return content.get();
        }
        if (find(tx, tenantId, id).isPresent()) {
            throw Rejection.conflict("data.alerting.user-rule", "사용자 룰에는 덮어쓰기가 없다",
                    "사용자 룰은 PUT /api/v1/alert-rules/{ruleId}로 고친다");
        }
        throw Rejection.notFound("그런 룰이 없다");
    }

    private RuleDefinition lockUserRule(Connection tx, long tenantId, String id) throws Rejection, SQLException {
        if (builtin.find(id).isPresent()) {
            throw Rejection.conflict("data.alerting.builtin-rule", "기본 룰은 고치거나 지울 수 없다",
                    "기본 룰은 .../override로 끄거나 바꾼다");
        }
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT * FROM data.alert_rule WHERE tenant_id = ? AND id = ? FOR UPDATE")) {
            statement.setLong(1, tenantId);
            statement.setString(2, id);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    throw Rejection.notFound("그런 룰이 없다");
                }
                return userRule(rows);
            }
        }
    }

    private static JsonObject storedSpec(Connection tx, String id) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT spec FROM data.alert_rule WHERE id = ?")) {
            statement.setString(1, id);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                return jsonObject(rows.getString(1));
            }
        }
    }

    private RuleDefinition withOverride(Connection tx, long tenantId, RuleDefinition base) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT override, updated_at, updated_by FROM "
                + "data.alert_rule_override WHERE tenant_id = ? AND content_rule_id = ?")) {
            statement.setLong(1, tenantId);
            statement.setString(2, base.id());
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return base;
                }
                Instant at = rows.getTimestamp(2).toInstant();
                return BuiltinRules.applyOverride(base, jsonObject(rows.getString(1)), new RuleDefinition.AuditStamp(
                        Optional.empty(), Optional.empty(), Optional.of(at), Optional.of(rows.getString(3))));
            }
        }
    }

    private static RuleDefinition userRule(ResultSet row) throws SQLException {
        return fromSpec(row.getString("id"), Wire.RuleKind.of(row.getString("kind")).orElseThrow(),
                jsonTexts(row.getString("kind_reasons")), row.getInt("rule_version"),
                jsonObject(row.getString("spec")), row.getBoolean("enabled"),
                new RuleDefinition.AuditStamp(Optional.of(row.getTimestamp("created_at").toInstant()),
                        Optional.of(row.getString("created_by")), Optional.of(row.getTimestamp("updated_at").toInstant()),
                        Optional.of(row.getString("updated_by"))));
    }

    /** 검증을 마친 사용자 룰 본문 → 적용 값. */
    private static RuleDefinition fromSpec(String id, Wire.RuleKind kind, List<String> reasons, int ruleVersion,
            JsonObject spec, boolean enabled, RuleDefinition.AuditStamp stamp) {
        Optional<RuleDefinition.Threshold> threshold = Fields.object(spec, "threshold").map(value ->
                new RuleDefinition.Threshold(Fields.text(value, "window").orElseThrow(),
                        Fields.integer(value, "count_gte").orElseThrow()));
        return new RuleDefinition(id, false, kind, reasons, ruleVersion,
                Fields.text(spec, "title").orElseThrow(), Optional.empty(), Fields.text(spec, "description"),
                Fields.member(spec, "applies_to").orElseThrow(), Fields.text(spec, "scope").orElseThrow(),
                Fields.object(spec, "filter"), threshold, Fields.texts(spec, "group_by").orElse(List.of()),
                Fields.object(spec, "clear_filter"), Fields.object(spec, "aggregation"),
                Fields.object(spec, "condition"), Fields.text(spec, "evaluate_every"), Optional.empty(),
                // 사용자 룰은 v0에 주의 질문이 없다(alerting.yaml AlertCaution — 기본 룰만).
                Optional.empty(), Fields.text(spec, "suppress").orElse(Durations.DEFAULT_SUPPRESS),
                Fields.text(spec, "severity").flatMap(Wire.Severity::of).orElseThrow(),
                // 사용자 룰은 자동 해결이 없다(AL-D20, alerting.yaml AlertRuleSpec).
                false, Fields.texts(spec, "channels").orElse(List.of()), enabled, Optional.empty(), Optional.empty(), stamp);
    }

    /** DB가 준 jsonb. 이 모듈이 쓴 값이라 깨졌으면 저장소가 망가진 것이다. */
    static JsonObject jsonObject(String text) throws SQLException {
        try {
            if (Json.parse(text) instanceof JsonObject object) {
                return object;
            }
        } catch (JsonParseException e) {
            throw new SQLException("저장된 JSON을 읽을 수 없다", e);
        }
        throw new SQLException("저장된 JSON이 객체가 아니다");
    }

    static List<String> jsonTexts(String text) throws SQLException {
        try {
            Json value = Json.parse(text);
            JsonObject wrapper = JsonObject.builder().put("v", value).build();
            return Fields.texts(wrapper, "v").orElseThrow(() -> new SQLException("저장된 JSON이 문자열 배열이 아니다"));
        } catch (JsonParseException e) {
            throw new SQLException("저장된 JSON을 읽을 수 없다", e);
        }
    }

    /** 리비전을 올리고 커밋 때 NOTIFY가 나가게 한다(pg_notify는 커밋해야 전달된다). */
    static void bumpRevision(Connection tx) throws SQLException {
        long revision;
        try (PreparedStatement statement = tx.prepareStatement("UPDATE data.alert_rule_revision_head "
                + "SET revision = revision + 1, updated_at = now() WHERE singleton RETURNING revision");
                ResultSet rows = statement.executeQuery()) {
            rows.next();
            revision = rows.getLong(1);
        }
        try (PreparedStatement statement = tx.prepareStatement("SELECT pg_notify(?, ?)")) {
            statement.setString(1, REVISION_CHANNEL);
            statement.setString(2, Long.toString(revision));
            statement.execute();
        }
    }

    /** 응답 상태가 아직 realtime 상태 읽기와 이어지지 않았다 — 켜진 룰은 not_loaded, 꺼진 룰은 disabled. */
    static JsonObject status(RuleDefinition rule) {
        // TODO(H30-후속): realtime GET /internal/alerting/state(realtime-alerting.md §5)를 1초마다 읽어 ok·key_limit_exceeded를 채운다.
        return JsonObject.builder().put("state", rule.enabled() ? "not_loaded" : "disabled").build();
    }
}
