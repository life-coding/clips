package dev.clipsplatform.data.forwarding;

// forwarder마다의 설정 적용 상태 (forwarding.yaml ForwardingApplyReport·ForwarderApplyState, forwarding.md §4.9 "보고").
//
// ingest의 ApplyReports와 같은 규칙: 메모리에만 둔다(server를 다시 띄우면 다음 보고로 채워진다), 멱등, 마지막 보고 하나만.
// 보고가 유실돼도 forwarder 지표의 applied_revision(ForwarderMetrics)으로 적용 리비전은 메운다.

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 적용 상태 기록. 스레드 안전하다(모든 메서드가 이 객체로 동기화한다 — 호출이 드물고 짧다). */
final class ApplyState {

    /** forwarding.yaml ForwardingStatus.forwarders.maxItems. 넘으면 가장 오래 소식이 없던 것을 잊는다(위조 보고로 메모리를 불리지 못하게). */
    static final int MAX_FORWARDERS = 8;

    /**
     * forwarder 하나.
     *
     * @param process 역할 이름(보통 {@code forwarder})
     * @param instance 같은 역할이 여럿일 때
     */
    record Key(String process, Optional<String> instance) {
    }

    /**
     * 적용 보고 하나(검증을 마친 값).
     *
     * @param failed 스냅샷 전체를 적용하지 못했다({@code result: failed})
     * @param reason 실패 분류
     * @param ruleErrors 적용하지 못한 규칙 → 이유
     * @param orphans 남은 offset 파일(스냅샷에 없는 forward-* 소비자)
     * @param receivedAt 받은 시각(보고의 시각이 아니다 — forwarder 시계가 어긋나도 늦은 쪽이 이긴다)
     */
    record Report(long attemptedRevision, long appliedRevision, String source, boolean failed, Optional<String> reason,
            Map<Long, String> ruleErrors, List<String> orphans, Instant receivedAt) {

        Report {
            ruleErrors = Map.copyOf(ruleErrors);
            orphans = List.copyOf(orphans);
        }
    }

    /**
     * 화면에 보일 상태(ForwarderApplyState).
     *
     * @param state {@code in_sync}·{@code applying}·{@code failed}·{@code unknown}
     * @param appliedRevision 적용 리비전(보고 또는 지표). 모르면 빈 값
     */
    record View(Key key, String state, Optional<Long> appliedRevision, Optional<String> lastError,
            Optional<Instant> lastReportAt, Optional<Instant> lastPollAt) {
    }

    private final Map<Key, Entry> entries = new LinkedHashMap<>();

    synchronized void report(Key key, Report report) {
        entry(key).report = Optional.of(report);
    }

    synchronized void polled(Key key, Instant at) {
        entry(key).lastPollAt = Optional.of(at);
    }

    /** 마지막 보고들의 규칙별 실패 이유(여러 forwarder면 합친다). */
    synchronized Map<Long, String> ruleErrors() {
        Map<Long, String> out = new LinkedHashMap<>();
        entries.values().forEach(entry -> entry.report.ifPresent(report -> out.putAll(report.ruleErrors())));
        return out;
    }

    /** 마지막 보고들의 남은 소비자. */
    synchronized List<String> orphans() {
        List<String> out = new ArrayList<>();
        entries.values().forEach(entry -> entry.report.ifPresent(report -> report.orphans().stream()
                .filter(name -> !out.contains(name)).forEach(out::add)));
        return out;
    }

    /**
     * forwarder마다의 상태.
     *
     * @param serverRevision server 리비전
     * @param metricsRevision 지표에서 읽은 적용 리비전(지표를 받는 forwarder 하나 — 보통 하나다). 없으면 빈 값
     */
    synchronized List<View> status(long serverRevision, Optional<Map.Entry<Key, Long>> metricsRevision) {
        Map<Key, View> out = new LinkedHashMap<>();
        metricsRevision.ifPresent(metric -> out.put(metric.getKey(),
                view(serverRevision, metric.getKey(), Optional.of(metric.getValue()), entries.get(metric.getKey()))));
        entries.forEach((key, entry) -> out.computeIfAbsent(key, ignored -> view(serverRevision, key,
                Optional.empty(), entry)));
        return new ArrayList<>(out.values());
    }

    private static View view(long serverRevision, Key key, Optional<Long> fromMetrics, Entry entry) {
        Optional<Report> report = entry == null ? Optional.empty() : entry.report;
        Optional<Instant> polled = entry == null ? Optional.empty() : entry.lastPollAt;
        Optional<Long> applied = report.map(Report::appliedRevision).or(() -> fromMetrics);
        if (applied.isEmpty()) {
            return new View(key, "unknown", Optional.empty(), Optional.empty(), Optional.empty(), polled);
        }
        Optional<String> error = report.filter(Report::failed).map(failed -> failed.reason().orElse("failed"));
        String state;
        if (report.filter(value -> value.failed() && value.attemptedRevision() > value.appliedRevision()).isPresent()) {
            state = "failed";
        } else if (applied.get() == serverRevision) {
            state = "in_sync";
        } else {
            // 작으면 반영 중, 크면 server DB를 되돌렸다 — forwarder가 다음 물음에서 되돌린 판을 받는다(X-Config-Revision-Reset).
            state = "applying";
        }
        return new View(key, state, applied, error, report.map(Report::receivedAt), polled);
    }

    private Entry entry(Key key) {
        Entry entry = entries.get(key);
        if (entry != null) {
            return entry;
        }
        if (entries.size() >= MAX_FORWARDERS) {
            entries.entrySet().stream()
                    .min(Comparator.comparing((Map.Entry<Key, Entry> e) -> e.getValue().lastSeen()))
                    .map(Map.Entry::getKey).ifPresent(entries::remove);
        }
        entry = new Entry();
        entries.put(key, entry);
        return entry;
    }

    /** forwarder 하나의 기록. {@link ApplyState}의 잠금 안에서만 고친다(그래서 가변이다). */
    private static final class Entry {
        private Optional<Report> report = Optional.empty();
        private Optional<Instant> lastPollAt = Optional.empty();

        Instant lastSeen() {
            Instant reported = report.map(Report::receivedAt).orElse(Instant.MIN);
            Instant polled = lastPollAt.orElse(Instant.MIN);
            return reported.isAfter(polled) ? reported : polled;
        }
    }
}
