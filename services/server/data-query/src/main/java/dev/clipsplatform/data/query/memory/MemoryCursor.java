package dev.clipsplatform.data.query.memory;

// 커서 만들기·읽기. 커서는 불투명 문자열이고 엔진마다 다르다
// (spec/interfaces/query-engine.md §1, §4.6~4.7).

import dev.clipsplatform.data.query.ProblemTypes;
import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.ir.IrWriter;
import dev.clipsplatform.data.query.ir.SearchQuery;
import dev.clipsplatform.data.query.ir.SortKey;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Base64;
import java.util.HexFormat;

/**
 * 기준 구현의 커서.
 *
 * <p>담는 것은 두 가지다. (1) 질의 지문 — 커서를 만든 질의와 {@code time_range}·{@code filter}·
 * {@code sort}가 다르면 거절해야 한다(§4.7). (2) 마지막으로 내보낸 레코드의 서수 —
 * 정렬 비교자가 "그 레코드보다 뒤"를 판정하는 기준점이다.
 *
 * <p>서수를 담지만 <b>offset 건너뛰기가 아니다</b>(§4.6). 다음 페이지는 정렬 키와 tiebreaker로
 * 비교해 그 지점 뒤를 고른다. 서수는 그 비교의 tiebreaker 값일 뿐이다.
 *
 * @param fingerprint 질의 지문
 * @param lastOrdinal 마지막으로 내보낸 레코드의 서수
 */
record MemoryCursor(String fingerprint, int lastOrdinal) {

    /** 커서 형식 버전. 형식을 바꾸면 올려서 옛 커서를 거절한다. */
    private static final String FORMAT = "m1";

    private static final String SEPARATOR = ":";

    /** 지문 길이(16진수 글자 수). 커서를 짧게 유지하면서 충돌 가능성을 무시할 수 있는 길이다. */
    private static final int FINGERPRINT_LENGTH = 16;

    /** 불투명 문자열로 만든다. 클라이언트가 해석하지 않는다 (ADR-0008). */
    String encode() {
        String payload = FORMAT + SEPARATOR + fingerprint + SEPARATOR + lastOrdinal;
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    /**
     * 커서를 읽고 질의와 맞는지 본다.
     *
     * @throws QueryException 손상되었거나 다른 질의의 커서다 ({@code data.query.invalid-cursor})
     */
    static MemoryCursor decode(String encoded, String expectedFingerprint) throws QueryException {
        String payload;
        try {
            payload = new String(Base64.getUrlDecoder().decode(encoded), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            // 원인 예외를 응답에 담지 않는다. 커서는 사용자가 만든 값이 아니므로 내용을 알려줄 이유도 없다.
            throw invalidCursor();
        }
        String[] parts = payload.split(SEPARATOR);
        if (parts.length != 3 || !FORMAT.equals(parts[0])) {
            throw invalidCursor();
        }
        if (!expectedFingerprint.equals(parts[1])) {
            throw new QueryException(ProblemTypes.INVALID_CURSOR,
                    "커서를 만든 질의와 time_range·filter·sort가 다르다");
        }
        try {
            return new MemoryCursor(parts[1], Integer.parseInt(parts[2]));
        } catch (NumberFormatException e) {
            throw invalidCursor();
        }
    }

    /**
     * 질의 지문. {@code time_range}·{@code filter}·{@code sort}만 넣는다. {@code limit}과
     * {@code fields}는 페이지마다 달라도 되므로 넣지 않는다.
     */
    static String fingerprint(SearchQuery query) {
        StringBuilder material = new StringBuilder();
        // 원천이 다르면 서수가 가리키는 행 목록이 다르다(레코드 ↔ 공격 행). 다른 원천의 커서를 받지 않는다.
        material.append(query.source().wireName());
        material.append(IrWriter.write(query.timeRange()).toJson());
        query.filter().ifPresent(filter -> material.append(IrWriter.write(filter).toJson()));
        for (SortKey key : query.effectiveSort()) {
            material.append(key.field()).append(key.order().wireName());
        }
        return hash(material.toString());
    }

    private static String hash(String material) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] bytes = digest.digest(material.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(bytes).substring(0, FINGERPRINT_LENGTH);
        } catch (NoSuchAlgorithmException e) {
            // SHA-256은 모든 JVM이 제공한다. 없으면 환경이 깨진 것이다.
            throw new IllegalStateException("SHA-256을 쓸 수 없다", e);
        }
    }

    private static QueryException invalidCursor() {
        return new QueryException(ProblemTypes.INVALID_CURSOR, "커서를 읽을 수 없다");
    }
}
