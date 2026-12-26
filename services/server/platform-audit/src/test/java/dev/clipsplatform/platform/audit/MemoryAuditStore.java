package dev.clipsplatform.platform.audit;

// 시험용 본체: 넣은 행을 그대로 들고 있다(중복도 그대로). 변조 시험이 행을 직접 바꾼다.

import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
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
    public synchronized Optional<SeqRange> seqRange(Instant from, Instant to) {
        List<Long> seqs = rows.stream().filter(row -> !row.event().occurredAt().isBefore(from)
                && row.event().occurredAt().isBefore(to)).map(AuditDeliverer.Chained::seq).toList();
        return seqs.isEmpty() ? Optional.empty()
                : Optional.of(new SeqRange(Collections.min(seqs), Collections.max(seqs)));
    }

    @Override
    public synchronized OptionalLong lastSeqBefore(Instant before) {
        return rows.stream().filter(row -> row.event().occurredAt().isBefore(before))
                .mapToLong(AuditDeliverer.Chained::seq).max();
    }

    @Override
    public synchronized OptionalLong nextSeq(long afterSeq) {
        return rows.stream().mapToLong(AuditDeliverer.Chained::seq).filter(seq -> seq > afterSeq).min();
    }

    @Override
    public synchronized void scan(long fromSeq, long toSeq, Consumer<AuditDeliverer.Chained> sink) {
        rows.stream().filter(row -> row.seq() >= fromSeq && row.seq() <= toSeq)
                .sorted(Comparator.comparingLong(AuditDeliverer.Chained::seq)).toList().forEach(sink);
    }

    @Override
    public synchronized OptionalLong firstConflictingEvent(long fromSeq, long toSeq) {
        Map<String, Set<String>> versions = new HashMap<>();
        rows.forEach(row -> versions.computeIfAbsent(row.event().eventId(), id -> new HashSet<>())
                .add(row.seq() + "/" + row.hash()));
        return rows.stream().filter(row -> row.seq() >= fromSeq && row.seq() <= toSeq)
                .filter(row -> versions.get(row.event().eventId()).size() > 1)
                .mapToLong(AuditDeliverer.Chained::seq).min();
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
