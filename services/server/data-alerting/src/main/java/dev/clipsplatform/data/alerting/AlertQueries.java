package dev.clipsplatform.data.alerting;

// 알람 목록·상세 (alerting.yaml listAlerts·getAlert). 기본 정렬은 심각도 내림차순 → 마지막 발생 내림차순(AL-R6).
//
// 커서는 키셋(정렬 칸 + id)이다 — OFFSET은 알람이 계속 늘어나는 동안 페이지가 밀린다. 커서는 불투명 문자열(common.yaml
// Cursor)이지만 클라이언트가 고칠 수 있으므로 해석할 때 다시 검증한다. SQL은 고정 조각을 잇고 값은 모두 바인딩한다
// (docs/coding-rules.md §3.2).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import javax.sql.DataSource;

/** 알람 읽기. 스레드 안전하다. */
final class AlertQueries {

    static final int DEFAULT_LIMIT = 100;
    static final int MAX_LIMIT = 1000;
    /** 상세의 활동·통지 기록 수(alerting.yaml AlertDetail). */
    static final int DETAIL_ACTIVITIES = 200;
    static final int DETAIL_NOTIFICATIONS = 50;

    private static final Pattern ALERT_ID = Pattern.compile("^[A-Za-z0-9_-]{1,64}$");
    /** alerting.yaml listAlerts {@code device_type_code} maxItems — devices/status와 같다(BoardView.device_types 상한). */
    static final int MAX_DEVICE_TYPE_CODES = 16;
    /** device-registry.yaml {@code DeviceTypeCode}: 1 ~ uint32 최대(레코드 {@code device_type}). 0은 미지정이라 받지 않는다. */
    private static final long MAX_DEVICE_TYPE_CODE = 4_294_967_295L;

    /** 장비 유형 코드 → 그 코드에 걸린 룰 ID(Rules#idsAppliedTo). 알람에는 장비 유형 칸이 없어 룰로 고른다(FC1). */
    @FunctionalInterface
    interface RuleTypeScope {
        Set<String> ruleIds(long tenantId, Set<Long> codes);
    }

    private final DataSource dataSource;
    private final OperatorDirectory operators;
    private final TypedConditions conditions;
    private final RuleTypeScope ruleScope;

    /**
     * @param conditions H34 전에 저장된 근거 필터를 읽을 때 고친다(TypedConditions.repair)
     * @param ruleScope {@code device_type_code} 거르기에 쓸 룰 범위
     */
    AlertQueries(DataSource dataSource, OperatorDirectory operators, TypedConditions conditions, RuleTypeScope ruleScope) {
        this.dataSource = dataSource;
        this.operators = operators;
        this.conditions = conditions;
        this.ruleScope = ruleScope;
    }

    static boolean validId(String id) {
        return ALERT_ID.matcher(id).matches();
    }

    /** 정렬. 커서에 이름을 넣어, 다른 정렬의 커서를 섞어 쓰면 400으로 거절한다. */
    private enum Sort {
        SEVERITY("severity", "severity_rank DESC, last_at DESC, id DESC", "(severity_rank, last_at, id) < (?, ?, ?)"),
        LAST_AT("last_at", "last_at DESC, id DESC", "(last_at, id) < (?, ?)"),
        FIRST_AT("first_at", "first_at DESC, id DESC", "(first_at, id) < (?, ?)");

        final String wire;
        final String orderBy;
        final String after;

        Sort(String wire, String orderBy, String after) {
            this.wire = wire;
            this.orderBy = orderBy;
            this.after = after;
        }
    }

    /**
     * 목록.
     *
     * @param query 질의 파라미터(같은 이름 여러 번 가능)
     * @return AlertListResponse
     * @throws Rejection 400(파라미터가 틀렸다)
     */
    JsonObject list(Operator operator, Map<String, List<String>> query) throws Rejection {
        Sort sort = switch (single(query, "sort").orElse("severity")) {
            case "severity" -> Sort.SEVERITY;
            case "last_at" -> Sort.LAST_AT;
            case "first_at" -> Sort.FIRST_AT;
            default -> throw Rejection.badRequest("sort는 severity·last_at·first_at 중 하나다");
        };
        int limit = single(query, "limit").map(AlertQueries::parseLimit).orElse(DEFAULT_LIMIT);
        if (limit < 1) {
            throw Rejection.badRequest("limit은 1~" + MAX_LIMIT + "이다");
        }
        StringBuilder sql = new StringBuilder("SELECT " + AlertRows.COLUMNS + " FROM data.alert WHERE tenant_id = ?");
        List<Object> values = new ArrayList<>();
        values.add(operator.tenantId());
        anyOf(query, "handling_state", 4, value -> Wire.HandlingState.of(value).isPresent(), sql, values);
        Optional<String> condition = single(query, "condition_state");
        if (condition.isPresent()) {
            if (!Wire.CONDITION_ACTIVE.equals(condition.get()) && !Wire.CONDITION_CLEARED.equals(condition.get())) {
                throw Rejection.badRequest("condition_state는 active·cleared다");
            }
            sql.append(" AND condition_state = ?");
            values.add(condition.get());
        }
        anyOf(query, "severity", 6, value -> Wire.Severity.of(value).isPresent(), sql, values);
        anyOf(query, "kind", 3, value -> Wire.RuleKind.of(value).isPresent(), sql, values);
        equal(query, "rule_id", BuiltinRules.RULE_ID, sql, values);
        Set<Long> codes = deviceTypeCodes(query);
        if (!codes.isEmpty()) {
            Set<String> ruleIds = ruleScope.ruleIds(operator.tenantId(), codes);
            if (ruleIds.isEmpty()) {
                // 그 유형에 걸린 룰이 없다 — 알람도 없다. 빈 IN ()은 SQL 문법 오류라 질의하지 않고 빈 쪽을 준다.
                return emptyPage();
            }
            sql.append(" AND rule_id IN (");
            int i = 0;
            for (String ruleId : ruleIds) {
                sql.append(i++ == 0 ? "?" : ", ?");
                values.add(ruleId);
            }
            sql.append(')');
        }
        Optional<String> scopeType = single(query, "scope_type");
        if (scopeType.isPresent()) {
            if (!Wire.SCOPE_TYPES.contains(scopeType.get())) {
                throw Rejection.badRequest("모르는 scope_type이다");
            }
            sql.append(" AND scope_type = ?");
            values.add(scopeType.get());
            Optional<String> scopeId = single(query, "scope_id").filter(text -> text.length() <= 128);
            if (scopeId.isPresent()) {
                sql.append(" AND scope_id = ?");
                values.add(scopeId.get());
            }
        } else if (single(query, "scope_id").isPresent()) {
            throw Rejection.badRequest("scope_id는 scope_type과 함께만 뜻이 있다");
        }
        Optional<String> assignee = single(query, "assignee");
        if (assignee.isPresent()) {
            String id = "me".equals(assignee.get()) ? operator.id() : assignee.get();
            if (id.length() > 128) {
                throw Rejection.badRequest("assignee는 128자까지다");
            }
            sql.append(" AND assignee = ?");
            values.add(id);
        }
        Optional<Instant> from = single(query, "from").map(AlertQueries::parseTime);
        Optional<Instant> to = single(query, "to").map(AlertQueries::parseTime);
        if (from.isPresent() && from.get().equals(Instant.EPOCH.minusSeconds(1))
                || to.isPresent() && to.get().equals(Instant.EPOCH.minusSeconds(1))) {
            throw Rejection.badRequest("from·to는 RFC 3339 시각이다");
        }
        if (from.isPresent()) {
            sql.append(" AND last_at >= ?");
            values.add(Timestamp.from(from.get()));
        }
        if (to.isPresent()) {
            sql.append(" AND last_at < ?");
            values.add(Timestamp.from(to.get()));
        }
        Optional<String> cursor = single(query, "cursor");
        if (cursor.isPresent()) {
            sql.append(" AND ").append(sort.after);
            values.addAll(decodeCursor(sort, cursor.get()));
        }
        sql.append(" ORDER BY ").append(sort.orderBy).append(" LIMIT ?");
        values.add(limit + 1);
        return Tx.plain(dataSource, "알람 목록", tx -> {
            List<Json> alerts = new ArrayList<>();
            Optional<String> next = Optional.empty();
            CursorRow lastRow = null;
            try (PreparedStatement statement = tx.prepareStatement(sql.toString())) {
                bind(statement, values);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        if (alerts.size() == limit) {
                            next = Optional.of(encodeCursor(sort, lastRow));
                            break;
                        }
                        alerts.add(AlertRows.alert(rows, operators));
                        lastRow = new CursorRow(rows.getInt("severity_rank"), rows.getTimestamp("last_at"),
                                rows.getTimestamp("first_at"), rows.getString("id"));
                    }
                }
            }
            return JsonObject.builder().put("alerts", JsonArray.of(alerts))
                    .put("page", JsonObject.builder().put("next_cursor", Fields.nullableText(next))
                            .put("has_more", next.isPresent()).build())
                    .build();
        });
    }

    /** 기간 요약의 기간 상한(alerting.yaml summarizeAlerts — 400일). 보고서 최대 기간(90일)보다 넉넉하다. */
    static final java.time.Duration MAX_SUMMARY_RANGE = java.time.Duration.ofDays(400);

    /**
     * {@code GET /api/v1/alerts/summary}(alerting.yaml summarizeAlerts, FX12). 인자를 읽어 {@link #summarize}를 부른다.
     *
     * @throws Rejection 400(from·to가 없거나 틀렸다, 기간이 거꾸로이거나 400일을 넘는다, kind·device_type_code가 틀렸다)
     */
    JsonObject summary(Operator operator, Map<String, List<String>> query) throws Rejection {
        Instant from = requiredTime(query, "from");
        Instant to = requiredTime(query, "to");
        List<String> kinds = query.getOrDefault("kind", List.of());
        if (kinds.size() > 3) {
            throw Rejection.badRequest("kind는 3개까지다");
        }
        for (String kind : kinds) {
            if (Wire.RuleKind.of(kind).isEmpty()) {
                throw Rejection.badRequest("모르는 kind 값이다");
            }
        }
        return summarize(operator.tenantId(), from, to, Set.copyOf(kinds), deviceTypeCodes(query)).toJson();
    }

    private static Instant requiredTime(Map<String, List<String>> query, String name) throws Rejection {
        Optional<String> text = single(query, name);
        if (text.isEmpty()) {
            throw Rejection.badRequest(name + "가 없다(기간 요약은 기간이 필수다)");
        }
        Instant at = parseTime(text.get());
        if (at.equals(Instant.EPOCH.minusSeconds(1))) {
            throw Rejection.badRequest(name + "는 RFC 3339 시각이다");
        }
        return at;
    }

    /**
     * 기간 알람 요약. 칸의 뜻은 {@link AlertPeriodSummary}. 알람 행의 지금 값으로 센다 — 기간 끝 전에 해결됐다가 뒤에 다시 열린 알람은
     * 끝에 남은 알람으로 센다(해결 이력을 행 하나에 다 담지 않는다, alerting.yaml summarizeAlerts 표).
     *
     * @param kinds 룰 종류(비어 있으면 모두)
     * @param codes 장비 유형 코드(비어 있으면 모두, 있으면 목록과 같은 FC1 규칙 — 룰 applies_to로 고른다)
     * @throws Rejection 400(기간이 거꾸로이거나 400일을 넘는다)
     * @throws AlertingStorageException 저장소를 읽지 못했다
     */
    AlertPeriodSummary summarize(long tenantId, Instant from, Instant to, Set<String> kinds, Set<Long> codes)
            throws Rejection {
        if (!to.isAfter(from)) {
            throw Rejection.badRequest("to는 from보다 뒤다");
        }
        if (java.time.Duration.between(from, to).compareTo(MAX_SUMMARY_RANGE) > 0) {
            throw Rejection.badRequest("기간은 400일 이하다");
        }
        Timestamp start = Timestamp.from(from);
        Timestamp end = Timestamp.from(to);
        // 한 번 훑어 네 값을 같이 센다. 기간에 걸린 알람만 읽는다: first_at < to이고, 해결됐으면 from 뒤에 해결됐다.
        StringBuilder sql = new StringBuilder("SELECT "
                + "count(*) FILTER (WHERE first_at >= ? AND first_at < ?), "
                + "count(*) FILTER (WHERE resolved_at >= ? AND resolved_at < ?), "
                + "count(*) FILTER (WHERE resolved_at IS NULL OR resolved_at >= ?), "
                + "avg(EXTRACT(EPOCH FROM (resolved_at - first_at))) FILTER (WHERE resolved_at >= ? AND resolved_at < ?) "
                + "FROM data.alert WHERE tenant_id = ? AND first_at < ? AND (resolved_at IS NULL OR resolved_at >= ?)");
        List<Object> values = new ArrayList<>(List.<Object>of(start, end, start, end, end, start, end, tenantId, end,
                start));
        if (!kinds.isEmpty()) {
            sql.append(" AND kind IN (");
            int i = 0;
            for (String kind : kinds) {
                sql.append(i++ == 0 ? "?" : ", ?");
                values.add(kind);
            }
            sql.append(')');
        }
        if (!codes.isEmpty()) {
            Set<String> ruleIds = ruleScope.ruleIds(tenantId, codes);
            if (ruleIds.isEmpty()) {
                // 그 유형에 걸린 룰이 없다 — 알람도 없다(목록과 같다). 빈 IN ()은 SQL 문법 오류라 묻지 않는다.
                return new AlertPeriodSummary(from, to, 0, 0, 0, java.util.OptionalDouble.empty());
            }
            sql.append(" AND rule_id IN (");
            int i = 0;
            for (String ruleId : ruleIds) {
                sql.append(i++ == 0 ? "?" : ", ?");
                values.add(ruleId);
            }
            sql.append(')');
        }
        return Tx.plain(dataSource, "기간 알람 요약", tx -> {
            try (PreparedStatement statement = tx.prepareStatement(sql.toString())) {
                bind(statement, values);
                try (ResultSet row = statement.executeQuery()) {
                    row.next();
                    double mean = row.getDouble(4);
                    java.util.OptionalDouble meanSeconds = row.wasNull() ? java.util.OptionalDouble.empty()
                            : java.util.OptionalDouble.of(Math.max(0.0, mean));
                    return new AlertPeriodSummary(from, to, row.getLong(1), row.getLong(2), row.getLong(3), meanSeconds);
                }
            }
        });
    }

    /** {@code device_type_code}(여러 번). 정수 1 ~ uint32 최대, 16개까지. 모르는 코드는 오류가 아니다(걸린 룰이 없을 뿐). */
    private static Set<Long> deviceTypeCodes(Map<String, List<String>> query) throws Rejection {
        List<String> given = query.getOrDefault("device_type_code", List.of());
        if (given.size() > MAX_DEVICE_TYPE_CODES) {
            throw Rejection.badRequest("device_type_code는 " + MAX_DEVICE_TYPE_CODES + "개까지다");
        }
        Set<Long> codes = new HashSet<>();
        for (String text : given) {
            long code;
            try {
                code = Long.parseLong(text);
            } catch (NumberFormatException e) {
                throw Rejection.badRequest("device_type_code는 1 이상 정수다");
            }
            if (code < 1 || code > MAX_DEVICE_TYPE_CODE) {
                throw Rejection.badRequest("device_type_code는 1~" + MAX_DEVICE_TYPE_CODE + "이다");
            }
            codes.add(code);
        }
        return codes;
    }

    private static JsonObject emptyPage() {
        return JsonObject.builder().put("alerts", JsonArray.of(List.of()))
                .put("page", JsonObject.builder().put("next_cursor", Json.ofNull()).put("has_more", false).build())
                .build();
    }

    /** 커서에 넣을 마지막 행의 정렬 칸. */
    private record CursorRow(int severityRank, Timestamp lastAt, Timestamp firstAt, String id) {
    }

    /**
     * 상세(AlertDetail): 알람 + 근거 구간 + 활동(최근 200) + 통지 기록(최근 50).
     *
     * @throws Rejection 404
     */
    JsonObject detail(Operator operator, String alertId) throws Rejection {
        if (!validId(alertId)) {
            throw Rejection.notFound("그런 알람이 없다");
        }
        return Tx.run(dataSource, "알람 상세", tx -> {
            JsonObject.Builder detail = JsonObject.builder();
            Instant firstAt;
            Instant lastAt;
            Optional<String> evidence;
            try (PreparedStatement statement = tx.prepareStatement("SELECT " + AlertRows.COLUMNS
                    + ", evidence_filter FROM data.alert WHERE tenant_id = ? AND id = ?")) {
                statement.setLong(1, operator.tenantId());
                statement.setString(2, alertId);
                try (ResultSet rows = statement.executeQuery()) {
                    if (!rows.next()) {
                        throw Rejection.notFound("그런 알람이 없다");
                    }
                    AlertRows.fill(detail, rows, operators);
                    firstAt = rows.getTimestamp("first_at").toInstant();
                    lastAt = rows.getTimestamp("last_at").toInstant();
                    evidence = Optional.ofNullable(rows.getString("evidence_filter"));
                }
            }
            detail.put("evidence", JsonObject.builder()
                    .put("time_range", JsonObject.builder().put("from", firstAt.toString())
                            // 근거 구간은 last_at + 1초까지(alerting.yaml AlertEvidence) — 끝이 열린 구간이라 마지막 로그가 빠지지 않게.
                            .put("to", lastAt.plusSeconds(1).toString()).build())
                    // H34 전에 저장된 알람은 묶음 키 값이 늘 string 리터럴이다 — 읽을 때 필드 타입으로 고친다(마이그레이션 없이, #342).
                    .put("filter", evidence.isPresent() ? conditions.repair(Rules.jsonObject(evidence.get()))
                            : Json.ofNull())
                    .build());
            activities(tx, operator.tenantId(), alertId, detail);
            detail.put("notifications", notifications(tx, alertId));
            return detail.build();
        });
    }

    private void activities(Connection tx, long tenantId, String alertId, JsonObject.Builder detail)
            throws SQLException {
        List<Json> items = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT * FROM data.alert_activity WHERE alert_id = ? ORDER BY id DESC LIMIT ?")) {
            statement.setString(1, alertId);
            statement.setInt(2, DETAIL_ACTIVITIES);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    items.add(activity(rows, tenantId, operators));
                }
            }
        }
        long total;
        try (PreparedStatement statement = tx.prepareStatement(
                "SELECT count(*) FROM data.alert_activity WHERE alert_id = ?")) {
            statement.setString(1, alertId);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                total = rows.getLong(1);
            }
        }
        detail.put("activities", JsonArray.of(items)).put("activities_total", total);
    }

    private static JsonArray notifications(Connection tx, String alertId) throws SQLException {
        List<Json> items = new ArrayList<>();
        try (PreparedStatement statement = tx.prepareStatement("SELECT channel_id, channel_type, event, at, attempt, "
                + "result, latency_ms, error_code, status_code FROM data.notification_log WHERE alert_id = ? "
                + "ORDER BY id DESC LIMIT ?")) {
            statement.setString(1, alertId);
            statement.setInt(2, DETAIL_NOTIFICATIONS);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    long latency = rows.getLong("latency_ms");
                    boolean latencyNull = rows.wasNull();
                    int status = rows.getInt("status_code");
                    boolean statusNull = rows.wasNull();
                    items.add(JsonObject.builder()
                            .put("channel_id", rows.getString("channel_id"))
                            .put("channel_type", rows.getString("channel_type"))
                            .put("event", rows.getString("event"))
                            .put("at", AlertRows.time(rows.getTimestamp("at")))
                            .put("attempt", rows.getInt("attempt"))
                            .put("result", rows.getString("result"))
                            .put("latency_ms", latencyNull ? Json.ofNull() : Json.of(latency))
                            .put("error_code", Fields.nullableText(Optional.ofNullable(rows.getString("error_code"))))
                            .put("status_code", statusNull ? Json.ofNull() : Json.of(status))
                            .build());
                }
            }
        }
        return JsonArray.of(items);
    }

    /** alert_activity 행 → AlertActivity. */
    static JsonObject activity(ResultSet row, long tenantId, OperatorDirectory operators) throws SQLException {
        Json actor = "system".equals(row.getString("actor_kind")) ? AlertRows.systemActor()
                : AlertRows.userActor(tenantId, row.getString("actor_id"), operators);
        return JsonObject.builder()
                .put("id", Long.toString(row.getLong("id")))
                .put("at", AlertRows.time(row.getTimestamp("at")))
                .put("actor", actor)
                .put("kind", row.getString("kind"))
                .put("from", Fields.nullableText(Optional.ofNullable(row.getString("from_value"))))
                .put("to", Fields.nullableText(Optional.ofNullable(row.getString("to_value"))))
                .put("memo", Fields.nullableText(Optional.ofNullable(row.getString("memo"))))
                .build();
    }

    // ---------------------------------------------------------------- 파라미터

    static Optional<String> single(Map<String, List<String>> query, String name) throws Rejection {
        List<String> values = query.getOrDefault(name, List.of());
        if (values.size() > 1) {
            throw Rejection.badRequest(name + "는 한 번만 준다");
        }
        return values.stream().findFirst();
    }

    @FunctionalInterface
    private interface Check {
        boolean valid(String value);
    }

    private static void anyOf(Map<String, List<String>> query, String name, int max, Check check, StringBuilder sql,
            List<Object> values) throws Rejection {
        List<String> given = query.getOrDefault(name, List.of());
        if (given.isEmpty()) {
            return;
        }
        if (given.size() > max) {
            throw Rejection.badRequest(name + "는 " + max + "개까지다");
        }
        sql.append(" AND ").append(name).append(" IN (");
        for (int i = 0; i < given.size(); i++) {
            if (!check.valid(given.get(i))) {
                throw Rejection.badRequest("모르는 " + name + " 값이다");
            }
            sql.append(i == 0 ? "?" : ", ?");
            values.add(given.get(i));
        }
        sql.append(')');
    }

    private static void equal(Map<String, List<String>> query, String name, Pattern shape, StringBuilder sql,
            List<Object> values) throws Rejection {
        Optional<String> value = single(query, name);
        if (value.isPresent()) {
            if (!shape.matcher(value.get()).matches()) {
                throw Rejection.badRequest(name + " 모양이 틀렸다");
            }
            sql.append(" AND ").append(name).append(" = ?");
            values.add(value.get());
        }
    }

    static int parseLimit(String text) {
        try {
            int value = Integer.parseInt(text);
            return value >= 1 && value <= MAX_LIMIT ? value : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** 틀리면 표시 값(EPOCH - 1초)을 돌려 호출자가 400으로 바꾼다 — 람다 안에서 검사 예외를 던지지 않으려고. */
    private static Instant parseTime(String text) {
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException e) {
            return Instant.EPOCH.minusSeconds(1);
        }
    }

    private static void bind(PreparedStatement statement, List<Object> values) throws SQLException {
        for (int i = 0; i < values.size(); i++) {
            Object value = values.get(i);
            switch (value) {
                case Long number -> statement.setLong(i + 1, number);
                case Integer number -> statement.setInt(i + 1, number);
                case Timestamp time -> statement.setTimestamp(i + 1, time);
                default -> statement.setString(i + 1, (String) value);
            }
        }
    }

    private static String encodeCursor(Sort sort, CursorRow row) {
        String text = switch (sort) {
            case SEVERITY -> sort.wire + "|" + row.severityRank() + "|" + micros(row.lastAt()) + "|" + row.id();
            case LAST_AT -> sort.wire + "|" + micros(row.lastAt()) + "|" + row.id();
            case FIRST_AT -> sort.wire + "|" + micros(row.firstAt()) + "|" + row.id();
        };
        return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
    }

    private static List<Object> decodeCursor(Sort sort, String cursor) throws Rejection {
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8).split("\\|", -1);
            if (!parts[0].equals(sort.wire)) {
                throw Rejection.badRequest("다른 정렬의 커서다");
            }
            if (sort == Sort.SEVERITY && parts.length == 4 && validId(parts[3])) {
                int rank = Integer.parseInt(parts[1]);
                return List.of(rank, fromMicros(parts[2]), parts[3]);
            }
            if (sort != Sort.SEVERITY && parts.length == 3 && validId(parts[2])) {
                return List.of(fromMicros(parts[1]), parts[2]);
            }
        } catch (IllegalArgumentException e) {
            // Base64·숫자가 깨졌다. 아래에서 같은 400으로 답한다.
            return badCursor();
        }
        return badCursor();
    }

    private static List<Object> badCursor() throws Rejection {
        throw Rejection.badRequest("커서가 올바르지 않다");
    }

    private static long micros(Timestamp timestamp) {
        Instant instant = timestamp.toInstant();
        return Math.addExact(Math.multiplyExact(instant.getEpochSecond(), 1_000_000L), instant.getNano() / 1_000L);
    }

    private static Timestamp fromMicros(String text) {
        long micros = Long.parseLong(text);
        return Timestamp.from(Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
                Math.floorMod(micros, 1_000_000L) * 1_000L));
    }
}
