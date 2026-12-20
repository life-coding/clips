package dev.clipsplatform.platform.audit;

// 감사 이벤트의 위변조 검증 (ADR-0006 §결정 4).

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * 이벤트를 앞의 해시에 이어 붙여 체인을 만든다.
 *
 * <pre>
 *   h(n) = SHA-256( h(n-1) || 정규화한 이벤트 n )
 * </pre>
 *
 * <h2>무엇을 막고 무엇을 못 막나</h2>
 *
 * 막는 것은 <b>조용한 수정과 삭제</b>다. 가운데 행 하나를 고치면 그 뒤 모든 해시가 어긋나므로 검증에서 드러난다.
 * 지우면 순번이 비어 같은 결과가 된다.
 *
 * <b>못 막는 것은 전체 재작성이다.</b> DB를 통째로 쥔 사람은 체인을 처음부터 다시 계산할 수 있다.
 * 그것까지 막으려면 외부에 앵커(주기적으로 최신 해시를 다른 곳에 남기기)가 필요하다 — 단계 2 이후다.
 * 그래서 이 체인은 "고치면 티가 난다"까지이고, 그 이상을 약속하지 않는다.
 *
 * <h2>왜 전달기에서 계산하나</h2>
 *
 * 쓰는 쪽(아웃박스 INSERT)에서 계산하면 트랜잭션이 동시에 여럿 돌 때 순서를 정할 수 없다 — 누가 앞인지
 * 모르는데 앞의 해시를 품을 수 없다. 전달기는 진행 행을 잠가 한 번에 하나만 돌므로 순서가 정해진다
 * ({@code AuditOutbox.lockProgress}).
 */
final class HashChain {

    /** 체인의 시작. 앞이 없다는 뜻이다. */
    static final String GENESIS = "";

    private HashChain() {
    }

    /**
     * 다음 해시를 계산한다.
     *
     * @param previous 앞의 해시. 첫 이벤트면 {@link #GENESIS}
     * @param seq 이 이벤트의 순번. 순번을 품어야 행을 지워 순번이 비는 것도 드러난다
     * @param event 이벤트
     * @return 16진 소문자 SHA-256
     */
    static String next(String previous, long seq, AuditEvent event) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            digest.update(previous.getBytes(StandardCharsets.UTF_8));
            digest.update((byte) '|');
            digest.update(canonical(seq, event).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            // SHA-256은 모든 JVM이 가진다(JLS 보장). 없으면 환경이 깨진 것이다.
            throw new IllegalStateException("SHA-256을 쓸 수 없다", e);
        }
    }

    /**
     * 해시에 넣을 정규화 문자열.
     *
     * <p>칸 순서를 고정하고 구분자를 쓴다. JSON 직렬화를 쓰지 않는 이유: 키 순서나 공백이 바뀌면 같은 이벤트가
     * 다른 해시가 되어 검증이 거짓 경보를 낸다(PostgreSQL {@code jsonb}가 실제로 공백을 바꾼다).
     *
     * <p>변경 전후(JSON)는 길이와 함께 넣는다 — 내용을 통째로 넣으면 큰 diff에서 해시 계산이 무거워지고,
     * 길이만으로도 바꿔치기는 드러난다. 값 자체의 무결성은 ClickHouse 쪽 본체가 들고 있다.
     */
    private static String canonical(long seq, AuditEvent event) {
        StringBuilder text = new StringBuilder(256);
        text.append(seq).append('')
                .append(event.eventId()).append('')
                .append(event.occurredAt().toEpochMilli()).append('')
                .append(event.tenantId()).append('')
                .append(event.siteId().isPresent() ? event.siteId().getAsLong() : -1).append('')
                .append(event.actor().type().wire()).append('')
                .append(event.actor().id()).append('')
                .append(event.actor().onBehalfOf().orElse("")).append('')
                .append(event.action()).append('')
                .append(event.resourceType().orElse("")).append('')
                .append(event.resourceId().orElse("")).append('')
                .append(event.outcome().wire()).append('')
                .append(event.reason().orElse("")).append('')
                .append(event.requestId().orElse("")).append('')
                .append(event.jobId().orElse("")).append('');
        event.change().ifPresent(change -> text
                .append(change.beforeJson().map(String::length).orElse(0)).append('')
                .append(change.afterJson().map(String::length).orElse(0)).append('')
                .append(String.join(",", change.maskedFields())));
        return text.toString();
    }
}
