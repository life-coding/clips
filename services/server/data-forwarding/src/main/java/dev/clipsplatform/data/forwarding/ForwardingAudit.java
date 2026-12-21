package dev.clipsplatform.data.forwarding;

// 전송 규칙 변경·테스트 전송의 감사 (forwarding.md §4.11, access.md 확정 v1 AC-R15 "전송 규칙(테스트 전송 포함)", ADR-0006).
//
// 변경은 같은 트랜잭션으로 platform 감사 아웃박스에 쓴다 — 변경은 남았는데 감사가 없는 일이 생기지 않게. 대상 주소는 남기고
// 클라이언트 개인 키는 남기지 않는다: 변경 전후 본문은 응답 모양(client_key_set만)이고, 가린 칸 이름만 밝힌다(FW-N9).

import dev.clipsplatform.platform.audit.AuditActor;
import dev.clipsplatform.platform.audit.AuditEvent;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditOutcome;
import java.sql.Connection;
import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/** 감사 기록. 스레드 안전하다(AuditLog가 스레드 안전하다). */
final class ForwardingAudit {

    /** 동작 문자열 = 경로 계약의 x-permission(access.md §4.4.2). 만들기·고치기·지우기·켜기/끄기는 변경 전후로 가른다. */
    static final String RULE_WRITE = "forwarding:rule:write";

    /** 테스트 전송(forwarding.yaml testForwardRule x-permission). */
    static final String RULE_TEST = "forwarding:rule:test";

    static final String RESOURCE = "forward_rule";

    /** 응답·감사 본문에 나오지 않는 칸(쓰기 전용). */
    static final String MASKED_KEY = "dest.tls.client_key_pem";

    private final AuditLog audit;
    private final Clock clock;

    ForwardingAudit(AuditLog audit, Clock clock) {
        this.audit = audit;
        this.clock = clock;
    }

    /**
     * 감사할 일 하나.
     *
     * @param beforeJson 변경 전 응답 모양(만들기면 빈 값)
     * @param afterJson 변경 뒤 응답 모양(지우기면 빈 값). 테스트 전송은 대상·결과 요약
     * @param keyInvolved 개인 키가 있는 규칙이다 — 가린 칸으로 밝힌다
     */
    record Entry(String action, String resourceId, String resourceName, Optional<String> beforeJson,
            Optional<String> afterJson, boolean keyInvolved) {
    }

    void inTransaction(Connection tx, Actor actor, Optional<String> requestId, Entry entry) {
        audit.recordInTransaction(tx, event(actor, requestId, entry));
    }

    /** 바꾸지 않은 일(테스트 전송)을 자기 트랜잭션으로 남긴다. */
    void record(Actor actor, Optional<String> requestId, Entry entry) {
        audit.record(event(actor, requestId, entry));
    }

    private AuditEvent event(Actor actor, Optional<String> requestId, Entry entry) {
        Optional<AuditEvent.AuditChange> change = entry.beforeJson().isEmpty() && entry.afterJson().isEmpty()
                ? Optional.empty()
                : Optional.of(new AuditEvent.AuditChange(entry.beforeJson(), entry.afterJson(),
                        entry.keyInvolved() ? List.of(MASKED_KEY) : List.of()));
        return new AuditEvent(audit.newEventId(), clock.instant(), AuditActor.user(actor.id()), entry.action(),
                Optional.of(RESOURCE), Optional.of(entry.resourceId()), Optional.of(entry.resourceName()),
                actor.tenantId(), OptionalLong.empty(), AuditOutcome.SUCCESS, Optional.empty(), change, requestId,
                Optional.empty());
    }
}
