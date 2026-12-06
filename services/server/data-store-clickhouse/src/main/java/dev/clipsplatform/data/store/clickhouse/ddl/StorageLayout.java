package dev.clipsplatform.data.store.clickhouse.ddl;

import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.FieldIds.FieldMeta;
import dev.clipsplatform.data.schema.FieldIds.FieldType;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import dev.clipsplatform.data.store.clickhouse.ddl.StoredColumn.Source;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * ClickHouse 테이블 배치. <b>컬럼 목록은 스키마 생성물({@code :schema:model})에서 만든다</b> —
 * 손으로 적은 컬럼 목록이 없다. 저장소 쪽 선택(LowCardinality, 인덱스, 롤업, 보관 기간)만
 * {@link StorageHints}에서 온다.
 *
 * <p>스키마에 공통·카테고리 필드가 더해지면 다시 생성할 때 컬럼이 따라 생기고, 생성하지 않으면
 * {@code DdlUpToDateTest}가 실패한다. 스키마에 새 표준 타입이 생기면 타입 대응의 {@code switch}가
 * 컴파일되지 않는다.
 *
 * <p>불변이고 스레드 안전하다.
 */
public final class StorageLayout {

    /** 원본 테이블 이름 접두어. 제품명을 쓰지 않는다(ADR-0008). */
    public static final String TABLE_PREFIX = "log_";
    /**
     * 원문 테이블의 카테고리 이름(테이블 {@code log_raw}). <b>카테고리가 없는 레코드</b> — 파싱하지 않았거나(미등록 장비,
     * 로그 유형 없는 장비, {@code module_id} 0) 넣을 카테고리 테이블이 없는 레코드 — 를 담는다(lead 결정 2026-12-07, 작업 F10).
     * 스키마 카테고리가 아니므로 카테고리 필드 칸은 없고 헤더·공통 필드·원문만 있다. 공통 필드는 대개 NULL이다.
     * 다른 원본 테이블과 모양(헤더·공통·Map·원문)·파티션·TTL·정렬 키·멱등 규칙이 같아서 검색·건수·롤업이 같은 길을 탄다.
     */
    public static final String RAW_CATEGORY = dev.clipsplatform.data.query.fields.SchemaFieldRegistry.RAW_CATEGORY;
    /** 롤업 테이블 이름 접두어. */
    public static final String ROLLUP_PREFIX = "rollup_";
    /** 롤업 MV 이름 접두어. */
    public static final String VIEW_PREFIX = "mv_";

    /** 멱등 키(W2): 스트림 이름 컬럼. */
    public static final String STREAM_COLUMN = "journal_stream";
    /** 멱등 키(W2): Journal 세대 ID 컬럼(C7, store-writer.md §4.1). 이 변경 전 행은 빈 값이다. */
    public static final String GENERATION_COLUMN = "journal_generation";
    /** 멱등 키(W2): Journal offset 컬럼. */
    public static final String OFFSET_COLUMN = "journal_offset";
    /** {@code JournalRecord.schema_version}. */
    public static final String SCHEMA_VERSION_COLUMN = "schema_version";
    /** {@code JournalRecord.flags}. */
    public static final String FLAGS_COLUMN = "flags";
    /** {@code JournalRecord.raw}. */
    public static final String RAW_COLUMN = "raw";
    /** 롤업의 시간 버킷 컬럼. */
    public static final String BUCKET_COLUMN = "bucket";
    /** 롤업의 건수 컬럼. */
    public static final String COUNT_COLUMN = "event_count";

    /** 같은 블록을 다시 넣으면 걸러 낼 최근 블록 수(non_replicated_deduplication_window). */
    public static final int DEDUP_WINDOW_BLOCKS = 1000;

    private static final String TIMESTAMP_TYPE = "DateTime64(6, 'UTC')";
    private static final Pattern IDENTIFIER = Pattern.compile("[a-z][a-z0-9_]{0,62}");

    private final StorageHints hints;
    private final List<Table> tables;
    private final List<Rollup> rollups;

    /**
     * 원본 테이블 하나.
     *
     * @param name          테이블 이름 ({@code log_<category>})
     * @param category      카테고리
     * @param columns       컬럼. DDL 순서다
     * @param indexes       보조 인덱스
     * @param retentionDays 보관 기간(일)
     */
    public record Table(String name, String category, List<StoredColumn> columns, List<Index> indexes,
            int retentionDays) {
        public Table {
            columns = List.copyOf(columns);
            indexes = List.copyOf(indexes);
        }

        /** 필드 컬럼의 비교 키 컬럼. 키가 필요 없는 필드(cs, 숫자 등)면 빈 값. */
        public Optional<StoredColumn> keyColumn(String columnName) {
            return column(columnName + EqualityKeys.KEY_SUFFIX)
                    .filter(c -> c.source() == StoredColumn.Source.FIELD_KEY);
        }

        /** 이름으로 컬럼을 찾는다. */
        public Optional<StoredColumn> column(String columnName) {
            return columns.stream().filter(c -> c.name().equals(columnName)).findFirst();
        }
    }

    /**
     * 보조 인덱스 하나.
     *
     * @param name       인덱스 이름
     * @param expression 인덱스 식. 엔진이 WHERE에 <b>같은 식</b>을 써야 인덱스가 쓰인다
     * @param type       인덱스 종류와 인자
     * @param granularity 인덱스 granularity
     */
    public record Index(String name, String expression, String type, int granularity) {
    }

    /** 롤업 지표 종류. */
    public enum MetricKind {
        /** 행 수. {@code SimpleAggregateFunction(sum, UInt64)}. */
        COUNT,
        /** 합계. 없는 값은 0으로 더한다(InMemoryQueryEngine의 sum과 같다). */
        SUM,
        /** 근사 고유값 개수. {@code AggregateFunction(uniq, T)}. IR {@code approximate: true}에만 쓸 수 있다. */
        DISTINCT
    }

    /**
     * 롤업 컬럼 하나.
     *
     * @param name   컬럼 이름
     * @param type   ClickHouse 타입
     * @param field  차원·지표의 원천 필드 이름. 버킷·건수는 빈 문자열
     * @param kind   지표 종류. 차원·버킷이면 빈 값
     */
    public record RollupColumn(String name, String type, String field, Optional<MetricKind> kind) {
    }

    /**
     * 롤업 테이블 하나(이름 × 간격).
     *
     * @param name          테이블 이름 ({@code rollup_<롤업>_<간격>})
     * @param rollup        롤업 이름
     * @param interval      간격 ({@code 1m}·{@code 1h}·{@code 1d})
     * @param sources       원천 테이블 이름
     * @param keyColumns    차원 컬럼(tenant_id, 버킷, site_id, 선언 차원 순). ORDER BY다
     * @param metricColumns 지표 컬럼
     * @param retentionDays 보관 기간(일)
     */
    public record Rollup(String name, String rollup, String interval, List<String> sources,
            List<RollupColumn> keyColumns, List<RollupColumn> metricColumns, int retentionDays) {
        public Rollup {
            sources = List.copyOf(sources);
            keyColumns = List.copyOf(keyColumns);
            metricColumns = List.copyOf(metricColumns);
        }

        /** 원천 테이블에서 이 롤업으로 가는 MV 이름. */
        public String viewName(String sourceTable) {
            return VIEW_PREFIX + rollup + "_" + interval + "_" + sourceTable.substring(TABLE_PREFIX.length());
        }
    }

    private StorageLayout(StorageHints hints) {
        this.hints = hints;
        Map<String, FieldMeta> byName = modelFieldsByName();
        validateHints(hints, byName);
        List<Table> builtTables = new ArrayList<>();
        for (String category : hints.categories()) {
            builtTables.add(buildTable(category, byName));
        }
        if (hints.categories().contains(RAW_CATEGORY)) {
            throw new IllegalArgumentException("table.categories: " + RAW_CATEGORY + "는 원문 테이블 이름이라 쓸 수 없다");
        }
        // 원문 테이블은 마지막에 둔다: 카테고리 테이블의 순서(질의 UNION·기본 테이블)를 바꾸지 않는다.
        builtTables.add(buildTable(RAW_CATEGORY, byName));
        this.tables = List.copyOf(builtTables);
        List<Rollup> builtRollups = new ArrayList<>();
        for (StorageHints.Rollup rollup : hints.rollups()) {
            for (String interval : rollup.intervalsOr(hints.intervals())) {
                builtRollups.add(buildRollup(rollup, interval));
            }
        }
        this.rollups = List.copyOf(builtRollups);
    }

    /**
     * 스키마 생성물과 힌트로 배치를 만든다.
     *
     * @throws IllegalArgumentException 힌트가 스키마와 맞지 않는다(없는 이름, 맞지 않는 타입, 원천에 없는 차원)
     */
    public static StorageLayout of(StorageHints hints) {
        return new StorageLayout(hints);
    }

    /** 클래스패스의 힌트로 만든다. */
    public static StorageLayout load() {
        return of(StorageHints.load());
    }

    public StorageHints hints() {
        return hints;
    }

    public List<Table> tables() {
        return tables;
    }

    public List<Rollup> rollups() {
        return rollups;
    }

    /** 카테고리의 원본 테이블. */
    public Optional<Table> tableForCategory(String category) {
        return tables.stream().filter(t -> t.category().equals(category)).findFirst();
    }

    // ---------------------------------------------------------------- 원본 테이블

    private Table buildTable(String category, Map<String, FieldMeta> byName) {
        List<StoredColumn> columns = new ArrayList<>();
        columns.add(new StoredColumn(STREAM_COLUMN, "LowCardinality(String)", Source.JOURNAL_STREAM, 0, ""));
        columns.add(new StoredColumn(GENERATION_COLUMN, "LowCardinality(String)", Source.JOURNAL_GENERATION, 0, ""));
        columns.add(new StoredColumn(OFFSET_COLUMN, "UInt64", Source.JOURNAL_OFFSET, 0, ""));
        for (FieldMeta field : FieldIds.MODEL_FIELDS) {
            if (field.inHeader()) {
                columns.add(new StoredColumn(identifier(field.name()), headerType(field), Source.HEADER,
                        field.id(), ""));
            }
        }
        columns.add(new StoredColumn(SCHEMA_VERSION_COLUMN, "UInt32", Source.SCHEMA_VERSION, 0, ""));
        columns.add(new StoredColumn(FLAGS_COLUMN, "UInt32", Source.FLAGS, 0, ""));
        for (FieldMeta field : FieldIds.MODEL_FIELDS) {
            if (field.inHeader() || !inTable(field, category)) {
                continue;
            }
            if (field.name().equals(hints.categoryField())) {
                columns.add(new StoredColumn(identifier(field.name()), "LowCardinality(String)", Source.ALIAS, 0,
                        category));
                continue;
            }
            columns.add(new StoredColumn(identifier(field.name()), fieldType(field), Source.FIELD, field.id(), ""));
        }
        // 비교 키 컬럼은 필드 컬럼 뒤에 모아 둔다(EqualityKeys). 키가 필요 없는 필드에는 만들지 않는다.
        for (FieldMeta field : FieldIds.MODEL_FIELDS) {
            if (field.inHeader() || !inTable(field, category) || field.name().equals(hints.categoryField())) {
                continue;
            }
            boolean text = field.type() == FieldType.STRING || field.type() == FieldType.COUNTRY;
            if (text && EqualityKeys.needsKey(field.name(), EqualityKeys.valueType(field.type()))) {
                columns.add(new StoredColumn(identifier(field.name()) + EqualityKeys.KEY_SUFFIX, fieldType(field),
                        Source.FIELD_KEY, field.id(), ""));
            }
        }
        for (DeviceMap map : DeviceMap.values()) {
            columns.add(new StoredColumn(map.column(), map.columnType(), Source.DEVICE_MAP, 0, ""));
        }
        columns.add(new StoredColumn(DeviceMap.STR_KEY_COLUMN, DeviceMap.STR.columnType(), Source.DEVICE_KEY_MAP, 0,
                ""));
        columns.add(new StoredColumn(DeviceMap.STR_LIST_KEY_COLUMN, DeviceMap.STR_LIST.columnType(),
                Source.DEVICE_KEY_MAP, 0, ""));
        columns.add(new StoredColumn(DeviceMap.RAW_COLUMN, "Map(LowCardinality(String), String)",
                Source.DEVICE_RAW_MAP, 0, ""));
        columns.add(new StoredColumn(RAW_COLUMN, "String", Source.RAW, 0, ""));

        Set<String> columnNames = new TreeSet<>();
        for (StoredColumn column : columns) {
            if (!columnNames.add(column.name())) {
                throw new IllegalStateException(category + ": 컬럼 이름이 겹친다: " + column.name());
            }
        }

        List<Index> indexes = new ArrayList<>();
        // 재시작 때 "이 offset 뒤로 무엇이 이미 들어갔나"를 찾는 질의(store-clickhouse)가 전체를 훑지 않게 한다.
        // offset은 들어온 순서라 파트·그래뉼마다 범위가 좁다.
        indexes.add(new Index("idx_" + OFFSET_COLUMN, ClickHouseDdl.q(OFFSET_COLUMN), "minmax", 1));
        for (String name : hints.bloomFilter()) {
            if (columnNames.contains(name)) {
                indexes.add(new Index("idx_" + name + "_bloom", ClickHouseDdl.q(name), "bloom_filter(0.01)", 4));
            }
        }
        for (String name : hints.ngram()) {
            if (columnNames.contains(name)) {
                indexes.add(new Index("idx_" + name + "_ngram", lowerExpression(name), "ngrambf_v1(3, 65536, 2, 0)", 4));
            }
        }
        for (String name : hints.token()) {
            if (columnNames.contains(name)) {
                indexes.add(new Index("idx_" + name + "_token", lowerExpression(name), "tokenbf_v1(32768, 3, 0)", 4));
            }
        }

        for (Modules.Module module : Modules.MODULES) {
            if (!module.category().equals(category)) {
                continue;
            }
            Set<String> keys = new TreeSet<>();
            for (Parsers.Column column : Parsers.columnsOf(module.id())) {
                if (!keys.add(column.queryName())) {
                    // 같은 모듈에 같은 키가 둘이면 Map에서 한 값이 다른 값을 덮는다. 생성기가 section으로 갈랐어야 한다.
                    throw new IllegalStateException(module.key() + ": 장비 칸 질의 이름이 겹친다: " + column.queryName());
                }
                DeviceMap.forType(column.type());
                // A5: 공통·카테고리·헤더 이름과 겹치는 칸은 dev.<이름>이다. 겹치면 이름 하나가 두 자리를 가리킨다.
                if (byName.containsKey(column.queryName())) {
                    throw new IllegalStateException(module.key() + ": 장비 칸 질의 이름이 공통·카테고리 필드와 겹친다: "
                            + column.queryName());
                }
            }
        }
        return new Table(TABLE_PREFIX + category, category, columns, indexes, hints.retentionDays(category));
    }

    /**
     * ngram·token 인덱스 식. collation {@code ci}라 소문자로 만든 값에 건다.
     *
     * <p>{@code assumeNotNull}인 이유: ClickHouse의 ngram·token 인덱스는 Nullable 식을 받지 않는다
     * (26.10에서 확인). NULL은 빈 문자열이 되므로 엔진은 이 식과 함께 {@code IS NOT NULL}을 건다.
     */
    public static String lowerExpression(String column) {
        return "lower(assumeNotNull(" + ClickHouseDdl.q(column) + "))";
    }

    /** 원문 테이블({@code log_raw})이다. */
    public Optional<Table> rawTable() {
        return tableForCategory(RAW_CATEGORY);
    }

    private boolean inTable(FieldMeta field, String category) {
        return switch (field.layer()) {
            case "common" -> true;
            case "category" -> field.category().equals(category);
            default -> throw new IllegalStateException("모르는 계층: " + field.layer() + " (" + field.name() + ")");
        };
    }

    // 헤더 칸은 record.proto의 폭을 그대로 쓴다(uint32·uint64). 스키마 타입(int32)으로 좁히면 uint32 값의
    // 위쪽 절반이 음수가 된다. 값은 writer가 헤더에서 그대로 옮긴다.
    private static String headerType(FieldMeta field) {
        return switch (field.type()) {
            case TIMESTAMP -> TIMESTAMP_TYPE;
            case INT32 -> "UInt32";
            case INT64 -> "UInt64";
            default -> throw new IllegalStateException("헤더 칸의 타입을 다루지 않는다: " + field.name() + " "
                    + field.type());
        };
    }

    private String fieldType(FieldMeta field) {
        // 공통·카테고리 필드는 레코드에 없을 수 있다. "값이 없다"와 "빈 값"을 가르려면 NULL이 필요하다
        // (spec/ir/README.md §3.1·§3.3: 없는 값의 비교는 거짓, exists는 값이 담겼는가).
        return switch (field.type()) {
            case STRING -> hints.lowCardinality().contains(field.name())
                    ? "LowCardinality(Nullable(String))" : "Nullable(String)";
            case COUNTRY -> "LowCardinality(Nullable(String))";
            case INT32 -> "Nullable(Int32)";
            case INT64 -> "Nullable(Int64)";
            case DOUBLE -> "Nullable(Float64)";
            case BOOL -> "Nullable(Bool)";
            case IP -> "Nullable(IPv6)";
            case TIMESTAMP -> "Nullable(" + TIMESTAMP_TYPE + ")";
            // Array는 Nullable이 될 수 없어 "없음"과 "빈 목록"을 가를 수 없다. 공통 모델에 목록 필드가
            // 생기면 표현을 정해야 하므로 조용히 만들지 않고 멈춘다.
            case STRING_LIST, INT64_LIST -> throw new IllegalStateException(
                    "공통·카테고리 목록 필드는 v0 DDL이 다루지 않는다: " + field.name());
        };
    }

    // ---------------------------------------------------------------- 롤업

    private Rollup buildRollup(StorageHints.Rollup decl, String interval) {
        List<Table> sources = decl.sources().stream()
                .map(s -> tableForCategory(s).orElseThrow(
                        () -> new IllegalArgumentException("rollup." + decl.name() + ".sources: 원본 테이블이 없는 카테고리: " + s)))
                .toList();
        String tenant = name(FieldIds.TENANT_ID);
        String site = name(FieldIds.SITE_ID);

        List<RollupColumn> keys = new ArrayList<>();
        keys.add(new RollupColumn(tenant, columnType(sources, tenant, decl), tenant, Optional.empty()));
        keys.add(new RollupColumn(BUCKET_COLUMN, "DateTime('UTC')", "", Optional.empty()));
        keys.add(new RollupColumn(site, columnType(sources, site, decl), site, Optional.empty()));
        for (String dimension : decl.dimensions()) {
            if (dimension.equals(tenant) || dimension.equals(site)) {
                throw new IllegalArgumentException("rollup." + decl.name() + ".dimensions: " + dimension
                        + "는 언제나 붙으므로 적지 않는다");
            }
            keys.add(new RollupColumn(dimension, columnType(sources, dimension, decl), dimension, Optional.empty()));
        }
        // 문자열 차원의 비교 키(EqualityKeys)도 롤업에 담는다. 키는 값의 함수라 행 수를 늘리지 않는다.
        // 롤업에서 eq·in으로 거를 때 원본과 같은 규칙으로 비교하려고 둔다. field가 빈 열은 원천의 같은 이름 열을 옮긴다.
        for (String dimension : decl.dimensions()) {
            String keyName = dimension + EqualityKeys.KEY_SUFFIX;
            if (sources.stream().allMatch(t -> t.keyColumn(dimension).isPresent())) {
                keys.add(new RollupColumn(keyName, columnType(sources, keyName, decl), "", Optional.empty()));
            }
        }

        List<RollupColumn> metrics = new ArrayList<>();
        metrics.add(new RollupColumn(COUNT_COLUMN, "SimpleAggregateFunction(sum, UInt64)", "",
                Optional.of(MetricKind.COUNT)));
        for (String field : decl.sums()) {
            String type = columnType(sources, field, decl);
            String sumType = switch (type) {
                case "Nullable(Int32)", "Nullable(Int64)" -> "Int64";
                case "Nullable(Float64)" -> "Float64";
                default -> throw new IllegalArgumentException("rollup." + decl.name() + ".sums: 숫자 필드가 아니다: "
                        + field + " " + type);
            };
            metrics.add(new RollupColumn("sum_" + field, "SimpleAggregateFunction(sum, " + sumType + ")", field,
                    Optional.of(MetricKind.SUM)));
        }
        for (String field : decl.distinct()) {
            String type = columnType(sources, field, decl);
            metrics.add(new RollupColumn("distinct_" + field, "AggregateFunction(uniq, " + type + ")", field,
                    Optional.of(MetricKind.DISTINCT)));
        }
        return new Rollup(ROLLUP_PREFIX + decl.name() + "_" + interval, decl.name(), interval,
                sources.stream().map(Table::name).toList(), keys, metrics, hints.rollupRetentionDays(interval));
    }

    // 차원·지표 필드는 모든 원천 테이블에 같은 타입으로 있어야 한다. 하나라도 없으면 그 원천의 MV를 만들 수 없다.
    private static String columnType(List<Table> sources, String field, StorageHints.Rollup decl) {
        String type = null;
        for (Table source : sources) {
            StoredColumn column = source.column(field).orElseThrow(() -> new IllegalArgumentException(
                    "rollup." + decl.name() + ": " + source.name() + "에 없는 필드: " + field));
            if (column.source() == Source.DEVICE_MAP || column.source() == Source.DEVICE_RAW_MAP
                    || column.source() == Source.DEVICE_KEY_MAP
                    || column.source() == Source.RAW) {
                throw new IllegalArgumentException("rollup." + decl.name() + ": 공통·카테고리 필드가 아니다: " + field);
            }
            if (type != null && !type.equals(column.type())) {
                throw new IllegalArgumentException("rollup." + decl.name() + ": 원천마다 타입이 다르다: " + field);
            }
            type = column.type();
        }
        return type;
    }

    // ---------------------------------------------------------------- 힌트 검사

    private static void validateHints(StorageHints hints, Map<String, FieldMeta> byName) {
        FieldMeta categoryField = requireField(byName, "table.category_field", hints.categoryField());
        if (categoryField.inHeader() || categoryField.type() != FieldType.STRING
                || !categoryField.layer().equals("common")) {
            throw new IllegalArgumentException("table.category_field: 헤더 밖의 공통 string 필드여야 한다: "
                    + hints.categoryField());
        }
        Set<String> schemaCategories = new TreeSet<>();
        for (FieldMeta field : FieldIds.MODEL_FIELDS) {
            if (field.layer().equals("category")) {
                schemaCategories.add(field.category());
            }
        }
        for (String category : hints.categories()) {
            // 카테고리는 테이블마다 상수(ALIAS)다. 엔진은 리터럴만 접어 비교하므로 상수가 이미 비교 키 꼴이어야 한다.
            String key = EqualityKeys.rule(hints.categoryField()).key(
                    dev.clipsplatform.data.query.FieldValueType.STRING, category);
            if (!key.equals(category)) {
                throw new IllegalArgumentException("table.categories: 비교 키 꼴(" + key + ")이 아니다: " + category);
            }
            if (!schemaCategories.contains(category)) {
                throw new IllegalArgumentException("table.categories: 스키마에 필드가 있는 카테고리가 아니다: " + category);
            }
        }
        // 스키마의 카테고리를 빠뜨리면 그 카테고리의 로그가 갈 테이블이 없다. 빠뜨린 것을 조용히 두지 않는다.
        Set<String> moduleCategories = new TreeSet<>();
        for (Modules.Module module : Modules.MODULES) {
            moduleCategories.add(module.category());
        }
        if (!hints.categories().containsAll(moduleCategories)) {
            throw new IllegalArgumentException("table.categories: 매핑된 모듈의 카테고리를 모두 덮지 않는다: "
                    + moduleCategories);
        }
        for (String name : hints.lowCardinality()) {
            requireStringField(byName, "low_cardinality", name);
        }
        for (String name : hints.bloomFilter()) {
            FieldMeta field = requireField(byName, "index.bloom_filter", name);
            if (field.type() == FieldType.STRING_LIST || field.type() == FieldType.INT64_LIST) {
                throw new IllegalArgumentException("index.bloom_filter: 목록 필드: " + name);
            }
        }
        for (String name : hints.ngram()) {
            requireStringField(byName, "index.ngram", name);
        }
        for (String name : hints.token()) {
            requireStringField(byName, "index.tokenbf", name);
        }
    }

    private static FieldMeta requireField(Map<String, FieldMeta> byName, String key, String name) {
        FieldMeta field = byName.get(name);
        if (field == null) {
            throw new IllegalArgumentException(key + ": 공통·카테고리 필드가 아니다: " + name);
        }
        return field;
    }

    private static void requireStringField(Map<String, FieldMeta> byName, String key, String name) {
        FieldMeta field = requireField(byName, key, name);
        if (field.inHeader() || field.type() != FieldType.STRING) {
            throw new IllegalArgumentException(key + ": 헤더 밖의 string 필드여야 한다: " + name + " " + field.type());
        }
    }

    // 공통·카테고리 필드 이름은 카테고리를 가로질러 유일하다(field-index.json). 겹치면 컬럼 하나에 두 뜻이 생긴다.
    private static Map<String, FieldMeta> modelFieldsByName() {
        Map<String, FieldMeta> byName = new TreeMap<>();
        for (FieldMeta field : FieldIds.MODEL_FIELDS) {
            identifier(field.name());
            if (byName.put(field.name(), field) != null) {
                throw new IllegalStateException("공통·카테고리 필드 이름이 겹친다: " + field.name());
            }
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(byName));
    }

    private static String name(int fieldId) {
        return FieldIds.metaById(fieldId).orElseThrow().name();
    }

    // 필드 이름은 DDL 식별자가 된다. 생성물이라도 꼴을 확인해 식별자 자리에 다른 SQL이 들어갈 여지를 없앤다.
    private static String identifier(String name) {
        // "__"는 비교 키 컬럼 접미어(EqualityKeys.KEY_SUFFIX) 자리다. 필드 이름에 있으면 키 컬럼과 헷갈린다.
        if (!IDENTIFIER.matcher(name).matches() || name.contains("__")) {
            throw new IllegalStateException("식별자로 쓸 수 없는 필드 이름: " + name);
        }
        return name;
    }
}
