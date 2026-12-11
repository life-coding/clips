package dev.clipsplatform.data.store.clickhouse.ddl;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * {@code schema/ddl/clickhouse/storage.properties}의 내용. 스키마가 모르는 저장소 쪽 선택만 담는다.
 *
 * <p>여기서는 <b>모양</b>만 검사한다(키가 있는가, 값이 이름 꼴인가). 이름이 스키마에 있는지, 타입이 맞는지는
 * {@link TableLayout}이 스키마와 맞춰 보며 검사한다.
 *
 * <p>불변이고 스레드 안전하다.
 */
public final class StorageHints {

    /** 클래스패스 경로. 원본은 {@code schema/ddl/clickhouse/storage.properties}이고 빌드가 넣는다. */
    public static final String RESOURCE = "schema/ddl/clickhouse/storage.properties";

    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_]{0,62}");
    private static final Pattern INTERVAL = Pattern.compile("([1-9][0-9]?)([mhd])");
    private static final int MAX_RETENTION_DAYS = 36_600;

    private final String categoryField;
    private final List<String> categories;
    private final Map<String, Integer> retentionDays;
    private final Set<String> lowCardinality;
    private final List<String> bloomFilter;
    private final List<String> ngram;
    private final List<String> token;
    private final int skipIndexGranularity;
    private final int indexGranularity;
    private final boolean rawTokenbf;
    private final List<String> intervals;
    private final Map<String, Integer> rollupRetentionDays;
    private final List<Rollup> rollups;
    private final java.util.Optional<AttackState> attackState;
    private final java.util.Optional<EntitySeen> entitySeen;

    /**
     * 롤업 하나의 선언.
     *
     * @param name       롤업 이름. 테이블은 {@code rollup_<name>_<간격>}이다
     * @param sources    원천 카테고리
     * @param dimensions 차원. tenant_id·site_id·시간 버킷은 언제나 붙으므로 적지 않는다
     * @param sums       합계를 둘 숫자 필드
     * @param distinct   근사 고유값 개수(uniq)를 둘 필드
     * @param intervals  이 롤업만의 간격({@code rollup.<name>.intervals}). 비면 전체 간격({@code rollup.intervals})을
     *                   모두 쓴다. 일 단위 요약처럼 한 간격만 필요한 롤업이 쓸모없는 1분·1시간 테이블을 만들지 않게 한다(A8)
     * @param mins       최솟값 상태를 둘 수·시각 필드({@code rollup.<name>.min}, F11). IR {@code min}(spec/ir/README.md 3.29)
     * @param maxes      최댓값 상태를 둘 필드({@code rollup.<name>.max}). IR {@code max}
     * @param avgs       평균용 상태(합 + 값 있는 레코드 수)를 둘 수 필드({@code rollup.<name>.avg}). IR {@code avg} = 합 ÷ 수(3.29)
     */
    public record Rollup(String name, List<String> sources, List<String> dimensions, List<String> sums,
            List<String> distinct, List<String> intervals, List<String> mins, List<String> maxes, List<String> avgs) {
        public Rollup {
            sources = List.copyOf(sources);
            dimensions = List.copyOf(dimensions);
            sums = List.copyOf(sums);
            distinct = List.copyOf(distinct);
            intervals = List.copyOf(intervals);
            mins = List.copyOf(mins);
            maxes = List.copyOf(maxes);
            avgs = List.copyOf(avgs);
        }

        /** F11 이전 모양. 최솟값·최댓값·평균 상태가 없다. */
        public Rollup(String name, List<String> sources, List<String> dimensions, List<String> sums,
                List<String> distinct, List<String> intervals) {
            this(name, sources, dimensions, sums, distinct, intervals, List.of(), List.of(), List.of());
        }

        /** A8 이전 모양. 전체 간격을 쓴다. */
        public Rollup(String name, List<String> sources, List<String> dimensions, List<String> sums,
                List<String> distinct) {
            this(name, sources, dimensions, sums, distinct, List.of());
        }

        /** 이 롤업이 실제로 만들 간격. */
        public List<String> intervalsOr(List<String> allIntervals) {
            return intervals.isEmpty() ? allIntervals : intervals;
        }
    }

    /**
     * 공격 단위 상태 표 선언(F11, 보안 콘텐츠 SC-R8·CT-Q1). 원본 이벤트(시작·계속·끝 로그)를 공격 식별자마다 한 행으로 모은다.
     * 테이블은 {@code <source>_attack_state}, 최종 값을 읽는 뷰는 {@code <source>_attacks}다(schema/ddl/clickhouse/README.md §7).
     *
     * @param source      원천 카테고리(원본 테이블 {@code log_<source>})
     * @param key         공격 식별자 필드(string). 값이 없는 레코드는 모으지 않는다
     * @param phase       단계 필드(string)
     * @param phases      단계 값 목록. 순서대로 비트 하나씩을 준다. 스키마 enum(categories.json)과 같게 적는다 — 생성물(Java)에
     *                    enum이 없어 생성기가 대조하지 못하므로 {@code StorageLayoutTest}가 저장된 값의 예와 대조한다
     * @param closedPhase 이 단계가 한 번이라도 보이면 공격이 끝났다고 본다({@code attack_state = closed}). {@code phases} 안의 값
     * @param attributes  공격의 속성 필드(string). 행마다 값이 같다고 보고 최댓값(사전순)을 남긴다 — 하나라도 값이 있으면 그 값
     * @param peaks       최고치를 둘 수 필드
     * @param link        연결된 레코드(S9). 없으면 빈 값
     */
    public record AttackState(String source, String key, String phase, List<String> phases, String closedPhase,
            List<String> attributes, List<String> peaks, java.util.Optional<AttackLink> link) {
        public AttackState {
            phases = List.copyOf(phases);
            attributes = List.copyOf(attributes);
            peaks = List.copyOf(peaks);
        }
    }

    /**
     * 공격 행의 최고치를 넓히는 연결된 레코드(S9, spec/ir/README.md §3.3 "연결된 탐지 레코드"). 다른 카테고리의 레코드가 같은
     * 장비·같은 공격 식별자를 가지면 그 레코드의 값도 최고치에 넣는다. 행의 존재·시각·속성·단계·건수는 바꾸지 않는다.
     *
     * @param source 연결된 레코드의 카테고리(원본 테이블 {@code log_<source>})
     * @param key    그 레코드의 공격 식별자 필드(string). 원천의 {@code attack.key}와 같은 값을 갖는다
     * @param peaks  원천 최고치 필드 → 연결된 레코드의 필드({@code attack.link.peak.<원천 필드> = <필드>})
     */
    public record AttackLink(String source, String key, Map<String, String> peaks) {
        public AttackLink {
            peaks = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(peaks));
        }
    }

    /**
     * 개체 상태 표에 모을 종류 하나(F13, spec/ir/README.md §3.4). 종류 이름 = 값을 읽은 레코드 필드 이름이라 장비 분기가 없다(ADR-0009).
     *
     * @param category 원천 카테고리(원본 테이블 {@code log_<category>})
     * @param field    값을 읽을 공통·카테고리 필드. {@code entity_kind}가 이 이름이다
     * @param actions  비면 모든 레코드. 있으면 공통 필드 {@code action}의 비교 키가 이 값 가운데 하나인 레코드만
     *                 ({@code entity.action.<category>.<field>}). 막은 출발지처럼 행 수가 큰 종류를 좁힌다
     */
    public record EntityKind(String category, String field, List<String> actions) {
        public EntityKind {
            actions = List.copyOf(actions);
        }

        /** 설정 이름 꼴 {@code <category>.<field>}. MV 이름에도 쓴다. */
        public String id() {
            return category + "." + field;
        }
    }

    /**
     * 개체 상태 표 선언(F13). 표 {@code entity_seen_daily}와 읽는 뷰 {@code entity_seen}을 만든다(README §8).
     *
     * @param kinds         모을 종류. 순서대로 MV를 만든다
     * @param retentionDays 보관 기간(일, {@code day} 기준). "처음 본 것"의 지평이다. {@link #MIN_ENTITY_RETENTION_DAYS} 이상
     */
    public record EntitySeen(List<EntityKind> kinds, int retentionDays) {
        public EntitySeen {
            kinds = List.copyOf(kinds);
        }
    }

    /** 개체 상태 표 기본 보관(일). spec/ir/README.md §3.4 "F13이 저장할 것". */
    public static final int DEFAULT_ENTITY_RETENTION_DAYS = 90;
    /** 최소 보관(일): 콘텐츠 되돌아보기 최대 30일(spec/content §4.29) + 날 단위로 넓히는 여유. */
    public static final int MIN_ENTITY_RETENTION_DAYS = 35;

    /** 보조 인덱스 granularity 기본값. ClickHouse 기본은 1이지만 이 저장소는 4로 시작했다. */
    public static final int DEFAULT_SKIP_INDEX_GRANULARITY = 4;
    /** 테이블 index_granularity 기본값(ClickHouse 기본). */
    public static final int DEFAULT_INDEX_GRANULARITY = 8192;

    private StorageHints(Properties p) {
        categoryField = name(p, "table.category_field");
        categories = List.copyOf(names(p, "table.categories", false));
        Map<String, Integer> retention = new LinkedHashMap<>();
        for (String category : categories) {
            retention.put(category, days(p, "retention_days." + category));
        }
        // 원문 테이블(카테고리 없는 레코드, F10)의 보관 기간. 카테고리 목록에는 넣지 않는다 — 스키마 카테고리가 아니다.
        retention.put(StorageLayout.RAW_CATEGORY, days(p, "retention_days." + StorageLayout.RAW_CATEGORY));
        retentionDays = java.util.Collections.unmodifiableMap(retention);
        lowCardinality = java.util.Collections.unmodifiableSet(new TreeSet<>(names(p, "low_cardinality", true)));
        bloomFilter = List.copyOf(names(p, "index.bloom_filter", true));
        ngram = List.copyOf(names(p, "index.ngram", true));
        token = List.copyOf(names(p, "index.tokenbf", true));
        skipIndexGranularity = positiveInt(p, "index.granularity", DEFAULT_SKIP_INDEX_GRANULARITY, 64);
        indexGranularity = positiveInt(p, "table.index_granularity", DEFAULT_INDEX_GRANULARITY, 65536);
        rawTokenbf = flag(p, "index.raw_tokenbf");

        List<String> parsedIntervals = list(p, "rollup.intervals", false);
        Map<String, Integer> rollupRetention = new LinkedHashMap<>();
        for (String interval : parsedIntervals) {
            if (!INTERVAL.matcher(interval).matches()) {
                throw new IllegalArgumentException("rollup.intervals: 간격은 <숫자><m|h|d> 꼴이어야 한다: " + interval);
            }
            rollupRetention.put(interval, days(p, "rollup.retention_days." + interval));
        }
        intervals = List.copyOf(parsedIntervals);
        rollupRetentionDays = java.util.Collections.unmodifiableMap(rollupRetention);

        List<Rollup> parsedRollups = new ArrayList<>();
        for (String rollup : names(p, "rollup.names", false)) {
            String prefix = "rollup." + rollup + ".";
            List<String> own = list(p, prefix + "intervals", true);
            for (String interval : own) {
                if (!rollupRetention.containsKey(interval)) {
                    throw new IllegalArgumentException(prefix + "intervals: rollup.intervals에 없는 간격이다: " + interval);
                }
            }
            if (new TreeSet<>(own).size() != own.size()) {
                throw new IllegalArgumentException(prefix + "intervals: 같은 간격이 두 번 있다: " + own);
            }
            parsedRollups.add(new Rollup(rollup,
                    names(p, prefix + "sources", false),
                    names(p, prefix + "dimensions", false),
                    names(p, prefix + "sums", true),
                    names(p, prefix + "distinct", true),
                    own,
                    names(p, prefix + "min", true),
                    names(p, prefix + "max", true),
                    names(p, prefix + "avg", true)));
        }
        rollups = List.copyOf(parsedRollups);
        if (p.getProperty("attack.source") == null) {
            attackState = java.util.Optional.empty();
        } else {
            List<String> peaks = names(p, "attack.peaks", true);
            attackState = java.util.Optional.of(new AttackState(name(p, "attack.source"), name(p, "attack.key"),
                    name(p, "attack.phase"), names(p, "attack.phases", false), name(p, "attack.closed_phase"), names(p, "attack.attributes", true),
                    peaks, attackLink(p, peaks)));
        }
        entitySeen = entitySeen(p);
        rejectUnknownKeys(p);
    }

    /**
     * 읽는다. 스트림은 호출자가 닫는다.
     *
     * @throws IllegalArgumentException 키가 없거나, 모르는 키가 있거나, 값이 이름 꼴이 아니다
     */
    public static StorageHints read(InputStream in) throws IOException {
        Properties p = new Properties();
        // Properties.load(InputStream)은 ISO-8859-1로 읽는다. 주석이 한국어라 UTF-8 Reader로 읽는다.
        try (Reader reader = new InputStreamReader(in, StandardCharsets.UTF_8)) {
            p.load(reader);
        }
        return new StorageHints(p);
    }

    /** 클래스패스의 {@link #RESOURCE}를 읽는다. */
    public static StorageHints load() {
        try (InputStream in = StorageHints.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException("클래스패스에 없다: " + RESOURCE);
            }
            return read(in);
        } catch (IOException e) {
            throw new IllegalStateException("읽을 수 없다: " + RESOURCE, e);
        }
    }

    public String categoryField() {
        return categoryField;
    }

    public List<String> categories() {
        return categories;
    }

    /** 카테고리의 원본 보관 기간(일). */
    public int retentionDays(String category) {
        Integer days = retentionDays.get(category);
        if (days == null) {
            throw new IllegalArgumentException("모르는 카테고리: " + category);
        }
        return days;
    }

    public Set<String> lowCardinality() {
        return lowCardinality;
    }

    public List<String> bloomFilter() {
        return bloomFilter;
    }

    public List<String> ngram() {
        return ngram;
    }

    /**
     * 보조 인덱스 하나가 덮는 그래뉼 수({@code GRANULARITY}).
     *
     * <p>작을수록 거르는 단위가 작아 읽는 행이 줄고, 인덱스 디스크는 그만큼 늘어난다.
     * 거르는 행 수 = 이 값 × {@link #indexGranularity()}.
     */
    public int skipIndexGranularity() {
        return skipIndexGranularity;
    }

    /** 테이블 {@code index_granularity}(그래뉼 하나의 행 수). 기본 키 색인의 해상도다. */
    public int indexGranularity() {
        return indexGranularity;
    }

    /**
     * 원문 컬럼({@code raw})에 토큰 bloom filter를 걸지 여부.
     *
     * <p>원문은 스키마 필드가 아니라 {@code index.tokenbf}에 적을 수 없다. 켜면 필드를
     * 지정하지 않은 "아무 데나 이 문자열" 검색이 전체 훑기에서 그래뉼 건너뛰기로 바뀐다.
     */
    public boolean rawTokenbf() {
        return rawTokenbf;
    }

    public List<String> token() {
        return token;
    }

    /** 롤업 간격. {@code 1m}, {@code 1h}, {@code 1d} 꼴. */
    public List<String> intervals() {
        return intervals;
    }

    public int rollupRetentionDays(String interval) {
        Integer days = rollupRetentionDays.get(interval);
        if (days == null) {
            throw new IllegalArgumentException("모르는 롤업 간격: " + interval);
        }
        return days;
    }

    public List<Rollup> rollups() {
        return rollups;
    }

    // attack.link.*: source가 없으면 연결 없음. 최고치 짝은 원천 최고치마다 하나까지(없으면 그 최고치는 원천 값만 본다).
    private static java.util.Optional<AttackLink> attackLink(Properties p, List<String> peaks) {
        if (p.getProperty("attack.link.source") == null) {
            return java.util.Optional.empty();
        }
        Map<String, String> pairs = new LinkedHashMap<>();
        for (String peak : peaks) {
            String key = "attack.link.peak." + peak;
            if (p.getProperty(key) != null) {
                pairs.put(peak, name(p, key));
            }
        }
        if (pairs.isEmpty()) {
            throw new IllegalArgumentException("attack.link: 넓힐 최고치(attack.link.peak.<필드>)가 없다");
        }
        return java.util.Optional.of(new AttackLink(name(p, "attack.link.source"), name(p, "attack.link.key"), pairs));
    }

    // entity.kinds가 없으면 표를 만들지 않는다. 항목은 <카테고리>.<필드>이고 조치 조건은 entity.action.<카테고리>.<필드>.
    private static java.util.Optional<EntitySeen> entitySeen(Properties p) {
        if (p.getProperty("entity.kinds") == null) {
            if (p.getProperty("entity.retention_days") != null) {
                throw new IllegalArgumentException("entity.retention_days: entity.kinds 없이 적었다");
            }
            return java.util.Optional.empty();
        }
        List<EntityKind> kinds = new ArrayList<>();
        Set<String> seen = new TreeSet<>();
        for (String item : list(p, "entity.kinds", false)) {
            int dot = item.indexOf('.');
            if (dot < 0) {
                throw new IllegalArgumentException("entity.kinds: <카테고리>.<필드> 꼴이 아니다: " + item);
            }
            String category = item.substring(0, dot);
            String field = item.substring(dot + 1);
            checkName("entity.kinds", category);
            checkName("entity.kinds", field);
            if (!seen.add(item)) {
                throw new IllegalArgumentException("entity.kinds: 같은 종류가 두 번 있다: " + item);
            }
            String actionKey = "entity.action." + item;
            List<String> actions = p.getProperty(actionKey) == null ? List.of() : names(p, actionKey, false);
            kinds.add(new EntityKind(category, field, actions));
        }
        int retention = p.getProperty("entity.retention_days") == null ? DEFAULT_ENTITY_RETENTION_DAYS
                : days(p, "entity.retention_days");
        if (retention < MIN_ENTITY_RETENTION_DAYS) {
            throw new IllegalArgumentException("entity.retention_days: " + MIN_ENTITY_RETENTION_DAYS
                    + "일보다 짧다(30일 되돌아보기 + 여유): " + retention);
        }
        return java.util.Optional.of(new EntitySeen(kinds, retention));
    }

    /** 개체 상태 표 선언(F13). {@code entity.kinds}가 없으면 빈 값(표를 만들지 않는다). */
    public java.util.Optional<EntitySeen> entitySeen() {
        return entitySeen;
    }

    /** 공격 단위 상태 표 선언. {@code attack.source}가 없으면 빈 값(표를 만들지 않는다). */
    public java.util.Optional<AttackState> attackState() {
        return attackState;
    }

    // 오타 난 키가 조용히 무시되면 인덱스·롤업이 빠진 DDL이 "성공"한다. 모르는 키는 거절한다.
    private static void rejectUnknownKeys(Properties p) {
        Set<String> known = new TreeSet<>(List.of("table.category_field", "table.categories", "low_cardinality",
                "index.bloom_filter", "index.ngram", "index.tokenbf", "index.granularity", "index.raw_tokenbf",
                "table.index_granularity", "rollup.intervals", "rollup.names",
                "retention_days." + StorageLayout.RAW_CATEGORY, "attack.source", "attack.key", "attack.phase",
                "attack.phases", "attack.closed_phase", "attack.attributes", "attack.peaks", "attack.link.source",
                "attack.link.key", "entity.kinds", "entity.retention_days"));
        for (String item : list(p, "entity.kinds", true)) {
            known.add("entity.action." + item);
        }
        for (String peak : list(p, "attack.peaks", true)) {
            known.add("attack.link.peak." + peak);
        }
        for (String category : list(p, "table.categories", true)) {
            known.add("retention_days." + category);
        }
        for (String interval : list(p, "rollup.intervals", true)) {
            known.add("rollup.retention_days." + interval);
        }
        for (String rollup : list(p, "rollup.names", true)) {
            for (String part : List.of("sources", "dimensions", "sums", "distinct", "intervals", "min", "max", "avg")) {
                known.add("rollup." + rollup + "." + part);
            }
        }
        for (String key : p.stringPropertyNames()) {
            if (!known.contains(key)) {
                throw new IllegalArgumentException("모르는 키: " + key);
            }
        }
    }

    private static String name(Properties p, String key) {
        String value = required(p, key).strip();
        checkName(key, value);
        return value;
    }

    private static List<String> names(Properties p, String key, boolean mayBeEmpty) {
        List<String> values = list(p, key, mayBeEmpty);
        for (String value : values) {
            checkName(key, value);
        }
        if (new TreeSet<>(values).size() != values.size()) {
            throw new IllegalArgumentException(key + ": 같은 이름이 두 번 있다: " + values);
        }
        return values;
    }

    private static List<String> list(Properties p, String key, boolean mayBeEmpty) {
        String raw = mayBeEmpty ? p.getProperty(key, "") : required(p, key);
        List<String> values = new ArrayList<>();
        for (String part : raw.split(",", -1)) {
            String value = part.strip();
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        if (values.isEmpty() && !mayBeEmpty) {
            throw new IllegalArgumentException(key + ": 비어 있다");
        }
        return List.copyOf(values);
    }

    private static int days(Properties p, String key) {
        String raw = required(p, key).strip();
        int days;
        try {
            days = Integer.parseInt(raw);
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + ": 정수가 아니다: " + raw, e);
        }
        if (days < 1 || days > MAX_RETENTION_DAYS) {
            throw new IllegalArgumentException(key + ": 1~" + MAX_RETENTION_DAYS + " 밖이다: " + days);
        }
        return days;
    }

    /** 2의 거듭제곱 양수를 읽는다. ClickHouse의 granularity 값은 2의 거듭제곱이어야 뜻이 분명하다. */
    private static int positiveInt(Properties p, String key, int fallback, int max) {
        String raw = p.getProperty(key);
        if (raw == null || raw.strip().isEmpty()) {
            return fallback;
        }
        int value;
        try {
            value = Integer.parseInt(raw.strip());
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException(key + ": 정수가 아니다: " + raw, e);
        }
        if (value < 1 || value > max) {
            throw new IllegalArgumentException(key + ": 1~" + max + " 밖이다: " + value);
        }
        if (Integer.bitCount(value) != 1) {
            throw new IllegalArgumentException(key + ": 2의 거듭제곱이어야 한다: " + value);
        }
        return value;
    }

    /** {@code true}/{@code false}만 받는다. 키가 없으면 거짓이다. */
    private static boolean flag(Properties p, String key) {
        String raw = p.getProperty(key);
        if (raw == null || raw.strip().isEmpty()) {
            return false;
        }
        return switch (raw.strip()) {
            case "true" -> true;
            case "false" -> false;
            default -> throw new IllegalArgumentException(key + ": true 또는 false여야 한다: " + raw);
        };
    }

    private static String required(Properties p, String key) {
        String value = p.getProperty(key);
        if (value == null) {
            throw new IllegalArgumentException("키가 없다: " + key);
        }
        return value;
    }

    // 이 값들은 DDL의 식별자로 들어간다. 이름 꼴만 받아 식별자 자리에 다른 SQL이 끼어들 여지를 없앤다.
    private static void checkName(String key, String value) {
        if (!NAME.matcher(value).matches()) {
            throw new IllegalArgumentException(key + ": 이름 꼴([a-z][a-z0-9_]*)이 아니다: " + value);
        }
    }
}
