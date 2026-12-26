package dev.clipsplatform.platform.audit;

// 아웃박스를 읽어 본체 저장소로 보낸다 (ADR-0006 §결정 3·4).

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * 아웃박스를 비우는 전달기.
 *
 * <h2>왜 전달기가 따로 있나</h2>
 *
 * 감사 본체는 ClickHouse다(ADR-0006 §결정 4) — 트랜잭션이 없고 삽입이 비동기다. 그래서 변경 트랜잭션 안에서
 * 직접 넣을 수 없다. PostgreSQL 아웃박스에 트랜잭션으로 넣고, 전달기가 따로 옮긴다.
 *
 * <h2>한 번에 하나만 돈다</h2>
 *
 * {@link AuditOutbox#lockProgress}가 진행 행을 잠근다. 체인 순번은 이 잠금 아래에서만 매긴다 — 전달기가 둘이어도 순번이
 * 갈라지지 않는다. 배정을 커밋한 뒤 본체에 쓰는 사이에는 잠금을 놓으므로 두 전달기가 같은 배정을 함께 보낼 수 있다 — 같은
 * 순번·같은 해시라 본체에서 같은 행이 둘일 뿐이다.
 *
 * <h2>중복보다 유실을 더 막는다</h2>
 *
 * 보낸 뒤 진행 위치를 적기 전에 죽으면 같은 배정(같은 순번·해시)을 다시 보낸다. 본체에는 똑같은 행이 둘 남고 조회·검사가
 * 한 번으로 본다(at-least-once). 반대로 하면(먼저 적고 보내기) 유실이 생기는데, <b>감사에서 유실은 중복보다 나쁘다</b> —
 * 중복은 걸러낼 수 있지만 없는 기록은 만들 수 없다.
 */
public final class AuditDeliverer {

    private static final Logger LOG = Logger.getLogger(AuditDeliverer.class.getName());

    /** 한 번에 옮기는 최대 개수. 트랜잭션을 짧게 유지해 진행 행 잠금을 오래 쥐지 않는다. */
    private static final int BATCH = 500;

    private final DataSource dataSource;
    private final AuditWriter writer;

    /** 감사 본체를 받는 곳. ClickHouse 구현은 bootstrap({@code ClickHouseAuditStore}, 작업 P4)이 꽂는다 — {@link AuditStore}. */
    @FunctionalInterface
    public interface AuditWriter {

        /**
         * 이벤트 묶음을 본체에 넣는다.
         *
         * <p><b>멱등해야 한다</b> — 같은 {@code event_id}가 두 번 와도 한 번만 남겨야 한다(위 at-least-once).
         *
         * @param events 순번 순으로 정렬된 묶음. 각 항목에 계산된 해시가 붙어 있다
         * @throws Exception 넣기 실패. 전달기가 진행 위치를 적지 않고 다음 주기에 다시 시도한다
         */
        void write(List<Chained> events) throws Exception;
    }

    /**
     * 해시가 붙은 이벤트.
     *
     * @param seq 체인 순번(전달기가 빈틈 없이 매긴 것, 본체 {@code seq}). 아웃박스 순번이 아니다
     * @param event 이벤트
     * @param hash 이 이벤트까지의 체인 해시
     * @param previousHash 앞의 해시. 본체에 함께 넣어야 검증할 수 있다
     */
    public record Chained(long seq, AuditEvent event, String hash, String previousHash) {
    }

    public AuditDeliverer(DataSource dataSource, AuditWriter writer) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
        this.writer = java.util.Objects.requireNonNull(writer, "writer");
    }

    /**
     * 한 묶음을 옮긴다.
     *
     * <p>세 단계다. ① 진행 행을 잠그고 체인 순번·해시를 아웃박스에 배정해 <b>커밋</b>한다(이미 배정된 것이 남아 있으면 그것을 다시
     * 보낸다) ② 본체에 넣는다 ③ 진행 위치를 적고 지운다. ①을 먼저 커밋하는 이유: ②와 ③ 사이에 죽어 다시 보낼 때 같은 순번에 같은
     * 이벤트가 나가야 한다(V5 마이그레이션 주석).
     *
     * @return 옮긴 개수. 0이면 보낼 것이 없었거나 본체 쓰기가 실패했다
     */
    public int deliverOnce() {
        List<Chained> chained = claim();
        if (chained.isEmpty()) {
            return 0;
        }
        // 본체 쓰기 실패는 **DB 실패와 다르게 다룬다.** 본체(ClickHouse)가 잠깐 아픈 것은 흔한 일이고 다음 주기에 같은 배정을
        // 다시 보내면 된다 — 전달기를 죽이면 그 뒤 모든 감사가 멈춘다. RuntimeException도 잡는다(구현이 비검사 예외를 던질 수 있다).
        try {
            writer.write(chained);
        } catch (Exception e) {
            LOG.log(Level.WARNING, "감사 본체 쓰기 실패 — 다음 주기에 다시 보낸다", e);
            return 0;
        }
        confirm(chained.get(chained.size() - 1));
        return chained.size();
    }

    /** ① 보낼 묶음: 배정됐는데 확인 못 한 것, 없으면 새로 배정한 것. 아웃박스(PostgreSQL) 실패는 삼키지 않는다. */
    private List<Chained> claim() {
        return inTransaction(tx -> {
            // 진행 행을 잠가 전달기를 한 줄로 세운다. 다른 전달기는 여기서 기다린다.
            AuditOutbox.Progress progress = AuditOutbox.lockProgress(tx);
            List<Chained> assigned = AuditOutbox.assigned(tx);
            if (!assigned.isEmpty()) {
                return assigned;
            }
            List<AuditOutbox.Pending> pending = AuditOutbox.unassigned(tx, BATCH);
            List<Chained> chained = chain(progress.deliveredSeq(), progress.lastHash(), pending);
            for (int i = 0; i < chained.size(); i++) {
                if (AuditOutbox.assign(tx, pending.get(i).seq(), chained.get(i)) != 1) {
                    throw new AuditStorageException("아웃박스 행에 체인 순번을 적지 못했다");
                }
            }
            return chained;
        });
    }

    /** ③ 본체에 넣은 끝을 적고 지운다. 다른 전달기가 먼저 적었으면(같은 묶음을 함께 보냈다) 뒤로 물리지 않는다. */
    private void confirm(Chained last) {
        inTransaction(tx -> {
            AuditOutbox.Progress progress = AuditOutbox.lockProgress(tx);
            if (progress.deliveredSeq() < last.seq()) {
                AuditOutbox.saveProgress(tx, last.seq(), last.hash());
            }
            AuditOutbox.deleteDelivered(tx, last.seq());
            return null;
        });
    }

    @FunctionalInterface
    private interface TxWork<T> {
        T run(Connection tx) throws SQLException;
    }

    private <T> T inTransaction(TxWork<T> work) {
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            try {
                T result = work.run(tx);
                tx.commit();
                return result;
            } catch (SQLException | RuntimeException e) {
                // 아웃박스 쪽(PostgreSQL) 실패다. 삼키지 않는다 — 감사를 아예 못 쓰는 상태이고, 조용히 0을 돌려주면 운영자가 멈춘 줄 모른다.
                tx.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new AuditStorageException("감사 전달", e);
        }
    }

    /** 진행 위치 다음 순번부터 빈틈 없이 매기고, 앞의 해시에서 시작해 체인을 잇는다. */
    private static List<Chained> chain(long deliveredSeq, String lastHash, List<AuditOutbox.Pending> pending) {
        List<Chained> chained = new java.util.ArrayList<>(pending.size());
        String previous = lastHash;
        long seq = deliveredSeq;
        for (AuditOutbox.Pending item : pending) {
            seq++;
            String hash = HashChain.next(previous, seq, item.event());
            chained.add(new Chained(seq, item.event(), hash, previous));
            previous = hash;
        }
        return chained;
    }
}
