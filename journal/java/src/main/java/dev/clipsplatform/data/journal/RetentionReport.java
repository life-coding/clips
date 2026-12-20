package dev.clipsplatform.data.journal;

import java.util.List;

/**
 * 보관 한 번의 결과. Go {@code journal.RetentionReport}와 같다.
 *
 * @param spilled spill한 세그먼트의 {@code base_offset}
 * @param deleted 일반 삭제한 세그먼트
 * @param forceDeleted 강제 삭제한 세그먼트(유실이 있었을 수 있다)
 * @param primaryUsedBytes primary 사용량
 * @param primaryCapacityBytes primary 한도(0이면 모름)
 * @param spillUsedBytes spill 사용량
 * @param spillCapacityBytes spill 한도(0이면 모름 또는 spill 없음)
 */
public record RetentionReport(
        List<Long> spilled,
        List<Long> deleted,
        List<Long> forceDeleted,
        long primaryUsedBytes,
        long primaryCapacityBytes,
        long spillUsedBytes,
        long spillCapacityBytes) {

    /** 목록을 복사해 불변으로 둔다. */
    public RetentionReport {
        spilled = List.copyOf(spilled);
        deleted = List.copyOf(deleted);
        forceDeleted = List.copyOf(forceDeleted);
    }
}
