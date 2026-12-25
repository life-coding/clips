package dev.clipsplatform.platform.backup;

// 백업에 담는 표 하나와 그 표의 비밀 칸(장비 키로 잠근 값 — operations.md §4.6.3).

import java.util.Set;

/**
 * @param name {@code <스키마>.<표>}
 * @param secretColumns 장비 키({@link SecretCodec})로 잠근 칸. 백업에는 풀어서(평문, 파일 전체가 백업 암호로 잠긴다), 복원 때는
 *        새 장비 키로 다시 잠근다(OP-R16)
 */
public record BackupTable(String name, Set<String> secretColumns) {

    public BackupTable {
        if (name == null || !BackupSection.QUALIFIED.matcher(name).matches()) {
            throw new IllegalArgumentException("표 이름은 <스키마>.<표> 소문자 식별자다: " + name);
        }
        secretColumns = Set.copyOf(secretColumns);
    }

    /** 비밀 칸이 없는 표. */
    public static BackupTable of(String name) {
        return new BackupTable(name, Set.of());
    }

    /** 비밀 칸이 있는 표. */
    public static BackupTable withSecrets(String name, String... secretColumns) {
        return new BackupTable(name, Set.of(secretColumns));
    }
}
