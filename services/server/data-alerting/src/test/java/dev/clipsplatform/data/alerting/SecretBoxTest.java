package dev.clipsplatform.data.alerting;

// AL-N9: 채널 비밀 값 저장 암호화. 다른 키로는 열리지 않고(빈 값), 저장 글자에 평문이 없다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class SecretBoxTest {

    @Test
    void roundTripAndWrongKey() {
        SecretBox box = SecretBox.of(Base64.getEncoder().encodeToString(new byte[32]));
        String sealed = box.seal("dev-not-a-real-password");
        assertFalse(sealed.contains("dev-not-a-real-password"));
        assertEquals(Optional.of("dev-not-a-real-password"), box.open(sealed));
        assertTrue(SecretBox.ephemeral().open(sealed).isEmpty());
        assertTrue(box.open("v1:깨진값").isEmpty());
        assertTrue(box.open("plain").isEmpty());
    }

    @Test
    void rejectsWrongKeyLength() {
        assertThrows(IllegalArgumentException.class, () -> SecretBox.of(Base64.getEncoder().encodeToString(new byte[16])));
        assertThrows(IllegalArgumentException.class, () -> SecretBox.of("not base64!"));
    }
}
