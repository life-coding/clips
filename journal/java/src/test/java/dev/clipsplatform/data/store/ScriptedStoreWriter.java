package dev.clipsplatform.data.store;

import dev.clipsplatform.data.journal.JournalNames;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 시나리오가 정한 순서대로 응답하는 가짜 {@link StoreWriter}.
 *
 * <p>규칙은 scenarios.json의 {@code _doc}와 Go 쪽 {@code scriptedWriter}(scenario_test.go)와 같다. 두 쪽이
 * 갈라지면 같은 표의 기대값이 한쪽에서 깨진다.
 *
 * <p>{@code write}는 런너 스레드에서, {@link #writes()}는 테스트 스레드에서 부르므로 잠근다.
 */
final class ScriptedStoreWriter implements StoreWriter {

    /** Write 호출 하나의 기록. */
    record RecordedWrite(long first, long next, List<Long> offsets, int hint) {}

    /** 행동 하나: {@code "ok"} 같은 문자열이거나 {@code {"action":"partial","reject":[...]}}다. */
    record Action(String name, List<Long> reject) {
        @SuppressWarnings("unchecked")
        static Action of(Object json) {
            if (json instanceof String name) {
                return new Action(name, List.of());
            }
            Map<String, Object> map = (Map<String, Object>) json;
            List<Long> reject = new ArrayList<>();
            Object raw = map.get("reject");
            if (raw != null) {
                for (Object value : (List<Object>) raw) {
                    reject.add((Long) value);
                }
            }
            return new Action((String) map.get("action"), List.copyOf(reject));
        }
    }

    private final List<Action> script;
    private final Action defaultAction;
    private final Action flushAction;

    private final List<RecordedWrite> recorded = new ArrayList<>();
    private int calls;
    private boolean buffering;
    private long bufferedFrom;
    private long bufferedNext;
    private int bufferedCount;
    private long durable;
    private boolean closed;

    ScriptedStoreWriter(List<Action> script, Action defaultAction, Action flushAction) {
        this.script = List.copyOf(script);
        this.defaultAction = defaultAction;
        this.flushAction = flushAction;
    }

    @Override
    public StoreWriterInfo info() {
        // 비멱등: 런너가 지속 위치가 나아갈 때마다 커밋한다.
        return new StoreWriterInfo("scripted", false, true, 1000, Set.of(JournalNames.STREAM_RECEIVED));
    }

    @Override
    public synchronized WriteResult write(RecordBatch batch) throws StoreWriteException {
        // 배치는 런너가 재사용하므로 들고 있지 않고 필요한 값만 복사한다(store-writer.md §3).
        List<Long> offsets = new ArrayList<>();
        for (StoredRecord record : batch.records()) {
            offsets.add(record.offset());
        }
        recorded.add(new RecordedWrite(batch.firstOffset(), batch.nextOffset(), offsets, batch.schemaVersionHint()));
        Action action = calls < script.size() ? script.get(calls) : defaultAction;
        calls++;
        int size = batch.records().size();
        return switch (action.name()) {
            case "ok" -> {
                durable = batch.nextOffset();
                buffering = false;
                bufferedCount = 0;
                yield new WriteResult(WriteStatus.OK, durable, size, List.of(), 0);
            }
            case "buffer" -> {
                if (!buffering) {
                    buffering = true;
                    bufferedFrom = batch.firstOffset();
                }
                bufferedNext = batch.nextOffset();
                bufferedCount += size;
                yield new WriteResult(WriteStatus.OK, bufferedFrom, 0, List.of(), 0);
            }
            case "retry" -> new WriteResult(WriteStatus.RETRY, 0, 0, List.of(), 0);
            case "error" -> throw new StoreWriteException("가짜 writer: 각본에 따른 일시 오류", null);
            case "partial" -> {
                List<RejectedRecord> rejected = new ArrayList<>();
                for (long offset : action.reject()) {
                    rejected.add(new RejectedRecord(offset, "가짜 writer: 각본에 따른 거절"));
                }
                durable = batch.nextOffset();
                buffering = false;
                bufferedCount = 0;
                yield new WriteResult(WriteStatus.PARTIAL, durable, size - rejected.size(), rejected, 0);
            }
            default -> throw new IllegalStateException("모르는 행동 " + action.name());
        };
    }

    @Override
    public synchronized WriteResult flush() {
        return switch (flushAction.name()) {
            case "ok" -> {
                int written = 0;
                if (buffering) {
                    durable = bufferedNext;
                    written = bufferedCount;
                    buffering = false;
                    bufferedCount = 0;
                }
                yield new WriteResult(WriteStatus.OK, durable, written, List.of(), 0);
            }
            case "retry" -> new WriteResult(WriteStatus.RETRY, 0, 0, List.of(), 0);
            default -> throw new IllegalStateException("모르는 flush 행동 " + flushAction.name());
        };
    }

    @Override
    public RetentionResult applyRetention(Instant now) {
        return new RetentionResult(0, 0, false);
    }

    @Override
    public synchronized void close() {
        closed = true;
    }

    synchronized boolean isClosed() {
        return closed;
    }

    synchronized List<RecordedWrite> writes() {
        return List.copyOf(recorded);
    }
}
