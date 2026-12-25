package dev.clipsplatform.platform.backup;

// 복원 미리 보기·실행 결과(spec/openapi/system.yaml `RestoreReport`).

import java.time.Instant;
import java.util.List;

/**
 * @param apply 실행이었나(아니면 미리 보기)
 * @param compatible 판·범위·칸이 맞아 복원할 수 있다
 * @param problems 맞지 않는 까닭(사람이 읽는 한 줄씩)
 * @param referenceFiles 참고 사본 파일 이름(복원하지 않는다, OP-Q7)
 * @param secretsReencrypted 실행에서 새 장비 키로 다시 잠근 비밀 값 수
 * @param secretsMissing 만든 장비에서 이미 풀 수 없던 비밀 값 수
 * @param applied 실행이고 커밋까지 끝났다
 */
public record RestoreReport(boolean apply, String backupId, String productVersion, Instant createdAt, String deviceName,
        boolean compatible, List<String> problems, List<Section> sections, List<String> referenceFiles,
        long secretsReencrypted, long secretsMissing, boolean applied) {

    public RestoreReport {
        problems = List.copyOf(problems);
        sections = List.copyOf(sections);
        referenceFiles = List.copyOf(referenceFiles);
    }

    /**
     * @param currentSchemaVersion 이 장비의 판. 이 장비가 모르는 범위면 -1
     */
    public record Section(String name, long backupSchemaVersion, long currentSchemaVersion, List<Table> tables) {
        public Section {
            tables = List.copyOf(tables);
        }
    }

    /** @param currentRows 이 장비의 지금 행 수. 없는 표면 -1 */
    public record Table(String table, long backupRows, long currentRows) {
    }
}
