package dev.clipsplatform.platform.scheduler;

// 1분마다 등록된 종류를 깨운다 (report.md §4.2 #1 "1분마다 next_run_at ≤ 지금인 예약을 찾아 작업을 만든다").
//
// 스레드 하나(데몬)가 차례로 부른다 — 종류 하나가 느리면 다음 종류가 늦을 뿐 겹쳐 돌지 않는다. 한 종류의 실패는 기록하고 다음으로 간다.
// 정밀한 시각이 필요 없다: 예약은 분 단위이고, 늦은 깨우기는 종류가 "놓친 실행" 규칙으로 처리한다(RP-R4).

import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/** 스케줄러. 스레드 안전하다. {@link #close()}로 멈춘다(돌던 깨우기는 끝까지 간다). */
public final class Scheduler implements AutoCloseable {

    /** 깨우는 간격(report.md §4.2 #1). */
    public static final Duration DEFAULT_INTERVAL = Duration.ofMinutes(1);

    private static final System.Logger LOG = System.getLogger(Scheduler.class.getName());

    private final Clock clock;
    private final List<ScheduledWork> works = new CopyOnWriteArrayList<>();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(
            Thread.ofPlatform().daemon().name("platform-scheduler").factory());
    private final AtomicBoolean started = new AtomicBoolean();

    public Scheduler(Clock clock) {
        this.clock = clock;
    }

    /** 종류를 꽂는다. 이미 돌고 있어도 된다 — 다음 깨우기부터 부른다. */
    public void register(ScheduledWork work) {
        works.add(work);
    }

    /**
     * 깨우기를 시작한다. 첫 깨우기는 바로 한다 — 기동 때 놓친 실행을 곧바로 본다(RP-R4). 한 번만 부른다.
     *
     * @throws IllegalStateException 이미 시작했다
     */
    public void start(Duration interval) {
        if (!started.compareAndSet(false, true)) {
            throw new IllegalStateException("스케줄러를 이미 시작했다");
        }
        timer.scheduleWithFixedDelay(this::tick, 0, interval.toMillis(), TimeUnit.MILLISECONDS);
    }

    /** 등록된 종류를 한 번씩 부른다. 테스트와 수동 깨우기가 쓴다. 고정 지연 스레드와 겹치지 않게 잠근다. */
    public synchronized void tick() {
        for (ScheduledWork work : works) {
            try {
                work.runDue(clock.instant());
            } catch (Exception e) {
                // 한 종류의 실패가 다른 종류·다음 깨우기를 막지 않는다. 다음 깨우기에 다시 부른다. 원인 메시지에 외부 입력이 섞일 수 있어
                // 종류 이름과 예외 클래스만 남긴다.
                LOG.log(System.Logger.Level.WARNING, "예약 깨우기 실패: {0} ({1})", work.name(), e.getClass().getName());
            }
        }
    }

    @Override
    public void close() {
        timer.shutdown();
        try {
            if (!timer.awaitTermination(10, TimeUnit.SECONDS)) {
                timer.shutdownNow();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            timer.shutdownNow();
        }
    }
}
