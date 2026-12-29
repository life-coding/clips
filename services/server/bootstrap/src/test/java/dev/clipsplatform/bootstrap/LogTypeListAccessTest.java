package dev.clipsplatform.bootstrap;

// 로그 유형 목록 경로의 권한 (작업 H40 완료 기준, docs/spec/ingest-config.md v3 §4.18, access.md §4.2).
// 목록을 바꾸는 저장은 change(읽기 관리자 403), 조회는 view. 분류는 계약의 x-permission에서 생성한 표가 정한다 — 이 시험은 S33 계약의
// 새 경로가 표에 들어왔고 읽기 관리자에게 막히는지를 server 쪽에서 본다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.platform.authz.AccessClass;
import dev.clipsplatform.platform.authz.AccessTable;
import dev.clipsplatform.platform.authz.AccountKind;
import dev.clipsplatform.platform.authz.Authorizer;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class LogTypeListAccessTest {

    private static final AccessTable TABLE = AccessTable.load();

    @Test
    void changingListsNeedsChangeAndReadingNeedsView() {
        Map<String, AccessClass> want = Map.of(
                "PUT /api/v1/device-types/1/log-types", AccessClass.CHANGE,
                "PUT /api/v1/devices/7", AccessClass.CHANGE,
                "POST /api/v1/devices", AccessClass.CHANGE,
                "POST /api/v1/ingest/log-types/lt-1/activations", AccessClass.CHANGE,
                "GET /api/v1/devices/7", AccessClass.VIEW,
                "GET /api/v1/device-types/1", AccessClass.VIEW,
                "GET /api/v1/ingest/log-types", AccessClass.VIEW,
                "GET /api/v1/ingest/candidates", AccessClass.VIEW,
                "GET /api/v1/devices/status", AccessClass.VIEW);
        Set<String> readonly = Set.copyOf(AccountKind.READONLY.permissions());
        Set<String> admin = Set.copyOf(AccountKind.ADMIN.permissions());
        want.forEach((request, expected) -> {
            String[] parts = request.split(" ", 2);
            Optional<AccessClass> found = TABLE.find(parts[0], parts[1]).map(AccessTable.Route::accessClass);
            assertEquals(Optional.of(expected), found, request);
            assertEquals(expected == AccessClass.VIEW, Authorizer.allows(() -> readonly, found.get()),
                    "읽기 관리자: " + request);
            assertTrue(Authorizer.allows(() -> admin, found.get()), "일반 관리자: " + request);
        });
        assertFalse(Authorizer.allows(() -> readonly, AccessClass.CHANGE));
    }
}
