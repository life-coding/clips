package dev.clipsplatform.data.alerting;

// 알람 룰·채널 설정 변경의 감사 (ADR-0006, 사용자 결정 2026-12-21: "감사 기록은 주요 설정 변경만").
//
// 변경과 같은 트랜잭션으로 platform 감사 아웃박스에 쓴다 — 변경은 남았는데 감사가 없는 일이 생기지 않게.
// 알람 처리(확인·담당·해결·메모)는 감사하지 않는다(위 결정). 처리 이력은 alert_activity가 화면에 보인다.
// 비밀 값은 남기지 않는다 — 변경 전후 본문은 응답 모양(비밀 없음)이고, 가린 칸 이름만 밝힌다(AL-N9).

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
final class AuditTrail {

    /**
     * 동작 문자열은 경로 계약의 {@code x-permission}을 그대로 쓴다(docs/spec/access.md §4.4.2) — 만들기·고치기·지우기는
     * 변경 전후(없음/있음)로 가른다. 세밀한 권한을 열어도 기록 형식이 바뀌지 않게.
     */
    static final String RULE_WRITE = "alerts:rule:write";

    /** 채널 만들기·고치기·지우기·시험 발송(alerting.yaml {@code alerts:channel:write}). */
    static final String CHANNEL_WRITE = "alerts:channel:write";

    /**
     * 유지보수 창. 계약에 경로가 없어 {@code x-permission}도 없다(MaintenanceWindows 주석) — 같은 꼴로 둔다.
     * TODO(H30-후속): 유지보수 창 경로가 alerting.yaml에 서면 그 x-permission으로 맞춘다.
     */
    static final String MAINTENANCE_WRITE = "alerts:maintenance:write";

    private final AuditLog audit;
    private final Clock clock;

    AuditTrail(AuditLog audit, Clock clock) {
        this.audit = audit;
        this.clock = clock;
    }

    /** 감사할 변경 하나. */
    record Change(String action, String resourceType, String resourceId, String resourceName,
            Optional<String> beforeJson, Optional<String> afterJson, List<String> maskedFields) {

        Change {
            maskedFields = List.copyOf(maskedFields);
        }
    }

    /**
     * 변경과 같은 트랜잭션에 남긴다.
     *
     */
    void inTransaction(Connection tx, Operator operator, Optional<String> requestId, Change change) {
        audit.recordInTransaction(tx, event(operator, requestId, change));
    }

    /** 바꾸지 않은 일(시험 발송)을 자기 트랜잭션으로 남긴다. */
    void record(Operator operator, Optional<String> requestId, Change change) {
        audit.record(event(operator, requestId, change));
    }

    private AuditEvent event(Operator operator, Optional<String> requestId, Change change) {
        Optional<AuditEvent.AuditChange> diff = change.beforeJson().isEmpty() && change.afterJson().isEmpty()
                ? Optional.empty()
                : Optional.of(new AuditEvent.AuditChange(change.beforeJson(), change.afterJson(), change.maskedFields()));
        return new AuditEvent(audit.newEventId(), clock.instant(), AuditActor.user(operator.id()), change.action(),
                Optional.of(change.resourceType()), Optional.of(change.resourceId()), Optional.of(change.resourceName()),
                operator.tenantId(), OptionalLong.empty(), AuditOutcome.SUCCESS, Optional.empty(), diff, requestId,
                Optional.empty());
    }
}
