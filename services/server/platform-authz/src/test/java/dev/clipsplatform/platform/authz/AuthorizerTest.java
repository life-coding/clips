package dev.clipsplatform.platform.authz;

// 분류 규칙(common.yaml §5)과 계정 종류별 판정(access.md §4.2 표).

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

class AuthorizerTest {

    private static Authorizer.Subject of(AccountKind kind) {
        Set<String> permissions = Set.copyOf(new HashSet<>(kind.permissions()));
        return () -> permissions;
    }

    @Test
    void classificationRuleFollowsCommonYamlOrder() {
        assertEquals(Optional.of(AccessClass.AUTHENTICATED),
                AccessClass.classify(Optional.of("platform:user:password"), Optional.of("authenticated")),
                "x-access-class가 규칙보다 앞선다");
        assertEquals(Optional.of(AccessClass.ACCOUNT), AccessClass.classify(Optional.of("platform:user:read"),
                Optional.empty()), "platform:user:*는 읽기여도 account다");
        assertEquals(Optional.of(AccessClass.ACCOUNT), AccessClass.classify(Optional.of("platform:security:read"),
                Optional.empty()));
        assertEquals(Optional.of(AccessClass.VIEW), AccessClass.classify(Optional.of("logs:event:read"),
                Optional.empty()));
        assertEquals(Optional.of(AccessClass.EXPORT), AccessClass.classify(Optional.of("logs:event:export"),
                Optional.empty()));
        for (String action : List.of("write", "manage", "test", "cancel")) {
            assertEquals(Optional.of(AccessClass.CHANGE), AccessClass.classify(Optional.of("alerts:alert:" + action),
                    Optional.empty()), action);
        }
        assertEquals(Optional.of(AccessClass.VIEW), AccessClass.classify(Optional.of("platform:audit:read"),
                Optional.empty()), "platform:audit:*는 계정 분류가 아니다");
        assertTrue(AccessClass.classify(Optional.empty(), Optional.empty()).isEmpty(), "표기가 없으면 분류도 없다");
        assertTrue(AccessClass.classify(Optional.of("bad"), Optional.empty()).isEmpty());
        assertTrue(AccessClass.classify(Optional.empty(), Optional.of("root")).isEmpty(), "모르는 분류");
    }

    @Test
    void readonlyOnlyViews() {
        Authorizer.Subject readonly = of(AccountKind.READONLY);
        assertTrue(Authorizer.allows(readonly, AccessClass.VIEW));
        assertTrue(Authorizer.allows(readonly, AccessClass.AUTHENTICATED));
        // S3: 내보내기·바꾸기(알람 처리 포함)·계정 관리는 막힌다.
        assertFalse(Authorizer.allows(readonly, AccessClass.CHANGE));
        assertFalse(Authorizer.allows(readonly, AccessClass.EXPORT));
        assertFalse(Authorizer.allows(readonly, AccessClass.ACCOUNT));
    }

    @Test
    void adminDoesEverythingButAccounts() {
        Authorizer.Subject admin = of(AccountKind.ADMIN);
        for (AccessClass allowed : List.of(AccessClass.VIEW, AccessClass.CHANGE, AccessClass.EXPORT)) {
            assertTrue(Authorizer.allows(admin, allowed), allowed.wire());
        }
        assertFalse(Authorizer.allows(admin, AccessClass.ACCOUNT));
        Authorizer.Subject superadmin = of(AccountKind.SUPERADMIN);
        for (AccessClass any : AccessClass.values()) {
            assertTrue(Authorizer.allows(superadmin, any), any.wire());
        }
    }

    @Test
    void unknownPermissionValuesAreIgnored() {
        // access.yaml Permission: 열거로 닫지 않는다. 모르는 값이 무엇을 열어 주지 않는다.
        Authorizer.Subject odd = () -> Set.of("logs:event:read", "everything");
        assertFalse(Authorizer.allows(odd, AccessClass.VIEW));
    }
}
