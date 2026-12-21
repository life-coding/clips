package dev.clipsplatform.data.journal;

import java.util.Optional;

/**
 * 잃은 구간 알림의 내용 ({@code spec/journal/streams.md} §3.5 "잃은 구간 알림의 내용").
 *
 * <p>{@link ReaderConfig.OutOfRange#SKIP} 소비자({@code realtime}, {@code forward-*})가 따라잡기 전에 세그먼트가 지워졌을 때
 * reader가 {@link JournalGapException}에 실어 한 번 넘긴다. 소비자는 이것을 기록(지표·server 보고)한 <b>뒤</b> 커밋한다 —
 * 그 전에 죽으면 다시 열 때 같은 구간을 다시 받는다(최소 1회). 중복은 {@code (stream, generation, fromOffset)}으로 합친다.
 *
 * <p>불변이다.
 *
 * @param stream 스트림 이름
 * @param consumer 소비자 이름
 * @param generation 스트림의 세대 ({@code segment-format.md} §8.1). 세대 파일을 못 읽으면 빈 값
 * @param fromOffset 잃은 첫 offset(= 건너뛰기 전 읽기 위치)
 * @param toOffset 다시 읽기 시작하는 offset(배타적) = 가장 오래된 {@code base_offset}
 * @param recordCount {@code toOffset - fromOffset}. Journal 레코드 수로는 정확하지만, 소비자가 원래 거를 레코드도
 *     들어 있으므로 "못 처리한 건수"로는 상한이다
 * @param fromTimeUs 그 소비자 offset 파일의 {@code last_event_time_us}. 0이면 모른다(근사)
 * @param toTimeUs 다시 읽기 시작하는 세그먼트 첫 블록의 {@code min_event_time_us}. 0이면 모른다(근사)
 * @param detectedTimeUs reader가 알아챈 시각(epoch 마이크로초)
 */
public record JournalGap(
        String stream,
        String consumer,
        Optional<Generation> generation,
        long fromOffset,
        long toOffset,
        long recordCount,
        long fromTimeUs,
        long toTimeUs,
        long detectedTimeUs) {

    /** {@code generation}이 {@code null}이면 빈 값으로 바꾼다 — 받는 쪽이 null을 따로 다루지 않게 한다. */
    public JournalGap {
        generation = generation == null ? Optional.empty() : generation;
    }
}
