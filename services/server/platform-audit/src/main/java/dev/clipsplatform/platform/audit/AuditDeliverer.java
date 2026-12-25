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
 * {@link AuditOutbox#lockProgress}가 진행 행을 잠근다. 전달기가 둘이면 같은 이벤트를 둘 다 보내고
 * <b>해시체인이 갈라진다</b>. 잠금이 그것을 막는다 — server가 여러 대여도 한 번에 하나만 전달한다.
 *
 * <h2>중복보다 유실을 더 막는다</h2>
 *
 * 보낸 뒤 진행 위치를 적기 전에 죽으면 같은 이벤트를 다시 보낸다. 본체 쪽이 {@code event_id}로 거른다
 * (at-least-once). 반대로 하면(먼저 적고 보내기) 유실이 생기는데, <b>감사에서 유실은 중복보다 나쁘다</b> —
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
     * @param seq 순번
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
     * @return 옮긴 개수. 0이면 보낼 것이 없었다
     */
    public int deliverOnce() {
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            try {
                // 진행 행을 잠가 전달기를 한 줄로 세운다. 다른 전달기는 여기서 기다린다.
                AuditOutbox.Progress progress = AuditOutbox.lockProgress(tx);
                List<AuditOutbox.Pending> pending = AuditOutbox.unsent(tx, progress.deliveredSeq(), BATCH);
                if (pending.isEmpty()) {
                    tx.rollback();
                    return 0;
                }

                List<Chained> chained = chain(progress.lastHash(), pending);
                Chained last = chained.get(chained.size() - 1);

                // 먼저 본체에 넣고, 성공해야 진행 위치를 적는다. 순서를 뒤집으면 유실이 생긴다(위 주석).
                //
                // 본체 쓰기 실패는 **DB 실패와 다르게 다룬다.** 본체(ClickHouse)가 잠깐 아픈 것은 흔한 일이고
                // 다음 주기에 다시 보내면 된다 — 전달기를 죽이면 그 뒤 모든 감사가 멈춘다. 그래서 여기만
                // 따로 감싼다. RuntimeException도 여기서 잡아야 한다(구현이 비검사 예외를 던질 수 있다).
                try {
                    writer.write(chained);
                } catch (Exception e) {
                    tx.rollback();
                    LOG.log(Level.WARNING, "감사 본체 쓰기 실패 — 다음 주기에 다시 보낸다", e);
                    return 0;
                }

                AuditOutbox.saveProgress(tx, last.seq(), last.hash());
                AuditOutbox.deleteDelivered(tx, last.seq());
                tx.commit();
                return chained.size();
            } catch (SQLException | RuntimeException e) {
                // 아웃박스 쪽(PostgreSQL) 실패다. 이것은 삼키지 않는다 — 감사를 아예 못 쓰는 상태이고
                // 조용히 0을 돌려주면 운영자가 멈춘 줄 모른다.
                tx.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new AuditStorageException("감사 전달", e);
        }
    }

    /** 앞의 해시에서 시작해 묶음 전체의 체인을 잇는다. */
    private static List<Chained> chain(String lastHash, List<AuditOutbox.Pending> pending) {
        List<Chained> chained = new java.util.ArrayList<>(pending.size());
        String previous = lastHash;
        for (AuditOutbox.Pending item : pending) {
            String hash = HashChain.next(previous, item.seq(), item.event());
            chained.add(new Chained(item.seq(), item.event(), hash, previous));
            previous = hash;
        }
        return chained;
    }
}
