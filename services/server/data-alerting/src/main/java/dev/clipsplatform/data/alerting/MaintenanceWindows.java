package dev.clipsplatform.data.alerting;

// 유지보수 창 (alerting.md §4.8 maintenance_window, AL-D3: 알람은 만들고 통지만 막는다, AL-D27: 단발만).
//
// HTTP 경로는 spec/openapi/alerting.yaml /api/v1/maintenance-windows(S28)다. 바인딩은 AlertingApi가 하고 여기는 저장·검증·응답 모양만
// 맡는다. 판정은 발동 처리가 같은 트랜잭션에서 active()로 한다 — 판정 시각은 server가 발동을 받은 시각이다(alerting.yaml "유지보수 창").

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;

/** 유지보수 창 저장소. 스레드 안전하다. */
public final class MaintenanceWindows {

    /** alerting.yaml MaintenanceWindowSpec 칸. 모르는 칸은 400이다(additionalProperties: false). */
    private static final Set<String> SPEC_FIELDS = Set.of("scope_type", "scope_id", "starts_at", "ends_at", "reason");

    /** alerting.yaml MaintenanceWindowSpec.scope_id·reason maxLength. */
    private static final int MAX_SCOPE_ID = 128;
    private static final int MAX_REASON = 512;

    private static final String COLUMNS = "id, tenant_id, scope_type, scope_id, starts_at, ends_at, reason, created_at, "
            + "created_by, updated_at, updated_by";

    /**
     * 창 하나.
     *
     * @param scopeType 대상 종류. 빈 값이면 테넌트 전체
     * @param scopeId 대상 값({@code scopeType}과 함께)
     * @param reason 사유(화면 표시)
     * @param updatedAt 마지막으로 고친 시각. 고친 적이 없으면 빈 값
     */
    record Window(long id, long tenantId, Optional<String> scopeType, Optional<String> scopeId, Instant startsAt,
            Instant endsAt, Optional<String> reason, Instant createdAt, String createdBy, Optional<Instant> updatedAt) {

        /** 지금 시각 기준 상태(MaintenanceWindow.state). */
        String state(Instant now) {
            if (now.isBefore(startsAt)) {
                return "scheduled";
            }
            return now.isBefore(endsAt) ? "active" : "ended";
        }

        /** 감사 전후 값. 사유는 사람이 쓴 글이라 길이만 계약이 막는다 — 비밀 값은 없다. */
        String auditJson() {
            return JsonObject.builder().put("scope_type", Fields.nullableText(scopeType))
                    .put("scope_id", Fields.nullableText(scopeId)).put("starts_at", startsAt.toString())
                    .put("ends_at", endsAt.toString()).put("reason", Fields.nullableText(reason)).build().toJson();
        }
    }

    /** 요청 본문을 검증한 값. */
    private record Spec(Optional<String> scopeType, Optional<String> scopeId, Instant startsAt, Instant endsAt,
            Optional<String> reason) {
    }

    private final DataSource dataSource;
    private final AuditTrail audit;
    private final OperatorDirectory operators;
    private final Clock clock;

    MaintenanceWindows(DataSource dataSource, AuditTrail audit, OperatorDirectory operators, Clock clock) {
        this.dataSource = dataSource;
        this.audit = audit;
        this.operators = operators;
        this.clock = clock;
    }

    /**
     * {@code POST /api/v1/maintenance-windows}. 설정 변경이라 변경과 같은 트랜잭션에 감사한다.
     *
     * @return 만든 창(MaintenanceWindow)
     * @throws Rejection 403 읽기 관리자, 400 모양이 틀림, 422 {@code data.alerting.maintenance-rejected}
     */
    JsonObject create(Operator operator, Optional<String> requestId, String body) throws Rejection {
        requireChange(operator);
        Spec spec = parse(body);
        Window window = Tx.plain(dataSource, "유지보수 창 만들기", tx -> {
            long id;
            try (PreparedStatement statement = tx.prepareStatement("INSERT INTO data.maintenance_window (tenant_id, "
                    + "scope_type, scope_id, starts_at, ends_at, reason, created_at, created_by) "
                    + "VALUES (?, ?, ?, ?, ?, ?, ?, ?) RETURNING id")) {
                statement.setLong(1, operator.tenantId());
                bindSpec(statement, 2, spec);
                statement.setTimestamp(7, Timestamp.from(clock.instant()));
                statement.setString(8, operator.id());
                try (ResultSet rows = statement.executeQuery()) {
                    rows.next();
                    id = rows.getLong(1);
                }
            }
            Window created = find(tx, operator.tenantId(), id).orElseThrow();
            audit.inTransaction(tx, operator, requestId, change(created, Optional.empty(),
                    Optional.of(created.auditJson())));
            return created;
        });
        return toJson(window);
    }

    /**
     * {@code PUT /api/v1/maintenance-windows/{id}}(전체 바꾸기). 지난 알람의 {@code in_maintenance}는 그대로다.
     *
     * @throws Rejection 403, 400, 404 없는 창, 422
     */
    JsonObject update(Operator operator, Optional<String> requestId, long id, String body) throws Rejection {
        requireChange(operator);
        Spec spec = parse(body);
        Optional<Window> updated = Tx.plain(dataSource, "유지보수 창 고치기", tx -> {
            Optional<Window> before = findForUpdate(tx, operator.tenantId(), id);
            if (before.isEmpty()) {
                return Optional.<Window>empty();
            }
            try (PreparedStatement statement = tx.prepareStatement("UPDATE data.maintenance_window SET scope_type = ?, "
                    + "scope_id = ?, starts_at = ?, ends_at = ?, reason = ?, updated_at = ?, updated_by = ? "
                    + "WHERE tenant_id = ? AND id = ?")) {
                bindSpec(statement, 1, spec);
                statement.setTimestamp(6, Timestamp.from(clock.instant()));
                statement.setString(7, operator.id());
                statement.setLong(8, operator.tenantId());
                statement.setLong(9, id);
                statement.executeUpdate();
            }
            Window after = find(tx, operator.tenantId(), id).orElseThrow();
            audit.inTransaction(tx, operator, requestId, change(after, Optional.of(before.get().auditJson()),
                    Optional.of(after.auditJson())));
            return Optional.of(after);
        });
        return toJson(updated.orElseThrow(MaintenanceWindows::notFound));
    }

    /**
     * {@code DELETE /api/v1/maintenance-windows/{id}}. 진행 중이면 지금 끝난다 — 지금부터의 발동은 통지한다.
     *
     * @throws Rejection 403, 404
     */
    void delete(Operator operator, Optional<String> requestId, long id) throws Rejection {
        requireChange(operator);
        boolean deleted = Tx.plain(dataSource, "유지보수 창 지우기", tx -> {
            Optional<Window> before = findForUpdate(tx, operator.tenantId(), id);
            if (before.isEmpty()) {
                return false;
            }
            try (PreparedStatement statement = tx.prepareStatement(
                    "DELETE FROM data.maintenance_window WHERE tenant_id = ? AND id = ?")) {
                statement.setLong(1, operator.tenantId());
                statement.setLong(2, id);
                statement.executeUpdate();
            }
            audit.inTransaction(tx, operator, requestId, change(before.get(), Optional.of(before.get().auditJson()),
                    Optional.empty()));
            return true;
        });
        if (!deleted) {
            throw notFound();
        }
    }

    /** {@code GET /api/v1/maintenance-windows/{id}}. 다른 테넌트의 창은 404다. */
    JsonObject get(Operator operator, long id) throws Rejection {
        Optional<Window> window = Tx.plain(dataSource, "유지보수 창 조회", tx -> find(tx, operator.tenantId(), id));
        return toJson(window.orElseThrow(MaintenanceWindows::notFound));
    }

    /**
     * {@code GET /api/v1/maintenance-windows}. 기본은 끝나지 않은 창을 시작 순으로, {@code include_ended=true}면 지난 창까지
     * 시작 늦은 순으로 준다(alerting.yaml listMaintenanceWindows).
     *
     * @return MaintenanceWindowListResponse
     * @throws Rejection 400 파라미터가 틀렸다
     */
    JsonObject list(Operator operator, Map<String, List<String>> query) throws Rejection {
        boolean includeEnded = switch (AlertQueries.single(query, "include_ended").orElse("false")) {
            case "true" -> true;
            case "false" -> false;
            default -> throw Rejection.badRequest("include_ended는 true·false다");
        };
        int limit = AlertQueries.single(query, "limit").map(AlertQueries::parseLimit)
                .orElse(AlertQueries.DEFAULT_LIMIT);
        if (limit < 1) {
            throw Rejection.badRequest("limit은 1~" + AlertQueries.MAX_LIMIT + "이다");
        }
        Optional<Cursor> after = AlertQueries.single(query, "cursor").isPresent()
                ? Optional.of(Cursor.decode(AlertQueries.single(query, "cursor").get(), includeEnded))
                : Optional.empty();
        Instant now = clock.instant();
        // SQL은 고정 조각만 잇는다 — 방향·조건은 위에서 고른 두 갈래뿐이고 값은 모두 바인딩한다.
        StringBuilder sql = new StringBuilder("SELECT " + COLUMNS + " FROM data.maintenance_window WHERE tenant_id = ?");
        if (!includeEnded) {
            sql.append(" AND ends_at > ?");
        }
        if (after.isPresent()) {
            sql.append(includeEnded ? " AND (starts_at, id) < (?, ?)" : " AND (starts_at, id) > (?, ?)");
        }
        sql.append(includeEnded ? " ORDER BY starts_at DESC, id DESC" : " ORDER BY starts_at, id").append(" LIMIT ?");
        List<Window> windows = Tx.plain(dataSource, "유지보수 창 목록", tx -> {
            List<Window> found = new ArrayList<>();
            try (PreparedStatement statement = tx.prepareStatement(sql.toString())) {
                int index = 1;
                statement.setLong(index++, operator.tenantId());
                if (!includeEnded) {
                    statement.setTimestamp(index++, Timestamp.from(now));
                }
                if (after.isPresent()) {
                    statement.setTimestamp(index++, Timestamp.from(after.get().startsAt()));
                    statement.setLong(index++, after.get().id());
                }
                statement.setInt(index, limit + 1);
                try (ResultSet rows = statement.executeQuery()) {
                    while (rows.next()) {
                        found.add(read(rows));
                    }
                }
            }
            return found;
        });
        boolean more = windows.size() > limit;
        List<Window> page = more ? windows.subList(0, limit) : windows;
        List<Json> items = new ArrayList<>(page.size());
        for (Window window : page) {
            items.add(toJson(window, now));
        }
        Json next = more ? Json.of(new Cursor(page.get(page.size() - 1).startsAt(), page.get(page.size() - 1).id())
                .encode(includeEnded)) : Json.ofNull();
        return JsonObject.builder().put("windows", JsonArray.of(items))
                .put("page", JsonObject.builder().put("next_cursor", next).put("has_more", more).build()).build();
    }

    /** 지금 이 대상에 걸린 창이 있나. 테넌트 전체 창(대상 없음)도 건다. 발동 처리가 같은 트랜잭션에서 부른다. */
    static boolean active(Connection tx, long tenantId, String scopeType, String scopeId, Instant now)
            throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT 1 FROM data.maintenance_window "
                + "WHERE tenant_id = ? AND starts_at <= ? AND ends_at > ? "
                + "AND (scope_type IS NULL OR (scope_type = ? AND scope_id = ?)) LIMIT 1")) {
            statement.setLong(1, tenantId);
            statement.setTimestamp(2, Timestamp.from(now));
            statement.setTimestamp(3, Timestamp.from(now));
            statement.setString(4, scopeType);
            statement.setString(5, scopeId);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next();
            }
        }
    }

    // ---------------------------------------------------------------- 내부

    private static void requireChange(Operator operator) throws Rejection {
        if (!operator.canChange()) {
            throw Rejection.forbidden();
        }
    }

    private static Rejection notFound() {
        return Rejection.notFound("그런 유지보수 창이 없다");
    }

    private static Rejection rejected(String pointer, String reason) {
        return new Rejection(422, "data.alerting.maintenance-rejected", "유지보수 창을 저장할 수 없다", reason,
                List.of(new Rejection.Item(pointer, reason)));
    }

    /**
     * 본문 → 값. 모양(타입·길이·모르는 칸)은 400, 뜻(시작·끝 순서, 대상 짝, 모르는 대상 종류)은 422다(alerting.yaml createMaintenanceWindow 표).
     * 사유는 적대적 입력처럼 다룬다 — 길이만 막고 화면이 글자로만 보인다.
     */
    private static Spec parse(String body) throws Rejection {
        JsonObject object = Fields.requestObject(body);
        for (String name : object.members().keySet()) {
            if (!SPEC_FIELDS.contains(name)) {
                throw Rejection.badRequest("/" + name, "모르는 칸이다");
            }
        }
        Optional<String> scopeType = nullableText(object, "scope_type");
        Optional<String> scopeId = nullableText(object, "scope_id");
        if (scopeId.filter(value -> value.isEmpty() || value.length() > MAX_SCOPE_ID).isPresent()) {
            throw Rejection.badRequest("/scope_id", "대상 값은 1~" + MAX_SCOPE_ID + "자다");
        }
        Optional<String> reason = nullableText(object, "reason");
        if (reason.filter(value -> value.length() > MAX_REASON).isPresent()) {
            throw Rejection.badRequest("/reason", "사유는 " + MAX_REASON + "자까지다");
        }
        Instant startsAt = timestamp(object, "starts_at");
        Instant endsAt = timestamp(object, "ends_at");
        if (scopeType.filter(type -> !Wire.SCOPE_TYPES.contains(type)).isPresent()) {
            throw rejected("/scope_type", "모르는 대상 종류다");
        }
        if (scopeType.isPresent() != scopeId.isPresent()) {
            throw rejected("/scope_id", "scope_type·scope_id는 함께 주거나 함께 뺀다");
        }
        if (!endsAt.isAfter(startsAt)) {
            throw rejected("/ends_at", "ends_at은 starts_at보다 뒤여야 한다");
        }
        return new Spec(scopeType, scopeId, startsAt, endsAt, reason);
    }

    /** 문자열 또는 null 칸. 다른 타입이면 400. */
    private static Optional<String> nullableText(JsonObject object, String name) throws Rejection {
        if (Fields.member(object, name).isEmpty()) {
            return Optional.empty();
        }
        Optional<String> text = Fields.text(object, name);
        if (text.isEmpty()) {
            throw Rejection.badRequest("/" + name, "문자열이어야 한다");
        }
        return text;
    }

    private static Instant timestamp(JsonObject object, String name) throws Rejection {
        Optional<String> text = Fields.text(object, name);
        if (text.isEmpty()) {
            throw Rejection.badRequest("/" + name, "필수 칸이다(RFC 3339)");
        }
        try {
            return OffsetDateTime.parse(text.get()).toInstant();
        } catch (DateTimeParseException e) {
            throw Rejection.badRequest("/" + name, "RFC 3339 시각이 아니다");
        }
    }

    private static void bindSpec(PreparedStatement statement, int first, Spec spec) throws SQLException {
        FiringIntake.setText(statement, first, spec.scopeType());
        FiringIntake.setText(statement, first + 1, spec.scopeId());
        statement.setTimestamp(first + 2, Timestamp.from(spec.startsAt()));
        statement.setTimestamp(first + 3, Timestamp.from(spec.endsAt()));
        FiringIntake.setText(statement, first + 4, spec.reason());
    }

    private static AuditTrail.Change change(Window window, Optional<String> before, Optional<String> after) {
        return new AuditTrail.Change(AuditTrail.MAINTENANCE_WRITE, "maintenance_window", Long.toString(window.id()),
                window.reason().orElse("유지보수 창"), before, after, List.of());
    }

    private static Optional<Window> find(Connection tx, long tenantId, long id) throws SQLException {
        return select(tx, tenantId, id, "");
    }

    private static Optional<Window> findForUpdate(Connection tx, long tenantId, long id) throws SQLException {
        return select(tx, tenantId, id, " FOR UPDATE");
    }

    private static Optional<Window> select(Connection tx, long tenantId, long id, String lock) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("SELECT " + COLUMNS
                + " FROM data.maintenance_window WHERE tenant_id = ? AND id = ?" + lock)) {
            statement.setLong(1, tenantId);
            statement.setLong(2, id);
            try (ResultSet rows = statement.executeQuery()) {
                return rows.next() ? Optional.of(read(rows)) : Optional.empty();
            }
        }
    }

    private static Window read(ResultSet rows) throws SQLException {
        Timestamp updated = rows.getTimestamp(10);
        return new Window(rows.getLong(1), rows.getLong(2), Optional.ofNullable(rows.getString(3)),
                Optional.ofNullable(rows.getString(4)), rows.getTimestamp(5).toInstant(),
                rows.getTimestamp(6).toInstant(), Optional.ofNullable(rows.getString(7)),
                rows.getTimestamp(8).toInstant(), rows.getString(9),
                updated == null ? Optional.empty() : Optional.of(updated.toInstant()));
    }

    private JsonObject toJson(Window window) {
        return toJson(window, clock.instant());
    }

    /** alerting.yaml MaintenanceWindow. */
    private JsonObject toJson(Window window, Instant now) {
        return JsonObject.builder()
                .put("id", window.id())
                .put("scope_type", Fields.nullableText(window.scopeType()))
                .put("scope_id", Fields.nullableText(window.scopeId()))
                .put("starts_at", window.startsAt().toString())
                .put("ends_at", window.endsAt().toString())
                .put("reason", Fields.nullableText(window.reason()))
                .put("state", window.state(now))
                .put("created_at", window.createdAt().toString())
                .put("created_by", AlertRows.userActor(window.tenantId(), window.createdBy(), operators))
                .put("updated_at", Fields.nullableText(window.updatedAt().map(Instant::toString)))
                .build();
    }

    /** 목록 커서: 정렬 방향 + 시작 시각(마이크로초) + 번호. 클라이언트가 고칠 수 있어 읽을 때 다시 검증한다. */
    private record Cursor(Instant startsAt, long id) {

        String encode(boolean includeEnded) {
            long micros = Math.addExact(Math.multiplyExact(startsAt.getEpochSecond(), 1_000_000L),
                    startsAt.getNano() / 1_000L);
            String text = (includeEnded ? "d" : "a") + "|" + micros + "|" + id;
            return Base64.getUrlEncoder().withoutPadding().encodeToString(text.getBytes(StandardCharsets.UTF_8));
        }

        static Cursor decode(String text, boolean includeEnded) throws Rejection {
            try {
                String[] parts = new String(Base64.getUrlDecoder().decode(text), StandardCharsets.UTF_8)
                        .split("\\|", -1);
                if (parts.length == 3 && parts[0].equals(includeEnded ? "d" : "a")) {
                    long micros = Long.parseLong(parts[1]);
                    long id = Long.parseLong(parts[2]);
                    if (id >= 1) {
                        return new Cursor(Instant.ofEpochSecond(Math.floorDiv(micros, 1_000_000L),
                                Math.floorMod(micros, 1_000_000L) * 1_000L), id);
                    }
                }
            } catch (IllegalArgumentException | java.time.DateTimeException e) {
                // Base64·숫자·시각 범위가 깨졌다. 아래에서 같은 400으로 답한다.
                throw Rejection.badRequest("커서가 올바르지 않다");
            }
            throw Rejection.badRequest("커서가 올바르지 않다");
        }
    }
}
