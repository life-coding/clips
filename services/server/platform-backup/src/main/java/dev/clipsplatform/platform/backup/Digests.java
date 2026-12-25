package dev.clipsplatform.platform.backup;

// 표 jsonl의 SHA-256(manifest에 적고 복원 때 대조한다 — 본문은 GCM이 지키지만, 만든 쪽 결함·잘린 항목을 표 단위로 잡으려고).

import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

final class Digests {

    private Digests() {
    }

    static String sha256Hex(byte[] content) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(content));
        } catch (NoSuchAlgorithmException e) {
            // 모든 JDK가 SHA-256을 갖는다.
            throw new IllegalStateException("SHA-256이 없다", e);
        }
    }
}
