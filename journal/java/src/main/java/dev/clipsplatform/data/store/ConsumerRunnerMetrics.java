// 런너 지표. /internal/metrics로 내보내는 것은 런너를 띄운 프로세스의 몫이므로
// (spec/openapi/ops-metrics.yaml, store-writer.md §7) 여기서는 값을 읽는 API만 둔다.
// Go 쪽 journal/go/store/metrics.go의 RunnerMetrics와 같은 항목이다.
package dev.clipsplatform.data.store;

/**
 * 한 시점의 지표 사본. 카운터는 {@link ConsumerRunner#run()} 이후 누적이다.
 *
 * <p>ops-metrics.yaml의 자리: {@code stages[stage=store_insert]}는 {@code writeEps},
 * {@code lastBatchRecords}, {@code recordsWritten}, {@code recordsRejected}(errors_total),
 * {@code recordsSkipped}. {@code consumers[consumer=store]}는 {@code committedNextOffset},
 * {@code headNextOffset}, {@code lagRecords}, {@code lagSeconds}. {@code io.retention_delete_active}는
 * {@code retentionActive}.
 *
 * @param stream 스트림 이름
 * @param consumer 소비자 이름
 * @param state 런너 상태
 * @param lastError 마지막 실패의 메시지. 없으면 빈 문자열. 구현의 예외 메시지가 그대로 들어가므로
 *     구현은 비밀정보를 넣지 않는다
 * @param recordsRead reader에서 받은 레코드 수(건너뛴 것 포함)
 * @param recordsSkipped {@code FLAG_SKIP_STORE}로 거른 레코드 수
 * @param recordsWritten write·flush 결과 {@code written}의 합
 * @param recordsRejected PARTIAL의 {@code rejected} 합. 계속 늘면 콘텐츠(스키마) 문제다
 * @param decodeErrors CRC는 통과했는데 풀 수 없어 건너뛴 레코드 수. 0이 아니면 writer 쪽 결함이다
 * @param batches write가 OK·PARTIAL로 받은 배치 수(재시도는 세지 않는다)
 * @param lastBatchRecords 마지막으로 받은 배치의 레코드 수
 * @param writeEps 최근 1초 이상 구간의 저장 건수/초
 * @param retries 같은 write·flush를 다시 준 횟수
 * @param flushes flush 호출 수(종료 때 포함)
 * @param retentionRuns {@code applyRetention} 호출 수
 * @param retentionErrors 그중 실패 수
 * @param retentionDeletedRecords 지운 레코드 수의 합
 * @param retentionDeletedBytes 지운 바이트 수의 합
 * @param retentionActive 마지막 {@code applyRetention}이 {@code more=true}였는가 (§6.5)
 * @param committedNextOffset offset 파일에 커밋한 위치
 * @param headNextOffset 마지막으로 본 head의 {@code next_offset}
 * @param lagRecords {@code headNextOffset - committedNextOffset}
 * @param lagSeconds 마지막으로 커밋한 레코드의 {@code event_time}과 지금의 차이. 모르면 0
 */
public record ConsumerRunnerMetrics(
        String stream,
        String consumer,
        RunnerState state,
        String lastError,
        long recordsRead,
        long recordsSkipped,
        long recordsWritten,
        long recordsRejected,
        long decodeErrors,
        long batches,
        int lastBatchRecords,
        double writeEps,
        long retries,
        long flushes,
        long retentionRuns,
        long retentionErrors,
        long retentionDeletedRecords,
        long retentionDeletedBytes,
        boolean retentionActive,
        long committedNextOffset,
        long headNextOffset,
        long lagRecords,
        double lagSeconds) {

    /** 런너 상태. Go 쪽 {@code RunnerState}와 같은 값이다. */
    public enum RunnerState {
        /** {@code run()}을 부르기 전. */
        IDLE,
        /** 읽고 쓰는 중. */
        RUNNING,
        /** RETRY·예외를 받고 같은 호출을 다시 주려고 기다리는 중. */
        RETRYING,
        /**
         * 재시도 상한·계약 위반·Journal 오류로 <b>멈췄다.</b> offset은 진행하지 않았다. 운영자가 원인을
         * 고치고 다시 띄운다 (store-writer.md §5).
         */
        STOPPED,
        /** 요청을 받아 정상 종료했다. */
        CLOSED
    }
}
