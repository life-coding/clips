package dev.clipsplatform.platform.backup;

// 장비에 놓인 백업 하나의 목록 칸(spec/openapi/system.yaml `Backup`). 파일 옆 메타 파일(<id>.json)에 같은 값을 둔다.

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * @param origin 만든 것·올린 것
 * @param createdBy 만든(올린) 사람. 명령으로 만들었으면 빈 값
 * @param verified 이 장비가 만들었거나 암호로 열어 확인했다. 올리기만 했으면 {@code false} — 머리 값은 믿을 수 없다
 * @param sections 범위별 건수. 올리기만 했으면 비어 있다
 */
public record BackupInfo(String id, Origin origin, Instant createdAt, Instant storedAt, Optional<String> createdBy,
        String productVersion, int formatVersion, String deviceName, long sizeBytes, boolean verified,
        List<SectionCount> sections) {

    public BackupInfo {
        sections = List.copyOf(sections);
    }

    /** 출처(system.yaml {@code Backup.origin}). */
    public enum Origin {
        CREATED("created"),
        UPLOADED("uploaded");

        private final String wire;

        Origin(String wire) {
            this.wire = wire;
        }

        public String wire() {
            return wire;
        }

        static Optional<Origin> of(String wire) {
            for (Origin origin : values()) {
                if (origin.wire.equals(wire)) {
                    return Optional.of(origin);
                }
            }
            return Optional.empty();
        }
    }

    /** 범위 하나의 스키마 판과 표마다 행 수. */
    public record SectionCount(String name, long schemaVersion, List<TableCount> tables) {
        public SectionCount {
            tables = List.copyOf(tables);
        }
    }

    public record TableCount(String table, long rows) {
    }

    BackupInfo verifiedWith(List<SectionCount> counted) {
        return new BackupInfo(id, origin, createdAt, storedAt, createdBy, productVersion, formatVersion, deviceName,
                sizeBytes, true, counted);
    }
}
