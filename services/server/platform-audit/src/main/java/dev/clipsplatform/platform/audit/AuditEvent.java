package dev.clipsplatform.platform.audit;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Pattern;

/**
 * 감사 이벤트 하나 (ADR-0006 §결정 1).
 *
 * @param eventId 이벤트 ID. 중복 전달을 막는 열쇠다
 * @param occurredAt 일어난 시각
 * @param actor 누가
 * @param action 무엇을. <b>권한 문자열과 같은 형식</b>이다(ADR-0003 {@code <도메인>:<리소스>:<동작>})
 * @param resourceType 리소스 종류
 * @param resourceId 리소스 ID
 * @param resourceName 사람이 알아보는 이름. 지워진 뒤에도 무엇이었는지 알 수 있게 찍어 둔다
 * @param tenantId 테넌트 (ADR-0002)
 * @param siteId 사이트
 * @param outcome 결과
 * @param reason 실패·거부 사유
 * @param change 변경 전후
 * @param requestId 요청 추적 ID (ADR-0008)
 * @param jobId 작업 ID (ADR-0007)
 */
public record AuditEvent(
        String eventId,
        Instant occurredAt,
        AuditActor actor,
        String action,
        Optional<String> resourceType,
        Optional<String> resourceId,
        Optional<String> resourceName,
        long tenantId,
        OptionalLong siteId,
        AuditOutcome outcome,
        Optional<String> reason,
        Optional<AuditChange> change,
        Optional<String> requestId,
        Optional<String> jobId) {

    /**
     * 동작 문자열의 무늬. 권한 문자열(ADR-0003)과 같다.
     *
     * <p>같은 형식을 강제하는 이유: 권한을 검사한 그 문자열로 감사가 남아야 <b>권한과 감사가 어긋날 수 없다.</b>
     * {@code logs:event:export}를 검사했으면 감사에도 같은 값이 남는다.
     */
    public static final Pattern ACTION = Pattern.compile("^[a-z][a-z0-9_-]*:[a-z][a-z0-9_-]*:[a-z][a-z0-9_-]*$");

    public AuditEvent {
        if (eventId == null || eventId.isBlank()) {
            throw new IllegalArgumentException("이벤트 ID가 비었다");
        }
        if (occurredAt == null || actor == null || outcome == null) {
            throw new IllegalArgumentException("occurredAt·actor·outcome은 null일 수 없다");
        }
        if (action == null || !ACTION.matcher(action).matches()) {
            throw new IllegalArgumentException("동작이 <도메인>:<리소스>:<동작> 형식이 아니다: " + action);
        }
        if (resourceType == null || resourceId == null || resourceName == null || siteId == null
                || reason == null || change == null || requestId == null || jobId == null) {
            throw new IllegalArgumentException("Optional 칸은 null이 아니라 빈 값이어야 한다");
        }
        if (outcome != AuditOutcome.SUCCESS && reason.isEmpty()) {
            // 이유 없는 실패·거부는 감사로서 쓸모가 없다. 표 제약(audit_outbox_reason_present)과 같은 규칙이다.
            throw new IllegalArgumentException(outcome.wire() + "에는 이유가 있어야 한다");
        }
    }

    /**
     * 변경 전후 (ADR-0006 §결정 1 변경).
     *
     * @param beforeJson 바뀌기 전. 만들기면 빈 값
     * @param afterJson 바뀐 뒤. 지우기면 빈 값
     * @param maskedFields 가린 칸 이름. <b>무엇을 가렸는지는 밝힌다</b> — 가린 사실 자체를 숨기면 감사가 아니다
     */
    public record AuditChange(Optional<String> beforeJson, Optional<String> afterJson, List<String> maskedFields) {

        public AuditChange {
            if (beforeJson == null || afterJson == null || maskedFields == null) {
                throw new IllegalArgumentException("칸은 null일 수 없다");
            }
            maskedFields = List.copyOf(maskedFields);
            if (beforeJson.isEmpty() && afterJson.isEmpty()) {
                throw new IllegalArgumentException("변경에는 전이나 후 하나는 있어야 한다");
            }
        }
    }
}
