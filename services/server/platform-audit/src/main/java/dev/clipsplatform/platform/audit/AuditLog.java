package dev.clipsplatform.platform.audit;

// 감사 기록의 입구 (ADR-0006). HTTP·JSON을 모른다.

import java.security.SecureRandom;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Base64;
import javax.sql.DataSource;

/**
 * 감사 이벤트를 남긴다.
 *
 * <h2>쓰기와 읽기가 다른 길을 탄다 (ADR-0006 §결정 3)</h2>
 *
 * <table>
 *   <caption>경로 구분</caption>
 *   <tr><th>종류</th><th>예</th><th>길</th></tr>
 *   <tr><td>쓰기</td><td>설정·권한·장비 변경, 작업 생성·취소</td>
 *       <td>{@link #recordInTransaction} — <b>변경과 같은 트랜잭션</b></td></tr>
 *   <tr><td>읽기</td><td>검색, 내보내기, 마스킹 해제, 감사 조회</td>
 *       <td>{@link #record} — 아웃박스를 거치지 않는다</td></tr>
 * </table>
 *
 * <p>읽기를 아웃박스에 넣지 않는 이유: 검색은 초당 여러 번 일어날 수 있고, <b>유실돼도 변경이 남지 않는다.</b>
 * 쓰기는 "변경은 남았는데 감사는 없다"가 생기면 안 되므로 트랜잭션에 묶는다.
 *
 * <p>지금은 둘 다 아웃박스에 넣는다 — 읽기 전용 빠른 길(스트림 직행)은 ingest event 스트림이 설 때 붙인다.
 * 그 전까지 읽기도 아웃박스를 거치지만, <b>같은 트랜잭션을 요구하지는 않는다.</b>
 */
public final class AuditLog {

    private final DataSource dataSource;
    private final SecureRandom random = new SecureRandom();

    /**
     * @param dataSource platform 스키마가 있는 DB. 마이그레이션은 {@link AuditSchema#migrate}로 먼저 한다
     */
    public AuditLog(DataSource dataSource) {
        this.dataSource = java.util.Objects.requireNonNull(dataSource, "dataSource");
    }

    /**
     * 변경과 <b>같은 트랜잭션</b>에 감사를 남긴다.
     *
     * <p>이것이 아웃박스의 요점이다 — 커밋되면 변경과 감사가 둘 다 남고, 되돌리면 둘 다 없다. 호출하는 쪽은
     * 자기 변경을 한 그 연결을 그대로 넘긴다.
     *
     * @param tx 변경을 한 트랜잭션
     * @param event 남길 이벤트
     * @return 매긴 순번
     * @throws AuditStorageException 쓰기 실패. <b>삼키지 않는다</b> — 감사를 못 쓰면 변경도 되돌아가야 한다
     */
    public long recordInTransaction(Connection tx, AuditEvent event) {
        try {
            return AuditOutbox.append(tx, event);
        } catch (SQLException e) {
            throw new AuditStorageException("감사 이벤트 기록", e);
        }
    }

    /**
     * 읽기 감사를 남긴다. 자기 트랜잭션을 연다.
     *
     * @param event 남길 이벤트
     * @return 매긴 순번
     */
    public long record(AuditEvent event) {
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            try {
                long seq = AuditOutbox.append(tx, event);
                tx.commit();
                return seq;
            } catch (SQLException | RuntimeException e) {
                tx.rollback();
                throw e;
            }
        } catch (SQLException e) {
            throw new AuditStorageException("감사 이벤트 기록", e);
        }
    }

    /**
     * 이벤트 ID를 만든다.
     *
     * <p>난수인 이유: 아웃박스의 {@code event_id}는 유니크라 중복 전달을 막는 열쇠인데, 순번을 쓰면
     * 서버가 여럿일 때 충돌한다.
     */
    public String newEventId() {
        byte[] bytes = new byte[16];
        random.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /**
     * 적체 상태(작업 P5, AC-R21): 아직 본체에 못 넣은 수와 그중 가장 오래된 것의 시각.
     *
     * @param pending 아직 전달되지 않은 수
     * @param oldestPendingAt 그중 가장 오래된 것이 일어난 시각. 없으면 빈 값
     */
    public record Backlog(long pending, java.util.Optional<java.time.Instant> oldestPendingAt) {
    }

    /** 적체 상태. 잠금을 잡지 않는다 — 전달기와 겨루지 않는 읽기 하나다(값은 그 순간의 근사다). */
    public Backlog backlogStatus() {
        try (Connection connection = dataSource.getConnection()) {
            return AuditOutbox.backlogStatus(connection);
        } catch (SQLException e) {
            throw new AuditStorageException("적체 상태 조회", e);
        }
    }

    /**
     * 아직 전달되지 않은 이벤트 수. 적체 감시용이다.
     *
     * <p><b>이 값이 계속 늘면 전달이 멈춘 것이다.</b> 감사는 멈춰도 변경은 계속되므로 조용히 쌓인다 —
     * 모니터링이 이 값을 봐야 한다(MO 쪽 후속).
     */
    public long backlog() {
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            AuditOutbox.Progress progress = AuditOutbox.lockProgress(tx);
            long backlog = AuditOutbox.backlog(tx, progress.deliveredSeq());
            tx.rollback();
            return backlog;
        } catch (SQLException e) {
            throw new AuditStorageException("적체 조회", e);
        }
    }
}
