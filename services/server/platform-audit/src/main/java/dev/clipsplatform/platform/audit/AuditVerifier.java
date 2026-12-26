package dev.clipsplatform.platform.audit;

// 해시체인 무결성 검사 (docs/spec/access.md §4.4.4, audit.yaml AuditVerificationResult, 작업 P4).

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.BooleanSupplier;
import java.util.function.LongConsumer;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 고른 시각 범위의 기록을 순번 순으로 읽어 해시를 다시 계산한다.
 *
 * <p>시각 범위는 먼저 <b>순번 경계</b>(범위에 든 기록의 가장 작은·큰 순번)로 바꾸고 그 순번 사이를 모두 읽는다. 시각 순서는 순번
 * 순서와 다를 수 있어(늦게 커밋한 기록) 시각으로만 고르면 경계에서 정상 기록이 빠져 거짓 빠짐이 난다. 범위에 기록이 하나도 없으면
 * 범위 앞 마지막 기록과 그 다음 순번이 이어지는지 본다 — 한 기간을 통째로 지우면 여기서 드러난다.
 *
 * <h2>무엇을 보나</h2>
 * <ol>
 *   <li><b>기록 자체:</b> {@code hash == SHA-256(prev_hash ‖ 정규화한 이벤트)}. 칸 하나만 고쳐도 어긋난다 → {@code broken}</li>
 *   <li><b>이음새:</b> 각 기록의 {@code prev_hash}가 바로 앞 순번의 {@code hash}와 같다. 범위 첫 기록은 범위 밖의 앞 기록과 잇는다</li>
 *   <li><b>빠짐:</b> 순번이 건너뛰면 그 사이가 빠졌다 → {@code missing}. 범위 뒤도 본다 — 전달된 마지막 순번까지 다음 기록이 있어야 한다</li>
 *   <li><b>끼워 넣기:</b> 같은 순번이 내용이 다르게 두 번 있으면 {@code broken}(같은 내용이면 at-least-once 중복이라 넘긴다).
 *   같은 {@code event_id}가 다른 순번·해시로 또 있어도 {@code broken}</li>
 * </ol>
 * 보관 기간으로 지운 앞부분은 체크포인트({@link AuditCheckpoints})로 가른다 — 그 순번 이하의 빠짐은 빠짐이 아니다.
 *
 * <p>체인은 테넌트를 가로질러 하나다(전달기가 매기는 체인 순번이 하나라서). MVP는 테넌트가 하나(AU-G5)라 범위의 기록이 전부 그 테넌트 것이다.
 *
 * <p>스레드 안전하지 않다 — 검사 한 번에 하나를 만든다.
 */
public final class AuditVerifier {

    /** 빠진 순번을 몇 개까지 적나(audit.yaml {@code missing_seqs.maxItems}). */
    public static final int MAX_MISSING = 100;

    /** 몇 건마다 진행률을 알리고 취소를 보나. */
    private static final int PROGRESS_EVERY = 1000;

    private final AuditStore store;
    private final Supplier<Optional<AuditCheckpoints.Checkpoint>> checkpoint;
    private final LongSupplier deliveredSeq;

    /**
     * @param store 본체
     * @param checkpoint 가장 앞선 체크포인트
     * @param deliveredSeq 전달기가 본체에 넣은 마지막 순번
     */
    public AuditVerifier(AuditStore store, Supplier<Optional<AuditCheckpoints.Checkpoint>> checkpoint,
            LongSupplier deliveredSeq) {
        this.store = Objects.requireNonNull(store, "store");
        this.checkpoint = Objects.requireNonNull(checkpoint, "checkpoint");
        this.deliveredSeq = Objects.requireNonNull(deliveredSeq, "deliveredSeq");
    }

    /** 운영 조립: 체크포인트·전달 위치를 PostgreSQL에서 읽는다. */
    public static AuditVerifier of(AuditStore store, AuditCheckpoints checkpoints) {
        return new AuditVerifier(store, checkpoints::latest, checkpoints::deliveredSeq);
    }

    /** 결과 상태(audit.yaml {@code AuditVerificationResult.status}). */
    public enum Status {
        INTACT("intact"), BROKEN("broken"), MISSING("missing");

        private final String wire;

        Status(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }
    }

    /**
     * 검사 결과.
     *
     * @param status 정상·불일치·빠짐. 불일치가 있으면 빠짐보다 앞선다
     * @param checkedEvents 다시 계산한 기록 수(중복은 한 번)
     * @param firstSeq 검사한 첫 순번
     * @param lastSeq 검사한 마지막 순번
     * @param firstMismatchSeq 처음 어긋난 순번
     * @param missingSeqs 빠진 순번(앞에서 {@link #MAX_MISSING}개까지)
     * @param retentionCutSeq 보관 기간으로 지워진 마지막 순번. 범위 앞이 그것으로 설명될 때만
     * @param cancelled 취소로 멈췄다. 그러면 나머지 칸은 거기까지의 것이다
     */
    public record Result(Status status, long checkedEvents, OptionalLong firstSeq, OptionalLong lastSeq,
            OptionalLong firstMismatchSeq, List<Long> missingSeqs, OptionalLong retentionCutSeq, boolean cancelled) {

        public Result {
            missingSeqs = List.copyOf(missingSeqs);
        }
    }

    /**
     * 검사한다.
     *
     * @param from 시작(포함)
     * @param to 끝(제외)
     * @param progress 검사한 건수를 가끔 받는다
     * @param cancelled 참이면 멈춘다
     * @throws AuditStorageException 본체·체크포인트에 닿지 못했다
     */
    public Result verify(Instant from, Instant to, LongConsumer progress, BooleanSupplier cancelled) {
        Walk walk = new Walk(progress, cancelled);
        Optional<AuditStore.SeqRange> range = store.seqRange(from, to);
        if (range.isEmpty()) {
            walk.checkGap(store.lastSeqBefore(from).orElse(0L));
            return walk.result(false);
        }
        try {
            store.scan(range.get().first(), range.get().last(), walk::accept);
        } catch (Cancelled e) {
            return walk.result(true);
        }
        walk.checkTail();
        store.firstConflictingEvent(range.get().first(), range.get().last()).ifPresent(walk::mismatch);
        return walk.result(false);
    }

    /** 취소를 흘리기 밖으로 알리는 표시. 스택을 만들지 않는다. */
    private static final class Cancelled extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Cancelled() {
            super("감사 검사 취소", null, false, false);
        }
    }

    /** 흘려 받는 기록을 따라가는 상태. */
    private final class Walk {

        private final LongConsumer progress;
        private final BooleanSupplier cancelled;
        private final List<Long> missing = new ArrayList<>();
        private Optional<AuditDeliverer.Chained> last = Optional.empty();
        private long checked;
        private OptionalLong firstSeq = OptionalLong.empty();
        private OptionalLong firstMismatch = OptionalLong.empty();
        private OptionalLong retentionCut = OptionalLong.empty();
        private boolean anyMissing;

        Walk(LongConsumer progress, BooleanSupplier cancelled) {
            this.progress = progress;
            this.cancelled = cancelled;
        }

        void accept(AuditDeliverer.Chained row) {
            if (last.isPresent() && row.seq() == last.get().seq()) {
                // 같은 순번이 또 왔다. 같은 내용이면 at-least-once 중복이고, 다르면 누가 끼워 넣었다.
                if (!sameContent(row, last.get())) {
                    mismatch(row.seq());
                }
                return;
            }
            if (last.isEmpty()) {
                firstSeq = OptionalLong.of(row.seq());
                checkHead(row);
            } else if (row.seq() == last.get().seq() + 1) {
                if (!row.previousHash().equals(last.get().hash())) {
                    mismatch(row.seq());
                }
            } else {
                // 순번이 건너뛰었다. 사이가 빠졌으므로 이음새는 볼 수 없다 — 빠짐으로 알린다.
                addMissing(last.get().seq() + 1, row.seq() - 1);
            }
            if (!HashChain.next(row.previousHash(), row.seq(), row.event()).equals(row.hash())) {
                mismatch(row.seq());
            }
            last = Optional.of(row);
            checked++;
            if (checked % PROGRESS_EVERY == 0) {
                progress.accept(checked);
                if (cancelled.getAsBoolean()) {
                    throw new Cancelled();
                }
            }
        }

        /**
         * 빈 범위: 범위 앞 마지막 기록({@code before}, 없으면 0) 다음 순번이 있어야 하고 그 기록이 앞과 이어져야 한다. 그 사이에 없는
         * 순번은 빠짐이다. 전달된 마지막 순번 뒤는 아직 없는 것이 맞다.
         */
        void checkGap(long before) {
            long delivered = deliveredSeq.getAsLong();
            if (before >= delivered) {
                return;
            }
            OptionalLong next = store.nextSeq(before);
            long cutSeq = checkpoint.get().map(AuditCheckpoints.Checkpoint::seq).orElse(0L);
            long gapEnd = next.isPresent() ? next.getAsLong() - 1 : delivered;
            long gapStart = Math.max(before + 1, cutSeq + 1);
            if (gapStart <= gapEnd) {
                addMissing(gapStart, gapEnd);
            }
            // 바로 앞(또는 보관 기간으로 잘린 자리)과 붙어 있으면 이음새를 본다. 사이가 빠졌으면 위에서 빠짐으로 알렸다.
            if (next.isPresent() && next.getAsLong() - 1 <= Math.max(before, cutSeq)) {
                store.bySeq(next.getAsLong()).ifPresent(this::checkHead);
            }
        }

        /** 범위 첫 기록을 범위 밖의 앞 기록과 잇는다. */
        private void checkHead(AuditDeliverer.Chained first) {
            if (first.seq() == 1) {
                if (!first.previousHash().equals(HashChain.GENESIS)) {
                    mismatch(first.seq());
                }
                return;
            }
            Optional<AuditDeliverer.Chained> previous = store.bySeq(first.seq() - 1);
            if (previous.isPresent()) {
                if (!previous.get().hash().equals(first.previousHash())) {
                    mismatch(first.seq());
                }
                return;
            }
            // 앞 기록이 없다. 보관 기간으로 지워진 범위 안이면 빠짐이 아니다.
            Optional<AuditCheckpoints.Checkpoint> cut = checkpoint.get();
            long cutSeq = cut.map(AuditCheckpoints.Checkpoint::seq).orElse(0L);
            if (first.seq() - 1 <= cutSeq) {
                retentionCut = OptionalLong.of(first.seq() - 1);
                if (first.seq() - 1 == cutSeq && !cut.orElseThrow().hash().equals(first.previousHash())) {
                    // 잘린 바로 다음인데 체크포인트의 해시와 다르다 — 잘린 자리를 누가 바꿨다.
                    mismatch(first.seq());
                }
                return;
            }
            addMissing(cutSeq + 1, first.seq() - 1);
        }

        /** 범위 뒤: 전달된 마지막 순번까지는 다음 기록이 있어야 한다(끝을 지우는 것도 드러나게). */
        void checkTail() {
            if (last.isEmpty()) {
                return;
            }
            long tail = last.get().seq();
            if (tail >= deliveredSeq.getAsLong()) {
                return;
            }
            Optional<AuditDeliverer.Chained> next = store.bySeq(tail + 1);
            if (next.isEmpty()) {
                addMissing(tail + 1, tail + 1);
            } else if (!next.get().previousHash().equals(last.get().hash())) {
                mismatch(tail + 1);
            }
        }

        void mismatch(long seq) {
            if (firstMismatch.isEmpty() || seq < firstMismatch.getAsLong()) {
                firstMismatch = OptionalLong.of(seq);
            }
        }

        private void addMissing(long fromSeq, long toSeq) {
            anyMissing = true;
            for (long seq = fromSeq; seq <= toSeq && missing.size() < MAX_MISSING; seq++) {
                missing.add(seq);
            }
        }

        Result result(boolean wasCancelled) {
            Status status = firstMismatch.isPresent() ? Status.BROKEN : anyMissing ? Status.MISSING : Status.INTACT;
            OptionalLong lastSeq = last.isPresent() ? OptionalLong.of(last.get().seq()) : OptionalLong.empty();
            return new Result(status, checked, firstSeq, lastSeq, firstMismatch, missing, retentionCut, wasCancelled);
        }
    }

    private static boolean sameContent(AuditDeliverer.Chained a, AuditDeliverer.Chained b) {
        return a.hash().equals(b.hash()) && a.previousHash().equals(b.previousHash())
                && HashChain.canonical(a.seq(), a.event()).equals(HashChain.canonical(b.seq(), b.event()));
    }
}
