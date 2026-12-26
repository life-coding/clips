package dev.clipsplatform.data.alerting;

// 주기 룰 작업 (ADR-0007 작업 실행 위 — alerting.md §5.2 #9, 작업 H33, alerting.yaml info "주기 룰 실행").
//
// 왜 오래 도는 작업 하나인가: 평가는 10초마다지만 평가마다 작업을 만들면 작업 표와 감사(작업 만들기·끝남 — ADR-0007 §결정 7)가 하루 수만 건 쌓인다.
// 대신 작업 하나가 1초 박자로 돌며 때가 된 룰만 평가한다. 실행기의 임대(60초, 20초마다 갱신)가 "여러 server 중 하나만 평가"를 지켜 주고,
// 그 server가 죽으면 임대가 끝난 뒤 다른 실행기가 이어받는다(ADR-0007 §결정 3·4). server가 닫힐 때는 작업을 큐로 되돌려(InterruptedException —
// JobExecutor가 requeue) 다음 기동이 이어서 돈다.

import dev.clipsplatform.platform.job.JobActor;
import dev.clipsplatform.platform.job.JobContext;
import dev.clipsplatform.platform.job.JobHandler;
import dev.clipsplatform.platform.job.JobOutcome;
import dev.clipsplatform.platform.job.JobProgress;
import dev.clipsplatform.platform.job.JobService;
import dev.clipsplatform.platform.job.JobState;
import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/** 주기 룰 작업 핸들러. 실행기 스레드 하나가 {@link #run}을 부르고, 다른 스레드가 {@link #stop()}을 부를 수 있다. */
public final class PeriodicJob implements JobHandler {

    /** 작업 종류(jobs.yaml JobKind). */
    public static final String KIND = "alerting.periodic";

    /** 때가 된 룰을 보는 박자. 간격의 하한(10초)보다 충분히 잘다. */
    static final Duration TICK = Duration.ofSeconds(1);

    /** 진행률(돈 회차)은 1분에 한 번 남긴다 — 작업 표 쓰기를 늘리지 않게. */
    private static final long PROGRESS_EVERY_ROUNDS = 60;

    /**
     * 시도 상한. 이 작업은 server가 재기동할 때마다 시도가 1 오른다(실행기의 requeue → claim). 상한에 닿으면 실행기가 다시 집지 않아 주기 룰이
     * 조용히 멈추므로 사실상 무한으로 둔다.
     */
    private static final int MAX_ATTEMPTS = Integer.MAX_VALUE;

    private static final System.Logger LOG = System.getLogger(PeriodicJob.class.getName());

    private final PeriodicEvaluator evaluator;
    /**
     * 장비 평소 수신 간격 학습(한 시간마다 — DeviceGapBaselines). 임대를 쥔 server 하나만 배우게 이 작업에 얹되, 장비 수천 대의 질의가
     * 주기 룰 박자를 막지 않게 따로 스레드 하나에서 돈다. {@link #stop()}이 그 스레드를 멈춘다.
     */
    private final Runnable learning;
    private final ExecutorService learner = Executors.newSingleThreadExecutor(runnable -> Thread.ofPlatform().daemon()
            .name("alerting-gap-learner").unstarted(runnable));
    private final AtomicBoolean learningBusy = new AtomicBoolean();
    private final Supplier<Optional<Duration>> storeLag;
    private final CountDownLatch stopped = new CountDownLatch(1);

    PeriodicJob(PeriodicEvaluator evaluator, Runnable learning, Supplier<Optional<Duration>> storeLag) {
        this.evaluator = evaluator;
        this.learning = learning;
        this.storeLag = storeLag;
    }

    @Override
    public String kind() {
        return KIND;
    }

    /**
     * 멈출 때까지 돈다. 평가가 실패해도 끝내지 않는다 — 끝나면 모든 주기 룰이 다음 기동까지 멈춘다. 시스템이 만든 작업이라 사람은 작업 API로
     * 취소할 수 없다(만든 사람만 취소한다 — jobs.yaml "권한"). 취소 깃발이 서면(운영자가 DB로 직접) 끝내고 다음 server 기동이 새 작업을
     * 만든다({@link #ensureScheduled}).
     *
     * @throws InterruptedException {@link #stop()} 또는 실행기 종료 — 실행기가 작업을 큐로 되돌린다
     */
    @Override
    public JobOutcome run(JobContext context) throws InterruptedException {
        long rounds = 0;
        boolean failing = false;
        while (!context.cancelRequested()) {
            if (stopped.getCount() == 0) {
                throw new InterruptedException("server가 닫힌다");
            }
            try {
                evaluator.evaluateDue(storeLag.get());
                failing = false;
            } catch (AlertingStorageException e) {
                // PostgreSQL을 잠깐 못 쓴다. 작업을 실패로 끝내면 주기 룰이 멈추므로 다음 박자에 다시 한다. 연속 실패는 처음만 남긴다.
                if (!failing) {
                    LOG.log(System.Logger.Level.WARNING, "주기 룰 평가가 알람 저장소를 쓰지 못했다: 원인={0}",
                            e.getCause() == null ? "-" : e.getCause().getClass().getName());
                }
                failing = true;
            } catch (RuntimeException e) {
                // 예상 밖 실패(룰 목록 해석 등)로 작업이 끝나면 주기 룰이 재기동까지 모두 멈춘다. 남기고 다음 박자에 다시 한다.
                if (!failing) {
                    LOG.log(System.Logger.Level.WARNING, "주기 룰 평가 중 예상 밖 실패: 원인={0}", e.getClass().getName());
                }
                failing = true;
            }
            learnInBackground();
            rounds++;
            if (rounds % PROGRESS_EVERY_ROUNDS == 0) {
                context.reportProgress(JobProgress.of(rounds, JobProgress.Unit.ROWS));
            }
            if (stopped.await(TICK.toMillis(), TimeUnit.MILLISECONDS)) {
                throw new InterruptedException("server가 닫힌다");
            }
        }
        return JobOutcome.done();
    }

    /** 학습이 돌고 있지 않으면 한 번 맡긴다(때가 아니면 학습 쪽이 바로 돌아온다). */
    private void learnInBackground() {
        if (!learningBusy.compareAndSet(false, true)) {
            return;
        }
        try {
            learner.execute(() -> {
                try {
                    learning.run();
                } catch (RuntimeException e) {
                    // 학습 실패(PostgreSQL 등)는 판정을 고정 임계로 둘 뿐이다 — 남기고 한 시간 뒤 다시 배운다.
                    LOG.log(System.Logger.Level.WARNING, "장비 수신 간격 학습 실패: {0}", e.getClass().getName());
                } finally {
                    learningBusy.set(false);
                }
            });
        } catch (RejectedExecutionException e) {
            // stop() 뒤다. 다음 기동이 배운다.
            learningBusy.set(false);
        }
    }

    /** 돌던 평가·학습을 멈추게 한다. 운영 수집기(저장 지연 원천)를 닫기 전에 부른다. 여러 번 불러도 된다. */
    public void stop() {
        stopped.countDown();
        learner.shutdownNow();
    }

    /**
     * 주기 룰 작업이 큐에 없으면 하나 만든다(테넌트 0 — 이 작업은 모든 테넌트의 주기 룰을 돈다). 기동 때 한 번 부른다.
     *
     * <p>두 server가 같은 순간에 뜨면 둘 다 만들 수 있다. 그때는 두 작업이 함께 돌아 같은 키가 두 번 발동할 수 있지만 알람 저장소가 묶는다
     * (fire_count만 더 오른다). 어플라이언스는 server가 하나다 — TODO(H33-후속): 여러 server 구성에서 멱등 키로 막는다.
     *
     * @throws dev.clipsplatform.platform.job.JobStorageException 작업 표를 쓰지 못했다
     */
    public static void ensureScheduled(JobService jobs) {
        if (jobs.list(0, Optional.of(KIND), List.of(JobState.PENDING, JobState.RUNNING), 1).isEmpty()) {
            jobs.create(new JobService.NewJob(0, KIND, "{}", JobActor.SYSTEM, JobProgress.Unit.ROWS, Optional.empty(),
                    MAX_ATTEMPTS));
        }
    }
}
