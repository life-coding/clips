package dev.clipsplatform.data.ingestconfig;

// ingest마다의 설정 적용 상태 (IC-R15, spec/openapi/ingest-config.yaml ConfigApplyReport·IngestConfigState).
//
// 두 원천 중 늦은 것을 쓴다: 적용 보고(POST /internal/config/applied)와 ingest 지표(ProcessMetrics.config). 보고가
// 유실돼도 지표로 메운다. 메모리에만 둔다(PostgreSQL에 쓰지 않는다, spec) — server를 다시 띄우면 다음 보고·지표로 채워진다.

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 적용 상태 기록. 스레드 안전하다(모든 메서드가 이 객체로 동기화한다 — 호출이 드물고 짧다). */
public final class ApplyReports {

    /** spec ConfigRevisionStatus.ingests.maxItems. 넘으면 가장 오래 소식이 없던 ingest를 잊는다(위조 보고로 메모리를 불리지 못하게). */
    public static final int MAX_INGESTS = 64;

    /** spec IngestConfigState.last_error.maxLength. */
    static final int MAX_ERROR = 1024;

    /** last_error에 합치는 problems[] 수. */
    private static final int ERROR_PROBLEMS = 3;

    /**
     * ingest 하나.
     *
     * @param process 역할 이름(보통 {@code ingest})
     * @param instance 같은 역할이 여럿일 때의 이름
     */
    public record Key(String process, Optional<String> instance) {
    }

    /**
     * 적용 시도 한 번의 결과(보고 또는 지표).
     *
     * @param appliedRevision 지금 쓰는 리비전
     * @param source {@code server}·{@code local}·{@code seed}·{@code none}
     * @param attemptedRevision 마지막으로 시도한 리비전
     * @param failed 마지막 시도가 실패했는가. 모르면 빈 값
     * @param error 실패 이유 한 줄
     * @param listenerErrors 적용은 됐지만 열지 못한 리스너 id → 이유
     * @param at 받은 시각(보고) 또는 지표의 {@code collected_at}
     */
    public record Observation(long appliedRevision, Optional<String> source, Optional<Long> attemptedRevision,
            Optional<Boolean> failed, Optional<String> error, Map<String, String> listenerErrors, Instant at) {

        public Observation {
            listenerErrors = Map.copyOf(listenerErrors);
            error = error.map(text -> text.length() <= MAX_ERROR ? text : text.substring(0, MAX_ERROR));
        }
    }

    /**
     * ingest 하나의 상태(spec IngestConfigState).
     *
     * @param key ingest
     * @param state {@code in_sync}·{@code applying}·{@code failed}·{@code unknown}
     * @param latest 늦은 쪽 원천의 값. 없으면 빈 값
     * @param lastPollAt 마지막으로 스냅샷을 물은 시각
     */
    public record IngestState(Key key, String state, Optional<Observation> latest, Optional<Instant> lastPollAt) {
    }

    private final Map<Key, Entry> entries = new LinkedHashMap<>();

    /** 적용 보고를 받는다. 멱등이다(같은 보고를 여러 번 받아도 결과가 같다). */
    public synchronized void report(Key key, Observation observation) {
        entry(key).report = Optional.of(observation);
    }

    /** ingest가 스냅샷을 물었다(long-poll이 끊긴 ingest를 가린다). */
    public synchronized void polled(Key key, Instant at) {
        entry(key).lastPollAt = Optional.of(at);
    }

    /** 마지막 적용 보고의 "열지 못한 리스너"(리스너 상태 {@code error}의 이유). */
    public synchronized Map<Key, Map<String, String>> listenerErrors() {
        Map<Key, Map<String, String>> out = new LinkedHashMap<>();
        entries.forEach((key, entry) -> entry.report.ifPresent(report -> out.put(key, report.listenerErrors())));
        return out;
    }

    /**
     * ingest마다의 상태.
     *
     * @param serverRevision server 리비전
     * @param metrics 지표에서 읽은 적용 상태(수집 대상 ingest마다. 못 받았으면 빈 값)
     * @return 보고·지표·물음 중 하나라도 있는 ingest와 지표 대상 전부. 처음 본 순서
     */
    public synchronized List<IngestState> status(long serverRevision, Map<Key, Optional<Observation>> metrics) {
        Map<Key, IngestState> out = new LinkedHashMap<>();
        metrics.forEach((key, observation) -> out.put(key, state(serverRevision, key, observation, entries.get(key))));
        entries.forEach((key, entry) -> out.computeIfAbsent(key,
                ignored -> state(serverRevision, key, Optional.empty(), entry)));
        return new ArrayList<>(out.values());
    }

    private static IngestState state(long serverRevision, Key key, Optional<Observation> fromMetrics, Entry entry) {
        Optional<Observation> fromReport = entry == null ? Optional.empty() : entry.report;
        Optional<Observation> latest = later(fromReport, fromMetrics);
        Optional<Instant> polled = entry == null ? Optional.empty() : entry.lastPollAt;
        if (latest.isEmpty()) {
            return new IngestState(key, "unknown", Optional.empty(), polled);
        }
        Observation value = latest.get();
        String state;
        if (value.failed().orElse(false)
                && value.attemptedRevision().filter(attempted -> attempted > value.appliedRevision()).isPresent()) {
            state = "failed";
        } else if (value.appliedRevision() == serverRevision) {
            state = "in_sync";
        } else {
            // 작으면 반영 중, 크면 server DB를 되돌렸다 — ingest가 다음 물음에서 되돌린 판을 받는다(spec X-Config-Revision-Reset).
            state = "applying";
        }
        return new IngestState(key, state, latest, polled);
    }

    private static Optional<Observation> later(Optional<Observation> a, Optional<Observation> b) {
        if (a.isEmpty()) {
            return b;
        }
        if (b.isEmpty()) {
            return a;
        }
        return a.get().at().isBefore(b.get().at()) ? b : a;
    }

    /** spec: 실패의 {@code reason}과 첫 {@code problems[]} 몇 개를 합친 한 줄. */
    public static Optional<String> errorLine(Optional<String> reason, List<String> problems) {
        if (reason.isEmpty() && problems.isEmpty()) {
            return Optional.empty();
        }
        StringBuilder out = new StringBuilder(reason.orElse("failed"));
        for (int i = 0; i < Math.min(ERROR_PROBLEMS, problems.size()); i++) {
            out.append(i == 0 ? ": " : "; ").append(problems.get(i));
        }
        return Optional.of(out.toString());
    }

    private Entry entry(Key key) {
        Entry entry = entries.get(key);
        if (entry != null) {
            return entry;
        }
        if (entries.size() >= MAX_INGESTS) {
            entries.entrySet().stream()
                    .min(Comparator.comparing((Map.Entry<Key, Entry> e) -> e.getValue().lastSeen()))
                    .map(Map.Entry::getKey).ifPresent(entries::remove);
        }
        entry = new Entry();
        entries.put(key, entry);
        return entry;
    }

    /** ingest 하나의 기록. {@link ApplyReports}의 잠금 안에서만 고친다(그래서 가변이다). */
    private static final class Entry {
        private Optional<Observation> report = Optional.empty();
        private Optional<Instant> lastPollAt = Optional.empty();

        Instant lastSeen() {
            Instant reported = report.map(Observation::at).orElse(Instant.MIN);
            Instant polled = lastPollAt.orElse(Instant.MIN);
            return reported.isAfter(polled) ? reported : polled;
        }
    }
}
