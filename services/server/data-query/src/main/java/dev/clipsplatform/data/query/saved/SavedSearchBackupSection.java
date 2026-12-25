package dev.clipsplatform.data.query.saved;

// 설정 백업 범위 "saved-search" — 저장된 검색(작업 J42 후속, lead 결정 2026-12-26: OP2 범위에 넣는다, docs/spec/operations.md §4.6.1).
// 개인·공유 검색 모두 담는다. 주인 ID는 계정 범위(iam)와 같은 백업에서 함께 옮겨지므로 그대로 둔다.

import dev.clipsplatform.platform.backup.BackupSection;
import dev.clipsplatform.platform.backup.BackupTable;
import java.util.List;

/** 상태가 없다. */
public final class SavedSearchBackupSection implements BackupSection {

    /** 범위 이름. 판이 올라도 바꾸지 않는다 — 옛 백업이 이 이름으로 찾아온다. */
    static final String NAME = "saved-search";

    @Override
    public String name() {
        return NAME;
    }

    @Override
    public String historyTable() {
        return JdbcSavedSearchStore.SCHEMA + "." + JdbcSavedSearchStore.HISTORY_TABLE;
    }

    @Override
    public List<BackupTable> tables() {
        // 외래 키·비밀 칸이 없는 표 하나다(V1__saved_search.sql).
        return List.of(BackupTable.of(JdbcSavedSearchStore.SCHEMA + ".saved_search"));
    }
}
