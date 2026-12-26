package dev.clipsplatform.platform.internalauth;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class InternalTokenTest {

    private static final String TOKEN = "dev-not-a-real-internal-test-token-0123"; // gitleaks:allow — 명백한 가짜 값

    @Test
    void 없으면_개발_기본값이다() {
        InternalToken token = InternalToken.fromEnvironment(Map.of());
        assertTrue(token.development());
        assertEquals(InternalToken.DEVELOPMENT_DEFAULT, token.value());
    }

    @Test
    void 필수인데_없거나_개발_기본값이면_거절한다() {
        assertThrows(IllegalArgumentException.class,
                () -> InternalToken.fromEnvironment(Map.of(InternalToken.ENV_REQUIRED, "true")));
        assertThrows(IllegalArgumentException.class, () -> InternalToken.fromEnvironment(Map.of(
                InternalToken.ENV_REQUIRED, "true", InternalToken.ENV_TOKEN, InternalToken.DEVELOPMENT_DEFAULT)));
        InternalToken token = InternalToken.fromEnvironment(Map.of(InternalToken.ENV_REQUIRED, "true",
                InternalToken.ENV_TOKEN, TOKEN));
        assertFalse(token.development());
    }

    @Test
    void 모양이_틀리면_값을_적지_않고_거절한다() {
        for (String bad : new String[] {"short", TOKEN.substring(0, 31), TOKEN + " x", "a".repeat(257), TOKEN + "\n"}) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> InternalToken.of(bad));
            assertFalse(e.getMessage().contains(bad), "오류에 값이 들어갔다");
        }
    }

    @Test
    void 같은_값만_맞는다() {
        InternalToken token = InternalToken.of(TOKEN);
        assertTrue(token.matches(Optional.of(TOKEN)));
        assertFalse(token.matches(Optional.empty()));
        assertFalse(token.matches(Optional.of("")));
        assertFalse(token.matches(Optional.of(TOKEN.substring(1))));
        assertFalse(token.matches(Optional.of(TOKEN.toUpperCase(java.util.Locale.ROOT))));
    }

    @Test
    void 문자열로_찍어도_값이_나오지_않는다() {
        assertFalse(InternalToken.of(TOKEN).toString().contains(TOKEN));
    }
}
