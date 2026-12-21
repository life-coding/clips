package dev.clipsplatform.data.alerting;

// 이 모듈의 트랜잭션 틀. 실패하면 되돌리고, 저장소 실패는 AlertingStorageException(API 503)으로 바꾼다.

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;

/** 트랜잭션 도우미. 상태가 없다. */
final class Tx {

    private Tx() {
    }

    /** 트랜잭션 안의 일. 거절하면 되돌린다. */
    @FunctionalInterface
    interface Work<T> {
        T run(Connection tx) throws SQLException, Rejection;
    }

    /** 거절이 없는 일. */
    @FunctionalInterface
    interface PlainWork<T> {
        T run(Connection tx) throws SQLException;
    }

    /**
     * READ COMMITTED 트랜잭션. 같은 알람·같은 키의 경합은 행 잠금·권고 잠금으로 막는다(FiringIntake 주석).
     *
     * @throws Rejection 일이 거절했다(되돌렸다)
     * @throws AlertingStorageException DB 실패(되돌렸다)
     */
    static <T> T run(DataSource dataSource, String what, Work<T> work) throws Rejection {
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            try {
                T value = work.run(tx);
                tx.commit();
                return value;
            } catch (SQLException | Rejection | RuntimeException e) {
                rollback(tx, e);
                throw e;
            }
        } catch (SQLException e) {
            throw new AlertingStorageException(what, e);
        }
    }

    /** 거절이 없는 트랜잭션. */
    static <T> T plain(DataSource dataSource, String what, PlainWork<T> work) {
        try {
            return run(dataSource, what, work::run);
        } catch (Rejection e) {
            // PlainWork는 Rejection을 던질 수 없다(시그니처). 여기 오면 프로그래머 실수다.
            throw new IllegalStateException("거절이 없는 일이 거절했다", e);
        }
    }

    private static void rollback(Connection tx, Exception cause) {
        try {
            tx.rollback();
        } catch (SQLException e) {
            // 연결이 끊겼다. 원래 실패를 올리고 이것은 덧붙인다.
            cause.addSuppressed(e);
        }
    }
}
