package dev.clipsplatform.data.forwarding;

// 이 모듈의 트랜잭션 틀. 실패는 ForwardingStorageException(503)으로, 거절은 그대로 올린다.

import java.sql.Connection;
import java.sql.SQLException;
import javax.sql.DataSource;

/** 트랜잭션 도우미. 상태가 없다. */
final class Store {

    private Store() {
    }

    /** 쓰기 일(거절할 수 있다). */
    @FunctionalInterface
    interface Work<T> {
        T run(Connection tx) throws SQLException, ForwardRejection;
    }

    /** 거절 없는 일. */
    @FunctionalInterface
    interface PlainWork<T> {
        T run(Connection tx) throws SQLException;
    }

    /** 읽기 전용 REPEATABLE READ — 스냅샷의 규칙과 리비전이 같은 시점이 되게. */
    static <T> T read(DataSource dataSource, String what, PlainWork<T> work) {
        try (Connection tx = dataSource.getConnection()) {
            tx.setReadOnly(true);
            tx.setTransactionIsolation(Connection.TRANSACTION_REPEATABLE_READ);
            tx.setAutoCommit(false);
            try {
                T value = work.run(tx);
                tx.commit();
                return value;
            } catch (SQLException | RuntimeException e) {
                rollback(tx, e);
                throw e;
            }
        } catch (SQLException e) {
            throw new ForwardingStorageException(what, e);
        }
    }

    static <T> T write(DataSource dataSource, String what, PlainWork<T> work) {
        try {
            return change(dataSource, what, work::run);
        } catch (ForwardRejection e) {
            // PlainWork는 거절을 던지지 않는다. 오면 프로그래머 실수다.
            throw new IllegalStateException("거절 없는 쓰기가 거절했다", e);
        }
    }

    static <T> T change(DataSource dataSource, String what, Work<T> work) throws ForwardRejection {
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            try {
                T value = work.run(tx);
                tx.commit();
                return value;
            } catch (SQLException | ForwardRejection | RuntimeException e) {
                rollback(tx, e);
                throw e;
            }
        } catch (SQLException e) {
            throw new ForwardingStorageException(what, e);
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
