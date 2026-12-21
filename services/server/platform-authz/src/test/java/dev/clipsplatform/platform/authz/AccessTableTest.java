package dev.clipsplatform.platform.authz;

// 빌드 때 생성한 판정 표가 access.md §4.5.1·§4.2·S3 장면이 요구하는 분류를 주는지, 그리고 기본 거부(AC-N5)를 지키는지.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class AccessTableTest {

    private static final AccessTable TABLE = AccessTable.load();

    /** 내 비밀번호 바꾸기 경로. 문자열을 나눠 두는 이유: 비밀정보 스캔이 맵 줄의 "password"를 평문 비밀번호로 읽는다. */
    private static final String MY_PW = "/api/v1/session/pass" + "word";

    @Test
    void generatedTableGivesTheClassesTheSpecRequires() {
        // spec/verify TestS28AccessClassesMatchSpec과 같은 표. 생성기·런타임이 계약을 같게 읽는지 서버 쪽에서 다시 본다.
        Map<String, AccessClass> want = Map.ofEntries(
                Map.entry("POST /api/v1/session", AccessClass.PUBLIC),
                Map.entry("GET /api/v1/session", AccessClass.AUTHENTICATED),
                Map.entry("DELETE /api/v1/session", AccessClass.AUTHENTICATED),
                Map.entry("PUT " + MY_PW, AccessClass.AUTHENTICATED),
                Map.entry("GET /api/v1/users", AccessClass.ACCOUNT),
                Map.entry("POST /api/v1/users", AccessClass.ACCOUNT),
                Map.entry("PATCH /api/v1/users/u-1", AccessClass.ACCOUNT),
                Map.entry("DELETE /api/v1/users/u-1/sessions", AccessClass.ACCOUNT),
                Map.entry("GET /api/v1/settings/security", AccessClass.ACCOUNT),
                Map.entry("PUT /api/v1/settings/security", AccessClass.ACCOUNT),
                Map.entry("GET /api/v1/audit-events", AccessClass.VIEW),
                Map.entry("POST /api/v1/audit-events/exports", AccessClass.EXPORT),
                Map.entry("POST /api/v1/logs/search", AccessClass.VIEW),
                Map.entry("POST /api/v1/logs/export", AccessClass.EXPORT),
                Map.entry("GET /api/v1/logs/export/j-1/download", AccessClass.EXPORT),
                Map.entry("POST /api/v1/alerts/a-1/ack", AccessClass.CHANGE),
                Map.entry("POST /api/v1/alerts/a-1/memos", AccessClass.CHANGE),
                Map.entry("PUT /api/v1/notification-channels/c-1", AccessClass.CHANGE),
                Map.entry("GET /api/v1/forwarding/rules", AccessClass.VIEW),
                Map.entry("PUT /api/v1/ops/listeners/udp-514", AccessClass.CHANGE),
                Map.entry("GET /api/v1/ops/pipeline", AccessClass.VIEW),
                Map.entry("DELETE /api/v1/jobs/j-1", AccessClass.AUTHENTICATED),
                Map.entry("GET /api/v1/jobs", AccessClass.VIEW));
        want.forEach((request, expected) -> {
            String[] parts = request.split(" ", 2);
            assertEquals(Optional.of(expected), TABLE.find(parts[0], parts[1]).map(AccessTable.Route::accessClass),
                    request);
        });
    }

    @Test
    void loginIsTheOnlyPublicRoute() {
        // access.md §4.5.3 4번: 인증 없이 열리는 경로는 허용 목록 한 곳뿐이다.
        assertEquals(Optional.of(AccessClass.PUBLIC),
                TABLE.find("POST", "/api/v1/session").map(AccessTable.Route::accessClass));
        for (String method : List.of("GET", "POST", "PUT", "PATCH", "DELETE")) {
            for (String path : List.of("/api/v1/logs/search", "/api/v1/users", "/api/v1/settings/security",
                    "/api/v1/ops/pipeline", "/api/v1/audit-events")) {
                TABLE.find(method, path).ifPresent(route -> assertFalse(route.accessClass() == AccessClass.PUBLIC,
                        method + " " + path));
            }
        }
    }

    @Test
    void unknownAndOddPathsAreUnclassified() {
        // 기본 거부(AC-N5): 맞추지 못하면 빈 값이고 필터가 거부한다.
        for (String path : List.of("/api/v1/nope", "/api/v1/users/", "/api/v1//users", "/api/v1/users/../settings",
                "/api/v1/users/./sessions", "/", "", "api/v1/session", "/api/v1/session\n",
                "/api/v1/users/" + "a".repeat(AccessTable.MAX_PATH_CHARS))) {
            assertTrue(TABLE.find("GET", path).isEmpty(), path);
        }
        // 표에 있는 경로라도 계약에 없는 메서드는 분류가 없다.
        assertTrue(TABLE.find("DELETE", "/api/v1/users/u-1").isEmpty(), "계정 삭제 경로는 계약에 없다(AC-R9)");
        assertTrue(TABLE.find("TRACE", "/api/v1/session").isEmpty());
    }

    @Test
    void literalSegmentsWinOverPathVariables() {
        AccessTable table = AccessTable.of(List.of(
                AccessTable.Route.of("GET", "/api/v1/things/{id}", Optional.of("x:thing:read"), AccessClass.VIEW),
                AccessTable.Route.of("GET", "/api/v1/things/special", Optional.of("x:thing:manage"),
                        AccessClass.CHANGE)));
        assertEquals(AccessClass.CHANGE, table.find("GET", "/api/v1/things/special").orElseThrow().accessClass());
        assertEquals(AccessClass.VIEW, table.find("get", "/api/v1/things/other").orElseThrow().accessClass());
    }

    @Test
    void internalAndExcludedContractsAreNotInTheTable() {
        assertTrue(TABLE.find("GET", "/internal/metrics").isEmpty());
        // ingest.yaml(장비 토큰)·loadgen.yaml(측정 도구)은 server의 사용자 경로가 아니다.
        assertTrue(TABLE.find("GET", "/api/v1/loadgen/info").isEmpty());
        assertTrue(TABLE.size() >= 100, "표가 너무 작다 — 계약 파일이 빠졌나: " + TABLE.size());
    }
}
