package dev.clipsplatform.platform.backup;

// 백업 파일(.cbk) 형식 (docs/spec/operations.md §4.6.2, spec/openapi/system.yaml §3).
//
//   "CFGBK1"(6 B) | 머리 길이(u16, 큰 끝) | 머리 JSON(UTF-8, 4 KiB 이하) | AES-256-GCM 암호문(zip, 태그 16 B 포함)
//
// 머리 JSON: format(형식 판) · product_version · created_at(UTC) · device_name · kdf · iterations · salt(16 B) · nonce(12 B).
// GCM의 추가 인증 데이터(AAD)는 파일 앞부분(표시 + 길이 + 머리) 전체다 — 머리의 판·장비 이름을 바꾸면 열리지 않는다.
// 키: 사용자 백업 = PBKDF2-HMAC-SHA256(암호, 솔트, 600,000회) — P3 비밀번호 해시와 같은 JDK 내장 방식.
//     업그레이드 전 내부 백업 = HMAC-SHA256(장비 키, "backup-internal-v1" ‖ 솔트) — 사람 암호 없이 같은 장비에서만 연다(§4.6.3).

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/** 상태가 없고 스레드 안전하다. */
final class BackupFormat {

    /** 파일 머리 표시. */
    static final byte[] MAGIC = "CFGBK1".getBytes(StandardCharsets.US_ASCII);

    /** 이 코드가 쓰는 형식 판. 읽기는 이 판 이하만 한다. */
    static final int FORMAT_VERSION = 1;

    /** 머리 상한(system.yaml §5). 머리는 평문이라 올리기에서도 읽는다 — 큰 머리로 메모리를 쓰게 두지 않는다. */
    static final int MAX_HEADER_BYTES = 4096;

    /** 파일 하나의 상한(system.yaml §5 "올리는 파일 64 MiB"). 만든 파일도 이 안이어야 다른 장비에 올릴 수 있다. */
    static final int MAX_FILE_BYTES = 64 * 1024 * 1024;

    /** PBKDF2 반복 수(§4.6.2). 머리의 값이 이것보다 작으면 거절한다 — 약하게 만든 파일을 믿지 않는다. */
    static final int PBKDF2_ITERATIONS = 600_000;

    /** 머리 반복 수 상한. 큰 값으로 키 유도 시간을 늘려 서버를 붙잡는 파일을 막는다. 앞으로 올릴 여유를 둔다. */
    static final int MAX_PBKDF2_ITERATIONS = 2_000_000;

    static final int SALT_BYTES = 16;
    /** GCM 권장 논스 길이(NIST SP 800-38D §8.2). */
    static final int NONCE_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final int KEY_BITS = 256;

    /** 내부 백업 키 유도의 문맥 문자열. 장비 키를 다른 용도(채널 비밀 값 상자)와 섞지 않는다. */
    private static final byte[] INTERNAL_CONTEXT = "backup-internal-v1".getBytes(StandardCharsets.US_ASCII);

    private static final SecureRandom RANDOM = new SecureRandom();

    private BackupFormat() {
    }

    /** 키 유도 방식. 이름이 머리에 들어간다. */
    enum Kdf {
        PASSWORD("pbkdf2-hmac-sha256"),
        DEVICE_KEY("device-key-hmac-sha256");

        private final String wire;

        Kdf(String wire) {
            this.wire = wire;
        }

        String wire() {
            return wire;
        }

        static Optional<Kdf> of(String wire) {
            for (Kdf kdf : values()) {
                if (kdf.wire.equals(wire)) {
                    return Optional.of(kdf);
                }
            }
            return Optional.empty();
        }
    }

    /**
     * 평문 머리.
     *
     * @param iterations PBKDF2 반복 수. {@link Kdf#DEVICE_KEY}면 0
     */
    record Header(int format, String productVersion, Instant createdAt, String deviceName, Kdf kdf, int iterations,
            byte[] salt, byte[] nonce) {

        Header {
            salt = salt.clone();
            nonce = nonce.clone();
        }

        @Override
        public byte[] salt() {
            return salt.clone();
        }

        @Override
        public byte[] nonce() {
            return nonce.clone();
        }

        @Override
        public boolean equals(Object other) {
            return other instanceof Header that && format == that.format && iterations == that.iterations
                    && productVersion.equals(that.productVersion) && createdAt.equals(that.createdAt)
                    && deviceName.equals(that.deviceName) && kdf == that.kdf && Arrays.equals(salt, that.salt)
                    && Arrays.equals(nonce, that.nonce);
        }

        @Override
        public int hashCode() {
            return 31 * productVersion.hashCode() + createdAt.hashCode();
        }

        @Override
        public String toString() {
            // 솔트·논스는 비밀이 아니지만 로그에 쓸 까닭이 없다.
            return "Header[format=" + format + ", product_version=" + productVersion + ", created_at=" + createdAt
                    + ", kdf=" + kdf.wire() + "]";
        }
    }

    /** 새 머리(새 솔트·논스). */
    static Header newHeader(String productVersion, Instant createdAt, String deviceName, Kdf kdf) {
        byte[] salt = new byte[SALT_BYTES];
        byte[] nonce = new byte[NONCE_BYTES];
        RANDOM.nextBytes(salt);
        RANDOM.nextBytes(nonce);
        return new Header(FORMAT_VERSION, productVersion, createdAt, deviceName, kdf,
                kdf == Kdf.PASSWORD ? PBKDF2_ITERATIONS : 0, salt, nonce);
    }

    /** 사용자 백업 암호에서 키. 비용이 크다(수백 ms) — 요청마다 한 번만 부른다. */
    static SecretKeySpec passwordKey(char[] password, Header header) {
        PBEKeySpec spec = new PBEKeySpec(password, header.salt(), header.iterations(), KEY_BITS);
        try {
            byte[] key = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).getEncoded();
            return new SecretKeySpec(key, "AES");
        } catch (GeneralSecurityException e) {
            // 모든 JDK가 PBKDF2WithHmacSHA256을 갖는다. 없으면 실행 환경이 깨진 것이다.
            throw new IllegalStateException("PBKDF2 키 유도 실패", e);
        } finally {
            spec.clearPassword();
        }
    }

    /** 장비 키(32 B)에서 내부 백업 키. */
    static SecretKeySpec deviceKey(byte[] deviceKey, Header header) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(deviceKey, "HmacSHA256"));
            mac.update(INTERNAL_CONTEXT);
            return new SecretKeySpec(mac.doFinal(header.salt()), "AES");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("HMAC-SHA256 키 유도 실패", e);
        }
    }

    /**
     * 파일 바이트를 만든다.
     *
     * @throws BackupException {@code INVALID_FILE} 결과가 파일 상한을 넘는다(만들 수는 있어도 다른 장비에 올릴 수 없다)
     */
    static byte[] seal(Header header, SecretKeySpec key, byte[] plain) {
        byte[] head = headBytes(header);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, header.nonce()));
            cipher.updateAAD(head);
            byte[] sealed = cipher.doFinal(plain);
            if ((long) head.length + sealed.length > MAX_FILE_BYTES) {
                throw new BackupException(BackupException.Kind.INVALID_FILE,
                        "백업 파일이 상한 " + MAX_FILE_BYTES + "바이트를 넘는다 — 설정이 비정상적으로 많다");
            }
            return ByteBuffer.allocate(head.length + sealed.length).put(head).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES/GCM 암호화 실패", e);
        }
    }

    /** 파일 앞부분(표시 + 길이 + 머리 JSON). AAD로도 쓴다. */
    private static byte[] headBytes(Header header) {
        Map<String, Object> json = new LinkedHashMap<>();
        json.put("format", (long) header.format());
        json.put("product_version", header.productVersion());
        json.put("created_at", header.createdAt().toString());
        json.put("device_name", header.deviceName());
        json.put("kdf", header.kdf().wire());
        json.put("iterations", (long) header.iterations());
        json.put("salt", Base64.getEncoder().encodeToString(header.salt()));
        json.put("nonce", Base64.getEncoder().encodeToString(header.nonce()));
        byte[] body = Json.write(json).getBytes(StandardCharsets.UTF_8);
        if (body.length > MAX_HEADER_BYTES) {
            throw new IllegalArgumentException("백업 머리가 상한을 넘는다 — 장비 이름·판이 너무 길다");
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream(MAGIC.length + 2 + body.length);
        out.writeBytes(MAGIC);
        out.write(body.length >>> 8);
        out.write(body.length & 0xff);
        out.writeBytes(body);
        return out.toByteArray();
    }

    /** 앞부분 길이(표시 + 길이 칸 + 머리). 머리 길이 칸까지 읽은 뒤에만 안다. */
    static int headLength(byte[] file) {
        requireMagic(file);
        int length = ((file[MAGIC.length] & 0xff) << 8) | (file[MAGIC.length + 1] & 0xff);
        if (length == 0 || length > MAX_HEADER_BYTES || MAGIC.length + 2 + length > file.length) {
            throw invalid("머리 길이가 올바르지 않다");
        }
        return MAGIC.length + 2 + length;
    }

    /**
     * 머리만 읽는다(암호 없이). 올린 파일의 목록 칸과 키 유도 매개변수가 여기서 온다 — <b>암호로 열기 전까지 확인되지 않은 값</b>이다.
     *
     * @param file 파일 앞부분(최소 머리까지) 또는 전체
     * @throws BackupException {@code INVALID_FILE}
     */
    static Header readHeader(byte[] file) {
        int end = headLength(file);
        int start = MAGIC.length + 2;
        String text = StandardCharsets.UTF_8.decode(ByteBuffer.wrap(file, start, end - start)).toString();
        Map<String, Object> json;
        try {
            json = Json.parseObject(text);
        } catch (IllegalArgumentException e) {
            throw invalid("머리가 JSON이 아니다");
        }
        long format = Json.integer(json, "format").orElseThrow(() -> invalid("머리에 format이 없다"));
        if (format < 1 || format > FORMAT_VERSION) {
            throw invalid("이 판이 모르는 파일 형식 판이다: " + format);
        }
        String product = Json.string(json, "product_version").filter(v -> !v.isEmpty() && v.length() <= 64)
                .orElseThrow(() -> invalid("머리의 product_version이 올바르지 않다"));
        String device = Json.string(json, "device_name").filter(v -> v.length() <= 255)
                .orElseThrow(() -> invalid("머리의 device_name이 올바르지 않다"));
        Instant created;
        try {
            created = Instant.parse(Json.string(json, "created_at").orElseThrow(() -> invalid("머리에 created_at이 없다")));
        } catch (DateTimeParseException e) {
            throw invalid("머리의 created_at이 RFC 3339가 아니다");
        }
        Kdf kdf = Json.string(json, "kdf").flatMap(Kdf::of).orElseThrow(() -> invalid("머리의 kdf를 모른다"));
        long iterations = Json.integer(json, "iterations").orElseThrow(() -> invalid("머리에 iterations가 없다"));
        if (kdf == Kdf.PASSWORD && (iterations < PBKDF2_ITERATIONS || iterations > MAX_PBKDF2_ITERATIONS)) {
            throw invalid("머리의 PBKDF2 반복 수가 허용 범위 밖이다");
        }
        byte[] salt = base64(json, "salt", SALT_BYTES);
        byte[] nonce = base64(json, "nonce", NONCE_BYTES);
        return new Header((int) format, product, created, device, kdf, (int) iterations, salt, nonce);
    }

    /**
     * 본문을 푼다.
     *
     * @throws BackupException {@code WRONG_PASSWORD_OR_CORRUPT} 태그가 맞지 않는다(암호 틀림·손상을 가르지 않는다)
     */
    static byte[] open(byte[] file, Header header, SecretKeySpec key) {
        int head = headLength(file);
        try {
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, header.nonce()));
            cipher.updateAAD(file, 0, head);
            return cipher.doFinal(file, head, file.length - head);
        } catch (AEADBadTagException e) {
            throw new BackupException(BackupException.Kind.WRONG_PASSWORD_OR_CORRUPT,
                    "백업 암호가 틀렸거나 파일이 깨졌다");
        } catch (GeneralSecurityException e) {
            // 짧은 파일(태그보다 짧은 본문) 등도 여기로 온다 — 사람에게는 같은 뜻이다.
            throw new BackupException(BackupException.Kind.WRONG_PASSWORD_OR_CORRUPT,
                    "백업 암호가 틀렸거나 파일이 깨졌다");
        }
    }

    private static void requireMagic(byte[] file) {
        if (file.length < MAGIC.length + 2 || !Arrays.equals(file, 0, MAGIC.length, MAGIC, 0, MAGIC.length)) {
            throw invalid("백업 파일이 아니다(머리 표시가 없다)");
        }
    }

    private static byte[] base64(Map<String, Object> json, String name, int length) {
        try {
            byte[] value = Base64.getDecoder().decode(Json.string(json, name).orElseThrow(() -> invalid("머리에 " + name
                    + "이 없다")));
            if (value.length != length) {
                throw invalid("머리의 " + name + " 길이가 " + length + "바이트가 아니다");
            }
            return value;
        } catch (IllegalArgumentException e) {
            throw invalid("머리의 " + name + "이 Base64가 아니다");
        }
    }

    private static BackupException invalid(String message) {
        return new BackupException(BackupException.Kind.INVALID_FILE, message);
    }
}
