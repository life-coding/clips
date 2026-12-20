package dev.clipsplatform.data.query.export;

import java.time.Duration;

/**
 * 내보내기 상한과 보관 (SS-D16·SS-D18).
 *
 * <p><b>상한은 크기 하나다.</b> 건수 상한을 두지 않는다 — 줄 길이가 장비마다 10배 넘게 달라서, 건수로는
 * 디스크도 메모리도 예측하지 못한다. 10만 건이 50 MB일 수도 5 GB일 수도 있다.
 *
 * @param maxBytes 파일 크기 상한. 넘으면 거기서 끊고 {@code partially_succeeded}로 둔다
 * @param keep 결과 파일 보관 기간
 * @param maxConcurrent 동시에 돌릴 내보내기 수
 */
public record ExportLimits(long maxBytes, Duration keep, int maxConcurrent) {

    /** 1 GiB (SS-D16, 사용자 결정 2026-12-19). */
    public static final long DEFAULT_MAX_BYTES = 1024L * 1024L * 1024L;

    /**
     * 7일 (SS-D18).
     *
     * <p>격리분(IC-D1)과 **같은 값**이다 — 운영자가 외울 보관 기간을 늘리지 않는다.
     */
    public static final Duration DEFAULT_KEEP = Duration.ofDays(7);

    /**
     * 동시 2개.
     *
     * <p>왜 낮은가: 하나가 최대 1 GiB를 만든다. 상한이 없으면 열 개가 동시에 돌아 10 GiB를 쓰고 디스크가 찬다
     * (ADR-0007 §결정 3이 종류별 상한을 두라고 한 이유다).
     */
    public static final int DEFAULT_MAX_CONCURRENT = 2;

    public ExportLimits {
        if (maxBytes < 1) {
            throw new IllegalArgumentException("크기 상한은 1 이상이다: " + maxBytes);
        }
        if (keep == null || keep.isNegative() || keep.isZero()) {
            throw new IllegalArgumentException("보관 기간은 양수다: " + keep);
        }
        if (maxConcurrent < 1) {
            throw new IllegalArgumentException("동시 실행 상한은 1 이상이다: " + maxConcurrent);
        }
    }

    /** 명세가 정한 기본값. */
    public static ExportLimits defaults() {
        return new ExportLimits(DEFAULT_MAX_BYTES, DEFAULT_KEEP, DEFAULT_MAX_CONCURRENT);
    }
}
