package dev.clipsplatform.platform.audit;

// 감사 이벤트의 위변조 검증 (ADR-0006 §결정 4).

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Optional;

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
 * 그래서 이 체인은 "고치면 티가 난다"까지이고, 그 이상을 약속하지 않는다. 키가 없으므로 계산법을 공개해도 잃는 것이 없다 —
 * 지켜 주는 것은 본체가 추가만 되는 구조(MergeTree, 추가만 하는 계정)와 이 체인을 함께 쓴 결과다.
 *
 * <h2>왜 전달기에서 계산하나</h2>
 *
 * 쓰는 쪽(아웃박스 INSERT)에서 계산하면 트랜잭션이 동시에 여럿 돌 때 순서를 정할 수 없다 — 누가 앞인지
 * 모르는데 앞의 해시를 품을 수 없다. 아웃박스 순번도 커밋 순서와 다를 수 있다. 그래서 전달기가 진행 행을 잠근 채
 * 체인 순번을 빈틈 없이 매기고 해시를 계산한다({@code AuditDeliverer}, V5).
 */
public final class HashChain {

    /** 체인의 시작. 앞이 없다는 뜻이다. */
    public static final String GENESIS = "";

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
    public static String next(String previous, long seq, AuditEvent event) {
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
     * 해시에 넣을 정규화 문자열 (판 2, 작업 P4).
     *
     * <p>칸 순서를 고정하고 <b>칸마다 길이를 앞에 붙인다</b>({@code <길이>:<값>}, 없으면 {@code -}). 구분자만 쓰면(판 1) 값 안에
     * 구분자 글자를 넣어 이웃 칸으로 글자를 옮겨도 같은 문자열이 된다 — 대상 이름은 적대적 입력에서 올 수 있다(coding-rules §3.1).
     * JSON 직렬화를 쓰지 않는 이유: 키 순서나 공백이 바뀌면 같은 이벤트가 다른 해시가 되어 검증이 거짓 경보를 낸다.
     *
     * <p>판 1과 달리 <b>모든 칸</b>을 넣는다(출발지·인증 수단·대상 이름·변경 전후 본문 포함). 판 1은 변경 전후의 길이만 넣어
     * "같은 길이로 값 바꾸기"를 못 잡았다. 변경 전후는 본체(ClickHouse)에 넣은 글자 그대로를 해시한다 — 전달기는 아웃박스
     * {@code jsonb}가 돌려준 글자를 넣고, 검사는 본체에서 같은 글자를 읽으므로 공백 차이가 생기지 않는다.
     * 판 1로 본체에 들어간 기록은 없다(본체가 P4에서 처음 섰다) — 판을 올려도 깨지는 체인이 없다.
     */
    static String canonical(long seq, AuditEvent event) {
        StringBuilder text = new StringBuilder(512).append(VERSION).append('|');
        text.append(seq).append('|');
        field(text, event.eventId());
        text.append(event.occurredAt().toEpochMilli()).append('|');
        text.append(event.tenantId()).append('|');
        text.append(event.siteId().isPresent() ? Long.toString(event.siteId().getAsLong()) : "-").append('|');
        field(text, event.actor().type().wire());
        field(text, event.actor().id());
        field(text, event.actor().onBehalfOf());
        field(text, event.actor().sourceIp());
        field(text, event.actor().authMethod());
        field(text, event.action());
        field(text, event.resourceType());
        field(text, event.resourceId());
        field(text, event.resourceName());
        field(text, event.outcome().wire());
        field(text, event.reason());
        if (event.change().isEmpty()) {
            text.append("-|");
        } else {
            AuditEvent.AuditChange change = event.change().get();
            text.append("c|");
            field(text, change.beforeJson());
            field(text, change.afterJson());
            text.append(change.maskedFields().size()).append('|');
            for (String masked : change.maskedFields()) {
                field(text, masked);
            }
        }
        field(text, event.requestId());
        field(text, event.jobId());
        return text.toString();
    }

    /** 정규화 판. 칸을 더하거나 꼴을 바꾸면 올린다 — 검사가 판을 보고 맞는 규칙을 고를 수 있게. */
    static final int VERSION = 2;

    private static void field(StringBuilder text, Optional<String> value) {
        if (value.isEmpty()) {
            text.append("-|");
        } else {
            field(text, value.get());
        }
    }

    private static void field(StringBuilder text, String value) {
        text.append(value.length()).append(':').append(value).append('|');
    }
}
