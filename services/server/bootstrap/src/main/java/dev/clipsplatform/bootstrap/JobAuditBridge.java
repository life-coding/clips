package dev.clipsplatform.bootstrap;

// platform-job의 감사 자리에 platform-audit을 꽂는다 (ADR-0007 §결정 7).
//
// **왜 bootstrap에 있나:** platform-job과 platform-audit은 같은 계층이다(ADR-0001 ④). 한쪽이 다른 쪽에 기대면
// 같은 계층 안에 방향이 생기고, 나중에 둘 중 하나만 떼어 쓸 수 없게 된다. 그래서 둘 다 인터페이스만 두고
// 조립하는 쪽이 잇는다 — device-registry의 ConfigChangeLog를 data-ingest-config가 구현하고 bootstrap이 잇는
// 것과 같은 방식이다(DeviceReferences·ConfigChangeLog 주석 참고).

import dev.clipsplatform.platform.audit.AuditActor;
import dev.clipsplatform.platform.audit.AuditEvent;
import dev.clipsplatform.platform.audit.AuditLog;
import dev.clipsplatform.platform.audit.AuditOutcome;
import dev.clipsplatform.platform.job.Job;
import dev.clipsplatform.platform.job.JobActor;
import dev.clipsplatform.platform.job.JobAuditSink;
import java.sql.Connection;
import java.time.Clock;
import java.util.Optional;
import java.util.OptionalLong;

/** 작업에 생긴 일을 감사 아웃박스에 넣는다. */
final class JobAuditBridge implements JobAuditSink {

    private final AuditLog audit;
    private final Clock clock;

    JobAuditBridge(AuditLog audit) {
        this(audit, Clock.systemUTC());
    }

    JobAuditBridge(AuditLog audit, Clock clock) {
        this.audit = java.util.Objects.requireNonNull(audit, "audit");
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
    }

    @Override
    public void record(Connection tx, Event event, Job job, JobActor actor) {
        // 작업 생성·취소·완료는 모두 상태를 바꾸는 일이다. 그래서 **같은 트랜잭션**에 넣는다
        // (ADR-0006 §결정 3) — 작업은 생겼는데 감사는 없는 상태가 생기지 않는다.
        audit.recordInTransaction(tx, toEvent(event, job, actor));
    }

    private AuditEvent toEvent(Event event, Job job, JobActor actor) {
        boolean failed = job.error().isPresent();
        return new AuditEvent(
                audit.newEventId(),
                // 일어난 때다. 작업의 만든·끝난 시각을 쓰면 도는 중 취소가 만든 시각으로 찍힌다.
                clock.instant(),
                actorOf(actor),
                event.action(),
                Optional.of("job"),
                Optional.of(job.id()),
                // 지워진 뒤에도 무엇이었는지 알 수 있게 종류를 이름으로 찍어 둔다.
                Optional.of(job.kind()),
                job.tenantId(),
                OptionalLong.empty(),
                failed ? AuditOutcome.FAILURE : AuditOutcome.SUCCESS,
                failed ? job.error().map(Job.JobError::message) : Optional.empty(),
                Optional.empty(),
                Optional.empty(),
                Optional.of(job.id()));
    }

    /**
     * 감사의 주체. 부르는 쪽이 정한다 — 만들기는 만든 사람, 취소는 취소한 사람, 끝남은 만든 사람이다
     * (끝남은 실행기가 부르지만 "누가 이 내보내기를 했나"의 답은 요청한 사람이다).
     */
    private static AuditActor actorOf(JobActor actor) {
        return new AuditActor(actor.system() ? AuditActor.Type.SYSTEM : AuditActor.Type.USER, actor.id(),
                Optional.empty(), actor.sourceIp(), Optional.empty());
    }
}
