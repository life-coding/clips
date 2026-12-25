package dev.clipsplatform.platform.audit;

// 시험용 본체: 넣은 행을 그대로 들고 있다(중복도 그대로). 변조 시험이 행을 직접 바꾼다.

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.function.Consumer;

final class MemoryAuditStore implements AuditStore {

    final List<AuditDeliverer.Chained> rows = new ArrayList<>();

    @Override
    public synchronized void write(List<AuditDeliverer.Chained> events) {
        rows.addAll(events);
    }

    @Override
    public synchronized AuditQuery.Page search(AuditQuery query) {
        throw new UnsupportedOperationException("검사 시험은 검색을 쓰지 않는다");
    }

    @Override
    public synchronized void scan(Instant from, Instant to, Consumer<AuditDeliverer.Chained> sink) {
        rows.stream().filter(row -> !row.event().occurredAt().isBefore(from) && row.event().occurredAt().isBefore(to))
                .sorted(Comparator.comparingLong(AuditDeliverer.Chained::seq)).toList().forEach(sink);
    }

    @Override
    public synchronized Optional<AuditDeliverer.Chained> bySeq(long seq) {
        return rows.stream().filter(row -> row.seq() == seq).findFirst();
    }

    @Override
    public synchronized Optional<AuditDeliverer.Chained> lastExpiring(int retentionDays, int marginDays) {
        return Optional.empty();
    }
}
