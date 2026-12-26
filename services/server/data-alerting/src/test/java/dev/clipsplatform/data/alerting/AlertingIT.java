package dev.clipsplatform.data.alerting;

// 알람 저장소 통합 테스트(공유 PostgreSQL, DB clips_h30): 묶기·억제·유지보수 창·처리 상태 전이·자동 해결·룰·채널·감사.
// 기준: alerting.md §4.3.3·§4.5·§4.6, alerting.yaml "상태 모델"·"묶기·억제·재통지".

import static dev.clipsplatform.data.alerting.AlertingFixture.call;
import static dev.clipsplatform.data.alerting.AlertingFixture.fire;
import static dev.clipsplatform.data.alerting.AlertingFixture.firing;
import static dev.clipsplatform.data.alerting.AlertingFixture.json;
import static dev.clipsplatform.data.alerting.AlertingFixture.outcomes;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonObject;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("postgres")
class AlertingIT {

    private static final String FW = "fw.mass_block_same_src";
    private static final Instant T0 = Instant.parse("2026-12-21T01:00:00Z");

    private DataSource dataSource;
    private AlertingFixture.MutableClock clock;
    private Alerting alerting;
    private final List<String> console = new java.util.concurrent.CopyOnWriteArrayList<>();

    @BeforeEach
    void open() throws SQLException {
        dataSource = AlertingFixture.fresh();
        clock = new AlertingFixture.MutableClock(T0);
        alerting = AlertingFixture.open(dataSource, clock, (tenant, body) -> console.add(body));
    }

    @AfterEach
    void close() {
        alerting.close();
    }

    // ---------------------------------------------------------------- 묶기·억제

    @Test
    void groupsSuppressesAndOpensAfterWindow() throws Exception {
        AlertingApi.Response first = fire(alerting, firing("f-1", "fire", FW, "0", "10.0.0.1", 1000, T0));
        assertEquals(200, first.status(), first.body());
        assertEquals(List.of("opened"), outcomes(first));
        String alertId = AlertingFixture.alertId(first, 0).orElseThrow();

        // 열린 알람에 같은 키: 묶는다, 통지 없음. 다른 키: 새 알람. 같은 firing_id: duplicate.
        AlertingApi.Response more = fire(alerting,
                firing("f-2", "fire", FW, "0", "10.0.0.1", 1200, T0.plusSeconds(5)),
                firing("f-3", "update", FW, "0", "10.0.0.1", 300, T0.plusSeconds(15)),
                firing("f-4", "fire", FW, "0", "10.0.0.2", 1000, T0.plusSeconds(20)),
                firing("f-1", "fire", FW, "0", "10.0.0.1", 1000, T0));
        assertEquals(List.of("grouped", "grouped", "opened", "duplicate"), outcomes(more));
        assertEquals(Optional.of(alertId), AlertingFixture.alertId(more, 3));

        JsonObject alert = json(call(alerting, "GET", "/api/v1/alerts/" + alertId, ""));
        assertEquals(2500L, Fields.integer(alert, "count").orElseThrow());
        // 묶인 발동 횟수(AL-D28): 만든 f-1 + 다시 발동한 f-2. update(f-3)·중복은 세지 않는다.
        assertEquals(2L, Fields.integer(alert, "fire_count").orElseThrow());
        assertEquals(T0.plusSeconds(15).toString(), Fields.text(alert, "last_at").orElseThrow());

        // 해결 → 억제 창(15분) 안 재발: 다시 연다(reopen_count +1), 통지 없음.
        assertEquals(200, call(alerting, "POST", "/api/v1/alerts/" + alertId + "/resolve",
                "{\"reason\":\"fixed\"}").status());
        clock.advance(Duration.ofMinutes(10));
        AlertingApi.Response again = fire(alerting, firing("f-5", "fire", FW, "0", "10.0.0.1", 1000, T0.plusSeconds(600)));
        assertEquals(List.of("reopened"), outcomes(again));
        assertEquals(Optional.of(alertId), AlertingFixture.alertId(again, 0));
        JsonObject reopened = json(call(alerting, "GET", "/api/v1/alerts/" + alertId, ""));
        assertEquals("new", Fields.text(reopened, "handling_state").orElseThrow());
        assertEquals(1L, Fields.integer(reopened, "reopen_count").orElseThrow());
        assertEquals(3L, Fields.integer(reopened, "fire_count").orElseThrow());

        // 해결 → 억제 창이 지난 뒤 발동: 새 알람, 통지.
        call(alerting, "POST", "/api/v1/alerts/" + alertId + "/resolve", "{\"reason\":\"false_positive\"}");
        clock.advance(Duration.ofMinutes(16));
        AlertingApi.Response later = fire(alerting, firing("f-6", "fire", FW, "0", "10.0.0.1", 1000, T0.plusSeconds(1600)));
        assertEquals(List.of("opened"), outcomes(later));
        assertNotEquals(Optional.of(alertId), AlertingFixture.alertId(later, 0));

        // 통지는 새 알람 세 번(f-1, f-4, f-6)만 — 묶기·재발은 통지하지 않는다(AL-K2).
        waitFor(() -> console.size() >= 3);
        Thread.sleep(200);
        assertEquals(3, console.size());
    }

    @Test
    void reopenRefusesWhenSameKeyIsAlreadyOpen() throws Exception {
        // A 해결 → 억제 창 뒤 같은 키로 B가 열림 → A를 손으로 다시 열면 409(열린 알람은 키마다 하나). 저장소 오류(503)가 아니다.
        String first = AlertingFixture.alertId(fire(alerting, firing("k-1", "fire", FW, "0", "10.0.0.9", 1000, T0)), 0)
                .orElseThrow();
        assertEquals(200, call(alerting, "POST", "/api/v1/alerts/" + first + "/resolve", "{\"reason\":\"fixed\"}")
                .status());
        clock.advance(Duration.ofMinutes(16));
        String second = AlertingFixture.alertId(fire(alerting, firing("k-2", "fire", FW, "0", "10.0.0.9", 1000,
                T0.plusSeconds(960))), 0).orElseThrow();
        assertNotEquals(first, second);
        AlertingApi.Response refused = call(alerting, "POST", "/api/v1/alerts/" + first + "/reopen", "");
        assertEquals(409, refused.status(), refused.body());
        assertTrue(refused.body().contains("urn:problem:data.alerting.invalid-transition"), refused.body());
        assertEquals("resolved", Fields.text(json(call(alerting, "GET", "/api/v1/alerts/" + first, "")),
                "handling_state").orElseThrow());
        // 열린 B를 해결하면 A를 다시 열 수 있다.
        call(alerting, "POST", "/api/v1/alerts/" + second + "/resolve", "{\"reason\":\"fixed\"}");
        assertEquals("new", state(call(alerting, "POST", "/api/v1/alerts/" + first + "/reopen", "")));
    }

    @Test
    void storedSecretsDoNotFollowANewTarget() throws Exception {
        String hook = "{'name':'h','channel_type':'webhook','webhook':{'url':'https://hooks.example.test/a',"
                + "'headers':{'Authorization':'Bearer dev-not-a-real-token'},"
                + "'signing_secret':'" + AlertingFixture.randomSecret() + "'}}";
        String id = Fields.text(json(call(alerting, "POST", "/api/v1/notification-channels", q(hook))), "id")
                .orElseThrow();
        String path = "/api/v1/notification-channels/" + id;
        // 출처가 바뀌는데 헤더를 생략: 옛 헤더 값을 새 대상에 보내지 않는다(422).
        AlertingApi.Response moved = call(alerting, "PUT", path,
                q("{'name':'h','channel_type':'webhook','webhook':{'url':'https://other.example.test/a'}}"));
        assertEquals(422, moved.status(), moved.body());
        assertTrue(moved.body().contains("/webhook/headers"), moved.body());
        // 포트만 바뀌어도 다른 출처다.
        assertEquals(422, call(alerting, "PUT", path,
                q("{'name':'h','channel_type':'webhook','webhook':{'url':'https://hooks.example.test:8443/a'}}")).status());
        // 헤더를 다시 넣거나 지우면 된다.
        assertEquals(200, call(alerting, "PUT", path, q("{'name':'h','channel_type':'webhook','webhook':"
                + "{'url':'https://other.example.test/a','headers':{}}}")).status());

        String mail = "{'name':'m','channel_type':'email','email':{'smtp_host':'relay.example.test','smtp_port':587,"
                + "'starttls':true,'username':'u','password':'dev-not-a-real-password',"
                + "'from_address':'a@example.test','recipients':['b@example.test']}}";
        String mailId = Fields.text(json(call(alerting, "POST", "/api/v1/notification-channels", q(mail))), "id")
                .orElseThrow();
        String movedMail = mail.replace("relay.example.test", "relay2.example.test")
                .replace(",'password':'dev-not-a-real-password'", "");
        AlertingApi.Response refused = call(alerting, "PUT", "/api/v1/notification-channels/" + mailId, q(movedMail));
        assertEquals(422, refused.status(), refused.body());
        assertTrue(refused.body().contains("/email/password"), refused.body());
        // 같은 릴레이면 생략한 비밀번호를 그대로 둔다(이름 대소문자는 같은 릴레이).
        assertEquals(200, call(alerting, "PUT", "/api/v1/notification-channels/" + mailId,
                q(movedMail.replace("relay2.example.test", "RELAY.example.test"))).status());

        // 메일 릴레이의 링크 로컬·미지정 주소는 저장 때 거절한다. 루프백(같은 장비의 릴레이)은 받는다.
        assertEquals(422, call(alerting, "POST", "/api/v1/notification-channels",
                q(mail.replace("'m'", "'m2'").replace("relay.example.test", "169.254.169.254"))).status());
        assertEquals(422, call(alerting, "POST", "/api/v1/notification-channels",
                q(mail.replace("'m'", "'m3'").replace("relay.example.test", "0.0.0.0"))).status());
        assertEquals(201, call(alerting, "POST", "/api/v1/notification-channels",
                q(mail.replace("'m'", "'m4'").replace("relay.example.test", "127.0.0.1"))).status());
    }

    /** 시험 JSON을 홑따옴표로 적고 겹따옴표로 바꾼다(값에 홑따옴표가 없다). */
    private static String q(String json) {
        return json.replace('\'', '"');
    }

    @Test
    void maintenanceWindowStoresButDoesNotNotify() throws Exception {
        String windows = "/api/v1/maintenance-windows";
        // 거절: 끝이 시작보다 앞 → 422, 대상 짝이 안 맞음 → 422, 모르는 칸 → 400, 읽기 관리자 → 403.
        assertEquals(422, call(alerting, "POST", windows, window(T0.plusSeconds(60), T0, "")).status());
        assertEquals(422, call(alerting, "POST", windows, "{\"scope_type\":\"device\",\"starts_at\":\""
                + T0 + "\",\"ends_at\":\"" + T0.plusSeconds(60) + "\"}").status());
        assertEquals(400, call(alerting, "POST", windows, "{\"repeat\":\"weekly\",\"starts_at\":\"" + T0
                + "\",\"ends_at\":\"" + T0.plusSeconds(60) + "\"}").status());
        Operator reader = new Operator(0, "viewer", Optional.empty(), Operator.Role.READ_ONLY);
        assertEquals(403, AlertingFixture.call(alerting, "POST", windows, Map.of(),
                window(T0.minusSeconds(60), T0.plusSeconds(3600), ""), reader).status());

        AlertingApi.Response created = call(alerting, "POST", windows,
                window(T0.minusSeconds(60), T0.plusSeconds(3600), ",\"reason\":\"정기 점검\""));
        assertEquals(201, created.status(), created.body());
        JsonObject window = json(created);
        assertEquals("active", Fields.text(window, "state").orElseThrow());
        long windowId = Fields.integer(window, "id").orElseThrow();

        // 창 안의 발동: 알람은 만들고(in_maintenance) 통지하지 않는다(AL-D3).
        AlertingApi.Response response = fire(alerting, firing("m-1", "fire", FW, "0", "10.0.0.9", 1000, T0));
        assertEquals(List.of("maintenance"), outcomes(response));
        String alertId = AlertingFixture.alertId(response, 0).orElseThrow();
        JsonObject alert = json(call(alerting, "GET", "/api/v1/alerts/" + alertId, ""));
        assertEquals(Optional.of(true), Fields.bool(alert, "in_maintenance"));

        // 목록·조회·고치기: 고치면 updated_at이 찬다. 다른 번호는 404.
        JsonObject list = json(call(alerting, "GET", windows, ""));
        assertEquals(1, Fields.array(list, "windows").orElseThrow().size());
        assertEquals(404, call(alerting, "GET", windows + "/" + (windowId + 100), "").status());
        assertEquals(404, call(alerting, "GET", windows + "/x", "").status());
        AlertingApi.Response updated = call(alerting, "PUT", windows + "/" + windowId,
                window(T0.minusSeconds(60), T0.plusSeconds(1800), ""));
        assertEquals(200, updated.status(), updated.body());
        assertTrue(Fields.text(json(updated), "updated_at").isPresent());

        // 지우면 지금 끝난다 — 그 뒤의 발동은 통지한다. 지난 알람의 in_maintenance는 그대로다.
        assertEquals(204, call(alerting, "DELETE", windows + "/" + windowId, "").status());
        assertEquals(404, call(alerting, "DELETE", windows + "/" + windowId, "").status());
        Thread.sleep(300);
        assertTrue(console.isEmpty());
        assertEquals(List.of("opened"), outcomes(fire(alerting, firing("m-2", "fire", FW, "0", "10.0.0.8", 1000, T0))));
        waitFor(() -> console.size() == 1);
        assertEquals(Optional.of(true), Fields.bool(json(call(alerting, "GET", "/api/v1/alerts/" + alertId, "")),
                "in_maintenance"));

        // 끝난 창은 기본 목록에서 빠지고 include_ended=true로 보인다(시작 늦은 순, 커서).
        call(alerting, "POST", windows, window(T0.minusSeconds(7200), T0.minusSeconds(3600), ""));
        call(alerting, "POST", windows, window(T0.minusSeconds(9000), T0.minusSeconds(8000), ""));
        assertEquals(0, Fields.array(json(call(alerting, "GET", windows, "")), "windows").orElseThrow().size());
        JsonObject ended = json(AlertingFixture.call(alerting, "GET", windows,
                Map.of("include_ended", List.of("true"), "limit", List.of("1")), "", Operator.development()));
        assertEquals(Optional.of(true), Fields.bool(Fields.object(ended, "page").orElseThrow(), "has_more"));
        String cursor = Fields.text(Fields.object(ended, "page").orElseThrow(), "next_cursor").orElseThrow();
        JsonObject second = json(AlertingFixture.call(alerting, "GET", windows,
                Map.of("include_ended", List.of("true"), "limit", List.of("1"), "cursor", List.of(cursor)), "",
                Operator.development()));
        JsonObject older = (JsonObject) Fields.array(second, "windows").orElseThrow().get(0);
        assertEquals(T0.minusSeconds(9000).toString(), Fields.text(older, "starts_at").orElseThrow());
    }

    private static String window(Instant startsAt, Instant endsAt, String extra) {
        return "{\"starts_at\":\"" + startsAt + "\",\"ends_at\":\"" + endsAt + "\"" + extra + "}";
    }

    @Test
    void severityRaiseRenotifies() throws Exception {
        String rule = userRule("medium", List.of());
        AlertingApi.Response first = fire(alerting, firing("s-1", "fire", rule, "0", "10.0.0.1", 5, T0));
        assertEquals(List.of("opened"), outcomes(first));
        // 같은 판(뜻은 그대로)에서 심각도만 올린다 → 열린 알람에 다시 발동하면 재통지(AL-D23).
        assertEquals(200, call(alerting, "PUT", "/api/v1/alert-rules/" + rule, ruleBody("high", List.of())).status());
        AlertingApi.Response raised = fire(alerting, firing("s-2", "fire", rule, "0", "10.0.0.1", 5, T0.plusSeconds(1)));
        assertEquals(List.of("severity_raised"), outcomes(raised));
        waitFor(() -> console.size() >= 2);
        assertTrue(console.get(1).contains("\"event\":\"alert.severity_raised\""));
        assertTrue(console.get(1).contains("\"previous_severity\":\"medium\""));
    }

    // ---------------------------------------------------------------- 처리 상태

    @Test
    void handlingTransitions() throws Exception {
        String alertId = AlertingFixture.alertId(fire(alerting, firing("h-1", "fire", FW, "0", "10.0.0.1", 1000, T0)), 0)
                .orElseThrow();
        String base = "/api/v1/alerts/" + alertId;
        assertEquals("acknowledged", state(call(alerting, "POST", base + "/ack", "{\"memo\":\"보는 중\"}")));
        // 이미 확인: 200, 바뀌지 않음.
        assertEquals("acknowledged", state(call(alerting, "POST", base + "/ack", "")));
        AlertingApi.Response assigned = call(alerting, "POST", base + "/assign", "{\"assignee\":\"me\"}");
        assertEquals("assigned", state(assigned));
        assertEquals("development", Fields.text(Fields.object(json(assigned), "assignee").orElseThrow(), "id")
                .orElseThrow());
        assertEquals(400, call(alerting, "POST", base + "/resolve", "{\"reason\":\"auto\"}").status());
        assertEquals("resolved", state(call(alerting, "POST", base + "/resolve", "{\"reason\":\"fixed\",\"memo\":\"차단\"}")));
        AlertingApi.Response invalid = call(alerting, "POST", base + "/ack", "");
        assertEquals(409, invalid.status());
        assertTrue(invalid.body().contains("urn:problem:data.alerting.invalid-transition"));
        AlertingApi.Response reopened = call(alerting, "POST", base + "/reopen", "");
        assertEquals("new", state(reopened));
        // 담당자는 다시 열어도 남는다.
        assertTrue(Fields.object(json(reopened), "assignee").isPresent());

        AlertingApi.Response memo = call(alerting, "POST", base + "/memos", "{\"text\":\"오탐 아님\"}");
        assertEquals(201, memo.status());
        assertEquals("memo", Fields.text(json(memo), "kind").orElseThrow());

        // 읽기 관리자는 처리할 수 없다(403). 읽기는 된다.
        Operator reader = new Operator(0, "viewer", Optional.empty(), Operator.Role.READ_ONLY);
        assertEquals(403, call(alerting, "POST", base + "/ack", Map.of(), "", reader).status());
        assertEquals(200, call(alerting, "GET", base, Map.of(), "", reader).status());

        JsonObject detail = json(call(alerting, "GET", base, ""));
        List<String> kinds = new ArrayList<>();
        for (Json activity : Fields.array(detail, "activities").orElseThrow().items()) {
            kinds.add(Fields.text((JsonObject) activity, "kind").orElseThrow());
        }
        // 최근 순: memo, state(reopen), memo(차단), state(resolve), assign, state(assign), memo(보는 중), state(ack)
        assertEquals(List.of("memo", "state", "memo", "state", "assign", "state", "memo", "state"), kinds);
        JsonObject evidence = Fields.object(detail, "evidence").orElseThrow();
        assertTrue(evidence.toJson().contains("\"op\":\"and\""));
        assertEquals(T0.plusSeconds(1).toString(),
                Fields.text(Fields.object(evidence, "time_range").orElseThrow(), "to").orElseThrow());
        assertEquals(404, call(alerting, "GET", "/api/v1/alerts/nope", "").status());
    }

    @Test
    void autoResolveOnlyUntouchedHealthAlerts() throws Exception {
        String untouched = AlertingFixture.alertId(fire(alerting,
                firing("p-1", "fire", "sys.process_down", "ingest/go", null, 1, T0)), 0).orElseThrow();
        String touched = AlertingFixture.alertId(fire(alerting,
                firing("p-2", "fire", "sys.process_down", "store", null, 1, T0)), 0).orElseThrow();
        call(alerting, "POST", "/api/v1/alerts/" + touched + "/ack", "");
        assertEquals(List.of("cleared", "cleared"), outcomes(fire(alerting,
                firing("p-3", "clear", "sys.process_down", "ingest/go", null, 0, T0.plusSeconds(10)),
                firing("p-4", "clear", "sys.process_down", "store", null, 0, T0.plusSeconds(10)))));
        JsonObject resolved = json(call(alerting, "GET", "/api/v1/alerts/" + untouched, ""));
        assertEquals("resolved", Fields.text(resolved, "handling_state").orElseThrow());
        assertEquals("auto", Fields.text(Fields.object(resolved, "resolution").orElseThrow(), "reason").orElseThrow());
        JsonObject stillOpen = json(call(alerting, "GET", "/api/v1/alerts/" + touched, ""));
        assertEquals("acknowledged", Fields.text(stillOpen, "handling_state").orElseThrow());
        assertEquals("cleared", Fields.text(stillOpen, "condition_state").orElseThrow());
        // 열린 알람이 없는 clear·update는 무시한다.
        assertEquals(List.of("ignored", "ignored"), outcomes(fire(alerting,
                firing("p-5", "clear", "sys.process_down", "journal", null, 0, T0),
                firing("p-6", "update", FW, "0", "10.9.9.9", 3, T0))));
    }

    @Test
    void listFiltersSortsAndPages() throws Exception {
        for (int i = 0; i < 5; i++) {
            fire(alerting, firing("l-" + i, "fire", FW, "0", "10.0.1." + i, 1000, T0.plusSeconds(i)));
        }
        fire(alerting, firing("l-p", "fire", "sys.process_down", "ingest/go", null, 1, T0));
        JsonObject page = json(call(alerting, "GET", "/api/v1/alerts", Map.of("limit", List.of("4")), "",
                Operator.development()));
        JsonArray alerts = Fields.array(page, "alerts").orElseThrow();
        assertEquals(4, alerts.size());
        // 심각도 내림차순: critical(프로세스 중단)이 먼저.
        assertEquals("critical", Fields.text((JsonObject) alerts.get(0), "severity").orElseThrow());
        JsonObject info = Fields.object(page, "page").orElseThrow();
        assertEquals(Optional.of(true), Fields.bool(info, "has_more"));
        // 목록은 알람 엔진의 마지막 판정 시각을 함께 준다(AlertListResponse.engine). 이 시험은 평가기를 돌리지 않았다.
        JsonObject engine = Fields.object(page, "engine").orElseThrow();
        assertEquals(Optional.of(1L), Fields.integer(engine, "interval_seconds"));
        assertTrue(Fields.bool(engine, "stale").isPresent());
        String cursor = Fields.text(info, "next_cursor").orElseThrow();
        JsonObject rest = json(call(alerting, "GET", "/api/v1/alerts",
                Map.of("limit", List.of("4"), "cursor", List.of(cursor)), "", Operator.development()));
        assertEquals(2, Fields.array(rest, "alerts").orElseThrow().size());
        assertEquals(Optional.of(false), Fields.bool(Fields.object(rest, "page").orElseThrow(), "has_more"));

        JsonObject health = json(call(alerting, "GET", "/api/v1/alerts", Map.of("kind", List.of("health")), "",
                Operator.development()));
        assertEquals(1, Fields.array(health, "alerts").orElseThrow().size());
        assertEquals(400, call(alerting, "GET", "/api/v1/alerts", Map.of("severity", List.of("huge")), "",
                Operator.development()).status());
        assertEquals(400, call(alerting, "GET", "/api/v1/alerts",
                Map.of("sort", List.of("last_at"), "cursor", List.of(cursor)), "", Operator.development()).status());
    }

    @Test
    void periodSummaryCountsRaisedResolvedAndOpenAtEnd() throws Exception {
        // FX12(alerting.yaml summarizeAlerts): 세 알람이 T0~T0+2초에 생기고, A는 1시간 뒤, B는 3시간 뒤 해결, C는 열려 있다.
        String a = AlertingFixture.alertId(fire(alerting, firing("s-a", "fire", FW, "0", "10.0.2.1", 1000, T0)), 0)
                .orElseThrow();
        String b = AlertingFixture.alertId(fire(alerting, firing("s-b", "fire", FW, "0", "10.0.2.2", 1000,
                T0.plusSeconds(1))), 0).orElseThrow();
        fire(alerting, firing("s-c", "fire", FW, "0", "10.0.2.3", 1000, T0.plusSeconds(2)));
        clock.advance(Duration.ofHours(1));
        call(alerting, "POST", "/api/v1/alerts/" + a + "/resolve", "{\"reason\":\"fixed\"}");
        clock.advance(Duration.ofHours(2));
        call(alerting, "POST", "/api/v1/alerts/" + b + "/resolve", "{\"reason\":\"fixed\"}");

        JsonObject first = summary(T0, T0.plus(Duration.ofHours(2)), Map.of());
        assertEquals(Optional.of(3L), Fields.integer(first, "raised"));
        assertEquals(Optional.of(1L), Fields.integer(first, "resolved"), "A만 기간 안에 해결");
        assertEquals(Optional.of(2L), Fields.integer(first, "open_at_end"), "B는 기간 뒤에 해결, C는 열려 있다");
        assertEquals(3600.0, mean(first), 1e-6);

        JsonObject second = summary(T0.plus(Duration.ofHours(2)), T0.plus(Duration.ofHours(4)), Map.of());
        assertEquals(Optional.of(0L), Fields.integer(second, "raised"));
        assertEquals(Optional.of(1L), Fields.integer(second, "resolved"));
        assertEquals(Optional.of(1L), Fields.integer(second, "open_at_end"));
        assertEquals(10799.0, mean(second), 1e-6);

        // 해결이 없으면 평균은 null(0이 아니다). 룰 종류·장비 유형으로 거른다(목록과 같은 인자).
        JsonObject health = summary(T0, T0.plus(Duration.ofHours(2)), Map.of("kind", List.of("health")));
        assertEquals(Optional.of(0L), Fields.integer(health, "raised"));
        assertTrue(health.toJson().contains("\"mean_resolve_seconds\":null"), health.toJson());
        JsonObject other = summary(T0, T0.plus(Duration.ofHours(2)), Map.of("device_type_code", List.of("999")));
        assertEquals(Optional.of(0L), Fields.integer(other, "raised"), "그 유형에 걸린 룰이 없다");

        // 보고서가 쓰는 공개 메서드는 HTTP와 같은 숫자다(RP-R12).
        AlertPeriodSummary direct = alerting.summarizeAlerts(0, T0, T0.plus(Duration.ofHours(2)), Set.of(), Set.of());
        assertEquals(first.toJson(), direct.toJson().toJson());

        // 기간은 필수, 거꾸로·400일 초과는 400.
        assertEquals(400, call(alerting, "GET", "/api/v1/alerts/summary", Map.of(), "", Operator.development()).status());
        assertEquals(400, call(alerting, "GET", "/api/v1/alerts/summary", Map.of("from", List.of(T0.toString()),
                "to", List.of(T0.toString())), "", Operator.development()).status());
        assertEquals(400, call(alerting, "GET", "/api/v1/alerts/summary", Map.of("from", List.of(T0.toString()),
                "to", List.of(T0.plus(Duration.ofDays(401)).toString())), "", Operator.development()).status());
        // 메서드가 틀리면 404(common.yaml 등록부에 405가 없다 — 다른 경로와 같다).
        assertEquals(404, call(alerting, "POST", "/api/v1/alerts/summary", "").status());
    }

    private static double mean(JsonObject summary) {
        return ((dev.clipsplatform.data.query.json.JsonNumber) Fields.member(summary, "mean_resolve_seconds").orElseThrow())
                .doubleValue();
    }

    private JsonObject summary(Instant from, Instant to, Map<String, List<String>> extra) throws Exception {
        Map<String, List<String>> query = new java.util.HashMap<>(extra);
        query.put("from", List.of(from.toString()));
        query.put("to", List.of(to.toString()));
        AlertingApi.Response response = call(alerting, "GET", "/api/v1/alerts/summary", query, "", Operator.development());
        assertEquals(200, response.status(), response.body());
        return json(response);
    }

    // ---------------------------------------------------------------- 룰·채널·감사

    @Test
    void rulesStoreKindOverrideAndAudit() throws Exception {
        String rule = userRule("medium", List.of());
        JsonObject created = json(call(alerting, "GET", "/api/v1/alert-rules/" + rule, ""));
        assertEquals("realtime", Fields.text(created, "kind").orElseThrow());
        assertEquals("15m", Fields.text(created, "suppress").orElseThrow());

        String regex = "{\"title\":\"정규식\",\"applies_to\":\"*\",\"scope\":\"tenant\",\"severity\":\"low\","
                + "\"filter\":{\"op\":\"regex\",\"field\":\"url\",\"pattern\":\"a.*\"},"
                + "\"threshold\":{\"window\":\"5m\",\"count_gte\":1}}";
        JsonObject periodic = json(call(alerting, "POST", "/api/v1/alert-rules", regex));
        assertEquals("periodic", Fields.text(periodic, "kind").orElseThrow());
        assertEquals(List.of("regex"), Fields.texts(periodic, "kind_reasons").orElseThrow());

        // 뜻이 바뀌면 rule_version +1, 제목만 바뀌면 그대로.
        String body = ruleBody("medium", List.of()).replace("\"count_gte\":5", "\"count_gte\":6");
        assertEquals(2L, Fields.integer(json(call(alerting, "PUT", "/api/v1/alert-rules/" + rule, body)),
                "rule_version").orElseThrow());
        assertEquals(2L, Fields.integer(json(call(alerting, "PUT", "/api/v1/alert-rules/" + rule,
                body.replace("시험 룰", "시험 룰 2"))), "rule_version").orElseThrow());

        // 기본 룰: 고치기·지우기는 409, 덮어쓰기는 된다. 사용자 룰에 덮어쓰기는 409.
        assertTrue(call(alerting, "PUT", "/api/v1/alert-rules/" + FW, ruleBody("low", List.of())).body()
                .contains("data.alerting.builtin-rule"));
        assertEquals(409, call(alerting, "DELETE", "/api/v1/alert-rules/" + FW, "").status());
        JsonObject overridden = json(call(alerting, "PUT", "/api/v1/alert-rules/" + FW + "/override",
                "{\"enabled\":false,\"threshold\":{\"window\":\"1m\",\"count_gte\":5000}}"));
        assertEquals(Optional.of(false), Fields.bool(overridden, "enabled"));
        assertEquals(5000L, Fields.integer(Fields.object(overridden, "threshold").orElseThrow(), "count_gte")
                .orElseThrow());
        assertTrue(call(alerting, "PUT", "/api/v1/alert-rules/" + rule + "/override", "{\"enabled\":false}").body()
                .contains("data.alerting.user-rule"));
        assertEquals(422, call(alerting, "PUT", "/api/v1/alert-rules/sys.process_down/override",
                "{\"threshold\":{\"window\":\"1m\",\"count_gte\":1}}").status());
        // 끈 기본 룰의 발동은 무시한다.
        assertEquals(List.of("ignored"), outcomes(fire(alerting, firing("o-1", "fire", FW, "0", "1.1.1.1", 9999, T0))));
        assertEquals(200, call(alerting, "DELETE", "/api/v1/alert-rules/" + FW + "/override", "").status());

        // 없는 채널 → 422 rule-rejected. 집계인데 condition 없음 → 422.
        AlertingApi.Response missing = call(alerting, "POST", "/api/v1/alert-rules", ruleBody("low", List.of("ch-nope")));
        assertEquals(422, missing.status());
        assertTrue(missing.body().contains("/channels/0"));
        // 코드표에 없는 장비 유형 이름 → 422 rule-rejected(H36 lead 결정 ②). 고치기도 같다. 모양이 틀린 이름은 여전히 400이다.
        AlertingApi.Response unknownType = call(alerting, "POST", "/api/v1/alert-rules",
                ruleBody("low", List.of()).replace("[\"NGFW\"]", "[\"NGFW\",\"NO_SUCH_TYPE\"]"));
        assertEquals(422, unknownType.status(), unknownType.body());
        assertTrue(unknownType.body().contains("urn:problem:data.alerting.rule-rejected"), unknownType.body());
        assertTrue(unknownType.body().contains("/applies_to/1"), unknownType.body());
        assertEquals(422, call(alerting, "PUT", "/api/v1/alert-rules/" + rule,
                ruleBody("low", List.of()).replace("[\"NGFW\"]", "[\"NO_SUCH_TYPE\"]")).status());
        assertEquals(400, call(alerting, "POST", "/api/v1/alert-rules",
                ruleBody("low", List.of()).replace("[\"NGFW\"]", "[\"bad name\"]")).status());
        assertEquals(204, call(alerting, "DELETE", "/api/v1/alert-rules/" + rule, "").status());
        assertEquals(404, call(alerting, "GET", "/api/v1/alert-rules/" + rule, "").status());

        List<String> actions = auditActions();
        // 만들기 2·고치기 2·덮어쓰기·되돌리기·지우기 = 7건, 동작은 계약의 x-permission 그대로(access.md §4.4.2).
        assertEquals(java.util.Collections.nCopies(7, AuditTrail.RULE_WRITE), actions);
        // 알람 처리는 감사하지 않는다(사용자 결정 2026-12-21: 주요 설정 변경만).
    }

    // ---------------------------------------------------------------- FC1: 장비 유형으로 알람 거르기·룰 기본값

    @Test
    void alertsFilterByDeviceTypeOfRule() throws Exception {
        // IPS에 걸린 사용자 룰 + "*" 사용자 룰. 기본 룰 FW는 NGFW에 걸렸다.
        String ips = userRule("medium", List.of());
        assertEquals(200, call(alerting, "PUT", "/api/v1/alert-rules/" + ips,
                ruleBody("medium", List.of()).replace("[\"NGFW\"]", "[\"IPS\"]")).status());
        String any = userRule("low", List.of());
        assertEquals(200, call(alerting, "PUT", "/api/v1/alert-rules/" + any,
                ruleBody("low", List.of()).replace("[\"NGFW\"]", "\"*\"")).status());
        int ipsVersion = Fields.integer(json(call(alerting, "GET", "/api/v1/alert-rules/" + ips, "")), "rule_version")
                .orElseThrow().intValue();
        int anyVersion = Fields.integer(json(call(alerting, "GET", "/api/v1/alert-rules/" + any, "")), "rule_version")
                .orElseThrow().intValue();
        assertEquals(List.of("opened", "opened", "opened"), outcomes(fire(alerting,
                firing("t-1", "fire", FW, "0", "10.0.0.1", 1000, T0),
                firing("t-2", "fire", ips, "0", "10.0.0.2", 5, T0).replace("\"rule_version\":1", "\"rule_version\":" + ipsVersion),
                firing("t-3", "fire", any, "0", "10.0.0.3", 5, T0).replace("\"rule_version\":1", "\"rule_version\":" + anyVersion))));

        assertEquals(List.of(ips), alertRules(List.of(String.valueOf(PeriodicFixture.IPS))));
        assertEquals(List.of(FW), alertRules(List.of(String.valueOf(PeriodicFixture.NGFW))));
        assertEquals(List.of(FW, ips).stream().sorted().toList(),
                alertRules(List.of(String.valueOf(PeriodicFixture.NGFW), String.valueOf(PeriodicFixture.IPS))).stream()
                        .sorted().toList());
        // 걸린 룰이 없는 코드는 오류가 아니라 빈 목록이다. "*" 룰의 알람은 어느 유형에도 들지 않는다.
        assertEquals(List.of(), alertRules(List.of("999")));
        // rule_id와 함께면 둘 다 맞아야 한다.
        AlertingApi.Response both = call(alerting, "GET", "/api/v1/alerts", Map.of("device_type_code",
                List.of(String.valueOf(PeriodicFixture.IPS)), "rule_id", List.of(FW)), "", Operator.development());
        assertEquals(0, Fields.array(json(both), "alerts").orElseThrow().size(), both.body());
        // 인자 없으면 셋 다.
        assertEquals(3, Fields.array(json(call(alerting, "GET", "/api/v1/alerts", "")), "alerts").orElseThrow().size());

        for (List<String> bad : List.of(List.of("x"), List.of("0"), List.of("4294967296"),
                java.util.Collections.nCopies(17, "1"))) {
            AlertingApi.Response rejected = call(alerting, "GET", "/api/v1/alerts", Map.of("device_type_code", bad), "",
                    Operator.development());
            assertEquals(400, rejected.status(), bad + " → " + rejected.body());
        }
    }

    @Test
    void rulesCarryContentDefaults() throws Exception {
        JsonObject builtin = json(call(alerting, "PUT", "/api/v1/alert-rules/" + FW + "/override",
                "{\"suppress\":\"1h\",\"threshold\":{\"window\":\"5m\",\"count_gte\":3000}}"));
        // 적용 값은 덮어쓴 값이고, defaults는 콘텐츠 값 그대로다 — 칸 하나만 되돌릴 수 있게.
        assertEquals("1h", Fields.text(builtin, "suppress").orElseThrow());
        JsonObject defaults = Fields.object(builtin, "defaults").orElseThrow();
        assertEquals("{\"enabled\":true,\"threshold\":{\"window\":\"1m\",\"count_gte\":1000},\"suppress\":\"15m\","
                + "\"channels\":[],\"health_params\":null,\"health_levels\":null}", defaults.toJson());
        // 덮어쓰기를 지워도 같다.
        JsonObject reset = json(call(alerting, "DELETE", "/api/v1/alert-rules/" + FW + "/override", ""));
        assertEquals(defaults.toJson(), Fields.object(reset, "defaults").orElseThrow().toJson());
        // 장애 룰은 임계가 없다. 사용자 룰은 기본값이 없다(null).
        JsonObject health = json(call(alerting, "GET", "/api/v1/alert-rules/sys.process_down", ""));
        JsonObject healthDefaults = Fields.object(health, "defaults").orElseThrow();
        assertTrue(healthDefaults.find("threshold").orElseThrow() instanceof JsonNull, health.toJson());
        String rule = userRule("medium", List.of());
        assertTrue(json(call(alerting, "GET", "/api/v1/alert-rules/" + rule, "")).find("defaults").orElseThrow()
                instanceof JsonNull);
    }

    /** {@code device_type_code}로 거른 알람의 룰 ID(목록 순서). */
    private List<String> alertRules(List<String> codes) {
        AlertingApi.Response response = call(alerting, "GET", "/api/v1/alerts", Map.of("device_type_code", codes), "",
                Operator.development());
        assertEquals(200, response.status(), response.body());
        return Fields.array(json(response), "alerts").orElseThrow().items().stream()
                .map(item -> Fields.text((JsonObject) item, "rule_id").orElseThrow()).toList();
    }

    @Test
    void channelsHideSecretsAndRefuseUnsafeTargets() throws Exception {
        String spec = "{\"name\":\"메신저\",\"channel_type\":\"webhook\",\"webhook\":{\"url\":\"https://hooks.example.test/a\","
                + "\"headers\":{\"Authorization\":\"Bearer dev-not-a-real-token\"},"
                + "\"signing_secret\":\"dev-not-a-real-signing-secret-0123456789\"}}";
        AlertingApi.Response created = call(alerting, "POST", "/api/v1/notification-channels", spec);
        assertEquals(201, created.status(), created.body());
        assertFalse(created.body().contains("dev-not-a-real"));
        String id = Fields.text(json(created), "id").orElseThrow();
        JsonObject webhook = Fields.object(json(created), "webhook").orElseThrow();
        assertEquals(List.of("Authorization"), Fields.texts(webhook, "header_names").orElseThrow());
        assertEquals(Optional.of(true), Fields.bool(webhook, "signing_secret_set"));
        // 저장된 행에도 평문 비밀이 없다(AL-N9).
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT config::text || coalesce(secrets, '') FROM data.notification_channel WHERE id = ?")) {
            statement.setString(1, id);
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                assertFalse(rows.getString(1).contains("dev-not-a-real"));
            }
        }
        // 비밀 값을 생략하고 고치면 그대로 남는다.
        AlertingApi.Response updated = call(alerting, "PUT", "/api/v1/notification-channels/" + id,
                "{\"name\":\"메신저2\",\"channel_type\":\"webhook\",\"webhook\":{\"url\":\"https://hooks.example.test/b\"}}");
        assertEquals(200, updated.status(), updated.body());
        assertEquals(Optional.of(true), Fields.bool(Fields.object(json(updated), "webhook").orElseThrow(),
                "signing_secret_set"));

        assertEquals(422, call(alerting, "POST", "/api/v1/notification-channels",
                spec.replace("https://hooks.example.test/a", "http://hooks.example.test/a")).status());
        assertEquals(422, call(alerting, "POST", "/api/v1/notification-channels",
                "{\"name\":\"c\",\"channel_type\":\"console\"}").status());
        assertEquals(422, call(alerting, "POST", "/api/v1/notification-channels",
                spec.replace("Authorization", "X-Webhook-Id")).status());
        assertEquals(409, call(alerting, "POST", "/api/v1/notification-channels",
                spec.replace("메신저", "메신저2")).status());

        // 룰이 쓰는 채널은 지울 수 없다.
        String rule = userRule("low", List.of(id));
        AlertingApi.Response inUse = call(alerting, "DELETE", "/api/v1/notification-channels/" + id, "");
        assertEquals(409, inUse.status());
        assertTrue(inUse.body().contains(rule));
        call(alerting, "DELETE", "/api/v1/alert-rules/" + rule, "");
        assertEquals(204, call(alerting, "DELETE", "/api/v1/notification-channels/" + id, "").status());

        List<String> actions = auditActions();
        // 만들기·고치기·지우기 3건(채널) + 룰 만들기·지우기 2건.
        assertEquals(3, actions.stream().filter(AuditTrail.CHANNEL_WRITE::equals).count());
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT count(*) FROM platform.audit_outbox WHERE coalesce(change_before::text, '') "
                                + "|| coalesce(change_after::text, '') LIKE '%dev-not-a-real%'")) {
            try (ResultSet rows = statement.executeQuery()) {
                rows.next();
                assertEquals(0, rows.getInt(1));
            }
        }
    }

    // ---------------------------------------------------------------- 도우미

    private String userRule(String severity, List<String> channels) {
        AlertingApi.Response response = call(alerting, "POST", "/api/v1/alert-rules", ruleBody(severity, channels));
        assertEquals(201, response.status(), response.body());
        return Fields.text(json(response), "id").orElseThrow();
    }

    static String ruleBody(String severity, List<String> channels) {
        StringBuilder list = new StringBuilder();
        for (String channel : channels) {
            list.append(list.isEmpty() ? "" : ",").append('"').append(channel).append('"');
        }
        return "{\"title\":\"시험 룰\",\"applies_to\":[\"NGFW\"],\"scope\":\"tenant\",\"severity\":\"" + severity + "\","
                + "\"filter\":{\"op\":\"eq\",\"field\":\"action\",\"value\":{\"type\":\"string\",\"value\":\"deny\"}},"
                + "\"threshold\":{\"window\":\"1m\",\"count_gte\":5},\"group_by\":[\"src_ip\"],\"channels\":[" + list
                + "]}";
    }

    private static String state(AlertingApi.Response response) {
        assertEquals(200, response.status(), response.body());
        return Fields.text(json(response), "handling_state").orElseThrow();
    }

    private List<String> auditActions() throws SQLException {
        List<String> actions = new ArrayList<>();
        try (Connection connection = dataSource.getConnection();
                PreparedStatement statement = connection.prepareStatement(
                        "SELECT action FROM platform.audit_outbox ORDER BY seq");
                ResultSet rows = statement.executeQuery()) {
            while (rows.next()) {
                actions.add(rows.getString(1));
            }
        }
        return actions;
    }

    static void waitFor(java.util.function.BooleanSupplier condition) throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > deadline) {
                throw new AssertionError("10초 안에 조건이 참이 되지 않았다");
            }
            Thread.sleep(20);
        }
    }
}
