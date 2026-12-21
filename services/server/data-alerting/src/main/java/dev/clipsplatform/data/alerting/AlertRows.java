package dev.clipsplatform.data.alerting;

// data.alert 행 → 응답 JSON (alerting.yaml Alert·AlertNotice). 목록·상세·전이 응답·통지 본문이 같은 변환을 쓴다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Optional;

/** 행 변환. 상태가 없다. */
final class AlertRows {

    /** 응답에 쓰는 칸(SELECT 목록). 표 칸 이름만 — 입력이 아니다. */
    static final String COLUMNS = "id, tenant_id, site_id, rule_id, rule_version, rule_title, kind, severity, "
            + "scope_type, scope_id, group_values, handling_state, condition_state, assignee, count, fire_count, reopen_count, "
            + "first_at, last_at, in_maintenance, late_evaluated, resolution_reason, resolved_at, resolved_by, "
            + "resolved_by_kind, parent_alert_id, updated_at, severity_rank";

    private AlertRows() {
    }

    /** alerting.yaml Alert. */
    static JsonObject alert(ResultSet row, OperatorDirectory operators) throws SQLException {
        JsonObject.Builder alert = JsonObject.builder();
        fill(alert, row, operators);
        return alert.build();
    }

    /** Alert 칸을 builder에 채운다(AlertDetail이 이어서 칸을 더한다). */
    static void fill(JsonObject.Builder alert, ResultSet row, OperatorDirectory operators) throws SQLException {
        long tenantId = row.getLong("tenant_id");
        long site = row.getLong("site_id");
        boolean siteNull = row.wasNull();
        Optional<String> assignee = Optional.ofNullable(row.getString("assignee"));
        alert.put("id", row.getString("id"))
                .put("tenant_id", tenantId)
                .put("site_id", siteNull ? Json.ofNull() : Json.of(site))
                .put("rule_id", row.getString("rule_id"))
                .put("rule_version", row.getInt("rule_version"))
                .put("rule_title", row.getString("rule_title"))
                .put("kind", row.getString("kind"))
                .put("severity", row.getString("severity"))
                .put("scope_type", row.getString("scope_type"))
                .put("scope_id", row.getString("scope_id"))
                // 장비 이름 등은 장비 대장(device 계층)을 읽어야 한다. data 계층에서 바로 읽지 않고 화면이 채운다.
                .put("scope_name", Json.ofNull())
                .put("group_values", jsonArray(row.getString("group_values")))
                .put("handling_state", row.getString("handling_state"))
                .put("condition_state", row.getString("condition_state"))
                .put("assignee", assignee.isPresent() ? userActor(tenantId, assignee.get(), operators) : Json.ofNull())
                .put("count", row.getLong("count"))
                .put("fire_count", row.getLong("fire_count"))
                .put("reopen_count", row.getInt("reopen_count"))
                .put("first_at", time(row.getTimestamp("first_at")))
                .put("last_at", time(row.getTimestamp("last_at")))
                .put("in_maintenance", row.getBoolean("in_maintenance"))
                .put("late_evaluated", row.getBoolean("late_evaluated"))
                .put("resolution", resolution(row, tenantId, operators))
                .put("parent_alert_id", Fields.nullableText(Optional.ofNullable(row.getString("parent_alert_id"))))
                .put("updated_at", time(row.getTimestamp("updated_at")));
    }

    private static Json resolution(ResultSet row, long tenantId, OperatorDirectory operators) throws SQLException {
        String reason = row.getString("resolution_reason");
        if (reason == null) {
            return Json.ofNull();
        }
        Json by = "system".equals(row.getString("resolved_by_kind")) ? systemActor()
                : userActor(tenantId, row.getString("resolved_by"), operators);
        return JsonObject.builder().put("reason", reason).put("at", time(row.getTimestamp("resolved_at")))
                .put("by", by).build();
    }

    static JsonObject systemActor() {
        return JsonObject.builder().put("kind", "system").put("id", Json.ofNull()).put("display_name", Json.ofNull())
                .build();
    }

    static JsonObject userActor(long tenantId, String id, OperatorDirectory operators) {
        Optional<String> name = operators.find(tenantId, id).flatMap(Operator::displayName);
        return JsonObject.builder().put("kind", "user").put("id", id).put("display_name", Fields.nullableText(name))
                .build();
    }

    static String time(Timestamp timestamp) {
        return timestamp.toInstant().toString();
    }

    static String time(Instant instant) {
        return instant.toString();
    }

    static JsonArray jsonArray(String text) throws SQLException {
        try {
            if (Json.parse(text) instanceof JsonArray array) {
                return array;
            }
        } catch (JsonParseException e) {
            throw new SQLException("저장된 JSON을 읽을 수 없다", e);
        }
        throw new SQLException("저장된 JSON이 배열이 아니다");
    }
}
