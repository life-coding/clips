package dev.clipsplatform.data.forwarding;

// TLS 자료 검사 (forwarding.yaml ForwardTls, FW-D9, forwarding.md §4.11).
//
// 서버 인증서 검증을 끄는 칸은 없다. 여기서는 "forwarder가 읽을 수 있는 PEM인가"와 "클라이언트 키와 인증서가 짝인가"만 본다 —
// 틀린 자료를 저장하면 forwarder가 그 규칙만 적용하지 못하고(apply_error) 사용자는 왜 안 가는지 늦게 안다.
// 개인 키 내용은 오류 문장·로그에 넣지 않는다(FW-N9).

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** TLS 자료 검사. 상태가 없다. */
final class TlsCheck {

    /** forwarding.yaml ForwardTls: PEM 하나 64 KiB. */
    static final int MAX_PEM_CHARS = 65_536;

    /** PKCS#8 PEM 머리·꼬리 표식(RFC 7468 §10). 키 값이 아니다. */
    private static final String PKCS8_BEGIN = "-----BEGIN PRIVATE KEY-----"; // gitleaks:allow — PEM 표식 상수(키 없음)
    private static final String PKCS8_END = "-----END PRIVATE KEY-----";

    /** 짝 검사에 서명할 임의 바이트 수. */
    private static final int CHALLENGE_BYTES = 32;

    /** 짝 검사의 임의 바이트. SecureRandom은 스레드 안전하다. */
    private static final SecureRandom RANDOM = new SecureRandom();

    private TlsCheck() {
    }

    /** 인증서 묶음(CA 또는 클라이언트 인증서)을 읽는다. 하나도 없으면 거절. */
    static List<Certificate> certificates(String pem, String pointer) throws ForwardRejection {
        if (pem.length() > MAX_PEM_CHARS) {
            throw ForwardRejection.badRequest(pointer, "PEM은 " + MAX_PEM_CHARS + "자까지다");
        }
        try {
            Collection<? extends Certificate> parsed = CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
            if (parsed.isEmpty()) {
                throw ForwardRejection.ruleRejected(pointer, "PEM에 인증서가 없다");
            }
            return List.copyOf(parsed);
        } catch (GeneralSecurityException e) {
            throw ForwardRejection.ruleRejected(pointer, "인증서 PEM을 읽을 수 없다");
        }
    }

    /**
     * 클라이언트 개인 키의 모양을 보고, PKCS#8이면 인증서와 짝인지 서명으로 확인한다. PKCS#1·SEC1(BEGIN RSA/EC PRIVATE KEY)은
     * forwarder(Go)가 읽을 수 있어 받되 짝 검사는 하지 않는다 — JDK가 그 형식을 직접 읽지 못한다.
     *
     * @param certificate 같은 규칙의 클라이언트 인증서(첫 번째)
     */
    static void privateKey(String pem, Certificate certificate, String pointer) throws ForwardRejection {
        if (pem.length() > MAX_PEM_CHARS) {
            throw ForwardRejection.badRequest(pointer, "PEM은 " + MAX_PEM_CHARS + "자까지다");
        }
        String trimmed = pem.strip();
        if (!trimmed.startsWith("-----BEGIN ") || !trimmed.contains("PRIVATE KEY-----")) {
            throw ForwardRejection.ruleRejected(pointer, "개인 키 PEM 모양이 아니다");
        }
        Optional<PrivateKey> key = pkcs8(trimmed);
        if (trimmed.startsWith(PKCS8_BEGIN) && key.isEmpty()) {
            throw ForwardRejection.ruleRejected(pointer, "개인 키(PKCS#8)를 읽을 수 없다");
        }
        if (key.isPresent() && !pair(key.get(), certificate.getPublicKey())) {
            throw ForwardRejection.ruleRejected(pointer, "개인 키가 클라이언트 인증서와 짝이 아니다");
        }
    }

    private static Optional<PrivateKey> pkcs8(String pem) {
        int begin = pem.indexOf(PKCS8_BEGIN);
        int end = pem.indexOf(PKCS8_END);
        if (begin != 0 || end < 0) {
            return Optional.empty();
        }
        byte[] der;
        try {
            der = Base64.getMimeDecoder().decode(pem.substring(PKCS8_BEGIN.length(), end));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
        for (String algorithm : List.of("RSA", "EC", "Ed25519")) {
            try {
                return Optional.of(KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(der)));
            } catch (GeneralSecurityException e) {
                // 이 알고리즘의 키가 아니다. 다음 것을 본다 — 모두 아니면 빈 값.
                continue;
            }
        }
        return Optional.empty();
    }

    private static boolean pair(PrivateKey key, PublicKey publicKey) {
        String algorithm = switch (key.getAlgorithm()) {
            case "RSA" -> "SHA256withRSA";
            case "EC" -> "SHA256withECDSA";
            default -> "Ed25519";
        };
        try {
            byte[] challenge = new byte[CHALLENGE_BYTES];
            RANDOM.nextBytes(challenge);
            Signature signer = Signature.getInstance(algorithm);
            signer.initSign(key);
            signer.update(challenge);
            byte[] signature = signer.sign();
            Signature verifier = Signature.getInstance(algorithm);
            verifier.initVerify(publicKey);
            verifier.update(challenge);
            return verifier.verify(signature);
        } catch (GeneralSecurityException e) {
            // 알고리즘이 다른 키·인증서(RSA 키 + EC 인증서 등)는 서명·검증 단계에서 예외가 난다 — 짝이 아니다.
            return false;
        }
    }
}
