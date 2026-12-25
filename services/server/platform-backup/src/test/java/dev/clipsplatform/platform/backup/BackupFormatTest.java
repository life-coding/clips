package dev.clipsplatform.platform.backup;

// 백업 파일 형식(operations.md §4.6.2): 왕복, 틀린 암호 = 깨진 파일(가르지 않는다), 머리 바꾸기 거절, 적대적 머리 거절.

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

class BackupFormatTest {

    private static final String PASSWORD = "dev-not-a-real-password";
    private static final Instant AT = Instant.parse("2026-12-25T03:15:00Z");

    private static byte[] sealed(byte[] plain) {
        BackupFormat.Header header = BackupFormat.newHeader("0.1.0-1", AT, "appliance-a", BackupFormat.Kdf.PASSWORD);
        return BackupFormat.seal(header, BackupFormat.passwordKey(PASSWORD.toCharArray(), header), plain);
    }

    @Test
    void passwordRoundTripAndHeaderReadableWithoutPassword() {
        byte[] plain = "zip-body".getBytes(StandardCharsets.UTF_8);
        byte[] file = sealed(plain);
        BackupFormat.Header header = BackupFormat.readHeader(file);
        assertEquals("0.1.0-1", header.productVersion());
        assertEquals(AT, header.createdAt());
        assertEquals("appliance-a", header.deviceName());
        assertEquals(BackupFormat.PBKDF2_ITERATIONS, header.iterations());
        assertArrayEquals(plain, BackupFormat.open(file, header, BackupFormat.passwordKey(PASSWORD.toCharArray(), header)));
        // 평문 본문이 파일에 그대로 들어 있지 않다.
        assertEquals(-1, new String(file, StandardCharsets.ISO_8859_1).indexOf("zip-body"));
    }

    @Test
    void wrongPasswordAndCorruptionAreTheSameError() {
        byte[] file = sealed("body".getBytes(StandardCharsets.UTF_8));
        BackupFormat.Header header = BackupFormat.readHeader(file);
        BackupException wrong = assertThrows(BackupException.class, () -> BackupFormat.open(file, header,
                BackupFormat.passwordKey("another-password-123".toCharArray(), header)));
        assertEquals(BackupException.Kind.WRONG_PASSWORD_OR_CORRUPT, wrong.kind());
        byte[] flipped = file.clone();
        flipped[flipped.length - 1] ^= 1;
        BackupException corrupt = assertThrows(BackupException.class, () -> BackupFormat.open(flipped, header,
                BackupFormat.passwordKey(PASSWORD.toCharArray(), header)));
        assertEquals(BackupException.Kind.WRONG_PASSWORD_OR_CORRUPT, corrupt.kind());
        assertEquals(wrong.getMessage(), corrupt.getMessage());
    }

    @Test
    void headerIsAuthenticated() {
        byte[] file = sealed("body".getBytes(StandardCharsets.UTF_8));
        // 머리 안의 장비 이름 한 글자를 바꾼다(길이는 그대로) — GCM AAD라 열리지 않아야 한다.
        String text = new String(file, StandardCharsets.ISO_8859_1);
        int at = text.indexOf("appliance-a");
        byte[] changed = file.clone();
        changed[at] = 'A';
        BackupFormat.Header header = BackupFormat.readHeader(changed);
        assertEquals("Appliance-a", header.deviceName());
        BackupException error = assertThrows(BackupException.class, () -> BackupFormat.open(changed, header,
                BackupFormat.passwordKey(PASSWORD.toCharArray(), header)));
        assertEquals(BackupException.Kind.WRONG_PASSWORD_OR_CORRUPT, error.kind());
    }

    @Test
    void deviceKeyRoundTrip() {
        byte[] key = new byte[32];
        Arrays.fill(key, (byte) 7);
        BackupFormat.Header header = BackupFormat.newHeader("0.1.0-1", AT, "a", BackupFormat.Kdf.DEVICE_KEY);
        byte[] file = BackupFormat.seal(header, BackupFormat.deviceKey(key, header), new byte[] {1, 2, 3});
        BackupFormat.Header read = BackupFormat.readHeader(file);
        assertEquals(BackupFormat.Kdf.DEVICE_KEY, read.kdf());
        assertArrayEquals(new byte[] {1, 2, 3}, BackupFormat.open(file, read, BackupFormat.deviceKey(key, read)));
        byte[] other = new byte[32];
        assertThrows(BackupException.class, () -> BackupFormat.open(file, read, BackupFormat.deviceKey(other, read)));
    }

    @Test
    void hostileHeadersAreRejected() {
        assertInvalid("not a backup at all".getBytes(StandardCharsets.UTF_8));
        assertInvalid(withHeader("{\"format\":1}"));
        assertInvalid(withHeader("{\"format\":9,\"product_version\":\"x\"}"));
        // 반복 수가 약하거나 지나치게 크면(키 유도로 서버 붙잡기) 거절한다.
        String base = "{\"format\":1,\"product_version\":\"0.1.0\",\"created_at\":\"2026-12-25T00:00:00Z\",\"device_name\":\"a\","
                + "\"kdf\":\"pbkdf2-hmac-sha256\",\"salt\":\"AAAAAAAAAAAAAAAAAAAAAA==\",\"nonce\":\"AAAAAAAAAAAAAAAA\",\"iterations\":";
        assertInvalid(withHeader(base + "1000}"));
        assertInvalid(withHeader(base + "999999999}"));
        // 머리 길이 칸이 파일보다 길다.
        byte[] truncated = withHeader(base + "600000}");
        assertInvalid(Arrays.copyOf(truncated, 20));
    }

    private static byte[] withHeader(String json) {
        byte[] body = json.getBytes(StandardCharsets.UTF_8);
        byte[] file = new byte[BackupFormat.MAGIC.length + 2 + body.length + 16];
        System.arraycopy(BackupFormat.MAGIC, 0, file, 0, BackupFormat.MAGIC.length);
        file[BackupFormat.MAGIC.length] = (byte) (body.length >>> 8);
        file[BackupFormat.MAGIC.length + 1] = (byte) body.length;
        System.arraycopy(body, 0, file, BackupFormat.MAGIC.length + 2, body.length);
        return file;
    }

    private static void assertInvalid(byte[] file) {
        BackupException error = assertThrows(BackupException.class, () -> BackupFormat.readHeader(file));
        assertEquals(BackupException.Kind.INVALID_FILE, error.kind());
    }
}
