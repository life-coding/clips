package dev.clipsplatform.platform.job;

// P1 완료 기준의 증명. 공유 PostgreSQL이 필요해 @Tag("postgres")다.
//
// 여기서 보는 것은 "돌아간다"가 아니라 **ADR-0007이 약속한 것이 실제로 지켜지는가**다 —
// 재시작해도 작업이 사라지지 않는다, 멱등 키로 두 번 눌러도 하나다, 취소가 먹는다, 상한이 지켜진다.

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("postgres")
class JobServiceIT {

    private static final long TENANT = 0L;
    private static final String ACTOR = "tester";
    private static final String KIND = "test.work";

    private DataSource dataSource;
    private JobService jobs;

    @BeforeEach
    void setUp() throws SQLException {
        dataSource = JobFixture.fresh();
        jobs = new JobService(dataSource, JobAuditSink.none());
    }

    @Test
    void createsAndReadsBack() {
        Job job = jobs.create(JobService.NewJob.of(TENANT, KIND, "{\"a\":1}", ACTOR));
        assertEquals(JobState.PENDING, job.state());
        assertEquals(0, job.attempt(), "아직 아무도 집어 가지 않았다");
        assertTrue(job.finishedAt().isEmpty());

        Job read = jobs.get(TENANT, job.id()).orElseThrow();
        assertEquals(job.id(), read.id());
        assertEquals(KIND, read.kind());
    }

    @Test
    void otherTenantsCannotSeeTheJob() {
        Job job = jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));
        assertTrue(jobs.get(TENANT + 1, job.id()).isEmpty(), "남의 테넌트 작업은 보이지 않는다");
    }

    // ADR-0007 §결정 4. 화면이 단추 두 번 눌림을 막는 용도라 두 번째는 오류가 아니라 같은 작업이어야 한다.
    @Test
    void sameIdempotencyKeyCreatesOneJob() {
        JobService.NewJob request = new JobService.NewJob(TENANT, KIND, "{}", ACTOR,
                JobProgress.Unit.ROWS, Optional.of("key-1"), 3);
        Job first = jobs.create(request);
        Job second = jobs.create(request);
        assertEquals(first.id(), second.id(), "같은 멱등 키는 작업을 하나만 만든다");
        assertEquals(1, jobs.list(TENANT, Optional.of(KIND), List.of(), 100).size());
    }

    @Test
    void differentKeysCreateDifferentJobs() {
        Job first = jobs.create(new JobService.NewJob(TENANT, KIND, "{}", ACTOR,
                JobProgress.Unit.ROWS, Optional.of("a"), 3));
        Job second = jobs.create(new JobService.NewJob(TENANT, KIND, "{}", ACTOR,
                JobProgress.Unit.ROWS, Optional.of("b"), 3));
        assertFalse(first.id().equals(second.id()));
    }

    // 완료 기준 2: 서버를 죽였다 살려도 running이던 작업이 복구된다.
    @Test
    void recoversRunningJobAfterRestart() throws Exception {
        Job job = jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));

        // 실행기가 집어 간 상태를 만든다.
        try (Connection tx = jobs.begin()) {
            Optional<Job> claimed = JobStore.claim(tx, List.of(KIND), "dead-executor", 60);
            tx.commit();
            assertEquals(JobState.RUNNING, claimed.orElseThrow().state());
        }

        // 그 실행기가 죽어 임대를 갱신하지 못한 상황 — 임대를 과거로 민다.
        expireLease(job.id());

        assertEquals(JobState.RUNNING, jobs.get(TENANT, job.id()).orElseThrow().state(),
                "복구 전에는 아직 실행 중으로 보인다");
        assertEquals(1, jobs.recoverAfterRestart(), "임대가 끝난 작업 하나를 되돌린다");
        assertEquals(JobState.PENDING, jobs.get(TENANT, job.id()).orElseThrow().state(),
                "큐로 돌아가 다른 실행기가 집어 갈 수 있다");
    }

    // 임대가 살아 있는 작업은 건드리지 않는다. 건드리면 멀쩡히 도는 작업이 두 번 돈다.
    @Test
    void doesNotRecoverLiveLease() throws Exception {
        jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));
        try (Connection tx = jobs.begin()) {
            JobStore.claim(tx, List.of(KIND), "live-executor", 600);
            tx.commit();
        }
        assertEquals(0, jobs.recoverAfterRestart(), "임대가 살아 있으면 되돌리지 않는다");
    }

    // 꺼내기는 server가 여러 대여도 같은 행을 둘이 집지 않아야 한다(FOR UPDATE SKIP LOCKED).
    @Test
    void twoExecutorsDoNotClaimTheSameJob() throws Exception {
        jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));

        try (Connection first = jobs.begin(); Connection second = jobs.begin()) {
            Optional<Job> a = JobStore.claim(first, List.of(KIND), "one", 60);
            // 첫 트랜잭션이 아직 커밋하지 않은 채로 둘째가 집으려 한다.
            Optional<Job> b = JobStore.claim(second, List.of(KIND), "two", 60);
            assertTrue(a.isPresent(), "첫 실행기가 집는다");
            assertTrue(b.isEmpty(), "둘째는 건너뛴다 — 기다리지 않는다(SKIP LOCKED)");
            first.commit();
            second.rollback();
        }
    }

    @Test
    void cancelsPendingJobImmediately() {
        Job job = jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));
        Job cancelled = jobs.cancel(TENANT, job.id(), JobActor.user(ACTOR, Optional.empty())).orElseThrow();
        assertEquals(JobState.CANCELLED, cancelled.state(), "아직 아무도 안 들고 있으니 바로 끝난다");
        assertTrue(cancelled.finishedAt().isPresent());
    }

    @Test
    void cancelOfRunningJobOnlyRaisesTheFlag() throws Exception {
        Job job = jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));
        try (Connection tx = jobs.begin()) {
            JobStore.claim(tx, List.of(KIND), "one", 60);
            tx.commit();
        }
        Job cancelled = jobs.cancel(TENANT, job.id(), JobActor.user(ACTOR, Optional.empty())).orElseThrow();
        assertEquals(JobState.RUNNING, cancelled.state(), "돌던 것은 바로 끝나지 않는다");
        assertTrue(cancelled.cancelRequested(), "깃발이 섰고 핸들러가 봐야 한다");
    }

    @Test
    void cancelOfFinishedJobDoesNothing() {
        Job job = jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));
        jobs.cancel(TENANT, job.id(), JobActor.user(ACTOR, Optional.empty()));
        assertTrue(jobs.cancel(TENANT, job.id(), JobActor.user(ACTOR, Optional.empty())).isEmpty(), "이미 끝난 작업은 취소할 수 없다");
    }

    // 완료 기준 4·5를 실행기까지 묶어서 본다.
    @Test
    void executorRunsHandlerAndRecordsOutcome() throws Exception {
        Job job = jobs.create(JobService.NewJob.of(TENANT, KIND, "{\"n\":3}", ACTOR));
        CountDownLatch done = new CountDownLatch(1);
        List<String> seenParams = new ArrayList<>();

        try (JobExecutor executor = new JobExecutor(jobs, 2)) {
            executor.register(new JobHandler() {
                @Override
                public String kind() {
                    return KIND;
                }

                @Override
                public JobOutcome run(JobContext context) {
                    seenParams.add(context.paramsJson());
                    context.reportProgress(JobProgress.of(3, 3, JobProgress.Unit.ROWS));
                    done.countDown();
                    return JobOutcome.done("{\"rows\":3}");
                }
            }, 1);
            executor.start(Duration.ofMillis(100));
            assertTrue(done.await(10, TimeUnit.SECONDS), "핸들러가 돌아야 한다");
            awaitState(job.id(), JobState.SUCCEEDED);
        }

        Job finished = jobs.get(TENANT, job.id()).orElseThrow();
        assertEquals(JobState.SUCCEEDED, finished.state());
        // jsonb는 값을 정규화해 돌려준다(공백·키 순서). 글자 그대로 비교하지 않고 내용을 본다 —
        // 계약이 요구하는 것은 객체이지 바이트 일치가 아니다(ADR-0010 §3이 JSONB를 고른 이유와 같다).
        String result = finished.resultJson().orElseThrow();
        assertTrue(result.replace(" ", "").contains("\"rows\":3"), "결과가 담긴다: " + result);
        assertEquals(1, finished.attempt(), "한 번에 끝났다");
        assertTrue(seenParams.get(0).contains("\"n\""), "작업 입력이 핸들러에 전달된다: " + seenParams);
    }

    // SS-D16: 1 GiB에서 끊긴 내보내기는 실패가 아니다. 받을 것은 있고 전부는 아니다.
    @Test
    void partialOutcomeBecomesPartiallySucceeded() throws Exception {
        Job job = jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));
        try (JobExecutor executor = new JobExecutor(jobs, 1)) {
            executor.register(handler(context -> JobOutcome.partial("{\"truncated\":true}")), 1);
            executor.start(Duration.ofMillis(100));
            awaitState(job.id(), JobState.PARTIALLY_SUCCEEDED);
        }
        Job finished = jobs.get(TENANT, job.id()).orElseThrow();
        assertEquals(JobState.PARTIALLY_SUCCEEDED, finished.state());
        assertTrue(finished.resultJson().orElseThrow().contains("truncated"));
    }

    // 실패는 시도가 남으면 다시 큐로, 다 쓰면 failed다. 어느 쪽이든 실행기가 죽지 않는다.
    @Test
    void failureRetriesThenFails() throws Exception {
        Job job = jobs.create(new JobService.NewJob(TENANT, KIND, "{}", ACTOR,
                JobProgress.Unit.ROWS, Optional.empty(), 2));
        AtomicInteger calls = new AtomicInteger();

        try (JobExecutor executor = new JobExecutor(jobs, 1)) {
            executor.register(handler(context -> {
                calls.incrementAndGet();
                throw new IllegalStateException("일부러 실패");
            }), 1);
            executor.start(Duration.ofMillis(100));
            awaitState(job.id(), JobState.FAILED);
        }

        Job finished = jobs.get(TENANT, job.id()).orElseThrow();
        assertEquals(JobState.FAILED, finished.state());
        assertEquals(2, finished.attempt(), "최대 시도까지 돌고 멈춘다");
        assertEquals(2, calls.get());
        assertTrue(finished.error().isPresent(), "실패에는 이유가 있다");
        assertTrue(finished.error().orElseThrow().message().contains("일부러 실패"));
    }

    // 핸들러가 취소를 보고 돌아오면 취소로 적는다 — 결과가 있어도 사용자가 멈추라고 한 것이다.
    @Test
    void handlerSeesCancelAndJobBecomesCancelled() throws Exception {
        Job job = jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));
        CountDownLatch started = new CountDownLatch(1);

        try (JobExecutor executor = new JobExecutor(jobs, 1)) {
            executor.register(handler(context -> {
                started.countDown();
                for (int i = 0; i < 100; i++) {
                    if (context.cancelRequested()) {
                        return JobOutcome.done();
                    }
                    Thread.sleep(50);
                }
                return JobOutcome.done();
            }), 1);
            executor.start(Duration.ofMillis(100));
            assertTrue(started.await(10, TimeUnit.SECONDS), "핸들러가 시작해야 한다");
            jobs.cancel(TENANT, job.id(), JobActor.user(ACTOR, Optional.empty()));
            awaitState(job.id(), JobState.CANCELLED);
        }
        assertEquals(JobState.CANCELLED, jobs.get(TENANT, job.id()).orElseThrow().state());
    }

    // 마지막 시도 중에 실행기가 죽으면 다시 집히지 않는다 — 재시작 복구가 실패로 마감해야 영원히 "도는 중"으로 남지 않는다.
    @Test
    void lastAttemptLostIsFailedOnRecovery() throws Exception {
        List<JobAuditSink.Event> seen = new ArrayList<>();
        JobService audited = new JobService(dataSource, (tx, event, job, actor) -> seen.add(event));
        Job job = audited.create(new JobService.NewJob(TENANT, KIND, "{}", ACTOR, JobProgress.Unit.ROWS,
                Optional.empty(), 1));
        holdByDeadExecutor(job.id(), 1);

        audited.recoverAfterRestart();

        Job after = jobs.get(TENANT, job.id()).orElseThrow();
        assertEquals(JobState.FAILED, after.state(), "시도를 다 쓴 작업은 실패로 마감한다");
        assertEquals("platform.job.attempts-exhausted", after.error().orElseThrow().code());
        assertTrue(seen.contains(JobAuditSink.Event.FINISHED), "마감도 감사에 남는다");
    }

    // 시도를 다 쓴 채 큐에 남은 작업(마지막 시도가 끊겨 되돌아왔다)도 실행기가 집기 전에 마감한다.
    @Test
    void exhaustedPendingJobIsFailedByExecutor() throws Exception {
        Job job = jobs.create(new JobService.NewJob(TENANT, KIND, "{}", ACTOR, JobProgress.Unit.ROWS,
                Optional.empty(), 1));
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE platform.job SET attempt = 1 WHERE id = '" + job.id() + "'");
        }
        try (JobExecutor executor = new JobExecutor(jobs, 1)) {
            executor.register(handler(context -> JobOutcome.done()), 1);
            executor.pollOnce();
        }
        assertEquals(JobState.FAILED, jobs.get(TENANT, job.id()).orElseThrow().state());
    }

    // 임대를 잃은 늦은 실행은 이어받은 실행기의 상태를 덮어쓰지 못한다.
    @Test
    void finishAndRequeueNeedTheLease() throws Exception {
        Job job = jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));
        holdByDeadExecutor(job.id(), 1);
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE platform.job SET lease_owner = 'executor-new',"
                    + " lease_until = now() + interval '1 minute' WHERE id = '" + job.id() + "'");
        }
        try (Connection tx = jobs.begin()) {
            assertFalse(JobStore.finish(tx, job.id(), "executor-old", JobState.SUCCEEDED, null, null, null));
            assertFalse(JobStore.requeue(tx, job.id(), "executor-old", null, null));
            tx.commit();
        }
        Job after = jobs.get(TENANT, job.id()).orElseThrow();
        assertEquals(JobState.RUNNING, after.state(), "옛 실행기가 덮어쓰지 않았다");
        try (Connection tx = jobs.begin()) {
            assertTrue(JobStore.finish(tx, job.id(), "executor-new", JobState.SUCCEEDED, null, null, null));
            tx.commit();
        }
        assertEquals(JobState.SUCCEEDED, jobs.get(TENANT, job.id()).orElseThrow().state());
    }

    // 같은 종류를 두 핸들러가 맡으면 어느 쪽이 돌았는지 알 수 없다. 조용히 덮어쓰지 않는다.
    @Test
    void registeringTheSameKindTwiceFails() {
        try (JobExecutor executor = new JobExecutor(jobs, 1)) {
            executor.register(handler(context -> JobOutcome.done()), 1);
            assertThrows(IllegalStateException.class,
                    () -> executor.register(handler(context -> JobOutcome.done()), 1));
        }
    }

    // ADR-0010 §2: 끝난 작업은 보관 기간 뒤 지운다. 이력은 감사 이벤트에 있다.
    @Test
    void purgesFinishedJobsPastRetention() throws Exception {
        Job job = jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));
        jobs.cancel(TENANT, job.id(), JobActor.user(ACTOR, Optional.empty()));
        backdateFinishedAt(job.id(), "8 days");

        assertEquals(0, jobs.purgeFinished(Duration.ofDays(30)), "보관 기간 안이면 남는다");
        assertEquals(1, jobs.purgeFinished(Duration.ofDays(7)), "지난 것은 지운다");
        assertTrue(jobs.get(TENANT, job.id()).isEmpty());
    }

    @Test
    void doesNotPurgeRunningJobs() throws Exception {
        jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));
        assertEquals(0, jobs.purgeFinished(Duration.ZERO), "끝나지 않은 작업은 지우지 않는다");
    }

    // 감사 자리가 실제로 불린다. platform-audit이 서면 여기에 진짜 구현이 꽂힌다(ADR-0007 §결정 7).
    @Test
    void auditSinkSeesCreateAndCancel() {
        List<JobAuditSink.Event> seen = new ArrayList<>();
        JobService audited = new JobService(dataSource, (tx, event, job, actor) -> seen.add(event));
        Job job = audited.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));
        audited.cancel(TENANT, job.id(), JobActor.user(ACTOR, Optional.empty()));
        assertEquals(List.of(JobAuditSink.Event.CREATED, JobAuditSink.Event.CANCELLED), seen);
    }

    // 감사 주체: 만들기는 만든 사람(+출발지 IP), 취소는 취소한 사람, 시스템이 만든 작업은 시스템 주체다.
    @Test
    void auditActorIsWhoDidIt() {
        List<JobActor> actors = new ArrayList<>();
        JobService audited = new JobService(dataSource, (tx, event, job, actor) -> actors.add(actor));
        Job job = audited.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR), Optional.of("192.0.2.10"));
        audited.cancel(TENANT, job.id(), JobActor.system("system:sweeper"));
        audited.create(JobService.NewJob.of(TENANT, KIND, "{}", "system:report-scheduler"));

        assertEquals(JobActor.user(ACTOR, Optional.of("192.0.2.10")), actors.get(0));
        assertEquals(JobActor.system("system:sweeper"), actors.get(1), "취소 감사에는 만든 사람이 아니라 취소한 주체가 남는다");
        assertTrue(actors.get(2).system(), "시스템이 만든 작업은 시스템 주체다");
    }

    // 작업은 만든 사람에게만 보인다(jobs.yaml "권한"). 남의 작업·시스템 작업은 없는 것과 같다.
    @Test
    void ownedViewsShowOnlyTheCreatorsJobs() {
        Job mine = jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", ACTOR));
        Job theirs = jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", "someone-else"));
        Job system = jobs.create(JobService.NewJob.of(TENANT, KIND, "{}", JobActor.SYSTEM));

        assertTrue(jobs.getOwned(TENANT, mine.id(), ACTOR).isPresent());
        assertTrue(jobs.getOwned(TENANT, theirs.id(), ACTOR).isEmpty(), "남의 작업은 보이지 않는다");
        assertTrue(jobs.getOwned(TENANT, system.id(), JobActor.SYSTEM).isEmpty(), "시스템 작업은 누구에게도 보이지 않는다");
        assertEquals(List.of(mine.id()), jobs.listOwned(TENANT, ACTOR, Optional.empty(), List.of(), 100).stream()
                .map(Job::id).toList());
        assertTrue(jobs.listOwned(TENANT, JobActor.SYSTEM, Optional.empty(), List.of(), 100).isEmpty());
        assertEquals(3, jobs.list(TENANT, Optional.empty(), List.of(), 100).size(), "시스템용 목록은 테넌트 전체다");
    }

    // 감사 동작 문자열은 권한 문자열과 같은 형식이어야 한다(ADR-0003) — 그래야 권한과 감사가 어긋나지 않는다.
    @Test
    void auditActionsLookLikePermissions() {
        for (JobAuditSink.Event event : JobAuditSink.Event.values()) {
            assertEquals(3, event.action().split(":", -1).length,
                    event + "의 동작이 <도메인>:<리소스>:<동작> 형식이 아니다: " + event.action());
        }
    }

    private JobHandler handler(Body body) {
        return new JobHandler() {
            @Override
            public String kind() {
                return KIND;
            }

            @Override
            public JobOutcome run(JobContext context) throws Exception {
                return body.run(context);
            }
        };
    }

    @FunctionalInterface
    private interface Body {
        JobOutcome run(JobContext context) throws Exception;
    }

    private void awaitState(String id, JobState want) throws InterruptedException {
        for (int i = 0; i < 200; i++) {
            Optional<Job> job = jobs.get(TENANT, id);
            if (job.isPresent() && job.get().state() == want) {
                return;
            }
            Thread.sleep(50);
        }
        Job last = jobs.get(TENANT, id).orElse(null);
        assertNotNull(last, "작업이 사라졌다: " + id);
        assertSame(want, last.state(), "상태가 " + want + "가 되지 않았다");
    }

    /** 실행기가 죽어 임대를 갱신하지 못한 상황을 만든다. */
    private void expireLease(String id) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE platform.job SET lease_until = now() - interval '1 minute'"
                    + " WHERE id = '" + id + "'");
        }
    }

    /** 죽은 실행기가 attempt번째 시도를 쥐고 있다가 임대가 끝난 상황을 만든다. */
    private void holdByDeadExecutor(String id, int attempt) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE platform.job SET state = 'running', attempt = " + attempt + ","
                    + " started_at = now(), lease_owner = 'executor-dead', lease_until = now() - interval '1 minute'"
                    + " WHERE id = '" + id + "'");
        }
    }

    /** 보관 기간 테스트용으로 끝난 시각을 과거로 민다. */
    private void backdateFinishedAt(String id, String interval) throws SQLException {
        try (Connection connection = dataSource.getConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate("UPDATE platform.job SET finished_at = now() - interval '" + interval + "'"
                    + " WHERE id = '" + id + "'");
        }
    }
}
