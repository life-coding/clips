package dev.clipsplatform.app.visibility.report;

// 설정 백업 범위 "report" — 보고서 예약 (docs/spec/operations.md §4.6.1, OP2 할 일 2). 이력(report_run)과 파일은 담지 않는다 — 기계 상태다.

import dev.clipsplatform.platform.backup.BackupSection;
import dev.clipsplatform.platform.backup.BackupTable;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

/** 상태가 없다. */
public final class ReportBackupSection implements BackupSection {

    @Override
    public String name() {
        return "report";
    }

    @Override
    public String historyTable() {
        return ReportSchema.SCHEMA + "." + ReportSchema.HISTORY_TABLE;
    }

    @Override
    public List<BackupTable> tables() {
        return List.of(BackupTable.of("visibility.report_schedule"));
    }

    /** 예약이 가리키는 마지막 실행이 이 장비 이력에 없으면 지운다 — 화면이 없는 이력 줄을 열지 않게. */
    @Override
    public void afterRestore(Connection tx) throws SQLException {
        try (PreparedStatement statement = tx.prepareStatement("UPDATE visibility.report_schedule s SET last_run_id = NULL"
                + " WHERE last_run_id IS NOT NULL AND NOT EXISTS (SELECT 1 FROM visibility.report_run r WHERE r.id = s.last_run_id)")) {
            statement.executeUpdate();
        }
    }
}
