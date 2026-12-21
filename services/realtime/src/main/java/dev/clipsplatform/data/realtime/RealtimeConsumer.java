package dev.clipsplatform.data.realtime;

// Journal `received`의 소비자 `realtime` (spec/journal/streams.md §2 선택 소비자, 시작 latest; realtime-alerting.md §4).
//
// 묶음(최대 512줄 — ingest 수신 묶음과 같은 크기, alerting.md §4.2.2 #1) 단위로 읽어 평가한다. 룰 교체는 묶음 경계에서만 한다.
// 위치 확정: 묶음이 낸 발동을 **모두 server가 받은 뒤**에 그 묶음 끝을 커밋한다 — 확정 뒤 죽어도 발동을 잃지 않는다(§4).
// 읽는 끝: 계약은 "쓰인 위치"(written, AL-D19)지만 Java reader에 아직 없어 head까지 읽는다(작업 문서 R1 "입력": 물러선다).
// 잃은 구간: 읽는 중 강제 삭제가 위치를 추월하면 기록을 남기고 남은 가장 오래된 위치로 건너뛴다(streams.md §3.5 `skip`).

import dev.clipsplatform.data.journal.JournalFormatException;
import dev.clipsplatform.data.journal.JournalReader;
import dev.clipsplatform.data.journal.JournalRecordView;
import dev.clipsplatform.data.journal.OffsetOutOfRangeException;
import dev.clipsplatform.data.journal.ReaderConfig;
import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.OptionalLong;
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
        } catch (OffsetOutOfRangeException e) {
            // 커밋된 위치가 이미 지워졌다. Java reader는 열 때 건너뛸 수 없다(streams.md §3.5 skip은 Journal 쪽 후속 —
            // R1 PR "남은 문제"). 구간을 남기고 멈춘다 — 운영자가 journal-cli offset --to-earliest로 되돌린다.
            gaps.record(new GapLog.Gap(OptionalLong.empty(), e.requestedOffset(), e.earliestOffset(), clock.instant()));
            LOG.log(System.Logger.Level.ERROR, "realtime 위치가 지워진 구간이다(offset {0} < {1}). journal-cli offset "
                    + "--to-earliest로 되돌린 뒤 다시 띄운다", e.requestedOffset(), e.earliestOffset());
        } catch (IOException e) {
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
        } catch (OffsetOutOfRangeException e) {
            skip(reader, e);
        }
        if (evaluated > 0) {
            metrics.batch(evaluated, System.nanoTime() - started);
            java.time.Instant now = clock.instant();
            metrics.recvLag(Math.max(0, now.toEpochMilli() - lastRecvUs / 1_000L));
        }
        candidates.add(reader.nextReadOffset(), ids.current(), lastEventUs);
        return evaluated;
    }

    /** 잃은 구간: 기록을 남긴 뒤 남은 가장 오래된 위치로 간다. 커밋은 평소 길(발동 확인 뒤)로 한다. */
    private void skip(JournalReader reader, OffsetOutOfRangeException e) throws IOException {
        // 세대: JournalGap.generation은 정수인데 Java reader의 세대는 32바이트 ID다(segment-format.md §8.1) — 모르는 값(null)으로 둔다.
        gaps.record(new GapLog.Gap(OptionalLong.empty(), e.requestedOffset(), e.earliestOffset(), clock.instant()));
        LOG.log(System.Logger.Level.WARNING, "realtime이 따라잡기 전에 지워진 구간을 건너뛴다: offset {0}~{1}",
                e.requestedOffset(), e.earliestOffset());
        reader.seek(e.earliestOffset());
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
