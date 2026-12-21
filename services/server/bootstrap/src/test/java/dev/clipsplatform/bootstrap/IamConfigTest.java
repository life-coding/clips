package dev.clipsplatform.bootstrap;

// 계정·세션 설정 키(작업 P3): 개발 우회는 기본 꺼짐이고 루프백 바인딩에서만 켤 수 있다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class IamConfigTest {

    @Test
    void developmentBypassIsOffByDefault() {
        ServerConfig config = ServerConfig.from(Map.of(), Map.of());
        assertFalse(config.iam().developmentBypass());
        assertTrue(config.toString().contains("세션 인증"));
    }

    @Test
    void bypassIsRefusedOffLoopback() {
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.from(Map.of(ServerConfig.HTTP_HOST, "0.0.0.0",
                ServerConfig.IAM_DEVELOPMENT_NO_AUTH, "true"), Map.of()));
        assertTrue(ServerConfig.from(Map.of(ServerConfig.IAM_DEVELOPMENT_NO_AUTH, "true"), Map.of()).iam()
                .developmentBypass());
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of(ServerConfig.IAM_DEVELOPMENT_NO_AUTH, "yes"), Map.of()));
    }

    @Test
    void allowedOriginsAreValidated() {
        assertEquals(List.of("http://127.0.0.1:5175"), ServerConfig.from(Map.of(ServerConfig.IAM_ALLOWED_ORIGINS,
                " HTTP://127.0.0.1:5175 ,"), Map.of()).iam().allowedOrigins());
        assertThrows(IllegalArgumentException.class, () -> ServerConfig.from(Map.of(ServerConfig.IAM_ALLOWED_ORIGINS,
                "http://127.0.0.1:5175/path"), Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> ServerConfig.from(Map.of("platform.iam.typo", "1"), Map.of()), "모르는 키는 거절");
    }
}
