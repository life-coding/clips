package dev.clipsplatform.data.ingest.pipeline;

import dev.clipsplatform.data.ingest.metrics.ListenerCounters;
import dev.clipsplatform.data.ingest.metrics.Registry;
import dev.clipsplatform.data.ingest.metrics.Stage;
import dev.clipsplatform.data.ingest.parse.Catalog;
import dev.clipsplatform.data.ingest.parse.LineParser;
import dev.clipsplatform.data.ingest.parse.Outcome;
import dev.clipsplatform.data.ingest.parse.RecordFlags;
import dev.clipsplatform.data.journal.JournalWriteException;
import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.io.IOException;
import java.lang.System.Logger.Level;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * 수신기가 모은 배치를 파싱하고 Journal에 append한다. Go 구현({@code internal/pipeline})과 같은 모양이다.
 *
 * <pre>수신기들 ─▶ parseQ ─▶ 파싱 스레드 N개 ─▶ appendQ ─▶ append 스레드 1개 ─▶ JournalWriter</pre>
 *
 * <p>왜 이 모양인가 (docs/architecture.md §4.1 병렬화):
 * <ul>
 *   <li>파싱은 병렬, Journal writer는 하나다. 스트림 하나에 writer 하나이고(streams.md §1) append는 어차피 직렬화된다.
 *   <li>단위는 이벤트가 아니라 배치다(AGENTS.md §5.6). 큐 하나를 지날 때 큐 연산이 배치당 한 번이다.
 *   <li>큐는 길이가 정해져 있다. Journal이 막히면(NO_SPACE) append 스레드가 멈추고, 큐가 차고, {@link #submit}이 막혀
 *       수신기가 소켓을 읽지 않는다 — 그것이 역압이다. 메모리에 무한히 쌓지 않는다.
 *   <li>파싱·append 스레드는 <b>플랫폼 스레드</b>다. CPU를 쓰는 일이라 가상 스레드로 얻을 것이 없고, 수가 고정이다
 *       (가상 스레드는 블로킹 I/O가 많은 연결 처리에 쓴다 — 수신기).
 * </ul>
 *
 * <p>배치 사이의 순서는 보장하지 않는다(파싱 스레드가 여럿이다). 레코드 순서가 필요한 소비자는 event_time으로 정렬한다.
 *
 * <p>메서드는 여러 스레드에서 동시에 불러도 안전하다.
 */
public final class Pipeline {

    private static final System.Logger LOG = System.getLogger(Pipeline.class.getName());

    /**
     * NO_SPACE 뒤 다시 append해 보기까지의 간격. Journal 보관 삭제가 1초마다 도는 것(retention_interval 기본값)에
     * 맞췄다. 이 동안 큐가 차서 수신이 멈춘다.
     */
    static final long NO_SPACE_RETRY_MILLIS = 500;

    /** 아주 큰 HTTP 요청 하나가 키워 놓은 버퍼를 계속 붙잡지 않게, 이보다 크면 풀에 돌려주지 않는다. */
    static final int MAX_POOLED_BUF_BYTES = 4 << 20;

    /** 큐에 넣을 자리를 기다리다 종료 여부를 다시 보는 간격. */
    private static final long OFFER_POLL_MILLIS = 50;

    /** 스레드에게 끝을 알리는 표지. */
    private static final Batch STOP = new Batch();

    private final Catalog catalog;
    private final JournalSink writer;
    private final Registry metrics;
    private final int maxRawBytes;
    private final BlockingQueue<Batch> parseQ;
    private final BlockingQueue<Batch> appendQ;
    private final BlockingQueue<Batch> free;
    private final List<Thread> workers = new ArrayList<>();
    private final Thread appender;

    /** close가 연다. NO_SPACE 재시도와 자리 기다리기를 끊는다. */
    private final CountDownLatch stopping = new CountDownLatch(1);
    /** closed와 STOP 넣기를 submit과 맞춘다. */
    private final ReentrantReadWriteLock gate = new ReentrantReadWriteLock();
    private boolean closed;

    /** 닫힌 파이프라인에 배치를 넣으려 했다(종료 중). */
    public static final class ClosedException extends Exception {
        private static final long serialVersionUID = 1L;

        ClosedException() {
            super("pipeline: 닫혔다");
        }
    }

    /**
     * 파이프라인을 만들고 스레드를 띄운다. 끝낼 때 {@link #close()}를 부른다.
     *
     * @param workers      파싱 스레드 수(1 이상)
     * @param queueBatches 파싱·append 큐 길이(배치 수)
     */
    @SuppressFBWarnings(value = "EI_EXPOSE_REP2",
            justification = "writer·지표는 공유하는 협력 객체다(복사할 값이 아니다). 파이프라인이 그것에 쓰는 것이 목적이다")
    public Pipeline(Catalog catalog, JournalSink writer, Registry metrics, int workers, int queueBatches,
                    int maxRawBytes) {
        if (workers < 1 || queueBatches < 1) {
            throw new IllegalArgumentException("workers·queueBatches는 1 이상이어야 한다");
        }
        this.catalog = catalog;
        this.writer = writer;
        this.metrics = metrics;
        this.maxRawBytes = maxRawBytes;
        this.parseQ = new ArrayBlockingQueue<>(queueBatches);
        this.appendQ = new ArrayBlockingQueue<>(queueBatches);
        this.free = new ArrayBlockingQueue<>(2 * queueBatches + workers);
        metrics.parse.queue(parseQ::size, () -> queueBatches);
        metrics.append.queue(appendQ::size, () -> queueBatches);
        for (int i = 0; i < workers; i++) {
            Thread t = Thread.ofPlatform().name("ingest-parse-" + i).daemon(false).unstarted(this::parseLoop);
            this.workers.add(t);
            t.start();
        }
        appender = Thread.ofPlatform().name("ingest-append").daemon(false).unstarted(this::appendLoop);
        appender.start();
    }

    /** 빈 배치를 꺼낸다(재사용). {@code l}은 배치를 만든 리스너의 카운터다. */
    public Batch newBatch(ListenerCounters l) {
        Batch b = free.poll();
        if (b == null) {
            b = new Batch();
        }
        b.reset(l);
        return b;
    }

    /** 다 쓴 배치를 돌려준다. {@link #submitWait} 뒤 결과를 읽은 호출자, 또는 넣지 않은 배치의 주인이 부른다. */
    public void release(Batch b) {
        if (b.buf.capacity() > MAX_POOLED_BUF_BYTES || b.out.capacity() > 2 * MAX_POOLED_BUF_BYTES) {
            return;
        }
        if (!free.offer(b)) {
            return; // 풀이 찼다. 버린다(GC가 거둔다)
        }
    }

    /**
     * 배치를 파싱 큐에 넣는다. 큐가 차 있으면 자리가 날 때까지 막힌다(역압). 돌아온 뒤 배치는 파이프라인 것이다 —
     * 호출자는 더 건드리지 않는다.
     *
     * @throws ClosedException 파이프라인이 닫혔다. 그때 배치는 호출자에게 남는다
     */
    public void submit(Batch b) throws ClosedException {
        if (b.lines == 0) {
            release(b);
            return;
        }
        b.waiting = false;
        b.done = null;
        enqueue(b);
    }

    /**
     * 배치를 넣고 append와 Commit이 끝날 때까지 기다린다(HTTP: 200은 "Journal에 기록·동기화됨"이다, D1 중 결정 ①). 돌아온
     * 뒤 {@link Batch#firstUnpersistedLine()}으로 몇 건이 지속되었는지 보고, 호출자가 {@link #release}한다.
     *
     * @throws ClosedException 파이프라인이 닫혔다. 아무 줄도 넣지 않았다
     */
    public void submitWait(Batch b) throws ClosedException {
        b.waiting = true;
        b.done = new CountDownLatch(1);
        if (b.lines == 0) {
            return;
        }
        enqueue(b);
        // append 스레드는 close 전까지 큐를 다 비우므로 done은 반드시 열린다. 배치가 파이프라인 안에 있으므로
        // 인터럽트돼도 돌려받지 않고 끝까지 기다린다.
        boolean interrupted = false;
        while (true) {
            try {
                b.done.await();
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private void enqueue(Batch b) throws ClosedException {
        gate.readLock().lock();
        try {
            if (closed) {
                throw new ClosedException();
            }
            if (parseQ.offer(b)) {
                return;
            }
            metrics.recv.backpressure.set(true);
            try {
                while (stopping.getCount() > 0) {
                    if (parseQ.offer(b, OFFER_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                        return;
                    }
                }
                throw new ClosedException();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ClosedException();
            } finally {
                metrics.recv.backpressure.set(false);
            }
        } finally {
            gate.readLock().unlock();
        }
    }

    /**
     * 새 배치를 막고, 이미 들어온 배치를 끝까지 처리한 뒤 돌아온다. Journal writer는 닫지 않는다(호출자 몫이다).
     * 수신기를 먼저 멈춘 뒤 부른다. 두 번 불러도 안전하다.
     */
    public void close() {
        // NO_SPACE로 멈춘 append가 있으면 기다려도 끝나지 않는다. 먼저 재시도를 끊는다.
        stopping.countDown();
        gate.writeLock().lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
        } finally {
            gate.writeLock().unlock();
        }
        for (int i = 0; i < workers.size(); i++) {
            putUninterruptibly(parseQ, STOP);
        }
        workers.forEach(Pipeline::joinUninterruptibly);
        putUninterruptibly(appendQ, STOP);
        joinUninterruptibly(appender);
    }

    private static void putUninterruptibly(BlockingQueue<Batch> q, Batch b) {
        boolean interrupted = false;
        while (true) {
            try {
                q.put(b);
                break;
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void joinUninterruptibly(Thread t) {
        boolean interrupted = false;
        while (t.isAlive()) {
            try {
                t.join();
            } catch (InterruptedException e) {
                interrupted = true;
            }
        }
        if (interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    // --- 파싱 ----------------------------------------------------------------------------------

    private void parseLoop() {
        LineParser parser = new LineParser(catalog, maxRawBytes);
        Outcome oc = new Outcome();
        Counters acc = new Counters(catalog.modules().size());
        Stage m = metrics.parse;
        while (true) {
            Batch b = takeUninterruptibly(parseQ);
            if (b == STOP) {
                return;
            }
            long t0 = System.nanoTime();
            parseBatch(parser, oc, b, acc);
            acc.flush(metrics);
            m.events.addAndGet(b.lines);
            m.bytes.addAndGet(b.buf.length());
            m.batches.incrementAndGet();
            m.observeNanos(System.nanoTime() - t0);
            putUninterruptibly(appendQ, b);
        }
    }

    private static Batch takeUninterruptibly(BlockingQueue<Batch> q) {
        while (true) {
            try {
                return q.take();
            } catch (InterruptedException e) {
                // 파이프라인 스레드는 STOP으로만 끝난다. 인터럽트로 끝내면 큐에 남은 배치를 잃는다.
                LOG.log(Level.DEBUG, "파이프라인 스레드 인터럽트를 무시한다(STOP으로 끝난다)");
            }
        }
    }

    private static void parseBatch(LineParser parser, Outcome oc, Batch b, Counters acc) {
        b.out.reset();
        b.recs = 0;
        byte[] buf = b.buf.array();
        for (int i = 0; i < b.lines; i++) {
            int start = b.out.length();
            int s = b.lineStart[i];
            parser.appendRecord(b.out, buf, s, b.lineEnd[i] - s, b.lineSrc[i], b.lineRecvUs[i], oc);
            acc.observe(oc, b.lineSrc[i].deviceType());
            if (oc.skipped()) {
                continue;
            }
            b.addRecord(start, b.out.length(), oc.eventTimeUs(), i);
        }
    }

    /**
     * 파싱 스레드 하나의 배치 단위 누적. 공유 원자 카운터를 줄마다 건드리지 않고 배치마다 한 번씩 더한다(여러 스레드가
     * 같은 캐시 줄을 다투지 않게).
     */
    private static final class Counters {
        final long[] byModule;
        final long[] byDevice = new long[256];
        final long[] rejects = new long[Catalog.REJECT_REASONS];
        long failed;
        long partial;
        long quarantined;

        Counters(int modules) {
            byModule = new long[modules];
        }

        void observe(Outcome oc, int deviceType) {
            if ((oc.skipped() || oc.failed()) && oc.reason() >= 0 && oc.reason() < rejects.length) {
                rejects[oc.reason()]++;
            }
            if (oc.skipped()) {
                return;
            }
            if (oc.failed()) {
                failed++;
            } else {
                byModule[oc.module().index()]++;
            }
            if ((oc.flags() & RecordFlags.PARSE_PARTIAL) != 0) {
                partial++;
            }
            if ((oc.flags() & RecordFlags.DEVICE_UNKNOWN) != 0) {
                quarantined++;
            }
            byDevice[deviceType >= 0 && deviceType < byDevice.length ? deviceType : 0]++;
        }

        void flush(Registry m) {
            for (int i = 0; i < byModule.length; i++) {
                if (byModule[i] > 0) {
                    m.countModule(i, byModule[i]);
                    byModule[i] = 0;
                }
            }
            for (int i = 0; i < byDevice.length; i++) {
                if (byDevice[i] > 0) {
                    m.countDeviceType(i, byDevice[i]);
                    byDevice[i] = 0;
                }
            }
            for (int i = 0; i < rejects.length; i++) {
                if (rejects[i] > 0) {
                    m.rejects.addAndGet(i, rejects[i]);
                    rejects[i] = 0;
                }
            }
            if (failed > 0) {
                m.parseFailed.addAndGet(failed);
                failed = 0;
            }
            if (partial > 0) {
                m.parsePartial.addAndGet(partial);
                partial = 0;
            }
            if (quarantined > 0) {
                m.quarantined.addAndGet(quarantined);
                quarantined = 0;
            }
        }
    }

    // --- append --------------------------------------------------------------------------------

    private void appendLoop() {
        Stage m = metrics.append;
        while (true) {
            Batch b = takeUninterruptibly(appendQ);
            if (b == STOP) {
                return;
            }
            long t0 = System.nanoTime();
            long[] bytes = {0};
            Exception err = appendBatch(b, bytes);
            int n = b.appended;
            m.events.addAndGet(n);
            m.bytes.addAndGet(bytes[0]);
            m.batches.incrementAndGet();
            m.observeNanos(System.nanoTime() - t0);
            b.error = err;
            if (b.waiting) {
                // HTTP 200은 "Journal에 기록·동기화됨"이다(D1 중 결정 ①, S3). append만으로는 레코드가 아직 메모리 블록에
                // 있어, Journal이 가득 차면 닫을 때 사라질 수 있다. 그래서 응답 전에 Commit한다. 요청마다 fdatasync가 한 번
                // 더 들지만 의미가 우선이다(묶어서 기다리는 API는 C5 후보, Go 구현과 같은 결정).
                if (n > 0) {
                    try {
                        writer.commit();
                    } catch (IOException cerr) {
                        // Commit 실패: 지속된 것은 head까지다(앞 요청의 Commit이 이 배치의 앞부분을 이미 내보냈을 수
                        // 있다). 그 앞까지만 accepted로 세고 나머지는 unprocessed_from_line·503이다.
                        m.errors.incrementAndGet();
                        b.appended = durablePrefix(b, n);
                        b.error = cerr;
                    }
                }
                b.done.countDown();
                continue;
            }
            if (err != null) {
                // 재시도할 수 없는 배치(종료 중 NO_SPACE, CLOSED). 조용히 버리지 않는다 — 세고 로그를 남긴다.
                int lost = b.recs - n;
                m.dropped.addAndGet(lost);
                LOG.log(Level.ERROR, "Journal append 실패로 레코드 %d건을 버렸다 (리스너 %s): %s"
                        .formatted(lost, b.listener == null ? "-" : b.listener.id(), err.getMessage()));
            }
            release(b);
        }
    }

    /**
     * 배치의 레코드를 순서대로 append한다. 앞에서부터 몇 건이 들어갔는지 {@code b.appended}에 둔다.
     *
     * <p>NO_SPACE: HTTP(wait) 배치는 바로 돌려준다 — 클라이언트에게 unprocessed_from_line·503으로 알리고 클라이언트가
     * 다시 보낸다. 소켓(UDP·TCP) 배치는 돌려줄 곳이 없으므로 간격을 두고 다시 해 본다. 그 동안 이 스레드가 멈추고 큐가
     * 차서 수신이 멈춘다(역압). 재시도는 이 배치 하나만 붙잡으므로 메모리가 늘지 않는다 — "NO_SPACE를 재시도로 감싸 무한히
     * 쌓는" 함정(C1 결과 절)과 다르다.
     *
     * @return 멈춘 이유. 다 넣었으면 null
     */
    private Exception appendBatch(Batch b, long[] bytes) {
        Stage m = metrics.append;
        byte[] out = b.out.array();
        int i = 0;
        try {
            while (i < b.recs) {
                int s = b.recStart[i];
                int len = b.recEnd[i] - s;
                try {
                    long off = writer.appendRaw(out, s, len, b.recEventUs[i]);
                    if (i == 0) {
                        b.firstOffset = off;
                    }
                    bytes[0] += len;
                    i++;
                    continue;
                } catch (JournalWriteException e) {
                    m.errors.incrementAndGet();
                    switch (e.reason()) {
                        case NO_SPACE -> {
                            if (b.waiting) {
                                return e;
                            }
                            m.backpressure.set(true);
                            if (stopping.await(NO_SPACE_RETRY_MILLIS, TimeUnit.MILLISECONDS)) {
                                return new IOException("종료 중이라 공간을 기다리지 않는다: " + e.getMessage(), e);
                            }
                        }
                        case RECORD_TOO_LARGE, EMPTY_RECORD -> {
                            // raw를 max_raw_bytes로 자르므로 오면 설정이 record 상한과 어긋난 것이다. 이 레코드 하나만
                            // 버리고 센다(다시 해도 같다).
                            m.dropped.incrementAndGet();
                            LOG.log(Level.ERROR, "레코드가 max_record_bytes를 넘어 버렸다 (%d바이트)".formatted(len));
                            b.removeRecord(i);
                        }
                        default -> {
                            return e;
                        }
                    }
                } catch (IOException e) {
                    m.errors.incrementAndGet();
                    return e;
                }
            }
            return null;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return new IOException("append 스레드가 인터럽트됐다", e);
        } finally {
            b.appended = i;
            m.backpressure.set(false);
        }
    }

    /**
     * 배치 앞에서부터 append한 n건 중 지속된(head 앞) 건수. 모르면 지속되었다고 말하지 않는다.
     */
    private int durablePrefix(Batch b, int n) {
        long head = writer.headNextOffset();
        if (head <= b.firstOffset) {
            return 0;
        }
        return (int) Math.min(n, head - b.firstOffset);
    }
}
