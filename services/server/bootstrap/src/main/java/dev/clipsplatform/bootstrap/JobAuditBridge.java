package dev.clipsplatform.bootstrap;

// platform-job의 감사 자리에 platform-audit을 꽂는다 (ADR-0007 §결정 7).
//
// **왜 bootstrap에 있나:** platform-job과 platform-audit은 같은 계층이다(ADR-0001 ④). 한쪽이 다른 쪽에 기대면
// 같은 계층 안에 방향이 생기고, 나중에 둘 중 하나만 떼어 쓸 수 없게 된다. 그래서 둘 다 인터페이스만 두고
// 조립하는 쪽이 잇는다 — device-registry의 ConfigChangeLog를 data-ingest-config가 구현하고 bootstrap이 잇는
// 것과 같은 방식이다(DeviceReferences·ConfigChangeLog 주석 참고).

import dev.clipsplatform.data.query.export.ExportJobHandler;
import dev.clipsplatform.data.query.export.ExportRequest;
import dev.clipsplatform.data.query.export.ExportRequestJson;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonObject;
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

    /**
     * 내보내기 작업이면 {@code platform:job:create} 대신 {@code logs:event:export}를 남긴다(access.md §4.4.2 "내보내기 감사", AC-D18) —
     * 같은 일이 두 줄이 되지 않게. 변경 후 칸에 내보낸 조건을 담는다. 작업 만들기와 같은 트랜잭션이라 못 남기면 작업도 없다(AC-N11).
     */
    @Override
    public void recordCreated(Connection tx, Job job, JobActor actor, String paramsJson) {
        if (!ExportJobHandler.KIND.equals(job.kind())) {
            record(tx, Event.CREATED, job, actor);
            return;
        }
        audit.recordInTransaction(tx, new AuditEvent(
                audit.newEventId(),
                clock.instant(),
                actorOf(actor),
                EXPORT_ACTION,
                Optional.of("export_job"),
                Optional.of(job.id()),
                Optional.of(job.kind()),
                job.tenantId(),
                OptionalLong.empty(),
                AuditOutcome.SUCCESS,
                Optional.empty(),
                Optional.of(new AuditEvent.AuditChange(Optional.empty(), Optional.of(exportConditions(paramsJson)),
                        java.util.List.of())),
                Optional.empty(),
                Optional.of(job.id())));
    }

    /** 내보내기 감사의 동작 — 내보내기 경로의 {@code x-permission}과 같은 문자열(data-query.yaml createLogExport). */
    static final String EXPORT_ACTION = "logs:event:export";

    /** 무엇을 내보냈나: 대상·형식·기간·검색식·엔진·머리줄. 작업 입력을 다시 읽어 사람이 읽는 시각으로 바꾼다. */
    private static String exportConditions(String paramsJson) {
        ExportRequest request = ExportRequestJson.parse(paramsJson);
        JsonObject.Builder json = JsonObject.builder()
                .put("target", request.target().wire())
                .put("format", request.format().wire())
                .put("time_range", JsonObject.builder().put("from", instant(request.fromMicros()))
                        .put("to", instant(request.toMicros())).build())
                .put("dsl", request.dsl().map(Json::of).orElse(Json.ofNull()))
                .put("engine", request.engine().map(Json::of).orElse(Json.ofNull()))
                .put("include_meta_header", request.includeMetaHeader());
        return json.build().toJson();
    }

    private static String instant(long micros) {
        return java.time.Instant.EPOCH.plusSeconds(Math.floorDiv(micros, 1_000_000L))
                .plusNanos(Math.floorMod(micros, 1_000_000L) * 1000L).toString();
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
