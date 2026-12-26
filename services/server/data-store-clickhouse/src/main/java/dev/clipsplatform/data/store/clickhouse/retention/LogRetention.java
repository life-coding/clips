package dev.clipsplatform.data.store.clickhouse.retention;

// 원본 보관 기간 보기·미리 보기·바꾸기 (작업 FX11, mvp-goals ST-G3, spec/openapi/system.yaml §7).
//
// 단일 기준은 저장소 표의 TTL이다 — 설정을 따로 두면 표와 어긋날 수 있고, 어긋난 쪽이 실제로 지우는 것은 표의 TTL이다. 그래서 읽을 때마다
// 표에서 읽고, 바꾸면 표에 적용한다. 묶음 = 원본 표 하나(카테고리, 원문 표는 raw). 롤업은 보기만 한다 — 질의 엔진이 롤업을 고를 때
// 롤업 보관을 보지 않아(ClickHouseEngine.chooseRollup) 줄이면 통계 숫자가 조용히 모자란다.
//
// 이 클래스는 저장소 I/O를 모른다(Store). 감사·HTTP는 위 계층(bootstrap)이 한다.

import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import java.io.IOException;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** 스레드 안전하다. 바꾸기는 한 번에 하나다({@link Busy}). */
public final class LogRetention {

    /** 바꿀 수 있는 일수의 범위(system.yaml §7 — 기술 범위다. 규제·계약이 정하는 업무 하한은 아직 정하지 않았다). */
    public static final int MIN_DAYS = 1;
    public static final int MAX_DAYS = 3650;

    /** 원본 표 이름 앞머리(StorageLayout.TABLE_PREFIX). */
    private static final String TABLE_PREFIX = "log_";

    /**
     * 표 정의에서 보관 일수를 읽는다. ClickHouse는 {@code INTERVAL n DAY}를 {@code toIntervalDay(n)}으로 고쳐 적는다 — 둘 다 받는다.
     * 원본 표의 TTL은 하나뿐이다(create.sql).
     */
    private static final Pattern TTL_DAYS = Pattern.compile("toIntervalDay\\((\\d+)\\)|INTERVAL (\\d+) DAY");

    /** 저장소 I/O. 구현은 여러 스레드가 함께 불러도 안전해야 한다. */
    public interface Store {

        /**
         * 표 이름 → 표 정의(TTL이 들어 있는 글자, ClickHouse {@code system.tables.engine_full}). 없는 표는 빠진다.
         *
         * @param tables 허용 목록(빌드 표)에서 온 이름만
         */
        Map<String, String> definitions(Collection<String> tables) throws IOException;

        /** 표들의 일 파티션마다 크기. 활성 part만. */
        List<Partition> partitions(Collection<String> tables) throws IOException;

        /**
         * 표 하나의 TTL을 바꾼다. 지우기는 저장소가 뒤에서 한다(비동기).
         *
         * @param table 허용 목록의 원본 표 이름
         * @param days {@link #MIN_DAYS}~{@link #MAX_DAYS}
         */
        void modifyTtl(String table, int days) throws IOException;
    }

    /** 일 파티션 하나의 크기. */
    public record Partition(String table, LocalDate day, long bytes, long rows) {
    }

    /**
     * 원본 묶음 하나.
     *
     * @param retentionDays 표의 지금 TTL 일수. 읽지 못했으면 빈 값
     * @param defaultDays 제품 기본값(storage.properties)
     * @param oldestDay 남아 있는 가장 오래된 날. 데이터가 없으면 빈 값
     */
    public record Group(String group, String table, OptionalInt retentionDays, int defaultDays,
            Optional<LocalDate> oldestDay, long bytes, long rows) {

        /** 실제 보관 일수 = 오늘 − 가장 오래된 날(system.yaml §7). 데이터가 없으면 빈 값. */
        public OptionalLong retainedDays(LocalDate today) {
            return oldestDay.map(day -> OptionalLong.of(Math.max(0, ChronoUnit.DAYS.between(day, today))))
                    .orElse(OptionalLong.empty());
        }
    }

    /** 롤업 간격 하나(보기만). */
    public record Rollup(String interval, List<String> tables, int retentionDays) {
        public Rollup {
            tables = List.copyOf(tables);
        }
    }

    /** 한 번 읽은 값. */
    public record Snapshot(LocalDate today, List<Group> logs, List<Rollup> rollups) {
        public Snapshot {
            logs = List.copyOf(logs);
            rollups = List.copyOf(rollups);
        }
    }

    /**
     * 묶음 하나를 바꾸면 생기는 일.
     *
     * @param keepFromDay 바꾼 뒤 남는 가장 오래된 날 = 오늘 − 새 일수(TTL은 event_time + n일이 지난 행을 지운다 — 그 날은 일부가 남는다)
     * @param deleteDays 그보다 오래된 일 파티션 수(바로 지워질 날)
     */
    public record Change(String group, String table, OptionalInt fromDays, int toDays, LocalDate keepFromDay,
            int deleteDays, long deleteBytes, long deleteRows) {

        /** 지금 값과 다른가(읽지 못한 지금 값은 다른 것으로 본다 — 적용해서 맞춘다). */
        public boolean changes() {
            return fromDays.isEmpty() || fromDays.getAsInt() != toDays;
        }
    }

    /** 바꾸면 생기는 일 전체(묶음 이름 순). */
    public record Preview(LocalDate today, List<Change> changes) {
        public Preview {
            changes = List.copyOf(changes);
        }

        public long deleteBytes() {
            return changes.stream().mapToLong(Change::deleteBytes).sum();
        }

        public long deleteRows() {
            return changes.stream().mapToLong(Change::deleteRows).sum();
        }

        public int deleteDays() {
            return changes.stream().mapToInt(Change::deleteDays).sum();
        }
    }

    /** 요청이 틀렸다(모르는 묶음, 범위 밖). {@code fields}는 묶음 → 이유. */
    public static final class Rejected extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient Map<String, String> fields;

        Rejected(Map<String, String> fields) {
            super("보관 기간을 바꿀 수 없다: " + fields.keySet(), null, false, false);
            this.fields = java.util.Collections.unmodifiableMap(new TreeMap<>(fields));
        }

        public Map<String, String> fields() {
            return fields;
        }
    }

    /** 줄이면 지울 날이 있는데 확인이 없다. 아무것도 바꾸지 않았다. */
    public static final class ConfirmRequired extends RuntimeException {
        private static final long serialVersionUID = 1L;
        private final transient Preview preview;

        ConfirmRequired(Preview preview) {
            super("지울 날이 있어 확인이 필요하다", null, false, false);
            this.preview = preview;
        }

        public Preview preview() {
            return preview;
        }
    }

    /** 다른 바꾸기가 돌고 있다. */
    public static final class Busy extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Busy() {
            super("다른 보관 기간 바꾸기가 돌고 있다", null, false, false);
        }
    }

    /**
     * 적용하다 실패했다. {@code applied}까지는 바뀌었다.
     */
    public static final class ApplyFailed extends Exception {
        private static final long serialVersionUID = 1L;
        private final transient List<Change> applied;
        private final String failedGroup;

        ApplyFailed(List<Change> applied, String failedGroup, IOException cause) {
            super(failedGroup + " 보관 기간을 적용하지 못했다", cause);
            this.applied = List.copyOf(applied);
            this.failedGroup = failedGroup;
        }

        public List<Change> applied() {
            return applied;
        }

        public String failedGroup() {
            return failedGroup;
        }
    }

    /** 적용 직전에 부른다(감사를 먼저 쓴다). 던지면 아무것도 적용하지 않는다. */
    @FunctionalInterface
    public interface BeforeApply<E extends Exception> {
        void accept(Preview preview) throws E;
    }

    /** 묶음 이름 → 원본 표·기본 일수. 빌드 표(StorageLayout)에서 온다 — ALTER에 쓰는 이름의 허용 목록이다. */
    private final Map<String, StorageLayout.Table> groups;
    private final List<Rollup> rollups;
    private final Store store;
    private final Clock clock;
    private final ReentrantLock updating = new ReentrantLock();

    /**
     * @param layout 빌드 표. 원본 표 = 묶음, 롤업 = 보기만
     */
    public LogRetention(StorageLayout layout, Store store, Clock clock) {
        Map<String, StorageLayout.Table> byGroup = new TreeMap<>();
        for (StorageLayout.Table table : layout.tables()) {
            if (!table.name().startsWith(TABLE_PREFIX)) {
                throw new IllegalArgumentException("원본 표 이름이 " + TABLE_PREFIX + "로 시작하지 않는다: " + table.name());
            }
            byGroup.put(table.name().substring(TABLE_PREFIX.length()), table);
        }
        this.groups = java.util.Collections.unmodifiableMap(byGroup);
        Map<String, List<String>> tablesByInterval = new LinkedHashMap<>();
        Map<String, Integer> daysByInterval = new LinkedHashMap<>();
        for (StorageLayout.Rollup rollup : layout.rollups()) {
            tablesByInterval.computeIfAbsent(rollup.interval(), ignored -> new ArrayList<>()).add(rollup.name());
            daysByInterval.merge(rollup.interval(), rollup.retentionDays(), Math::max);
        }
        List<Rollup> out = new ArrayList<>();
        tablesByInterval.forEach((interval, tables) -> out.add(new Rollup(interval, tables, daysByInterval.get(interval))));
        this.rollups = List.copyOf(out);
        this.store = store;
        this.clock = clock;
    }

    /** 묶음 이름(정렬). */
    public List<String> groupNames() {
        return List.copyOf(groups.keySet());
    }

    /** 지금 값. */
    public Snapshot snapshot() throws IOException {
        LocalDate today = today();
        Map<String, OptionalInt> ttl = currentDays();
        Map<String, List<Partition>> parts = partitionsByTable();
        List<Group> logs = new ArrayList<>();
        groups.forEach((group, table) -> {
            List<Partition> mine = parts.getOrDefault(table.name(), List.of());
            Optional<LocalDate> oldest = mine.stream().map(Partition::day).min(LocalDate::compareTo);
            logs.add(new Group(group, table.name(), ttl.getOrDefault(table.name(), OptionalInt.empty()),
                    table.retentionDays(), oldest, mine.stream().mapToLong(Partition::bytes).sum(),
                    mine.stream().mapToLong(Partition::rows).sum()));
        });
        return new Snapshot(today, logs, rollups);
    }

    /**
     * 바꾸면 생기는 일. 아무것도 바꾸지 않는다.
     *
     * @param requested 묶음 → 새 일수
     * @throws Rejected 모르는 묶음·범위 밖
     */
    public Preview preview(Map<String, Integer> requested) throws IOException {
        validate(requested);
        LocalDate today = today();
        Map<String, OptionalInt> ttl = currentDays();
        Map<String, List<Partition>> parts = partitionsByTable();
        List<Change> changes = new ArrayList<>();
        for (Map.Entry<String, Integer> entry : new TreeMap<>(requested).entrySet()) {
            StorageLayout.Table table = groups.get(entry.getKey());
            int to = entry.getValue();
            LocalDate keepFrom = today.minusDays(to);
            int days = 0;
            long bytes = 0;
            long rows = 0;
            for (Partition part : parts.getOrDefault(table.name(), List.of())) {
                if (part.day().isBefore(keepFrom)) {
                    days++;
                    bytes += part.bytes();
                    rows += part.rows();
                }
            }
            changes.add(new Change(entry.getKey(), table.name(), ttl.getOrDefault(table.name(), OptionalInt.empty()), to,
                    keepFrom, days, bytes, rows));
        }
        return new Preview(today, changes);
    }

    /**
     * 바꾼다. 지금과 다른 묶음만 적용한다. 바뀐 것이 없으면 {@code beforeApply}를 부르지 않는다.
     *
     * @param confirmDelete 지울 날이 있어도 바꾼다(사람이 지울 양을 보고 확인했다)
     * @param beforeApply 적용 직전(감사 쓰기). 던지면 아무것도 적용하지 않고 그 예외가 나간다
     * @return 적용한 변경(지금과 같은 묶음은 빠진다)
     * @throws Rejected 모르는 묶음·범위 밖
     * @throws ConfirmRequired 지울 날이 있는데 {@code confirmDelete}가 거짓
     * @throws Busy 다른 바꾸기가 돌고 있다
     * @throws ApplyFailed 적용하다 실패했다 — 앞 묶음까지는 바뀌었다
     */
    public <E extends Exception> Preview update(Map<String, Integer> requested, boolean confirmDelete,
            BeforeApply<E> beforeApply) throws IOException, ApplyFailed, E {
        if (!updating.tryLock()) {
            throw new Busy();
        }
        try {
            Preview preview = preview(requested);
            Preview effective = new Preview(preview.today(),
                    preview.changes().stream().filter(Change::changes).toList());
            if (effective.changes().isEmpty()) {
                return effective;
            }
            if (effective.deleteDays() > 0 && !confirmDelete) {
                throw new ConfirmRequired(effective);
            }
            beforeApply.accept(effective);
            List<Change> applied = new ArrayList<>();
            for (Change change : effective.changes()) {
                try {
                    store.modifyTtl(change.table(), change.toDays());
                } catch (IOException e) {
                    throw new ApplyFailed(applied, change.group(), e);
                }
                applied.add(change);
            }
            return effective;
        } finally {
            updating.unlock();
        }
    }

    private void validate(Map<String, Integer> requested) {
        Map<String, String> problems = new TreeMap<>();
        if (requested.isEmpty()) {
            problems.put("logs", "바꿀 묶음이 없다");
        }
        requested.forEach((group, days) -> {
            if (!groups.containsKey(group)) {
                problems.put(group, "모르는 묶음이다");
            } else if (days == null || days < MIN_DAYS || days > MAX_DAYS) {
                problems.put(group, "보관 일수는 " + MIN_DAYS + "~" + MAX_DAYS + "일이다");
            }
        });
        if (!problems.isEmpty()) {
            throw new Rejected(problems);
        }
    }

    private LocalDate today() {
        return LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
    }

    /** 표 이름 → 지금 TTL 일수. 표가 없거나 TTL이 없으면 빈 값. */
    private Map<String, OptionalInt> currentDays() throws IOException {
        Map<String, OptionalInt> out = new TreeMap<>();
        store.definitions(tableNames()).forEach((table, definition) -> out.put(table, ttlDays(definition)));
        return out;
    }

    private Map<String, List<Partition>> partitionsByTable() throws IOException {
        Map<String, List<Partition>> out = new TreeMap<>();
        for (Partition part : store.partitions(tableNames())) {
            out.computeIfAbsent(part.table(), ignored -> new ArrayList<>()).add(part);
        }
        return out;
    }

    private List<String> tableNames() {
        return groups.values().stream().map(StorageLayout.Table::name).toList();
    }

    /** 표 정의(system.tables.engine_full)의 TTL 일수. 없거나 범위 밖이면 빈 값. */
    public static OptionalInt ttlDays(String definition) {
        Matcher matcher = TTL_DAYS.matcher(definition);
        if (!matcher.find()) {
            return OptionalInt.empty();
        }
        String digits = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
        try {
            int days = Integer.parseInt(digits);
            return days >= 1 ? OptionalInt.of(days) : OptionalInt.empty();
        } catch (NumberFormatException e) {
            return OptionalInt.empty();
        }
    }
}
