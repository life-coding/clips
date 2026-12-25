package dev.clipsplatform.data.ingestconfig;

// 이 모듈의 트랜잭션 틀. 쓰기는 설정 잠금(ConfigChangeLog.lock)을 첫 문장으로 잡고, 커밋한 뒤 대기자를 깨운다
// (device-registry의 DeviceRegistry와 같은 순서 — 두 모듈의 쓰기가 같은 잠금으로 한 줄에 선다).

import dev.clipsplatform.device.registry.ConfigChangeLog;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.Optional;
import javax.sql.DataSource;

/** 트랜잭션 도우미. 상태가 없다. */
final class Tx {

    private Tx() {
    }

    /** 쓰기 일. */
    @FunctionalInterface
    interface Work<T> {
        Committed<T> run(Connection tx) throws SQLException, ConfigRejection;
    }

    /** 읽기 일. */
    @FunctionalInterface
    interface ReadWork<T> {
        T run(Connection tx) throws SQLException;
    }

    /**
     * 쓰기 결과와 그 리비전.
     *
     * @param value 돌려줄 값
     * @param revision 올린 리비전. 0이면 바꾼 것이 없다
     */
    record Committed<T>(T value, long revision) {
    }

    static <T> T read(DataSource dataSource, String what, ReadWork<T> work) {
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
            throw new ConfigStorageException(what, e);
        }
    }

    static <T> T write(DataSource dataSource, ConfigChangeLog changeLog, String what, Work<T> work)
            throws ConfigRejection {
        Committed<T> committed;
        try (Connection tx = dataSource.getConnection()) {
            tx.setAutoCommit(false);
            try {
                changeLog.lock(tx);
                committed = work.run(tx);
                // 걸어 둔 감사가 있으면 같은 트랜잭션에 넣는다(작업 P5, AC-N10). 감사를 못 쓰면 예외 → 아래에서 변경까지 되돌린다.
                dev.clipsplatform.platform.audit.TransactionAudit.beforeCommit(tx, committed.value());
                tx.commit();
            } catch (SQLException | ConfigRejection | RuntimeException e) {
                rollback(tx, e);
                throw e;
            }
        } catch (SQLException e) {
            throw new ConfigStorageException(what, e);
        }
        if (committed.revision() > 0) {
            changeLog.committed(committed.revision());
        }
        return committed.value();
    }

    static void setText(PreparedStatement statement, int index, Optional<String> value) throws SQLException {
        if (value.isPresent()) {
            statement.setString(index, value.get());
        } else {
            statement.setNull(index, Types.VARCHAR);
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
