package dev.clipsplatform.data.forwarding;

// 설정 백업 범위 "forwarding" — 전송 규칙 (docs/spec/operations.md §4.6.1). 전송 TLS 클라이언트 개인 키(client_key, SecretBox — FW-D9)는
// 백업에 풀어 넣고 복원 때 새 장비 키로 다시 잠근다(§4.6.3).

import dev.clipsplatform.platform.backup.BackupSection;
import dev.clipsplatform.platform.backup.BackupTable;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;

/** 상태가 없다. */
public final class ForwardingBackupSection implements BackupSection {

    @Override
    public String name() {
        return "forwarding";
    }

    @Override
    public String historyTable() {
        return ForwardingSchema.SCHEMA + "." + ForwardingSchema.HISTORY_TABLE;
    }

    @Override
    public List<BackupTable> tables() {
        return List.of(BackupTable.withSecrets("data.forward_rule", "client_key"));
    }

    @Override
    public List<String> sequences() {
        return List.of("data.forward_rule_id_seq");
    }

    /**
     * 전송 리비전을 올리고(FW-D7, 커밋 때 NOTIFY) 이름 표 digest를 비운다 — 장비 대장도 바뀌었을 수 있어 이름 표 반영(NamesSync)이 다시
     * 계산하게. 머리 행이 없으면(전송 모듈이 한 번도 뜨지 않았다) 할 일이 없다.
     */
    @Override
    public void afterRestore(Connection tx) throws SQLException {
        Long revision = null;
        try (PreparedStatement statement = tx.prepareStatement("UPDATE data.forward_revision_head SET revision = revision + 1,"
                + " updated_at = now(), names_digest = NULL WHERE singleton RETURNING revision");
                ResultSet rows = statement.executeQuery()) {
            if (rows.next()) {
                revision = rows.getLong(1);
            }
        }
        if (revision == null) {
            return;
        }
        try (PreparedStatement statement = tx.prepareStatement("SELECT pg_notify(?, ?)")) {
            statement.setString(1, ForwardRevisions.CHANNEL);
            statement.setString(2, Long.toString(revision));
            statement.execute();
        }
    }
}
