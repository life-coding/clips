package dev.clipsplatform.data.ingest.metrics;

import java.net.InetAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;
import java.util.function.IntFunction;
import java.util.function.Supplier;

/**
 * 프로세스의 카운터 전체와 {@code GET /internal/metrics} 응답(spec/openapi/ops-metrics.yaml ProcessMetrics).
 *
 * <p>데이터 경로는 원자 카운터만 올리고, 비율(EPS)·분위수·자원 값은 {@link #refresh()}가 주기마다 미리 계산해 JSON으로
 * 만들어 둔다. 응답은 그 문자열을 그대로 돌려준다 — "값은 미리 계산해 두고 응답에서 계산하지 않는다"(ops-metrics.yaml).
 * 모르는 값은 0이 아니라 null이다. Go 구현({@code internal/metrics})과 같은 칸을 같은 뜻으로 채운다.
 *
 * <p>카운터는 여러 스레드가 함께 올려도 안전하다. {@link #refresh()}는 한 스레드(스냅샷 타이머)에서만 부른다.
 */
public final class Registry {

    /** ops-metrics.yaml ProcessName. 제품명 접두어를 붙이지 않는다 (ADR-0008). */
    public static final String PROCESS_NAME = "ingest";

    /**
     * ops-metrics.yaml ProcessMetrics.instance. ingest-go와 함께 띄우는 언어 스파이크에서 행을 가른다
     * (권고값 {@code go}·{@code java}, "프로세스 구분과 지표 포트"). 단독 실행이어도 내보낸다 — 어느 구현의 지표인지
     * 알 수 있어 손해가 없고, 프로세스는 자기가 혼자인지 모른다.
     */
    public static final String INSTANCE = "java";

    /** by_device_type·by_module에 담는 상위 개수. */
    static final int TOP_N = 20;

    /** 미등록 송신 주소를 세는 집합의 상한. 위조한 출발지 주소로 집합을 무한히 키우지 못하게 막는다. */
    static final int MAX_UNREGISTERED_TRACKED = 65536;

    /** 장비 종류 코드별 카운터 크기(255를 넘는 코드는 0에 센다). */
    static final int DEVICE_TYPE_SLOTS = 256;

    private final Instant started = Instant.now();
    private final int schemaVersion;
    private final double windowSeconds;

    private final List<ListenerCounters> listeners = new CopyOnWriteArrayList<>();
    public final Stage recv = new Stage("recv");
    public final Stage parse = new Stage("parse");
    public final Stage append = new Stage("journal_append");
    public final Stage store = new Stage("store_insert");

    public final AtomicLong parseFailed = new AtomicLong();
    public final AtomicLong parsePartial = new AtomicLong();
    public final AtomicLong quarantined = new AtomicLong();
    /** 거절 이유별(Catalog.REJECT_*). 응답에 칸이 없어 싣지 않는다(Go와 같다). 로그·진단용. */
    public final AtomicLongArray rejects;

    private final int[] moduleIds;
    private final String[] moduleLabels;
    private final AtomicLongArray byModule;
    private final long[] prevModule;
    private final AtomicLongArray byDeviceType = new AtomicLongArray(DEVICE_TYPE_SLOTS);
    private final long[] prevDevice = new long[DEVICE_TYPE_SLOTS];
    private final IntFunction<Optional<String>> deviceLabel;

    private final Set<InetAddress> unregistered = ConcurrentHashMap.newKeySet();

    private volatile double lastRecoveryMs = -1;
    /** 수신 → 조회 가능 지연(ms). 저장 소비자가 알려 준다. 모르면 -1. */
    private volatile long recvToSearchableP50Ms = -1;
    private volatile long recvToSearchableP95Ms = -1;
    private volatile Supplier<JournalStatus> journal;
    private final ProcResources resources = new ProcResources();
    private volatile String snapshot;

    /**
     * @param moduleIds    모듈 index 순서의 module_id
     * @param moduleLabels 같은 순서의 라벨
     * @param deviceLabel  장비 종류 코드의 이름
     * @param windowSeconds 스냅샷 주기(초). EPS의 분모다
     */
    public Registry(int schemaVersion, int[] moduleIds, String[] moduleLabels,
                    IntFunction<Optional<String>> deviceLabel, double windowSeconds, int rejectReasons) {
        this.schemaVersion = schemaVersion;
        this.moduleIds = moduleIds.clone();
        this.moduleLabels = moduleLabels.clone();
        this.byModule = new AtomicLongArray(moduleIds.length);
        this.prevModule = new long[moduleIds.length];
        this.deviceLabel = deviceLabel;
        this.windowSeconds = windowSeconds;
        this.rejects = new AtomicLongArray(rejectReasons);
        recv.enabled.set(true);
        parse.enabled.set(true);
        append.enabled.set(true);
    }

    /** 리스너 카운터를 등록한다. */
    public void addListener(ListenerCounters l) {
        listeners.add(l);
    }

    /** 리스너 카운터를 뺀다(리스너를 닫았을 때). 다음 스냅샷부터 보이지 않는다. */
    public void removeListener(ListenerCounters l) {
        listeners.remove(l);
    }

    /** 등록된 리스너(등록 순서). */
    public List<ListenerCounters> listeners() {
        return List.copyOf(listeners);
    }

    /** 모듈 index별 수신을 더한다. */
    public void countModule(int moduleIndex, long n) {
        byModule.addAndGet(moduleIndex, n);
    }

    /** 장비 종류별 수신을 더한다. */
    public void countDeviceType(int code, long n) {
        byDeviceType.addAndGet(code < 0 || code >= DEVICE_TYPE_SLOTS ? 0 : code, n);
    }

    /** 미등록 송신 주소를 기록한다. 상한을 넘으면 더 세지 않는다(값이 하한이 된다). */
    public void noteUnregistered(InetAddress addr) {
        if (unregistered.size() < MAX_UNREGISTERED_TRACKED) {
            unregistered.add(addr);
        }
    }

    public void lastRecoveryMs(double ms) {
        this.lastRecoveryMs = ms;
    }

    /** 수신 → 조회 가능 지연(ms)을 알린다. 모르면 -1. */
    public void recvToSearchable(long p50Ms, long p95Ms) {
        this.recvToSearchableP50Ms = p50Ms;
        this.recvToSearchableP95Ms = p95Ms;
    }

    public void journal(Supplier<JournalStatus> source) {
        this.journal = source;
    }

    /** 기동 뒤 GC 멈춤 분포(STW만). 측정 요약용 — 응답의 jvm_gc_pause_p99_ms는 창 단위다. */
    public Histogram gcPauses() {
        return resources.gcPauses;
    }

    /** 기동 뒤 GC 멈춤 누적(ms). */
    public double gcPauseTotalMillis() {
        return resources.gcPauseTotalMicros.get() / 1000.0;
    }

    /** 마지막 스냅샷. 아직 없으면 빈 값. */
    public Optional<String> snapshot() {
        return Optional.ofNullable(snapshot);
    }

    static double rate(long now, long prev, double window) {
        return now < prev || window <= 0 ? 0 : (now - prev) / window;
    }

    /** 스냅샷을 다시 만든다. 스냅샷 스레드 하나에서만 부른다. */
    public synchronized void refresh() {
        double window = windowSeconds;
        JsonOut o = new JsonOut();
        o.open().str("process", PROCESS_NAME).str("instance", INSTANCE).str("collected_at", Instant.now().toString())
                .str("started_at", started.toString()).num("last_recovery_ms", lastRecoveryMs)
                .num("window_seconds", window).count("schema_version", schemaVersion);

        o.key("ingest").open().openArray("listeners");
        for (ListenerCounters l : listeners) {
            long ev = l.events.sum();
            long by = l.bytes.sum();
            l.lastEps = rate(ev, l.prevEvents, window);
            l.lastBytesPerSec = rate(by, l.prevBytes, window);
            l.prevEvents = ev;
            l.prevBytes = by;
            l.render(o);
        }
        o.closeArray();
        renderDeviceTypes(o, window);
        renderModules(o, window);
        o.count("top_n_limit", TOP_N).count("unregistered_devices", unregistered.size())
                .count("quarantined_events_total", quarantined.get()).count("parse_failed_total", parseFailed.get())
                .count("parse_partial_total", parsePartial.get());
        o.close();

        o.openArray("stages");
        for (Stage s : List.of(recv, parse, append, store)) {
            s.tick(window);
            if (!s.enabled.get()) {
                continue;
            }
            o.open().str("stage", s.name).str("process", PROCESS_NAME).num("eps", s.eps).num("bytes_per_sec", s.bps)
                    .count("events_total", s.events.get()).count("bytes_total", s.bytes.get())
                    .count("errors_total", s.errors.get()).count("dropped_total", s.dropped.get());
            if (s.queueDepth != null) {
                o.count("queue_depth", s.queueDepth.getAsInt()).count("queue_capacity", s.queueCapacity.getAsInt());
            }
            o.bool("backpressure", s.backpressure.get()).num("batch_size_avg", s.batchAvg).num("p99_ms", s.p99ms);
            o.close();
        }
        o.closeArray();

        Supplier<JournalStatus> js = journal;
        JournalStatus status = js == null ? null : js.get();
        if (status != null) {
            status.render(o);
        }
        o.key("resources");
        resources.render(o, window);
        o.key("latency").open().num("recv_to_searchable_p50_ms", recvToSearchableP50Ms)
                .num("recv_to_searchable_p95_ms", recvToSearchableP95Ms)
                .num("parse_p99_ms", parse.p99ms).num("journal_append_p99_ms", append.p99ms)
                .num("store_insert_p99_ms", store.enabled.get() ? store.p99ms : -1).nul("event_loss_ratio").close();
        o.close();
        snapshot = o.toString();
    }

    private void renderModules(JsonOut o, double window) {
        record Row(int i, long n, double eps) {
        }
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < moduleIds.length; i++) {
            long n = byModule.get(i);
            double eps = rate(n, prevModule[i], window);
            prevModule[i] = n;
            if (n > 0) {
                rows.add(new Row(i, n, eps));
            }
        }
        rows.sort(Comparator.comparingLong(Row::n).reversed());
        o.openArray("by_module");
        for (Row r : rows.subList(0, Math.min(rows.size(), TOP_N))) {
            o.open().count("module_id", moduleIds[r.i]).str("label", moduleLabels[r.i]).count("events_total", r.n)
                    .num("eps", r.eps).close();
        }
        o.closeArray();
    }

    private void renderDeviceTypes(JsonOut o, double window) {
        record Row(int code, long n, double eps) {
        }
        List<Row> rows = new ArrayList<>();
        for (int code = 0; code < DEVICE_TYPE_SLOTS; code++) {
            long n = byDeviceType.get(code);
            double eps = rate(n, prevDevice[code], window);
            prevDevice[code] = n;
            if (n > 0) {
                rows.add(new Row(code, n, eps));
            }
        }
        rows.sort(Comparator.comparingLong(Row::n).reversed());
        o.openArray("by_device_type");
        for (Row r : rows.subList(0, Math.min(rows.size(), TOP_N))) {
            o.open().count("device_type", r.code).str("label", deviceLabel.apply(r.code).orElse(null))
                    .count("events_total", r.n).num("eps", r.eps).close();
        }
        o.closeArray();
    }
}
