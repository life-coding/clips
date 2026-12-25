package dev.clipsplatform.platform.backup;

// 복원 재시도 기준: DB 교착 희생자(40P01)만 다시 한다 — 다른 실패(잠금 대기 초과·제약 위반·호환 안 됨)는 그대로 알린다.

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class RestoreRetryTest {

    private static BackupException storage(String state) {
        return new BackupException(BackupException.Kind.STORAGE, "복원 중 DB 실패", new SQLException("x", state));
    }

    @Test
    @DisplayName("교착(40P01)만 다시 한다")
    void onlyDeadlockIsRetryable() {
        assertTrue(Backups.retryable(storage("40P01")));
        assertFalse(Backups.retryable(storage("55P03")), "잠금 대기 초과");
        assertFalse(Backups.retryable(storage("23505")), "제약 위반");
        assertFalse(Backups.retryable(new BackupException(BackupException.Kind.INCOMPATIBLE, "판이 새롭다")));
    }
}
