package dev.clipsplatform.data.ingestconfig;

// 설정 백업 범위 "ingest-config" — 리스너·장비 유형·로그 유형(판·적용 기록·장비 고유 칸) (docs/spec/operations.md §4.6.1).
// 리비전 머리·리비전 기록은 담지 않는다 — 이 장비의 증가 순서를 지키려고(§4.5 "증가만"). 복원 끝에 리비전을 올려 ingest가 새 스냅샷을
// 받게 한다(OP-R16). 장비 대장(device 범위)도 같은 리비전을 쓴다 — 두 범위를 함께 복원해도 리비전은 한 번만 오르면 되지만,
// 장비 범위만 따로 복원하는 백업은 없다(범위 목록은 판마다 고정).

import dev.clipsplatform.platform.backup.BackupSection;
import dev.clipsplatform.platform.backup.BackupTable;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.List;

/** 상태가 없다(시계만 쥔다). */
public final class IngestConfigBackupSection implements BackupSection {

    /** 리비전 기록의 행위자. 복원은 사람이 했지만 리비전 줄은 시스템 일이다 — 누가 했는지는 감사(platform:backup:restore)에 있다. */
    static final String ACTOR = "system:restore";

    private final Clock clock;

    public IngestConfigBackupSection(Clock clock) {
        this.clock = clock;
    }

    @Override
    public String name() {
        return "ingest-config";
    }

    @Override
    public String historyTable() {
        return IngestConfigSchema.SCHEMA + "." + IngestConfigSchema.HISTORY_TABLE;
    }

    @Override
    public List<BackupTable> tables() {
        return List.of(BackupTable.of("data.listener"), BackupTable.of("data.device_type"), BackupTable.of("data.log_type"),
                BackupTable.of("data.log_type_version"), BackupTable.of("data.log_type_activation"),
                BackupTable.of("data.log_type_field"));
    }

    @Override
    public void afterRestore(Connection tx) throws SQLException {
        ConfigRevisions.recordRestore(tx, clock.instant(), ACTOR, "설정 복원(백업에서 장비·리스너·로그 유형을 통째로 바꿨다)");
    }
}
