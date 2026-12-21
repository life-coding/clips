package dev.clipsplatform.data.realtime;

// Journal `received`의 소비자 `realtime` (spec/journal/streams.md §2 선택 소비자, 시작 latest; realtime-alerting.md §4).
//
// 묶음(최대 512줄 — ingest 수신 묶음과 같은 크기, alerting.md §4.2.2 #1) 단위로 읽어 평가한다. 룰 교체는 묶음 경계에서만 한다.
// 위치 확정: 묶음이 낸 발동을 **모두 server가 받은 뒤**에 그 묶음 끝을 커밋한다 — 확정 뒤 죽어도 발동을 잃지 않는다(§4).
// 읽는 끝: 쓰인 위치(written, AL-D19, streams.md §2.1)까지 읽는다 — ReaderConfig.of가 소비자 realtime의 기본값으로 고른다(C9).
// 잃은 구간: 강제 삭제가 위치를 추월하면(열 때·읽는 중 모두) reader가 남은 가장 오래된 위치로 옮기고 잃은 구간 알림
// (JournalGapException — 세대·근사 시각 포함)을 한 번 준다(streams.md §3.5 `skip`, 소비자 realtime의 기본값). 기록을 남긴 뒤
// 평소 길(발동 확인 뒤 커밋)로 건너뛴 위치를 커밋한다.

import dev.clipsplatform.data.journal.JournalFormatException;
import dev.clipsplatform.data.journal.JournalGap;
import dev.clipsplatform.data.journal.JournalGapException;
import dev.clipsplatform.data.journal.JournalReader;
import dev.clipsplatform.data.journal.JournalRecordView;
import dev.clipsplatform.data.journal.ReaderConfig;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicBoolean;

/** 소비 루프. {@link #run()}을 스레드 하나에서 돌린다. {@link #stop()}으로 멈춘다. */
final class RealtimeConsumer implements Runnable {

    /** 묶음 줄 수(ingest BatchMaxLines 512와 같다 — 평가 예산 "묶음 512줄당 ≤ 50ms"의 단위). */
    static final int BATCH_RECORDS = 512;

    /**
     * 커밋 간격. 커밋은 파일 쓰기 + rename이라(OffsetStore) 묶음마다 하지 않는다. 재시작하면 이 구간을 다시 읽어 다시 판정한다 —
     * 같은 키·같은 창이면 server가 열린 알람에 묶는다(§4 "위치 확정").
     */
    static final Duration COMMIT_INTERVAL = Duration.ofSeconds(1);

    private static final System.Logger LOG = System.getLogger(RealtimeConsumer.class.getName());

    private final ReaderConfig config;
    private final RuleEngine engine;
    private final RuleLoader rules;
    private final FiringSender sender;
    private final FiringIds ids;
    private final GapLog gaps;
    private final RealtimeMetrics metrics;
    private final Clock clock;
    private final AtomicBoolean running = new AtomicBoolean(true);

    private final CommitCandidates candidates = new CommitCandidates();
    private long lastCommitNanos = System.nanoTime();
    private long committedOffset = -1;

    RealtimeConsumer(ReaderConfig config, RuleEngine engine, RuleLoader rules, FiringSender sender, FiringIds ids,
            GapLog gaps, RealtimeMetrics metrics, Clock clock) {
        this.config = config;
        this.engine = engine;
        this.rules = rules;
        this.sender = sender;
        this.ids = ids;
        this.gaps = gaps;
        this.metrics = metrics;
        this.clock = clock;
    }

    @Override
    public void run() {
        try (JournalReader reader = new JournalReader(config)) {
            loop(reader);
            commitAcknowledged(reader, true);
        } catch (IOException e) {
            // OffsetOutOfRangeException(IOException)도 여기로 온다 — skip이 아닌 설정으로 열었을 때만이다. 멈추고 알린다.
            LOG.log(System.Logger.Level.ERROR, "Journal을 읽을 수 없어 realtime 소비를 멈춘다: {0}", e.getClass().getName());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void loop(JournalReader reader) throws IOException, InterruptedException {
        long idleNanos = config.pollInterval().toNanos();
        while (running.get()) {
            rules.takePending().ifPresent(engine::apply);
            if (engine.appliedRevision().isEmpty()) {
                // 룰을 모르면 아무것도 평가하지 않는다 — 읽지도 않는다(읽고 버리면 그 구간을 영영 평가하지 못한다, §2 "기동").
                Thread.sleep(Duration.ofNanos(idleNanos));
                continue;
            }
            int evaluated = readBatch(reader);
            if (evaluated == 0) {
                engine.idle();
                Thread.sleep(Duration.ofNanos(idleNanos));
            }
            commitAcknowledged(reader, false);
        }
    }

    /** 묶음 하나. 평가한 레코드 수를 돌려준다. */
    private int readBatch(JournalReader reader) throws IOException, InterruptedException {
        long started = System.nanoTime();
        int evaluated = 0;
        long lastEventUs = 0;
        long lastRecvUs = 0;
        try {
            while (evaluated < BATCH_RECORDS && reader.next()) {
                JournalRecordView record;
                try {
                    record = reader.record();
                } catch (JournalFormatException e) {
                    // 깨진 레코드 하나 — 그 건만 건너뛴다(docs/coding-rules.md §3.1 "깨진 입력은 일상이다").
                    metrics.recordSkipped();
                    continue;
                }
                engine.process(record);
                evaluated++;
                lastEventUs = record.eventTimeUs();
                lastRecvUs = record.recvTimeUs();
            }
        } catch (JournalGapException e) {
            // reader는 이미 남은 가장 오래된 위치에 있다. 기록하고 아래에서 그 위치를 커밋 후보로 넣는다(기록 → 커밋, §3.5).
            recordGap(e.gap());
        }
        if (evaluated > 0) {
            metrics.batch(evaluated, System.nanoTime() - started);
            java.time.Instant now = clock.instant();
            metrics.recvLag(Math.max(0, now.toEpochMilli() - lastRecvUs / 1_000L));
        }
        candidates.add(reader.nextReadOffset(), ids.current(), lastEventUs);
        return evaluated;
    }

    /** 잃은 구간 알림을 기록한다("실시간 알람 누락 구간"의 근거 — streams.md §3.5 S5 결정). 커밋은 평소 길(발동 확인 뒤)로 한다. */
    private void recordGap(JournalGap gap) {
        gaps.record(GapLog.Gap.of(gap, clock.instant()));
        LOG.log(System.Logger.Level.WARNING, "realtime이 따라잡기 전에 지워진 구간을 건너뛴다: offset {0}~{1}(약 {2}건)",
                gap.fromOffset(), gap.toOffset(), gap.recordCount());
    }

    /** server가 받은 발동까지만 낸 묶음 중 가장 뒤 것을 커밋한다(간격마다, 끝날 때는 바로). */
    private void commitAcknowledged(JournalReader reader, boolean force) throws IOException {
        if (!force && System.nanoTime() - lastCommitNanos < COMMIT_INTERVAL.toNanos()) {
            return;
        }
        lastCommitNanos = System.nanoTime();
        int chosen = candidates.takeAcknowledged(sender.completedThrough());
        if (chosen < 0) {
            return;
        }
        long offset = candidates.offset(chosen);
        long eventUs = candidates.eventUs(chosen);
        if (offset != committedOffset) {
            reader.commit(offset, eventUs);
            committedOffset = offset;
        }
        metrics.committed(offset, reader.headNextOffset(), eventUs);
    }

    /** 멈춘다. 루프는 지금 묶음을 끝내고 나간다(커밋은 발동이 확인된 데까지). */
    void stop() {
        running.set(false);
    }
}
