package dev.clipsplatform.data.journal;

/**
 * writer가 아는 지표 값. Go {@code journal.WriterMetrics}와 같은 필드다 ({@code journal/go/metrics.go}).
 * 지표 이름({@code data.journal.*})과 내보내기(/internal/metrics)는 ingest가 정한다 — journal은 값만 준다.
 *
 * @param stream 스트림 이름
 * @param headNextOffset 지속되어 공개된 다음 레코드 offset
 * @param nextOffset 부여 예정 offset. {@code headNextOffset}과의 차이가 아직 commit되지 않은 레코드 수다
 * @param appendedRecordsTotal append한 레코드 수
 * @param appendedBytesTotal 압축 <b>전</b> 바이트(프레이밍 포함)
 * @param compressedBytesTotal 블록 payload 바이트(압축 후)
 * @param segmentsDeletedTotal 일반 삭제한 세그먼트 수
 * @param segmentsForceDeletedTotal 강제 삭제한 세그먼트 수
 * @param spillEventsTotal spill한 세그먼트 수
 * @param spillBytesTotal spill한 바이트
 */
public record WriterMetrics(
        String stream,
        long headNextOffset,
        long nextOffset,
        long appendedRecordsTotal,
        long appendedBytesTotal,
        long compressedBytesTotal,
        long segmentsDeletedTotal,
        long segmentsForceDeletedTotal,
        long spillEventsTotal,
        long spillBytesTotal) {

    /** 압축 전/후 비율. 압축한 블록이 없으면 0. */
    public double compressionRatio() {
        return compressedBytesTotal == 0 ? 0 : (double) appendedBytesTotal / compressedBytesTotal;
    }
}
