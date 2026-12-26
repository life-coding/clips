package dev.clipsplatform.platform.job;

// 작업을 꺼내 돌리는 실행기 (ADR-0007 §결정 3). clips-server 안의 스레드 풀이다 — 프로세스를 늘리지 않는다.

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 큐에서 작업을 꺼내 핸들러에게 넘긴다.
 *
 * <h2>왜 폴링인가</h2>
 *
 * DB가 큐이므로(ADR-0007 §결정 2) 꺼낼 때가 됐다는 신호가 따로 없다. {@code LISTEN/NOTIFY}로 깨울 수도 있지만
 * (ADR-0010 §1 요구 ②) 제어성 작업은 초당 수백 건이 아니라 하루 수십~수백 건이다. 폴링 간격 1초면 충분하고,
 * 알림 경로를 하나 더 만들면 놓쳤을 때 조용히 멈춘다. <b>단순한 쪽이 멈추지 않는다.</b>
 *
 * <h2>동시 실행 상한</h2>
 *
 * 종류마다 다르다(ADR-0007 §결정 3). 내보내기는 1 GiB 파일을 만들므로 낮게 잡는다 — 상한이 없으면
 * 동시에 10개가 돌아 디스크가 찬다.
 */
public final class JobExecutor implements AutoCloseable {

    private static final Logger LOG = Logger.getLogger(JobExecutor.class.getName());

    /** 임대 길이. 실행기가 죽으면 이 시간 뒤 다른 실행기가 집어 간다. */
    private static final int LEASE_SECONDS = 60;

    /** 임대 갱신 주기. 임대의 1/3이라 두 번 놓쳐도 뺏기지 않는다. */
    private static final long RENEW_SECONDS = LEASE_SECONDS / 3;

    private final JobService jobs;
    private final Map<String, JobHandler> handlers = new ConcurrentHashMap<>();
    private final Map<String, Semaphore> limits = new ConcurrentHashMap<>();
    private final ExecutorService workers;
    private final ScheduledExecutorService poller;
    private final String owner = "executor-" + UUID.randomUUID();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicLong startedCount = new AtomicLong();

    /**
     * @param jobs 작업 저장소
     * @param workerThreads 동시에 돌릴 수 있는 작업의 총 수. 종류별 상한은 {@link #register}가 따로 받는다
     */
    public JobExecutor(JobService jobs, int workerThreads) {
        if (workerThreads < 1) {
            throw new IllegalArgumentException("작업 스레드는 1개 이상이다: " + workerThreads);
        }
        this.jobs = java.util.Objects.requireNonNull(jobs, "jobs");
        this.workers = Executors.newFixedThreadPool(workerThreads, runnable -> {
            Thread thread = new Thread(runnable, "job-worker");
            // 데몬이라 server가 내려갈 때 붙잡지 않는다. 돌던 작업은 임대 만료로 다른 실행기가 이어받는다.
            thread.setDaemon(true);
            return thread;
        });
        this.poller = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "job-poller");
            thread.setDaemon(true);
            return thread;
        });
    }

    /**
     * 작업 종류 하나를 꽂는다.
     *
     * @param handler 그 종류를 하는 것
     * @param concurrency 이 종류를 동시에 몇 개까지 돌릴까. 내보내기처럼 디스크를 쓰는 것은 낮게 잡는다
     * @throws IllegalStateException 같은 종류가 이미 등록됨. <b>조용히 덮어쓰지 않는다</b> — 어느 쪽이 돌았는지
     *         알 수 없게 된다
     */
    public void register(JobHandler handler, int concurrency) {
        java.util.Objects.requireNonNull(handler, "handler");
        if (concurrency < 1) {
            throw new IllegalArgumentException("동시 실행 상한은 1 이상이다: " + concurrency);
        }
        String kind = handler.kind();
        if (handlers.putIfAbsent(kind, handler) != null) {
            throw new IllegalStateException("이미 등록된 작업 종류다: " + kind);
        }
        limits.put(kind, new Semaphore(concurrency));
    }

    /**
     * 돌기 시작한다. 뜰 때 <b>재시작 복구를 먼저 한다</b> — 죽은 실행기가 들고 있던 작업을 되살린다.
     *
     * @param pollInterval 큐를 보는 간격
     */
    public void start(Duration pollInterval) {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException("이미 돌고 있다");
        }
        int recovered = jobs.recoverAfterRestart();
        if (recovered > 0) {
            LOG.log(Level.INFO, "재시작 복구: 임대가 끝난 작업 {0}개를 큐로 되돌렸다", recovered);
        }
        long millis = Math.max(100, pollInterval.toMillis());
        poller.scheduleWithFixedDelay(this::pollOnce, 0, millis, TimeUnit.MILLISECONDS);
    }

    /** 한 번만 꺼내 본다. 테스트가 폴링을 기다리지 않고 부르는 자리이기도 하다. */
    void pollOnce() {
        try {
            // 상한이 남은 종류만 집는다. 상한이 다 찬 종류를 집으면 집어 놓고 못 돌려 임대만 쥔다.
            List<String> ready = handlers.keySet().stream()
                    .filter(kind -> limits.get(kind).availablePermits() > 0)
                    .toList();
            if (ready.isEmpty()) {
                return;
            }
            Optional<Job> claimed = claim(ready);
            claimed.ifPresent(this::dispatch);
        } catch (RuntimeException e) {
            // 폴링 스레드가 예외로 죽으면 큐가 영영 멈춘다. 잡아서 적고 다음 주기를 기다린다.
            LOG.log(Level.WARNING, "작업을 꺼내지 못했다", e);
        }
    }

    private Optional<Job> claim(List<String> kinds) {
        try (Connection tx = jobs.begin()) {
            try {
                // 시도를 다 쓴 채 멈춘 작업을 먼저 끝낸다 — 집히지 않으니 여기서 끝내지 않으면 영원히 남는다(JobStore.failExhausted).
                for (Job exhausted : JobStore.failExhausted(tx)) {
                    LOG.log(Level.WARNING, "시도를 다 쓴 작업을 실패로 마감했다: {0} ({1})",
                            new Object[] {exhausted.id(), exhausted.kind()});
                    jobs.audit().record(tx, JobAuditSink.Event.FINISHED, exhausted,
                            JobActor.ofCreator(exhausted.createdBy()));
                }
                Optional<Job> job = JobStore.claim(tx, kinds, owner, LEASE_SECONDS);
                tx.commit();
                return job;
            } catch (SQLException | RuntimeException e) {
                tx.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new JobStorageException("작업 꺼내기", e);
        }
    }

    private void dispatch(Job job) {
        Semaphore limit = limits.get(job.kind());
        if (limit == null || !limit.tryAcquire()) {
            // 집은 뒤 상한이 찼다. 들고 있지 말고 바로 돌려준다 — 임대가 끝날 때까지 아무도 못 집는다. 돌지 않았으니 시도도 되돌린다.
            release(job);
            return;
        }
        startedCount.incrementAndGet();
        workers.submit(() -> {
            try {
                run(job);
            } catch (RuntimeException e) {
                // 마무리(finish·requeue)가 DB 실패로 깨졌다. submit의 Future에 묻히면 아무도 모른다 — 남긴다.
                // 작업은 running으로 남고 임대가 끝나면 다시 집히거나(시도가 남았으면) 실패로 마감된다.
                LOG.log(Level.WARNING, e, () -> "작업 마무리 실패: " + job.id() + " (" + job.kind() + ")");
            } finally {
                limit.release();
            }
        });
    }

    private void run(Job job) {
        JobHandler handler = handlers.get(job.kind());
        if (handler == null) {
            finish(job, JobState.FAILED, null, "platform.job.no-handler", "이 종류를 맡는 핸들러가 없다: " + job.kind());
            return;
        }

        Context context = new Context(job);
        // 핸들러가 도는 동안 임대를 늘린다. 안 늘리면 오래 걸리는 작업을 남이 뺏어 두 번 돈다.
        var renewal = poller.scheduleWithFixedDelay(() -> renewLease(job), RENEW_SECONDS, RENEW_SECONDS,
                TimeUnit.SECONDS);
        try {
            JobOutcome outcome = handler.run(context);
            if (context.cancelRequested()) {
                // 핸들러가 취소를 보고 돌아왔다. 결과가 있어도 취소로 적는다 — 사용자가 멈추라고 한 것이다.
                finish(job, JobState.CANCELLED, outcome.resultJson().orElse(null), null, null);
                return;
            }
            finish(job, outcome.partial() ? JobState.PARTIALLY_SUCCEEDED : JobState.SUCCEEDED,
                    outcome.resultJson().orElse(null), null, null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            requeue(job, "platform.job.interrupted", "실행이 끊겼다");
        } catch (Exception e) {
            // 핸들러의 어떤 실패도 실행기를 죽이지 않는다. 시도가 남았으면 다시 큐에, 아니면 실패로 적는다.
            LOG.log(Level.WARNING, e, () -> "작업 실패: " + job.id() + " (" + job.kind() + ")");
            String message = Optional.ofNullable(e.getMessage()).orElse(e.getClass().getSimpleName());
            if (job.attempt() < maxAttempts(job)) {
                requeue(job, "platform.job.attempt-failed", message);
            } else {
                finish(job, JobState.FAILED, null, "platform.job.failed", message);
            }
        } finally {
            renewal.cancel(false);
        }
    }

    private int maxAttempts(Job job) {
        try (Connection tx = jobs.begin()) {
            try (var statement = tx.prepareStatement("SELECT max_attempts FROM platform.job WHERE id = ?")) {
                statement.setString(1, job.id());
                try (var rows = statement.executeQuery()) {
                    int value = rows.next() ? rows.getInt(1) : 1;
                    tx.rollback();
                    return value;
                }
            }
        } catch (SQLException e) {
            throw new JobStorageException("재시도 상한 조회", e);
        }
    }

    private void renewLease(Job job) {
        try (Connection tx = jobs.begin()) {
            boolean kept = JobStore.renewLease(tx, job.id(), owner, LEASE_SECONDS);
            tx.commit();
            if (!kept) {
                // 임대를 잃었다(이미 다른 실행기가 집어 갔거나 끝났다). 적어 두면 두 번 돈 이유를 추적할 수 있다.
                LOG.log(Level.WARNING, "임대를 잃었다: {0}", job.id());
            }
        } catch (SQLException | JobStorageException e) {
            LOG.log(Level.WARNING, e, () -> "임대 갱신 실패: " + job.id());
        }
    }

    private void finish(Job job, JobState state, String resultJson, String errorCode, String errorMessage) {
        try (Connection tx = jobs.begin()) {
            try {
                if (!JobStore.finish(tx, job.id(), owner, state, resultJson, errorCode, errorMessage)) {
                    // 임대를 잃었다 — 다른 실행기가 이어받았거나 이미 마감됐다. 그쪽 결과를 덮어쓰지 않는다.
                    tx.rollback();
                    LOG.log(Level.WARNING, "임대를 잃어 결과를 적지 않았다: {0}", job.id());
                    return;
                }
                JobStore.find(tx, job.tenantId(), job.id())
                        .ifPresent(finished -> jobs.audit().record(tx, JobAuditSink.Event.FINISHED, finished,
                                JobActor.ofCreator(finished.createdBy())));
                tx.commit();
            } catch (SQLException | RuntimeException e) {
                tx.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new JobStorageException("작업 마무리", e);
        }
    }

    private void requeue(Job job, String errorCode, String errorMessage) {
        try (Connection tx = jobs.begin()) {
            boolean kept = JobStore.requeue(tx, job.id(), owner, errorCode, errorMessage);
            tx.commit();
            if (!kept) {
                LOG.log(Level.WARNING, "임대를 잃어 큐로 되돌리지 않았다: {0}", job.id());
            }
        } catch (SQLException e) {
            throw new JobStorageException("작업 되돌리기", e);
        }
    }

    private void release(Job job) {
        try (Connection tx = jobs.begin()) {
            boolean kept = JobStore.release(tx, job.id(), owner);
            tx.commit();
            if (!kept) {
                LOG.log(Level.WARNING, "임대를 잃어 큐로 돌려주지 않았다: {0}", job.id());
            }
        } catch (SQLException e) {
            throw new JobStorageException("작업 돌려주기", e);
        }
    }

    /** 시작한 작업 수. 테스트와 지표용이다. */
    public long startedCount() {
        return startedCount.get();
    }

    @Override
    public void close() {
        running.set(false);
        poller.shutdownNow();
        workers.shutdown();
        try {
            // 돌던 작업이 끝날 시간을 조금 준다. 못 끝내면 임대 만료로 다른 실행기가 이어받는다.
            if (!workers.awaitTermination(5, TimeUnit.SECONDS)) {
                workers.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            workers.shutdownNow();
        }
    }

    /** 실행 중인 작업 하나의 사정. */
    private final class Context implements JobContext {

        private final Job job;
        private volatile boolean cancelSeen;

        Context(Job job) {
            this.job = job;
        }

        @Override
        public String jobId() {
            return job.id();
        }

        @Override
        public long tenantId() {
            return job.tenantId();
        }

        @Override
        public String paramsJson() {
            return paramsOf(job.id());
        }

        @Override
        public String createdBy() {
            return job.createdBy();
        }

        @Override
        public int attempt() {
            return job.attempt();
        }

        @Override
        public void reportProgress(JobProgress progress) {
            try (Connection tx = jobs.begin()) {
                JobStore.updateProgress(tx, job.id(), progress);
                tx.commit();
            } catch (SQLException e) {
                // 진행률을 못 적었다고 작업을 죽이지 않는다. 숫자가 안 움직일 뿐 결과는 나온다.
                LOG.log(Level.FINE, e, () -> "진행률 기록 실패: " + job.id());
            }
        }

        @Override
        public boolean cancelRequested() {
            if (cancelSeen) {
                return true;
            }
            try (Connection tx = jobs.begin()) {
                boolean requested = JobStore.cancelRequested(tx, job.id());
                tx.rollback();
                cancelSeen = requested;
                return requested;
            } catch (SQLException e) {
                // 못 읽었으면 취소가 아닌 것으로 본다 — 읽기 실패로 멀쩡한 작업을 멈추지 않는다.
                LOG.log(Level.FINE, e, () -> "취소 확인 실패: " + job.id());
                return false;
            }
        }

        private String paramsOf(String id) {
            try (Connection tx = jobs.begin()) {
                try (var statement = tx.prepareStatement("SELECT params::text FROM platform.job WHERE id = ?")) {
                    statement.setString(1, id);
                    try (var rows = statement.executeQuery()) {
                        String value = rows.next() ? rows.getString(1) : "{}";
                        tx.rollback();
                        return value;
                    }
                }
            } catch (SQLException e) {
                throw new JobStorageException("작업 입력 조회", e);
            }
        }
    }
}
