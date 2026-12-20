package dev.clipsplatform.data.lucene;

// 색인 디렉터리 하나: IndexWriter(쓰기), SearcherManager(근실시간 읽기), 커밋 지점의 Journal offset.
// 저장(LuceneStoreWriter)과 조회(LuceneEngine)가 같은 인스턴스를 나눠 쓴다 — 조회가 커밋을 기다리지 않고
// 자기 색인을 바로 읽는 것이 원격 조회 결정의 근거 중 하나다(docs/plan/tasks/S2.md).

import java.io.Closeable;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import org.apache.lucene.document.Document;
import org.apache.lucene.index.ConcurrentMergeScheduler;
import org.apache.lucene.index.IndexWriter;
import org.apache.lucene.index.IndexWriterConfig;
import org.apache.lucene.search.IndexSearcher;
import org.apache.lucene.search.Query;
import org.apache.lucene.search.SearcherFactory;
import org.apache.lucene.search.SearcherManager;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.FSDirectory;

/**
 * Lucene 색인 하나. 스레드 안전하다: 쓰기는 소비자 스레드 하나가, 읽기는 여러 요청 스레드가, 새로 고침은 전용
 * 스레드가 한다(IndexWriter·SearcherManager가 동시 사용을 허용한다).
 *
 * <p>{@link #close()}는 커밋하지 않는다. 지속은 {@link #commit(long)}만 한다 — 커밋되지 않은 것은 프로세스가
 * 죽은 것과 같이 다루어 Journal에서 다시 받는다(store-writer.md §4).
 */
final class LuceneIndex implements Closeable {

    /** 커밋 사용자 데이터의 키: 이 커밋까지 지속된 received 스트림의 다음 offset (W2). */
    static final String COMMIT_NEXT_OFFSET = "received.next_offset";
    /**
     * 커밋한 레코드의 Journal 세대 ID(segment-format.md §8.1, C7). {@link #COMMIT_NEXT_OFFSET}은 이 세대 안의 offset이다.
     * 이 키가 생기기 전 색인은 값이 없다(빈 세대, store-writer.md §4.8).
     */
    static final String COMMIT_GENERATION = "received.generation";

    private static final System.Logger LOG = System.getLogger(LuceneIndex.class.getName());

    /**
     * 검색기가 이만큼 넘게 뒤처지면(아직 보이지 않는 가장 오래된 문서의 대기) 조회를 "쓸 수 없음"으로 알린다 — 멈춘 결과를
     * 조용히 내지 않는다(G23). 새로 고침 주기의 30배와 1분 중 큰 값: 무거운 부하에서 새로 고침 한 번이 몇 초 걸려도 넘지 않는다.
     */
    static final Duration MIN_STALE_UNAVAILABLE = Duration.ofMinutes(1);

    private final Directory directory;
    private final IndexWriter writer;
    private final ConcurrentMergeScheduler merges;
    private final SearcherManager searchers;
    private final ScheduledExecutorService refresher;
    private final SearchableLatency latency = new SearchableLatency();
    /**
     * 새로 고침 하나의 "표본 수 잡기 → 새로 고침 → 표본 소비"를 한 덩어리로 묶는다. 주기 스레드와 소비자 스레드(커밋
     * 뒤·보관 삭제 전)가 동시에 새로 고치면 두 쪽이 같은 표본 수를 잡고 두 번 소비해 집계가 깨졌다(I1 스모크).
     * SearcherManager도 새로 고침을 한 번에 하나만 하므로 이 잠금으로 늘어나는 대기는 없다.
     */
    private final ReentrantLock refreshLock = new ReentrantLock();
    private final AtomicLong refreshFailures = new AtomicLong();
    private final AtomicLong consecutiveRefreshFailures = new AtomicLong();
    private final AtomicLong latencyFailures = new AtomicLong();
    /** 넣은 문서 수(지운 것 포함, 새로 고침의 기준). */
    private final AtomicLong added = new AtomicLong();
    /**
     * 아직 검색에 보이지 않는 가장 오래된 문서를 넣은 시각(nanoTime). 0이면 넣은 것이 모두 보인다. 검색 가능 지연 표본과 달리 새로
     * 고침이 멈춰도 계속 늘어난다 — I4에서 검색기가 35~40분 멈춘 동안 표본 분위수는 "1.2초"로 남아 있었다.
     */
    private final AtomicLong unseenSinceNanos = new AtomicLong();
    private volatile long lastRefreshOkNanos = System.nanoTime();
    private final long staleUnavailableNanos;
    /** JVM 오류(OOM 등)를 본 뒤. 색인 상태를 믿을 수 없다. */
    private volatile boolean fatal;
    private volatile Consumer<VirtualMachineError> onFatal = error -> { };
    /** 시험용: 새로 고침 안에서 던질 것. 평소 null. */
    private volatile Runnable refreshFault;
    private final long committedAtOpen;
    private final String generationAtOpen;

    private LuceneIndex(Directory directory, IndexWriter writer, ConcurrentMergeScheduler merges,
            Duration refreshInterval, Duration staleUnavailable) throws IOException {
        this.directory = directory;
        this.writer = writer;
        this.merges = merges;
        this.committedAtOpen = readCommittedNextOffset(writer);
        this.generationAtOpen = readCommittedGeneration(writer);
        this.searchers = new SearcherManager(writer, new SearcherFactory());
        this.refresher = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "lucene-refresh");
            thread.setDaemon(true);
            return thread;
        });
        long periodMillis = Math.max(1L, refreshInterval.toMillis());
        this.staleUnavailableNanos = staleUnavailable != null ? staleUnavailable.toNanos()
                : Math.max(MIN_STALE_UNAVAILABLE.toNanos(), Math.multiplyExact(periodMillis, 30L) * 1_000_000L);
        refresher.scheduleWithFixedDelay(this::refreshQuietly, periodMillis, periodMillis, TimeUnit.MILLISECONDS);
    }

    /**
     * 디렉터리를 연다. 없으면 만든다. 마지막 커밋 상태로 시작한다(커밋되지 않은 것은 없다).
     *
     * @param path 색인 디렉터리
     * @param refreshInterval 근실시간 새로 고침 주기. 검색 가능 지연의 하한이다
     * @throws IOException 열 수 없다(잠금이 이미 잡혀 있으면 다른 프로세스가 쓰는 중이다)
     */
    static LuceneIndex open(Path path, Duration refreshInterval) throws IOException {
        return open(path, refreshInterval, null);
    }

    /**
     * 시험용: "쓸 수 없음" 한도까지 정해 연다.
     *
     * @param staleUnavailable 검색기가 이만큼 넘게 뒤처지면 {@link #searchable()}이 거짓. null이면 기본(주기 × 30, 1분 이상)
     */
    static LuceneIndex open(Path path, Duration refreshInterval, Duration staleUnavailable) throws IOException {
        Directory directory = FSDirectory.open(path);
        try {
            ConcurrentMergeScheduler merges = new ConcurrentMergeScheduler();
            IndexWriterConfig config = new IndexWriterConfig()
                    .setOpenMode(IndexWriterConfig.OpenMode.CREATE_OR_APPEND)
                    .setMergeScheduler(merges)
                    // 커밋은 store-writer의 flush가 정한다. 닫을 때 몰래 커밋하면 지속 위치가 어긋난다.
                    .setCommitOnClose(false);
            IndexWriter writer = new IndexWriter(directory, config);
            return new LuceneIndex(directory, writer, merges, refreshInterval, staleUnavailable);
        } catch (IOException | RuntimeException e) {
            directory.close();
            throw e;
        }
    }

    private static String readCommittedGeneration(IndexWriter writer) {
        Iterable<Map.Entry<String, String>> data = writer.getLiveCommitData();
        if (data == null) {
            return "";
        }
        for (Map.Entry<String, String> entry : data) {
            if (COMMIT_GENERATION.equals(entry.getKey())) {
                return entry.getValue();
            }
        }
        return "";
    }

    /** 연 시점의 마지막 커밋의 세대. 처음이거나 세대를 적기 전 색인이면 빈 문자열. */
    String committedGenerationAtOpen() {
        return generationAtOpen;
    }

    private static long readCommittedNextOffset(IndexWriter writer) {
        Iterable<Map.Entry<String, String>> data = writer.getLiveCommitData();
        if (data == null) {
            return 0L;
        }
        for (Map.Entry<String, String> entry : data) {
            if (COMMIT_NEXT_OFFSET.equals(entry.getKey())) {
                return Long.parseLong(entry.getValue());
            }
        }
        return 0L;
    }

    /** 연 시점의 마지막 커밋이 지속한 다음 offset. 처음이면 0. */
    long committedNextOffsetAtOpen() {
        return committedAtOpen;
    }

    void add(Document doc, long recvTimeMicros) throws IOException {
        writer.addDocument(doc);
        added.incrementAndGet();
        unseenSinceNanos.compareAndSet(0L, System.nanoTime());
        latency.added(recvTimeMicros);
    }

    /** 아직 지속되지 않은 변경이 있는가. */
    boolean hasUncommittedChanges() {
        return writer.hasUncommittedChanges();
    }

    /**
     * 지금까지 넣은 것을 지속시키고 지속 위치를 기록한다. 끝나면 새로 고쳐 바로 조회되게 한다.
     *
     * @param nextOffset 이 커밋까지 넣은 레코드의 다음 offset
     * @param generation 그 레코드들의 Journal 세대 ID
     */
    void commit(long nextOffset, String generation) throws IOException {
        writer.setLiveCommitData(Map.of(COMMIT_NEXT_OFFSET, Long.toString(nextOffset),
                COMMIT_GENERATION, generation).entrySet());
        writer.commit();
        refresh();
    }

    /** 조건에 맞는 문서를 지운다(다음 커밋에 지속). */
    void delete(Query query) throws IOException {
        writer.deleteDocuments(query);
    }

    /** 근실시간 검색기. 반드시 {@link #release}로 돌려준다. */
    IndexSearcher acquire() throws IOException {
        return searchers.acquire();
    }

    void release(IndexSearcher searcher) throws IOException {
        searchers.release(searcher);
    }

    /**
     * 새로 고친다. 새로 보이게 된 문서의 수신 → 검색 가능 지연을 기록한다. 여러 스레드가 동시에 불러도 된다.
     *
     * <p>지연 기록은 지표일 뿐이다: 거기서 난 예외는 남기고 삼킨다 — 지표 계산 실패가 커밋·색인 경로를 멈추면
     * 안 된다. 새로 고침 자체의 실패만 던진다.
     *
     * <p>실패(던진 것 모두 — {@link Error} 포함)는 실패 횟수에 센다. 성공하면 시작 전에 넣은 문서는 모두 보인다(근실시간 검색기는
     * 열 때까지 넣은 문서를 담는다).
     *
     * @throws IOException 새 검색기를 열지 못했다
     */
    void refresh() throws IOException {
        refreshLock.lock();
        try {
            long addedBefore = added.get();
            long began = System.nanoTime();
            long pending = recordLatency(-1L);
            try {
                Runnable fault = refreshFault;
                if (fault != null) {
                    fault.run();
                }
                searchers.maybeRefreshBlocking();
            } catch (IOException | RuntimeException | Error e) {
                refreshFailures.incrementAndGet();
                consecutiveRefreshFailures.incrementAndGet();
                throw e;
            }
            recordLatency(pending);
            lastRefreshOkNanos = System.nanoTime();
            consecutiveRefreshFailures.set(0L);
            // 시작 뒤에 들어온 문서는 이번 검색기에 없을 수 있다 — 그것들은 시작 시각부터 기다린 것으로 본다(조금 크게 잡는다).
            unseenSinceNanos.set(0L);
            if (added.get() > addedBefore) {
                unseenSinceNanos.set(began);
            }
        } finally {
            refreshLock.unlock();
        }
    }

    /** {@code pending < 0}이면 표본 수를 잡아 돌려주고, 아니면 그만큼 소비한다. 실패하면 0을 돌려준다. */
    private long recordLatency(long pending) {
        try {
            if (pending < 0) {
                return latency.beginRefresh();
            }
            latency.endRefresh(pending);
        } catch (RuntimeException e) {
            latencyFailures.incrementAndGet();
            LOG.log(System.Logger.Level.WARNING, "검색 가능 지연 집계 실패(색인은 계속한다)", e);
        }
        return 0L;
    }

    /**
     * 주기 새로 고침. <b>무엇이 던져져도 이 작업은 다음 주기에 다시 불린다</b>: 주기 작업이 예외·오류로 끝나면
     * {@link ScheduledExecutorService}가 조용히 그 작업을 버린다 — 전에는 {@link IOException}·{@link RuntimeException}만 잡아,
     * 힙이 찬 상태의 {@link OutOfMemoryError}가 새로 고침을 영원히 멈추고 검색기가 옛 것으로 남았다(I4, 3,000만 건에서 35~40분).
     *
     * <p>JVM 오류({@link VirtualMachineError}: OOM 등)는 {@link #onFatal}로 넘긴다 — 프로세스는 빨리 죽고 다시 띄워지는 쪽을 고른다
     * (StoreLuceneProcess). 그 밖의 실패는 남기고 다음 주기에 다시 한다.
     */
    private void refreshQuietly() {
        try {
            refresh();
        } catch (Throwable t) {
            LOG.log(System.Logger.Level.ERROR, "색인 새로 고침 실패 — 연속 " + consecutiveRefreshFailures.get() + "번, 누적 "
                    + refreshFailures.get() + "번, 마지막 성공 " + lastRefreshAgeSeconds() + "초 전, 보이지 않는 문서 대기 "
                    + stalenessMillis() + " ms", t);
            if (t instanceof VirtualMachineError error) {
                fatal = true;
                try {
                    onFatal.accept(error);
                } catch (Throwable ignored) {
                    // 처리기가 실패해도 주기 작업은 살아 있어야 한다(다음 주기에 다시 알린다).
                }
            }
        }
    }

    /**
     * JVM 오류(OOM 등)를 받을 곳. 프로세스가 정한다 — 색인 혼자서는 프로세스를 끝낼지 정하지 않는다.
     *
     * @param handler 새로 고침에서 본 {@link VirtualMachineError}를 받는다. 주기 스레드에서 불린다
     */
    void onFatal(Consumer<VirtualMachineError> handler) {
        this.onFatal = handler;
    }

    /** 시험용: 다음 새로 고침들이 {@code fault}를 먼저 부른다(던지면 실패). null이면 끈다. */
    void injectRefreshFault(Runnable fault) {
        this.refreshFault = fault;
    }

    /** 새로 고침이 실패한 누적 횟수(주기·커밋 뒤 모두). 0이 아니면 검색 가능 지연이 늘고 있을 수 있다. */
    long refreshFailures() {
        return refreshFailures.get();
    }

    /** 마지막으로 성공한 새로 고침 뒤 지난 초. */
    double lastRefreshAgeSeconds() {
        return (System.nanoTime() - lastRefreshOkNanos) / 1e9;
    }

    /** 아직 검색에 보이지 않는 가장 오래된 문서가 기다린 시간(ms). 모두 보이면 0. */
    long stalenessMillis() {
        long since = unseenSinceNanos.get();
        return since == 0L ? 0L : Math.max(0L, (System.nanoTime() - since) / 1_000_000L);
    }

    /**
     * 조회가 지금 색인을 믿고 답해도 되는가: JVM 오류를 보지 않았고 검색기가 한도({@link #MIN_STALE_UNAVAILABLE} 이상)보다 뒤처지지
     * 않았다. 거짓이면 엔진이 "쓸 수 없음"을 알려 멈춘 결과를 조용히 내지 않는다. 새로 고침이 다시 성공하면 저절로 참이 된다.
     */
    boolean searchable() {
        long since = unseenSinceNanos.get();
        return !fatal && (since == 0L || System.nanoTime() - since <= staleUnavailableNanos);
    }

    /** 검색 가능 지연 집계가 실패한 횟수. 색인은 계속했지만 지연 지표가 빠졌다. */
    long latencyFailures() {
        return latencyFailures.get();
    }

    /** 수신 → 검색 가능 지연 표본. */
    SearchableLatency latency() {
        return latency;
    }

    /** 색인 파일 크기의 합. 지표 주기 작업이 부른다(요청마다 부르지 않는다). */
    long diskUsedBytes() throws IOException {
        long total = 0;
        for (String file : directory.listAll()) {
            try {
                total += directory.fileLength(file);
            } catch (java.nio.file.NoSuchFileException e) {
                // 병합이 끝나 방금 지운 파일이다. 지금 쓰는 디스크가 아니므로 세지 않는다.
                continue;
            }
        }
        return total;
    }

    /** 진행 중인 병합 수. */
    int mergesRunning() {
        return merges.mergeThreadCount();
    }

    /** 색인의 문서 수(지운 것 제외, 새로 고침 전 것 포함). */
    long docCount() {
        return writer.getDocStats().numDocs;
    }

    /** 데이터 디렉터리를 커밋하지 않고 닫는다. 커밋되지 않은 변경은 버린다(강제 종료와 같다). */
    void rollback() throws IOException {
        refresher.shutdownNow();
        try {
            searchers.close();
            writer.rollback();
        } finally {
            directory.close();
        }
    }

    @Override
    public void close() throws IOException {
        rollback();
    }

    /** 수신 → 검색 가능 지연(ms) 표본을 모으고 분위수를 낸다. 스레드 안전하다. */
    static final class SearchableLatency {

        /** 새로 고침 한 번에 재는 표본 상한. 표본만 있으면 분위수에 충분하고 메모리가 고정된다. */
        private static final int MAX_PENDING = 1024;
        /** 분위수를 내는 최근 표본 수. */
        private static final int WINDOW = 4096;

        private final long[] pending = new long[MAX_PENDING];
        private int pendingCount;
        private final long[] window = new long[WINDOW];
        private int windowCount;
        private int windowNext;
        private long recorded;

        synchronized void added(long recvTimeMicros) {
            if (pendingCount < MAX_PENDING) {
                pending[pendingCount++] = recvTimeMicros;
            }
        }

        /** 새로 고침 전에 지금까지 쌓인 표본 수를 잡는다. 그 뒤에 들어온 문서는 이번 새로 고침에 안 보일 수 있다. */
        synchronized long beginRefresh() {
            return pendingCount;
        }

        /**
         * {@link #beginRefresh}가 잡은 표본을 소비한다. 그 사이 다른 쪽이 이미 소비했으면 남은 것만 소비한다
         * (호출자가 잠금으로 겹치지 않게 하지만, 지표가 배열 경계를 넘어 예외를 던지는 일은 여기서도 막는다).
         */
        synchronized void endRefresh(long count) {
            long nowMicros = Math.multiplyExact(System.currentTimeMillis(), 1000L);
            int n = (int) Math.max(0L, Math.min(count, pendingCount));
            for (int i = 0; i < n; i++) {
                long millis = Math.max(0L, (nowMicros - pending[i]) / 1000L);
                window[windowNext] = millis;
                windowNext = (windowNext + 1) % WINDOW;
                windowCount = Math.min(WINDOW, windowCount + 1);
                recorded++;
            }
            System.arraycopy(pending, n, pending, 0, pendingCount - n);
            pendingCount -= n;
        }

        /** 지금까지 기록한 표본 수(창 밖으로 밀려난 것 포함). */
        synchronized long samples() {
            return recorded;
        }

        /**
         * 최근 표본의 분위수(ms).
         *
         * @param quantile 0~1
         * @return 표본이 없으면 -1 (모른다)
         */
        synchronized long percentile(double quantile) {
            if (windowCount == 0) {
                return -1;
            }
            long[] sorted = java.util.Arrays.copyOf(window, windowCount);
            java.util.Arrays.sort(sorted);
            int index = (int) Math.min(windowCount - 1, Math.floor(quantile * windowCount));
            return sorted[index];
        }
    }
}
