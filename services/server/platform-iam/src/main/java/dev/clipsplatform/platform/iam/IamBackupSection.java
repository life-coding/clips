package dev.clipsplatform.platform.iam;

// 설정 백업 범위 "iam" — 계정·비밀번호 이력·보안 정책 (docs/spec/operations.md §4.6.1, OP-R16 "계정은 그대로 넘어오고 모든 세션은 끊긴다").
// 비밀번호는 해시 그대로 옮긴다(PBKDF2, 풀 수 없다). 세션은 담지 않고 복원 때 비운다 — 세션이 계정을 가리켜 지우기를 막기도 한다.

import dev.clipsplatform.platform.backup.BackupSection;
import dev.clipsplatform.platform.backup.BackupTable;
import java.util.List;

/** 상태가 없다. */
public final class IamBackupSection implements BackupSection {

    @Override
    public String name() {
        return "iam";
    }

    @Override
    public String historyTable() {
        // platform 스키마의 이력 표는 작업·감사·계정이 나눠 쓴다(판 번호 한 줄). 그 표의 판을 이 범위의 판으로 본다.
        return "platform.schema_history";
    }

    @Override
    public List<BackupTable> tables() {
        return List.of(BackupTable.of("platform.user_account"), BackupTable.of("platform.password_history"),
                BackupTable.of("platform.security_settings"));
    }

    @Override
    public List<String> clearBeforeRestore() {
        // 복원 뒤 모든 세션을 끊는다(OP-R16). 떠 있는 server의 세션 캐시는 IamService.REVALIDATE_AFTER 안에 DB를 다시 읽어 버린다.
        return List.of("platform.session");
    }
}
