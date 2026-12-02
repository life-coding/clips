package dev.clipsplatform.data.ingest.metrics;

import java.util.List;

/**
 * Journal 스트림 상태와 소비자 lag (ops-metrics.yaml JournalStream·ConsumerLag). app이 writer·런너 지표에서 채운다.
 * 값이 음수면 모름(null)이다.
 */
public record JournalStatus(Stream stream, List<Lag> consumers) {

    public JournalStatus {
        consumers = List.copyOf(consumers);
    }

    /** ops-metrics.yaml JournalStream. */
    public record Stream(String stream, long headNextOffset, long earliestOffset, long segments,
                         long segmentsDeletedTotal, long segmentsForceDeletedTotal, long bytesUsed) {
    }

    /** ops-metrics.yaml ConsumerLag. */
    public record Lag(String stream, String consumer, boolean required, long committedNextOffset,
                      long headNextOffset, long lagRecords, double lagSeconds, String status) {
    }

    void render(JsonOut o) {
        o.key("journal").open().openArray("streams").open().str("stream", stream.stream())
                .count("head_next_offset", stream.headNextOffset()).count("earliest_offset", stream.earliestOffset())
                .count("segments", stream.segments()).count("segments_deleted_total", stream.segmentsDeletedTotal())
                .count("segments_force_deleted_total", stream.segmentsForceDeletedTotal())
                .count("bytes_used", stream.bytesUsed()).close().closeArray().close();
        o.openArray("consumers");
        for (Lag l : consumers) {
            o.open().str("stream", l.stream()).str("consumer", l.consumer()).bool("required", l.required())
                    .count("committed_next_offset", l.committedNextOffset())
                    .count("head_next_offset", l.headNextOffset()).count("lag_records", l.lagRecords())
                    .num("lag_seconds", l.lagSeconds()).str("status", l.status()).close();
        }
        o.closeArray();
    }
}
