package dev.clipsplatform.data.alerting;

// 발동 받기 → 묶기·억제·유지보수 창 → 알람 저장 (alerting.md §4.3.3·§4.5, alerting.yaml "묶기·억제·재통지",
// realtime-alerting.md §3). 통지는 커밋한 뒤 따로(Notifier) — 응답이 통지를 기다리지 않는다.
//
// 동시성: 같은 키(테넌트 × 룰 × 대상 × 묶음 키)의 발동이 두 요청에서 동시에 오면 둘 다 "열린 알람 없음"을 보고 새 알람을
// 만들려 한다. 키마다 트랜잭션 권고 잠금(pg_advisory_xact_lock)을 먼저 잡아 한 줄로 세운다 — 열린 알람 부분 유일 색인은
// 마지막 안전망이다. 잠금은 커밋·되돌리기 때 풀린다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import javax.sql.DataSource;

/** 발동 처리기. 스레드 안전하다(상태는 DB에만 있다). */
final class FiringIntake {

    /** 같은 firing_id를 기억하는 시간(realtime-alerting.md §3 "멱등": 최근 10분). */
    static final java.time.Duration DEDUP_WINDOW = java.time.Duration.ofMinutes(10);

    private final DataSource dataSource;
    private final Rules rules;
    private final Clock clock;
    private final TypedConditions conditions;
    private final DeviceTypeCodes deviceTypes;
    private final SecureRandom random = new SecureRandom();

    /**
     * @param conditions 근거 구간 조건의 묶음 키 값을 필드 타입 리터럴로 만든다(H34)
     * @param deviceTypes 근거 구간 조건에 룰의 {@code applies_to}를 넣을 때 쓴다(모르는 이름이면 넣지 않는다)
     */
    FiringIntake(DataSource dataSource, Rules rules, Clock clock, TypedConditions conditions,
            DeviceTypeCodes deviceTypes) {
        this.dataSource = dataSource;
        this.rules = rules;
        this.clock = clock;
        this.conditions = conditions;
        this.deviceTypes = deviceTypes;
    }

    /** 발동 하나의 결과(alerting.yaml FiringBatchResult.results[]). */
    record Outcome(String firingId, String outcome, Optional<String> alertId) {

        JsonObject toJson() {
            return JsonObject.builder().put("firing_id", firingId).put("outcome", outcome)
                    .put("alert_id", Fields.nullableText(alertId)).build();
        }
    }

    /**
     * 커밋 뒤 보낼 통지 하나.
     *
     * @param event {@code alert.opened}·{@code alert.severity_raised}
     * @param previousSeverity 심각도가 올랐을 때 이전 값
     * @param receivedNanos server가 발동을 받은 순간({@code System.nanoTime()}) — 지연 계측의 시작(AL-D25)
     * @param channels 화면 알림에 더해 보낼 채널
     */
    record Notice(String alertId, long tenantId, String event, Optional<String> previousSeverity, long receivedNanos,
            List<String> channels) {

        Notice {
            channels = List.copyOf(channels);
        }
    }

    /** 묶음 처리 결과. */
    record Accepted(List<Outcome> outcomes, List<Notice> notices) {

        Accepted {
            outcomes = List.copyOf(outcomes);
            notices = List.copyOf(notices);
        }
    }

    /**
     * 묶음 하나를 한 트랜잭션으로 처리한다. 커밋한 뒤 돌아온다(alerting.yaml: "커밋하고 나서 응답").
     *
     * @param receivedNanos 요청을 받은 순간
     * @throws AlertingStorageException DB 실패 — 아무것도 남지 않았다. realtime은 같은 묶음을 다시 보낸다
     */
    Accepted accept(List<Firing> firings, long receivedNanos) {
        return Tx.plain(dataSource, "발동 저장", tx -> {
            List<Outcome> outcomes = new ArrayList<>(firings.size());
            List<Notice> notices = new ArrayList<>();
            for (Firing firing : firings) {
                outcomes.add(one(tx, firing, receivedNanos, notices));
            }
            return new Accepted(outcomes, notices);
        });
    }

    private Outcome one(Connection tx, Firing firing, long receivedNanos, List<Notice> notices) throws SQLException {
        Instant now = now();
        Optional<Outcome> duplicate = remember(tx, firing, now);
        if (duplicate.isPresent()) {
            return duplicate.get();
        }
        Optional<RuleDefinition> rule = rules.find(tx, firing.tenantId(), firing.ruleId());
        Outcome outcome;
        if (rule.isEmpty() || !rule.get().enabled()) {
            // 지운·끈 룰의 발동. realtime이 아직 옛 스냅샷으로 돌 수 있다 — 버리고 알린다(FiringBatchResult ignored).
            outcome = new Outcome(firing.firingId(), "ignored", Optional.empty());
        } else {
            lockKey(tx, firing, rule.get());
            Optional<OpenAlert> open = openAlert(tx, firing, rule.get());
            outcome = switch (firing.kind()) {
                case FIRE -> fire(tx, firing, rule.get(), open, now, receivedNanos, notices);
                case UPDATE -> open.isPresent() ? grouped(tx, firing, open.get(), now)
                        : new Outcome(firing.firingId(), "ignored", Optional.empty());
                case CLEAR -> open.isPresent() ? clear(tx, firing, rule.get(), open.get(), now)
                        : new Outcome(firing.firingId(), "ignored", Optional.empty());
            };
        }
        try (PreparedStatement statement = tx.prepareStatement(
                "UPDATE data.alert_firing_seen SET outcome = ?, alert_id = ? WHERE firing_id = ?")) {
            statement.setString(1, outcome.outcome());
            setText(statement, 2, outcome.alertId());
            statement.setString(3, firing.firingId());
            statement.executeUpdate();
        }
        return outcome;
    }

    /** 처음 본 firing_id면 기억하고 빈 값, 이미 받았으면 {@code duplicate}. */
    private static Optional<Outcome> remember(Connection tx, Firing firing, Instant now) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.alert_firing_seen "
                + "(firing_id, outcome, received_at) VALUES (?, 'pending', ?) ON CONFLICT (firing_id) DO NOTHING")) {
            statement.setString(1, firing.firingId());
            statement.setTimestamp(2, Timestamp.from(now));
            if (statement.executeUpdate() == 1) {
                return Optional.empty();
            }
        }
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT alert_id FROM data.alert_firing_seen WHERE firing_id = ?")) {
            statement.setString(1, firing.firingId());
            try (ResultSet rows = statement.executeQuery()) {
                Optional<String> alertId = rows.next() ? Optional.ofNullable(rows.getString(1)) : Optional.empty();
                return Optional.of(new Outcome(firing.firingId(), "duplicate", alertId));
            }
        }
    }

    private static void lockKey(Connection tx, Firing firing, RuleDefinition rule) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT pg_advisory_xact_lock(hashtextextended(?, 0))")) {
            // 구분자는 단위 구분 문자(U+001F)다. PostgreSQL text는 NUL을 받지 않는다. 해시 충돌은 잠금을 넓힐 뿐 틀리게 하지 않는다.
            statement.setString(1, firing.tenantId() + "\u001f" + rule.id() + "\u001f" + rule.scope() + "\u001f"
                    + firing.scopeId() + "\u001f" + firing.groupKey());
            statement.execute();
        }
    }

    /** 열린 알람의 지금 값(행을 잠근다). */
    private record OpenAlert(String id, int severityRank, String conditionState, String handlingState, long count,
            boolean inMaintenance) {
    }

    private static Optional<OpenAlert> openAlert(Connection tx, Firing firing, RuleDefinition rule) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT id, severity_rank, condition_state, "
                + "handling_state, count, in_maintenance FROM data.alert WHERE tenant_id = ? AND rule_id = ? "
                + "AND scope_type = ? AND scope_id = ? AND group_key = ? AND handling_state <> 'resolved' FOR UPDATE")) {
            bindKey(statement, firing, rule);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(new OpenAlert(rows.getString(1), rows.getInt(2), rows.getString(3),
                        rows.getString(4), rows.getLong(5), rows.getBoolean(6))) : Optional.empty();
            }
        }
    }

    private static void bindKey(PreparedStatement statement, Firing firing, RuleDefinition rule) throws SQLException {
        statement.setLong(1, firing.tenantId());
        statement.setString(2, rule.id());
        statement.setString(3, rule.scope());
        statement.setString(4, firing.scopeId());
        statement.setString(5, firing.groupKey());
    }

    private Outcome fire(Connection tx, Firing firing, RuleDefinition rule, Optional<OpenAlert> open, Instant now,
            long receivedNanos, List<Notice> notices) throws SQLException {
        if (open.isPresent()) {
            return fireOnOpen(tx, firing, rule, open.get(), now, receivedNanos, notices);
        }
        Optional<String> recent = resolvedWithinSuppress(tx, firing, rule, now);
        if (recent.isPresent()) {
            // 억제 창 안 재발: 다시 연다, 통지하지 않는다(§4.3.3).
            reopen(tx, recent.get(), firing, rule, now);
            return new Outcome(firing.firingId(), "reopened", recent);
        }
        boolean maintenance = MaintenanceWindows.active(tx, firing.tenantId(), rule.scope(), firing.scopeId(), now);
        String id = insert(tx, firing, rule, maintenance, now);
        if (maintenance) {
            return new Outcome(firing.firingId(), "maintenance", Optional.of(id));
        }
        notices.add(new Notice(id, firing.tenantId(), Notifier.EVENT_OPENED, Optional.empty(), receivedNanos,
                rule.consoleOnly() ? List.of() : rule.channels()));
        return new Outcome(firing.firingId(), "opened", Optional.of(id));
    }

    /** 열린 알람에 다시 발동: 묶는다. 심각도가 오르면 다시 통지한다(AL-D23). */
    private Outcome fireOnOpen(Connection tx, Firing firing, RuleDefinition rule, OpenAlert open, Instant now,
            long receivedNanos, List<Notice> notices) throws SQLException {
        addCount(tx, firing, open, now, true);
        if (Wire.CONDITION_CLEARED.equals(open.conditionState())) {
            setCondition(tx, open.id(), Wire.CONDITION_ACTIVE, now);
            activity(tx, open.id(), now, Optional.empty(), "condition", Optional.of(Wire.CONDITION_CLEARED),
                    Optional.of(Wire.CONDITION_ACTIVE), Optional.empty());
        }
        Wire.Severity severity = severity(firing, rule);
        if (severity.rank() <= open.severityRank()) {
            return new Outcome(firing.firingId(), "grouped", Optional.of(open.id()));
        }
        String previous = Wire.Severity.values()[open.severityRank() - 1].wire();
        try (PreparedStatement statement = tx.prepareStatement(
                "UPDATE data.alert SET severity = ?, severity_rank = ?, updated_at = ? WHERE id = ?")) {
            statement.setString(1, severity.wire());
            statement.setInt(2, severity.rank());
            statement.setTimestamp(3, Timestamp.from(now));
            statement.setString(4, open.id());
            statement.executeUpdate();
        }
        activity(tx, open.id(), now, Optional.empty(), "severity", Optional.of(previous),
                Optional.of(severity.wire()), Optional.empty());
        if (MaintenanceWindows.active(tx, firing.tenantId(), rule.scope(), firing.scopeId(), now)) {
            return new Outcome(firing.firingId(), "maintenance", Optional.of(open.id()));
        }
        notices.add(new Notice(open.id(), firing.tenantId(), Notifier.EVENT_SEVERITY_RAISED, Optional.of(previous),
                receivedNanos, rule.consoleOnly() ? List.of() : rule.channels()));
        return new Outcome(firing.firingId(), "severity_raised", Optional.of(open.id()));
    }

    /** 이 발동의 심각도: 판정기가 고른 단계(HealthRef.levels)가 있으면 그것, 없으면 룰의 값. 모르는 이름은 룰의 값으로 둔다. */
    static Wire.Severity severity(Firing firing, RuleDefinition rule) {
        return firing.severity().flatMap(Wire.Severity::of).orElse(rule.severity());
    }

    private Outcome grouped(Connection tx, Firing firing, OpenAlert open, Instant now) throws SQLException {
        // update는 억제 중 건수만 올리는 보고다 — 다시 발동한 것이 아니라 fire_count를 올리지 않는다(AL-D28).
        addCount(tx, firing, open, now, false);
        return new Outcome(firing.firingId(), "grouped", Optional.of(open.id()));
    }

    /** 조건 해소(AL-D7·D24). 장애 룰 + 자동 해결 + 아무도 손대지 않음이면 해결까지(AL-D20). */
    private Outcome clear(Connection tx, Firing firing, RuleDefinition rule, OpenAlert open, Instant now)
            throws SQLException {
        if (Wire.CONDITION_ACTIVE.equals(open.conditionState())) {
            setCondition(tx, open.id(), Wire.CONDITION_CLEARED, now);
            activity(tx, open.id(), now, Optional.empty(), "condition", Optional.of(Wire.CONDITION_ACTIVE),
                    Optional.of(Wire.CONDITION_CLEARED), firing.memo());
        }
        boolean autoResolve = rule.kind() == Wire.RuleKind.HEALTH && rule.autoResolve()
                && Wire.HandlingState.NEW.wire().equals(open.handlingState());
        if (autoResolve) {
            try (PreparedStatement statement = tx.prepareStatement("UPDATE data.alert SET handling_state = 'resolved', "
                    + "resolution_reason = 'auto', resolved_at = ?, resolved_by = NULL, resolved_by_kind = 'system', "
                    + "updated_at = ? WHERE id = ?")) {
                statement.setTimestamp(1, Timestamp.from(now));
                statement.setTimestamp(2, Timestamp.from(now));
                statement.setString(3, open.id());
                statement.executeUpdate();
            }
            activity(tx, open.id(), now, Optional.empty(), "state", Optional.of(open.handlingState()),
                    Optional.of(Wire.HandlingState.RESOLVED.wire()), Optional.empty());
        }
        return new Outcome(firing.firingId(), "cleared", Optional.of(open.id()));
    }

    private static Optional<String> resolvedWithinSuppress(Connection tx, Firing firing, RuleDefinition rule,
            Instant now) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT id, resolved_at FROM data.alert "
                + "WHERE tenant_id = ? AND rule_id = ? AND scope_type = ? AND scope_id = ? AND group_key = ? "
                + "AND handling_state = 'resolved' ORDER BY resolved_at DESC LIMIT 1 FOR UPDATE")) {
            bindKey(statement, firing, rule);
            try (ResultSet rows = statement.executeQuery()) {
                if (!rows.next()) {
                    return Optional.empty();
                }
                Instant resolvedAt = rows.getTimestamp(2).toInstant();
                return resolvedAt.plus(rule.suppressWindow()).isAfter(now) ? Optional.of(rows.getString(1))
                        : Optional.empty();
            }
        }
    }

    private static void reopen(Connection tx, String id, Firing firing, RuleDefinition rule, Instant now)
            throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("UPDATE data.alert SET handling_state = 'new', "
                + "condition_state = 'active', resolution_reason = NULL, resolved_at = NULL, resolved_by = NULL, "
                + "resolved_by_kind = NULL, reopen_count = reopen_count + 1, fire_count = fire_count + 1, "
                + "count = count + ?, "
                + "last_at = GREATEST(last_at, ?), late_evaluated = late_evaluated OR ?, severity = ?, "
                + "severity_rank = ?, updated_at = ? WHERE id = ?")) {
            statement.setLong(1, firing.count());
            statement.setTimestamp(2, Timestamp.from(firing.lastRecvTime()));
            statement.setBoolean(3, firing.late());
            statement.setString(4, severity(firing, rule).wire());
            statement.setInt(5, severity(firing, rule).rank());
            statement.setTimestamp(6, Timestamp.from(now));
            statement.setString(7, id);
            statement.executeUpdate();
        }
        activity(tx, id, now, Optional.empty(), "state", Optional.of(Wire.HandlingState.RESOLVED.wire()),
                Optional.of(Wire.HandlingState.NEW.wire()), Optional.of("억제 창 안에 다시 발동했다"));
    }

    private String insert(Connection tx, Firing firing, RuleDefinition rule, boolean maintenance, Instant now)
            throws SQLException {
        String id = newAlertId();
        try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.alert (id, tenant_id, site_id, "
                + "rule_id, rule_version, rule_title, kind, severity, severity_rank, scope_type, scope_id, group_key, "
                + "group_values, handling_state, condition_state, count, first_at, last_at, in_maintenance, "
                + "late_evaluated, evidence_filter, created_at, updated_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, "
                + "?::jsonb, 'new', 'active', ?, ?, ?, ?, ?, ?::jsonb, ?, ?)")) {
            statement.setString(1, id);
            statement.setLong(2, firing.tenantId());
            if (firing.siteId().isPresent()) {
                statement.setLong(3, firing.siteId().getAsLong());
            } else {
                statement.setNull(3, Types.BIGINT);
            }
            statement.setString(4, rule.id());
            statement.setInt(5, firing.ruleVersion());
            statement.setString(6, rule.title());
            statement.setString(7, rule.kind().wire());
            statement.setString(8, severity(firing, rule).wire());
            statement.setInt(9, severity(firing, rule).rank());
            statement.setString(10, rule.scope());
            statement.setString(11, firing.scopeId());
            statement.setString(12, firing.groupKey());
            statement.setString(13, groupValuesJson(firing.groupValues()).toJson());
            statement.setLong(14, firing.count());
            statement.setTimestamp(15, Timestamp.from(firing.firstRecvTime()));
            statement.setTimestamp(16, Timestamp.from(firing.lastRecvTime()));
            statement.setBoolean(17, maintenance);
            statement.setBoolean(18, firing.late());
            Optional<JsonObject> evidence = evidenceFilter(conditions, deviceTypes, rule, firing);
            if (evidence.isPresent()) {
                statement.setString(19, evidence.get().toJson());
            } else {
                statement.setNull(19, Types.OTHER);
            }
            statement.setTimestamp(20, Timestamp.from(now));
            statement.setTimestamp(21, Timestamp.from(now));
            statement.executeUpdate();
        }
        return id;
    }

    /**
     * 근거 구간의 필터(AlertEvidence, AL-R13): 룰 필터 + 장비 유형({@code applies_to}) + 대상(장비·사이트) + 묶음 키 값 {@code eq}.
     * 장애 알람은 로그 조건이 없어 빈 값이다.
     *
     * <p>값은 필드 정의의 타입 리터럴로 넣는다(H34) — 화면이 이 필터를 그대로 logs/search·stats에 넣고, 질의 검증은 ip·정수 필드의
     * string 리터럴을 거절한다(#342). 타입을 모르는 필드·타입으로 읽히지 않는 값(엔진이 돌려준 값이라 생기지 않아야 한다)은 string으로
     * 둔다 — 조건을 빼면 다른 키의 로그까지 근거로 보인다. 거절되면 화면이 실패를 알린다.
     */
    static Optional<JsonObject> evidenceFilter(TypedConditions conditions, DeviceTypeCodes deviceTypes,
            RuleDefinition rule, Firing firing) {
        if (rule.filter().isEmpty()) {
            return Optional.empty();
        }
        List<Json> nodes = new ArrayList<>();
        nodes.add(rule.filter().get());
        appliesTo(rule, deviceTypes).ifPresent(nodes::add);
        TypedConditions.scopeField(rule.scope()).ifPresent(field -> nodes.add(typedEq(conditions, field,
                firing.scopeId())));
        for (Firing.GroupValue value : firing.groupValues()) {
            nodes.add(typedEq(conditions, value.field(), value.value()));
        }
        return Optional.of(nodes.size() == 1 ? rule.filter().get()
                : JsonObject.builder().put("op", "and").put("nodes", JsonArray.of(nodes)).build());
    }

    private static JsonObject typedEq(TypedConditions conditions, String field, String value) {
        return conditions.eq(field, value).orElseGet(() -> JsonObject.builder().put("op", "eq").put("field", field)
                .put("value", JsonObject.builder().put("type", "string").put("value", value).build()).build());
    }

    /**
     * 룰의 장비 유형 → {@code device_type in [코드…]}. {@code "*"}이거나 이름 하나라도 코드로 풀리지 않으면 빈 값 — 실시간 룰 스냅샷도
     * 풀리지 않는 룰은 싣지 않으므로(DeviceTypeCodes) 그런 룰의 발동은 장비 유형으로 걸러지지 않았다. 근거만 좁히면 센 것과 어긋난다.
     */
    static Optional<JsonObject> appliesTo(RuleDefinition rule, DeviceTypeCodes deviceTypes) {
        if (!(rule.appliesTo() instanceof JsonArray names) || names.size() == 0) {
            return Optional.empty();
        }
        List<Json> codes = new ArrayList<>(names.size());
        for (Json name : names.items()) {
            if (!(name instanceof JsonString text)) {
                return Optional.empty();
            }
            OptionalLong code = deviceTypes.codeOf(text.value());
            if (code.isEmpty()) {
                return Optional.empty();
            }
            codes.add(JsonObject.builder().put("type", "int64").put("value", code.getAsLong()).build());
        }
        return Optional.of(JsonObject.builder().put("op", "in").put("field", "device_type")
                .put("values", JsonArray.of(codes)).build());
    }

    static JsonArray groupValuesJson(List<Firing.GroupValue> values) {
        List<Json> items = new ArrayList<>(values.size());
        for (Firing.GroupValue value : values) {
            items.add(JsonObject.builder().put("field", value.field()).put("value", value.value()).build());
        }
        return JsonArray.of(items);
    }

    /**
     * 열린 알람에 건수를 더한다.
     *
     * @param refire 같은 일로 다시 발동했다({@code fire}) — 묶인 발동 횟수 {@code fire_count}를 +1 한다(AL-D28, lead 2026-12-22,
     *     J31 #325 CF-D12). 건수만 올리는 {@code update}는 거짓
     */
    private static void addCount(Connection tx, Firing firing, OpenAlert open, Instant now, boolean refire)
            throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("UPDATE data.alert SET count = count + ?, "
                + "fire_count = fire_count + ?, last_at = GREATEST(last_at, ?), late_evaluated = late_evaluated OR ?, "
                + "updated_at = ? WHERE id = ?")) {
            statement.setLong(1, firing.count());
            statement.setInt(2, refire ? 1 : 0);
            statement.setTimestamp(3, Timestamp.from(firing.lastRecvTime()));
            statement.setBoolean(4, firing.late());
            statement.setTimestamp(5, Timestamp.from(now));
            statement.setString(6, open.id());
            statement.executeUpdate();
        }
        if (firing.count() > 0) {
            countActivity(tx, open.id(), open.count(), open.count() + firing.count(), now);
        }
    }

    /**
     * 건수 활동은 갱신마다가 아니라 분 단위로 묶어 남긴다(alerting.yaml AlertActivity {@code count}) — 10초마다 오는 update가
     * 활동 목록을 덮지 않게. 같은 분의 마지막 count 행이 있으면 그 행의 {@code to}만 고친다.
     */
    private static void countActivity(Connection tx, String alertId, long from, long to, Instant now)
            throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("UPDATE data.alert_activity SET to_value = ?, at = ? "
                + "WHERE id = (SELECT id FROM data.alert_activity WHERE alert_id = ? AND kind = 'count' "
                + "AND date_trunc('minute', at) = date_trunc('minute', ?::timestamptz) ORDER BY id DESC LIMIT 1)")) {
            statement.setString(1, Long.toString(to));
            statement.setTimestamp(2, Timestamp.from(now));
            statement.setString(3, alertId);
            statement.setTimestamp(4, Timestamp.from(now));
            if (statement.executeUpdate() == 1) {
                return;
            }
        }
        activity(tx, alertId, now, Optional.empty(), "count", Optional.of(Long.toString(from)),
                Optional.of(Long.toString(to)), Optional.empty());
    }

    private static void setCondition(Connection tx, String id, String state, Instant now) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement(
                "UPDATE data.alert SET condition_state = ?, updated_at = ? WHERE id = ?")) {
            statement.setString(1, state);
            statement.setTimestamp(2, Timestamp.from(now));
            statement.setString(3, id);
            statement.executeUpdate();
        }
    }

    /**
     * 활동 한 줄.
     *
     * @param actor 사람이면 사용자 ID, 빈 값이면 {@code system}
     */
    static void activity(Connection tx, String alertId, Instant at, Optional<String> actor, String kind,
            Optional<String> from, Optional<String> to, Optional<String> memo) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.alert_activity (alert_id, at, "
                + "actor_kind, actor_id, kind, from_value, to_value, memo) VALUES (?, ?, ?, ?, ?, ?, ?, ?)")) {
            statement.setString(1, alertId);
            statement.setTimestamp(2, Timestamp.from(at));
            statement.setString(3, actor.isPresent() ? "user" : "system");
            setText(statement, 4, actor);
            statement.setString(5, kind);
            setText(statement, 6, from);
            setText(statement, 7, to);
            setText(statement, 8, memo);
            statement.executeUpdate();
        }
    }

    static void setText(PreparedStatement statement, int index, Optional<String> value) throws SQLException {
        if (value.isPresent()) {
            statement.setString(index, value.get());
        } else {
            statement.setNull(index, Types.VARCHAR);
        }
    }

    /** 알람 ID: 추측할 수 없는 22자(alerting.yaml AlertId `^[A-Za-z0-9_-]+$`). */
    private String newAlertId() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private Instant now() {
        return clock.instant().truncatedTo(ChronoUnit.MICROS);
    }

    /** 오래된 멱등 기록을 치운다. 주기 정리(Notifier)가 부른다. */
    int purgeSeen() {
        return Tx.plain(dataSource, "발동 멱등 기록 정리", tx -> {
            try (PreparedStatement statement = tx.prepareStatement(
                    "DELETE FROM data.alert_firing_seen WHERE received_at < ?")) {
                statement.setTimestamp(1, Timestamp.from(now().minus(DEDUP_WINDOW)));
                return statement.executeUpdate();
            }
        });
    }
}
