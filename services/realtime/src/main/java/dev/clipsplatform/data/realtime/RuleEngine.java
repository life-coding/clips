package dev.clipsplatform.data.realtime;

// 실시간 룰 평가 (alerting.md §4.2.2 #4·§4.3.2·§4.3.3, realtime-alerting.md §3, AL-D7·D24).
//
// - 레코드마다: 헤더(테넌트·장비 유형) → 필터 → 묶음 키 → 1초 칸 더하기. 합이 count_gte에 닿는 **그 레코드에서** 바로 fire
//   (미끄럼 창 — 텀블링 금지, §4.2.2 끝). 객체를 만들지 않는다(발동할 때만 만든다).
// - 1초 경계마다(평가): 발동한 키의 창을 밀어 합이 임계 아래면 센다 — 연속 2번이면 clear(AL-D7). 10초마다 억제 창 동안 더 온
//   건수를 update로 보낸다(§4.3.3 — server 호출이 이벤트 수만큼 늘지 않게).
// - clear_filter에 맞는 로그 → 그 키가 발동 상태면 clear(memo "종료 로그", AL-D24).
//
// 시간: 칸은 레코드의 수신 시각(recv_time)으로 고른다 — 장비 시계(event_time)는 틀릴 수 있고(§4.2.1), 재시작 뒤 따라잡을 때도
// 같은 칸에 들어가야 창이 맞다. 평가 시각(엔진 초)은 본 레코드의 가장 늦은 수신 초이고, 새 로그가 없으면 벽시계로 민다(idle).

import edu.umd.cs.findbugs.annotations.SuppressFBWarnings;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/** 룰 평가기. 스레드 안전하지 않다 — 소비 스레드 하나가 부른다. {@link #statuses()}만 다른 스레드가 읽는다. */
final class RuleEngine {

    /** 해소 판정: 연속 몇 번 임계 아래여야 하나(AL-D7). */
    static final int CLEAR_AFTER_EVALUATIONS = 2;

    /** update 묶음 간격(초, §4.3.3). */
    static final long UPDATE_INTERVAL_SECONDS = 10;

    /** 늦은 판정 기준(마이크로초): 로그 수신보다 5초 넘게 뒤에 판정했다(realtime-alerting.md §3). */
    static final long LATE_AFTER_US = 5_000_000L;

    /** clear_filter로 해소한 발동의 memo(AL-D24 "종료 로그"). */
    static final String CLEAR_FILTER_MEMO = "종료 로그";

    private static final long MICROS = 1_000_000L;

    /** 발동을 받는 쪽. 큐가 fire·clear로 차 있으면 막는다(그동안 Journal을 읽지 않는다 — §3 "server 장애"). */
    interface Sink {
        void emit(Firing firing) throws InterruptedException;
    }

    /** 룰 하나의 상태. 표는 룰 판이 같으면 스냅샷이 바뀌어도 이어 쓴다. */
    static final class RuleState {
        CompiledRule rule;
        final KeyTable table;
        long keysDroppedTotal;
        boolean limitHit;
        long lastFiredAtUs = -1;
        long lastUpdateSecond;

        RuleState(CompiledRule rule, KeyTable table) {
            this.rule = rule;
            this.table = table;
        }
    }

    private final Sink sink;
    private final Clock clock;
    private final MemoryBudget budget;
    private final FiringIds ids;
    private final RealtimeMetrics metrics;
    private final TextView text = new TextView();
    private final byte[] key = new byte[GroupKey.MAX_KEY_BYTES];

    private RuleState[] states = new RuleState[0];
    private List<RuleStatus> errors = List.of();
    /** 상태 API·전송기(본문 rule_revision)가 다른 스레드에서 읽는다. */
    private volatile long revision = -1;
    /** 소비 스레드만 읽고 쓴다(레코드마다 읽어 volatile로 두지 않는다). */
    @SuppressFBWarnings(value = "AT_NONATOMIC_64BIT_PRIMITIVE",
            justification = "소비 스레드 하나만 읽고 쓴다(클래스 주석). 다른 스레드가 보는 값은 published·revision뿐이다")
    private long engineSecond = Long.MIN_VALUE;
    private volatile List<RuleStatus> published = List.of();

    RuleEngine(Sink sink, Clock clock, MemoryBudget budget, FiringIds ids, RealtimeMetrics metrics) {
        this.sink = sink;
        this.clock = clock;
        this.budget = budget;
        this.ids = ids;
        this.metrics = metrics;
    }

    /** 적용한 룰 리비전. 아직 없으면 빈 값(그동안 아무것도 평가하지 않는다 — §2 "기동"). */
    OptionalLong appliedRevision() {
        return revision < 0 ? OptionalLong.empty() : OptionalLong.of(revision);
    }

    /**
     * 새 룰 묶음을 적용한다. 묶음(배치) 경계에서만 부른다(§2 "바뀐 룰은 묶음 경계에서 교체"). 판·창이 같은 룰은 창·키 상태를
     * 이어 쓰고, 판이 바뀐 룰은 버리고 새로 센다(조건이 바뀐 창의 건수를 이어 쓰면 틀린다).
     */
    void apply(RuleSet set) {
        RuleState[] previous = states;
        boolean[] kept = new boolean[previous.length];
        List<RuleState> next = new ArrayList<>(set.rules().size());
        for (CompiledRule rule : set.rules()) {
            RuleState carried = null;
            for (int i = 0; i < previous.length; i++) {
                if (!kept[i] && rule.keepsStateOf(previous[i].rule)) {
                    carried = previous[i];
                    kept[i] = true;
                    break;
                }
            }
            if (carried != null) {
                carried.rule = rule;
                // 룰 판·창이 같아도 스냅샷의 키 상한은 바뀔 수 있다 — 옛 상한을 계속 쓰지 않게.
                carried.table.keyLimit(set.keyLimit());
                next.add(carried);
            } else {
                next.add(new RuleState(rule, new KeyTable(rule.windowSeconds, set.keyLimit(), budget)));
            }
        }
        for (int i = 0; i < previous.length; i++) {
            if (!kept[i]) {
                previous[i].table.release();
            }
        }
        states = next.toArray(new RuleState[0]);
        errors = set.errors();
        revision = set.revision();
        publish();
    }

    /**
     * 레코드 하나를 평가한다. 객체를 만들지 않는다(발동·드문 비ASCII 문자열 비교 제외).
     *
     * @throws InterruptedException 발동 큐가 차서 기다리던 중 멈췄다
     */
    void process(dev.clipsplatform.data.journal.JournalRecordView record) throws InterruptedException {
        long recvUs = record.recvTimeUs();
        long second = Math.floorDiv(recvUs, MICROS);
        if (second > engineSecond) {
            tick(second);
        }
        int tenant = record.tenantId();
        int deviceType = record.deviceType();
        for (RuleState state : states) {
            CompiledRule rule = state.rule;
            if (!rule.appliesTo(tenant, deviceType)) {
                continue;
            }
            if (rule.filter.test(record, text)) {
                count(state, record, second, recvUs);
            }
            if (rule.clearFilter != null && rule.clearFilter.test(record, text)) {
                clearByLog(state, record, recvUs);
            }
        }
    }

    private void count(RuleState state, dev.clipsplatform.data.journal.JournalRecordView record, long second,
            long recvUs) throws InterruptedException {
        CompiledRule rule = state.rule;
        KeyTable table = state.table;
        int length = GroupKey.write(rule, record, key);
        long hash = TextView.hash(key, 0, length);
        int entry = table.findOrInsert(key, length, hash, second);
        if (entry < 0) {
            state.keysDroppedTotal++;
            state.limitHit = true;
            metrics.keyDropped();
            return;
        }
        if (!table.add(entry, second)) {
            return;
        }
        if (recvUs > table.lastRecvUs[entry]) {
            table.lastRecvUs[entry] = recvUs;
        }
        if (table.fired[entry]) {
            table.belowCount[entry] = 0;
            if (second < table.suppressUntilSecond[entry] || table.sum[entry] < rule.countGte) {
                addPending(table, entry, recvUs);
                return;
            }
            // 억제 창이 지났고 아직 임계 위다 — 다시 fire(새 알람·다시 열기·묶기는 server가 정한다, §3).
            flushUpdate(state, entry);
        }
        if (table.sum[entry] >= rule.countGte) {
            fire(state, entry, recvUs, second);
        }
    }

    private static void addPending(KeyTable table, int entry, long recvUs) {
        if (table.pendingCount[entry] == 0) {
            table.pendingFirstUs[entry] = recvUs;
        }
        table.pendingCount[entry]++;
        table.pendingLastUs[entry] = Math.max(table.pendingLastUs[entry], recvUs);
    }

    private void fire(RuleState state, int entry, long recvUs, long second) throws InterruptedException {
        KeyTable table = state.table;
        table.fired[entry] = true;
        table.belowCount[entry] = 0;
        table.suppressUntilSecond[entry] = second + state.rule.suppressSeconds;
        table.pendingCount[entry] = 0;
        emit(state, entry, Firing.Kind.FIRE, table.sum[entry], recvUs, recvUs, Optional.empty());
    }

    private void flushUpdate(RuleState state, int entry) throws InterruptedException {
        KeyTable table = state.table;
        long pending = table.pendingCount[entry];
        if (pending == 0) {
            return;
        }
        table.pendingCount[entry] = 0;
        emit(state, entry, Firing.Kind.UPDATE, pending, table.pendingFirstUs[entry], table.pendingLastUs[entry],
                Optional.empty());
    }

    private void clearByLog(RuleState state, dev.clipsplatform.data.journal.JournalRecordView record, long recvUs)
            throws InterruptedException {
        int length = GroupKey.write(state.rule, record, key);
        int entry = state.table.find(key, length, TextView.hash(key, 0, length));
        if (entry < 0 || !state.table.fired[entry]) {
            return;
        }
        flushUpdate(state, entry);
        state.table.fired[entry] = false;
        state.table.belowCount[entry] = 0;
        state.table.resetWindow(entry);
        emit(state, entry, Firing.Kind.CLEAR, 0, recvUs, recvUs, Optional.of(CLEAR_FILTER_MEMO));
    }

    private void emit(RuleState state, int entry, Firing.Kind kind, long count, long firstUs, long lastUs,
            Optional<String> memo) throws InterruptedException {
        CompiledRule rule = state.rule;
        KeyTable table = state.table;
        byte[] keys = table.keyArray();
        int offset = table.keyOffset(entry);
        long nowUs = nowMicros();
        long scope = GroupKey.scopeValue(rule, keys, offset);
        OptionalLong siteId = rule.scope == CompiledRule.Scope.SITE ? OptionalLong.of(scope) : OptionalLong.empty();
        long sequence = ids.next();
        Firing firing = new Firing(sequence, ids.id(sequence), kind, rule.ruleId, rule.ruleVersion, rule.tenantId,
                siteId, GroupKey.scopeId(rule, keys, offset),
                GroupKey.values(rule, keys, offset, table.keyLength(entry)), count, firstUs, lastUs, nowUs,
                nowUs - firstUs > LATE_AFTER_US, memo, System.nanoTime());
        if (kind == Firing.Kind.FIRE) {
            state.lastFiredAtUs = nowUs;
        }
        metrics.firing(kind);
        sink.emit(firing);
    }

    /** 로그가 없을 때 벽시계로 평가 시각을 민다(조건 해소·update가 로그 없이도 나게). */
    void idle() throws InterruptedException {
        long second = Math.floorDiv(nowMicros(), MICROS);
        if (second > engineSecond) {
            tick(second);
        }
    }

    /**
     * 1초 경계 평가. 시각이 크게 뛰었으면(재시작·멈춤) 평가 두 번으로 센다 — 그 사이 로그가 없었다는 뜻이다.
     */
    private void tick(long second) throws InterruptedException {
        long evaluations = engineSecond == Long.MIN_VALUE ? 1 : Math.min(second - engineSecond, CLEAR_AFTER_EVALUATIONS);
        engineSecond = second;
        for (RuleState state : states) {
            evaluate(state, second, (int) evaluations);
        }
        publish();
    }

    private void evaluate(RuleState state, long second, int evaluations) throws InterruptedException {
        KeyTable table = state.table;
        CompiledRule rule = state.rule;
        boolean flushUpdates = second - state.lastUpdateSecond >= UPDATE_INTERVAL_SECONDS;
        int dead = 0;
        for (int entry = 0; entry < table.size(); entry++) {
            if (!table.fired[entry]) {
                if (table.dead(entry, second)) {
                    dead++;
                }
                continue;
            }
            table.advance(entry, second);
            if (table.sum[entry] < rule.countGte) {
                table.belowCount[entry] = (byte) Math.min(CLEAR_AFTER_EVALUATIONS, table.belowCount[entry] + evaluations);
                if (table.belowCount[entry] >= CLEAR_AFTER_EVALUATIONS) {
                    flushUpdate(state, entry);
                    table.fired[entry] = false;
                    table.belowCount[entry] = 0;
                    long last = table.lastRecvUs[entry];
                    emit(state, entry, Firing.Kind.CLEAR, 0, last, last, Optional.empty());
                    continue;
                }
            } else {
                table.belowCount[entry] = 0;
            }
            if (flushUpdates) {
                flushUpdate(state, entry);
            }
        }
        if (flushUpdates) {
            state.lastUpdateSecond = second;
        }
        // 죽은 키가 4분의 1을 넘거나 상한에 닿았을 때만 치운다 — 배열을 새로 만드는 일이라 매초 하지 않는다.
        if (dead > 0 && (dead * 4 > table.size() || table.full())) {
            table.compact(second);
        }
        if (!table.full()) {
            state.limitHit = false;
        }
    }

    private long nowMicros() {
        java.time.Instant now = clock.instant();
        return now.getEpochSecond() * MICROS + now.getNano() / 1_000L;
    }

    /** 상태 API가 읽을 값을 만든다(1초에 한 번 — 평가 경로가 아니다). */
    private void publish() {
        List<RuleStatus> out = new ArrayList<>(states.length + errors.size());
        for (RuleState state : states) {
            out.add(new RuleStatus(state.rule.ruleId, state.rule.ruleVersion, state.rule.tenantId,
                    state.limitHit || state.table.full() ? RuleStatus.State.KEY_LIMIT_EXCEEDED : RuleStatus.State.OK,
                    state.table.size(), state.keysDroppedTotal,
                    state.lastFiredAtUs < 0 ? OptionalLong.empty() : OptionalLong.of(state.lastFiredAtUs),
                    Optional.empty()));
        }
        out.addAll(errors);
        published = List.copyOf(out);
    }

    /** 룰별 상태(GET /internal/alerting/state). 어느 스레드에서 불러도 된다. */
    List<RuleStatus> statuses() {
        return published;
    }
}
