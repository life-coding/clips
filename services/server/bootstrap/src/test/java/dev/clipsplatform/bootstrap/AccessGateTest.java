package dev.clipsplatform.bootstrap;

// 인증·권한 필터 (작업 P3 완료 기준): 401/403 구분(common.yaml §5), 읽기 관리자 거부(바꾸기·내보내기·알람 처리·계정),
// 분류 없는 경로 거부(AC-N5), 비밀번호 변경 강제(AC-R3), CSRF(AC-N4). 세션 저장소는 가짜다 — DB 없이 돈다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.app.visibility.search.ApiRequest;
import dev.clipsplatform.app.visibility.search.ApiResponse;
import dev.clipsplatform.platform.authz.AccessTable;
import dev.clipsplatform.platform.authz.AccountKind;
import dev.clipsplatform.platform.iam.Principal;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AccessGateTest {

    private static final AccessTable TABLE = AccessTable.load();
    private static final String HOST = "console.example.test:8080";

    private static Principal principal(AccountKind kind, boolean mustChange) {
        return new Principal("u-" + kind.wire(), 0, kind.wire() + "-user", "이름", Optional.empty(), kind,
                Set.copyOf(kind.permissions()), mustChange, Optional.empty(), false, "s-1",
                Instant.parse("2026-12-21T12:00:00Z"), Optional.of(java.time.Duration.ofMinutes(30)));
    }

    /** 쿠키 값 → 주체. 키는 계정 종류 이름(실제 식별자 모양과 다르다 — 이 테스트는 필터만 본다). */
    private static AccessGate gate(boolean mustChange) {
        Map<String, Principal> sessions = new LinkedHashMap<>();
        for (AccountKind kind : AccountKind.values()) {
            sessions.put(kind.wire(), principal(kind, mustChange));
        }
        return new AccessGate(TABLE, (token, background) -> Optional.ofNullable(sessions.get(token)),
                List.of("http://127.0.0.1:5175"));
    }

    private static ApiRequest request(String method, String path, Optional<String> session) {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("host", HOST);
        headers.put("origin", "http://" + HOST);
        session.ifPresent(value -> headers.put("cookie", "theme=dark; session=" + value));
        return new ApiRequest(method, path, Map.of(), headers, "");
    }

    private static int status(AccessGate gate, String method, String path, Optional<String> session) {
        return gate.check(request(method, path, session)).denial().map(ApiResponse::status).orElse(200);
    }

    @Test
    void readonlyAdminViewsButCannotChangeExportOrManage() {
        AccessGate gate = gate(false);
        Optional<String> readonly = Optional.of("readonly");
        assertEquals(200, status(gate, "POST", "/api/v1/logs/search", readonly), "원본 포함 보기는 된다(AC-D1)");
        assertEquals(200, status(gate, "GET", "/api/v1/alerts", readonly));
        assertEquals(403, status(gate, "POST", "/api/v1/logs/export", readonly), "내보내기(S3)");
        assertEquals(403, status(gate, "POST", "/api/v1/alerts/a-1/ack", readonly), "알람 처리");
        assertEquals(403, status(gate, "PUT", "/api/v1/ops/listeners/udp-514", readonly), "설정 바꾸기");
        assertEquals(403, status(gate, "GET", "/api/v1/users", readonly), "계정 관리");
        assertEquals(200, status(gate, "DELETE", "/api/v1/session", readonly), "로그아웃은 누구나");
        ApiResponse denied = gate.check(request("POST", "/api/v1/logs/export", readonly)).denial().orElseThrow();
        assertTrue(denied.body().contains("urn:problem:common.forbidden"), denied.body());
    }

    @Test
    void adminDoesEverythingButAccountsAndSuperadminManagesAccounts() {
        AccessGate gate = gate(false);
        assertEquals(200, status(gate, "POST", "/api/v1/logs/export", Optional.of("admin")));
        assertEquals(200, status(gate, "POST", "/api/v1/alerts/a-1/ack", Optional.of("admin")));
        assertEquals(403, status(gate, "POST", "/api/v1/users", Optional.of("admin")));
        assertEquals(403, status(gate, "GET", "/api/v1/settings/security", Optional.of("admin")));
        assertEquals(200, status(gate, "POST", "/api/v1/users", Optional.of("superadmin")));
        assertEquals(200, status(gate, "PUT", "/api/v1/settings/security", Optional.of("superadmin")));
    }

    @Test
    void missingSessionIs401AndUnclassifiedPathIs403() {
        AccessGate gate = gate(false);
        assertEquals(401, status(gate, "POST", "/api/v1/logs/search", Optional.empty()));
        assertEquals(401, status(gate, "POST", "/api/v1/logs/search", Optional.of("no-such-session")));
        ApiResponse unauthorized = gate.check(request("GET", "/api/v1/ops/pipeline", Optional.empty()))
                .denial().orElseThrow();
        assertTrue(unauthorized.body().contains("urn:problem:common.unauthorized"));
        // 기본 거부(AC-N5): 표에 없는 경로는 최상위 관리자도 못 부른다. 로그인 전에는 경로가 있는지도 알리지 않는다(401).
        assertEquals(403, status(gate, "GET", "/api/v1/not-in-contract", Optional.of("superadmin")));
        assertEquals(403, status(gate, "DELETE", "/api/v1/users/u-1", Optional.of("superadmin")), "계정 삭제 경로는 없다");
        assertEquals(403, status(gate, "GET", "/internal/config/snapshot", Optional.of("superadmin")));
        assertEquals(401, status(gate, "GET", "/api/v1/not-in-contract", Optional.empty()));
    }

    @Test
    void loginIsTheOnlyRouteOpenWithoutASession() {
        AccessGate gate = gate(false);
        assertEquals(200, status(gate, "POST", "/api/v1/session", Optional.empty()));
        assertEquals(401, status(gate, "GET", "/api/v1/session", Optional.empty()));
    }

    @Test
    void mustChangePasswordOpensOnlyTheChangeRoutes() {
        AccessGate gate = gate(true);
        Optional<String> admin = Optional.of("admin");
        assertEquals(200, status(gate, "PUT", AccessApi.MY_PASSWORD_PATH, admin));
        assertEquals(200, status(gate, "GET", "/api/v1/session", admin));
        assertEquals(200, status(gate, "DELETE", "/api/v1/session", admin));
        ApiResponse denied = gate.check(request("POST", "/api/v1/logs/search", admin)).denial().orElseThrow();
        assertEquals(403, denied.status());
        assertTrue(denied.body().contains("urn:problem:common.password-change-required"), denied.body());
    }

    @Test
    void stateChangingRequestsNeedTheConsoleOrigin() {
        AccessGate gate = gate(false);
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("host", HOST);
        headers.put("cookie", "session=admin");
        headers.put("origin", "http://evil.example.test");
        assertEquals(403, statusOf(gate, new ApiRequest("POST", "/api/v1/alerts/a-1/ack", Map.of(), headers, "")));
        assertEquals(403, statusOf(gate, new ApiRequest("POST", "/api/v1/session", Map.of(), headers, "")),
                "로그인도 다른 출처에서는 막는다");
        headers.remove("origin");
        assertEquals(403, statusOf(gate, new ApiRequest("POST", "/api/v1/alerts/a-1/ack", Map.of(), headers, "")),
                "Origin·Referer가 둘 다 없으면 막는다");
        headers.put("referer", "http://" + HOST + "/alerts");
        assertEquals(200, statusOf(gate, new ApiRequest("POST", "/api/v1/alerts/a-1/ack", Map.of(), headers, "")));
        headers.remove("referer");
        headers.put("origin", "http://127.0.0.1:5175");
        assertEquals(200, statusOf(gate, new ApiRequest("POST", "/api/v1/alerts/a-1/ack", Map.of(), headers, "")),
                "설정한 허용 출처");
        headers.remove("origin");
        assertEquals(200, statusOf(gate, new ApiRequest("GET", "/api/v1/alerts", Map.of(), headers, "")),
                "읽기 요청은 출처를 보지 않는다");
    }

    @Test
    void duplicateSessionCookiesCountAsNone() {
        ApiRequest twice = new ApiRequest("GET", "/api/v1/session", Map.of(),
                Map.of("cookie", "session=admin; session=superadmin"), "");
        assertTrue(AccessGate.sessionToken(twice).isEmpty());
        assertEquals(401, statusOf(gate(false), twice));
    }

    private static int statusOf(AccessGate gate, ApiRequest request) {
        return gate.check(request).denial().map(ApiResponse::status).orElse(200);
    }
}
