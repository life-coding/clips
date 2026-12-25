package dev.clipsplatform.data.alerting;

// 설정 백업 범위 "alerting" — 사용자 알람 룰·기본 룰 덮어쓰기·유지보수 창·알림 채널 (docs/spec/operations.md §4.6.1).
// 채널 비밀 값(SMTP 비밀번호·Webhook 서명 키, SecretBox)은 백업에 풀어 넣고 복원 때 새 장비 키로 다시 잠근다(§4.6.3, OP-R16).
// 담지 않는 것: 알람·활동·통지 기록, 발동 멱등 표, 장비 끊김 기준선 — 기계 상태다.

import dev.clipsplatform.platform.backup.BackupSection;
import dev.clipsplatform.platform.backup.BackupTable;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;

/** 상태가 없다. */
public final class AlertingBackupSection implements BackupSection {

    @Override
    public String name() {
        return "alerting";
    }

    @Override
    public String historyTable() {
        return AlertingSchema.SCHEMA + "." + AlertingSchema.HISTORY_TABLE;
    }

    @Override
    public List<BackupTable> tables() {
        return List.of(BackupTable.of("data.alert_rule"), BackupTable.of("data.alert_rule_override"),
                BackupTable.of("data.maintenance_window"), BackupTable.withSecrets("data.notification_channel", "secrets"));
    }

    @Override
    public List<String> sequences() {
        // 사용자 룰 ID 번호(user.<번호>) — 지운 룰 번호를 다시 쓰지 않는다(alerting.yaml AlertRuleId).
        return List.of("data.alert_rule_user_seq");
    }

    @Override
    public void afterRestore(Connection tx) throws SQLException {
        // 룰이 통째로 바뀌었다 — realtime이 새 룰 스냅샷을 받게 리비전을 올린다(커밋 때 NOTIFY).
        Rules.bumpRevision(tx);
    }
}
