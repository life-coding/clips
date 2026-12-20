package dev.clipsplatform.data.lucene;

// 질의 조립에 여러 곳이 쓰는 작은 도우미: 시각 변환, 열린·닫힌 경계를 가진 long 범위.

import java.time.Instant;
import java.util.Optional;
import org.apache.lucene.document.LongField;
import org.apache.lucene.search.MatchNoDocsQuery;
import org.apache.lucene.search.Query;

/** 상태가 없다. */
final class LuceneQueries {

    private LuceneQueries() {
    }

    /** {@link Instant} → epoch 마이크로초. 기준 구현(MemoryValue.toMicros)과 같은 내림이다. */
    static long micros(Instant instant) {
        return instant.getEpochSecond() * 1_000_000L + instant.getNano() / 1_000L;
    }

    /** long 범위. 열린 경계는 1씩 좁힌다. 좁힐 수 없으면(경계가 최댓값·최솟값) 빈 범위다. */
    static Query longRange(String field, Optional<Long> from, boolean includeFrom, Optional<Long> to,
            boolean includeTo) {
        long lower = Long.MIN_VALUE;
        if (from.isPresent()) {
            if (!includeFrom && from.get() == Long.MAX_VALUE) {
                return new MatchNoDocsQuery("빈 범위");
            }
            lower = includeFrom ? from.get() : from.get() + 1;
        }
        long upper = Long.MAX_VALUE;
        if (to.isPresent()) {
            if (!includeTo && to.get() == Long.MIN_VALUE) {
                return new MatchNoDocsQuery("빈 범위");
            }
            upper = includeTo ? to.get() : to.get() - 1;
        }
        return lower > upper ? new MatchNoDocsQuery("빈 범위") : LongField.newRangeQuery(field, lower, upper);
    }
}
