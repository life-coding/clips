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
    /**
     * {@code JournalRecord.expand_index}(F11, spec/journal/expand.md §6). 원문 찾기: 머리 행 = 같은
     * {@code (journal_stream, journal_generation)}의 {@code journal_offset − expand_index}.
     */
    public static final String EXPAND_INDEX_COLUMN = "expand_index";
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
    private final Optional<AttackStateTable> attackState;
    private final Optional<EntitySeenTable> entitySeen;

    /**
     * 원본 테이블 하나.
     *
     * @param name          테이블 이름 ({@code log_<category>})
     * @param category      카테고리
     * @param columns       컬럼. DDL 순서다
     * @param indexes       보조 인덱스
     * @param retentionDays 보관 기간(일)
     * @param indexGranularity 그래뉼 하나의 행 수({@code SETTINGS index_granularity})
     */
    public record Table(String name, String category, List<StoredColumn> columns, List<Index> indexes,
            int retentionDays, int indexGranularity) {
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
        DISTINCT,
        /** 최솟값({@code min_<f>}, F11). 값이 없는 레코드는 빼고, 하나도 없으면 NULL(spec/ir/README.md 3.21·3.22). */
        MIN,
        /** 최댓값({@code max_<f>}, F11). {@link #MIN}과 같은 규칙. */
        MAX,
        /**
         * 값 있는 레코드 수({@code count_<f>}, F11). {@code avg = sum(sum_<f>) ÷ sum(count_<f>)}(3.29) — 전체 건수로 나누지 않는다.
         * NULL과 NaN(3.24)은 세지 않는다.
         */
        VALUE_COUNT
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

    /**
     * 공격 단위 상태 표(F11, SC-R8·CT-Q1). 원본 테이블의 이벤트를 공격 식별자마다 한 행으로 모은 AggregatingMergeTree와,
     * 그 행을 최종 값으로 합쳐 {@code attack_state}(open·closed)를 붙인 보통 뷰다. README §7.
     *
     * @param table         상태 테이블 이름 ({@code <source>_attack_state})
     * @param view          읽는 뷰 이름 ({@code <source>_attacks})
     * @param mv            원본 → 상태 MV 이름
     * @param source        원본 테이블 이름
     * @param keyField      공격 식별자 필드
     * @param keyColumns    키(tenant_id, site_id, device_type, device_id, 공격 식별자). ORDER BY다
     * @param metricColumns 상태 컬럼(처음·마지막 시각, 속성 최댓값, 최고치, 단계 비트, 건수)
     * @param phaseField    단계 필드
     * @param phaseBits     단계 값 → 비트(enum 순서)
     * @param closedBit     끝 단계의 비트
     * @param retentionDays 보관 기간(일, 원천 카테고리와 같다). 마지막 시각 기준
     * @param link          연결된 레코드 → 같은 표(S9). 없으면 빈 값
     */
    public record AttackStateTable(String table, String view, String mv, String source, String keyField,
            List<RollupColumn> keyColumns, List<RollupColumn> metricColumns, String phaseField,
            Map<String, Integer> phaseBits, int closedBit, int retentionDays, Optional<AttackLinkView> link) {
        public AttackStateTable {
            keyColumns = List.copyOf(keyColumns);
            metricColumns = List.copyOf(metricColumns);
            phaseBits = Collections.unmodifiableMap(new LinkedHashMap<>(phaseBits));
        }
    }

    /**
     * 연결된 레코드가 공격 상태 표에 더하는 것(S9). 연결된 레코드는 자기 칸({@code linked_max_<f>}, 마지막 시각)만 채우고 원천 칸은
     * 중립값(처음 시각 = 표현 가능한 가장 늦은 시각, 마지막 시각 = 0, 단계 0, 건수 0)으로 둔다 — 원천 행과 합쳐져도 값을 바꾸지 않는다.
     * 읽는 뷰는 건수 0인 키(원천 레코드가 없는 공격)를 거른다.
     *
     * @param mv          연결 원본 → 상태 MV 이름
     * @param source      연결 원본 테이블 이름
     * @param keyField    연결 원본의 공격 식별자 필드
     * @param peaks       원천 최고치 컬럼 이름({@code max_<f>}) → 연결 최고치 컬럼({@code linked_max_<f>}, 필드는 연결 원본의 필드)
     * @param lastColumn  연결 레코드의 마지막 시각 컬럼. 보관(TTL)이 원천 행 없이 먼저 들어온 연결 행을 바로 지우지 않게 둔다
     */
    public record AttackLinkView(String mv, String source, String keyField, Map<String, RollupColumn> peaks,
            RollupColumn lastColumn) {
        public AttackLinkView {
            peaks = Collections.unmodifiableMap(new LinkedHashMap<>(peaks));
        }
    }

    /** 개체 값의 모양(F13). 값 칸 {@code entity_value}의 글자 표현과 타입 칸({@code entity_ip}·{@code entity_port})을 정한다. */
    public enum EntityValueShape {
        /** ip 필드. {@code entity_ip}에 값, 글자는 정규 표기(IPv4 점 십진, IPv6 소문자 축약). */
        IP,
        /** {@code _port}로 끝나는 int32 필드. {@code entity_port}에 값, 글자는 10진. */
        PORT,
        /** 그 밖의 정수 필드. 글자는 10진. */
        INTEGER,
        /** 문자열(string·country). 글자는 레코드 값 그대로 — ci 필드도 접지 않는다(spec/ir/README.md §3.4). */
        TEXT
    }

    /**
     * 개체 종류 하나의 MV(F13).
     *
     * @param mv          MV 이름 ({@code mv_entity_seen_daily_<category>_<field>})
     * @param category    원천 카테고리. 표의 {@code category} 값
     * @param source      원본 테이블 이름
     * @param field       값을 읽는 필드 = {@code entity_kind} 값
     * @param shape       값 모양
     * @param actions     비면 조건 없음. 있으면 {@code action}의 비교 키가 이 값 가운데 하나인 레코드만
     * @param actionValue {@code action}의 비교 값 식(비교 키 칸이 있으면 {@code ifNull(action__key, action)}). 조건이 없으면 빈 문자열
     */
    public record EntityKindView(String mv, String category, String source, String field, EntityValueShape shape,
            List<String> actions, String actionValue) {
        public EntityKindView {
            actions = List.copyOf(actions);
        }
    }

    /**
     * 개체 상태 표(F13, spec/ir/README.md §3.4). (장비, 카테고리, 종류, 값, UTC 날)마다 건수·처음·마지막 시각을 모은
     * AggregatingMergeTree와, 날 범위를 받아 §3.4 행으로 합치는 매개변수 뷰다. README §8.
     *
     * @param table         상태 표 이름 ({@code entity_seen_daily})
     * @param view          읽는 매개변수 뷰 이름 ({@code entity_seen})
     * @param keyColumns    키 = ORDER BY 순서(합쳐지는 단위)
     * @param valueColumns  값 칸(타입 칸 둘 + 건수·처음·마지막)
     * @param kinds         종류별 MV
     * @param retentionDays 보관(일, {@code day} 기준)
     */
    public record EntitySeenTable(String table, String view, List<RollupColumn> keyColumns,
            List<RollupColumn> valueColumns, List<EntityKindView> kinds, int retentionDays) {
        public EntitySeenTable {
            keyColumns = List.copyOf(keyColumns);
            valueColumns = List.copyOf(valueColumns);
            kinds = List.copyOf(kinds);
        }
    }

    /** 개체 상태 표 이름. spec/ir/README.md §3.4가 정한 이름이다. */
    public static final String ENTITY_TABLE = "entity_seen_daily";
    /** 개체 상태 표를 읽는 매개변수 뷰 이름. */
    public static final String ENTITY_VIEW = "entity_seen";
    /** 개체 상태 표 칸 이름. 읽는 쪽(H)이 쓴다. */
    public static final String ENTITY_KIND_COLUMN = "entity_kind";
    public static final String ENTITY_VALUE_COLUMN = "entity_value";
    public static final String ENTITY_DAY_COLUMN = "day";
    public static final String ENTITY_IP_COLUMN = "entity_ip";
    public static final String ENTITY_PORT_COLUMN = "entity_port";
    public static final String ENTITY_EVENTS_COLUMN = "events";
    public static final String ENTITY_FIRST_COLUMN = "first_time";
    public static final String ENTITY_LAST_COLUMN = "last_time";
    /** 조치 조건(entity.action.*)이 보는 공통 필드. spec/ir/README.md §3.4 "(카테고리, 필드[, action 값 목록])". */
    public static final String ENTITY_ACTION_FIELD = "action";

    /** 상태 표의 연결 레코드 마지막 시각 컬럼(S9). */
    public static final String ATTACK_LINKED_LAST_COLUMN = "linked_max_event_time";

    /** 상태 표의 처음 시각 컬럼. */
    public static final String ATTACK_FIRST_COLUMN = "min_event_time";
    /** 상태 표의 마지막 시각 컬럼. */
    public static final String ATTACK_LAST_COLUMN = "max_event_time";
    /** 상태 표의 단계 비트 컬럼({@code groupBitOr}). */
    public static final String ATTACK_PHASES_COLUMN = "phase_bits_state";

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
        this.attackState = hints.attackState().map(a -> buildAttackState(a, byName));
        this.entitySeen = hints.entitySeen().map(e -> buildEntitySeen(e, byName));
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

    /** 공격 단위 상태 표. 힌트에 {@code attack.*}가 없으면 빈 값. */
    public Optional<AttackStateTable> attackState() {
        return attackState;
    }

    /** 개체 상태 표(F13). 힌트에 {@code entity.kinds}가 없으면 빈 값. */
    public Optional<EntitySeenTable> entitySeen() {
        return entitySeen;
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
        // 모든 원본 테이블에 둔다(expand.md §6은 log_metrics만 필수). 테이블마다 모양이 같아야 writer·질의가 한 길을 탄다.
        // 펼치지 않은 행은 늘 0이라 압축 뒤 거의 공간을 쓰지 않는다. 값은 64 미만(§5)이라 UInt8이다.
        columns.add(new StoredColumn(EXPAND_INDEX_COLUMN, "UInt8", Source.EXPAND_INDEX, 0, ""));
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
        int skipGranularity = hints.skipIndexGranularity();
        for (String name : hints.bloomFilter()) {
            if (columnNames.contains(name)) {
                indexes.add(new Index("idx_" + name + "_bloom", ClickHouseDdl.q(name), "bloom_filter(0.01)",
                        skipGranularity));
            }
        }
        for (String name : hints.ngram()) {
            if (columnNames.contains(name)) {
                indexes.add(new Index("idx_" + name + "_ngram", lowerExpression(name), "ngrambf_v1(3, 65536, 2, 0)",
                        skipGranularity));
            }
        }
        for (String name : hints.token()) {
            if (columnNames.contains(name)) {
                indexes.add(new Index("idx_" + name + "_token", lowerExpression(name), "tokenbf_v1(32768, 3, 0)",
                        skipGranularity));
            }
        }
        // 원문 토큰 인덱스: 필드를 지정하지 않은 "아무 데나 이 문자열" 검색의 유일한 가속 수단이다.
        // raw는 스키마 필드가 아니므로 index.tokenbf가 아니라 전용 힌트로 켠다. 원문은 대소문자가
        // 섞여 오므로 소문자로 접은 식에 건다 — 질의도 같은 식을 써야 인덱스가 쓰인다.
        if (hints.rawTokenbf() && columnNames.contains(RAW_COLUMN)) {
            indexes.add(new Index("idx_" + RAW_COLUMN + "_token", "lower(" + ClickHouseDdl.q(RAW_COLUMN) + ")",
                    "tokenbf_v1(65536, 3, 0)", skipGranularity));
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
        return new Table(TABLE_PREFIX + category, category, columns, indexes, hints.retentionDays(category),
                hints.indexGranularity());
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
        // F11: min·max·avg 상태(spec/ir/README.md 3.29). 값이 없는 레코드는 빼므로 Nullable 그대로 둔다 — 그룹에 값이 하나도
        // 없으면 NULL로 남아 3.22(빈 입력은 null)를 지킨다.
        for (String field : decl.mins()) {
            metrics.add(new RollupColumn("min_" + field, "SimpleAggregateFunction(min, "
                    + orderedType(sources, field, decl, "min") + ")", field, Optional.of(MetricKind.MIN)));
        }
        for (String field : decl.maxes()) {
            metrics.add(new RollupColumn("max_" + field, "SimpleAggregateFunction(max, "
                    + orderedType(sources, field, decl, "max") + ")", field, Optional.of(MetricKind.MAX)));
        }
        for (String field : decl.avgs()) {
            String type = columnType(sources, field, decl);
            String sumType = switch (type) {
                case "Nullable(Int32)", "Nullable(Int64)" -> "Int64";
                case "Nullable(Float64)" -> "Float64";
                default -> throw new IllegalArgumentException("rollup." + decl.name() + ".avg: 숫자 필드가 아니다: "
                        + field + " " + type);
            };
            // 평균의 분자는 합계와 같은 열이다. sums에 이미 있으면 다시 만들지 않는다.
            if (!decl.sums().contains(field)) {
                metrics.add(new RollupColumn("sum_" + field, "SimpleAggregateFunction(sum, " + sumType + ")", field,
                        Optional.of(MetricKind.SUM)));
            }
            metrics.add(new RollupColumn("count_" + field, "SimpleAggregateFunction(sum, UInt64)", field,
                    Optional.of(MetricKind.VALUE_COUNT)));
        }
        Set<String> metricNames = new TreeSet<>();
        for (RollupColumn column : metrics) {
            if (!metricNames.add(column.name())) {
                throw new IllegalArgumentException("rollup." + decl.name() + ": 지표 컬럼이 겹친다: " + column.name());
            }
        }
        return new Rollup(ROLLUP_PREFIX + decl.name() + "_" + interval, decl.name(), interval,
                sources.stream().map(Table::name).toList(), keys, metrics, hints.rollupRetentionDays(interval));
    }

    // min·max는 순서가 있는 수·시각 타입에만(spec/ir/README.md 3.20).
    private static String orderedType(List<Table> sources, String field, StorageHints.Rollup decl, String op) {
        String type = columnType(sources, field, decl);
        return switch (type) {
            case "Nullable(Int32)", "Nullable(Int64)", "Nullable(Float64)", "Nullable(" + TIMESTAMP_TYPE + ")" -> type;
            default -> throw new IllegalArgumentException("rollup." + decl.name() + "." + op
                    + ": 수·시각 필드가 아니다: " + field + " " + type);
        };
    }

    // ---------------------------------------------------------------- 공격 단위 상태 표

    private AttackStateTable buildAttackState(StorageHints.AttackState decl, Map<String, FieldMeta> byName) {
        String where = "attack.";
        Table source = tableForCategory(decl.source()).orElseThrow(() -> new IllegalArgumentException(
                where + "source: 원본 테이블이 없는 카테고리: " + decl.source()));
        FieldMeta key = requireField(byName, where + "key", decl.key());
        if (key.type() != FieldType.STRING || source.column(decl.key()).isEmpty()) {
            throw new IllegalArgumentException(where + "key: 원천의 string 필드여야 한다: " + decl.key());
        }
        FieldMeta phase = requireField(byName, where + "phase", decl.phase());
        if (phase.type() != FieldType.STRING || source.column(decl.phase()).isEmpty()) {
            throw new IllegalArgumentException(where + "phase: 원천의 string 필드여야 한다: " + decl.phase());
        }
        // 단계 값 하나에 비트 하나(attack.phases 순서). 값은 SQL 상수가 되므로 이름 꼴만 받는다(StorageHints가 검사했다).
        // 목록에 없는 값은 비트가 없다(0) — 단계 수에 세지 않는다.
        Map<String, Integer> bits = new LinkedHashMap<>();
        for (String value : decl.phases()) {
            if (!IDENTIFIER.matcher(value).matches()) {
                throw new IllegalArgumentException(where + "phase: 이름 꼴이 아닌 단계 값: " + value);
            }
            bits.put(value, 1 << bits.size());
        }
        if (bits.size() > 8) {
            throw new IllegalArgumentException(where + "phase: 단계가 8개를 넘는다(UInt8 비트): " + bits.keySet());
        }
        Integer closed = bits.get(decl.closedPhase());
        if (closed == null) {
            throw new IllegalArgumentException(where + "closed_phase: 단계 값이 아니다: " + decl.closedPhase());
        }
        String tenant = name(FieldIds.TENANT_ID);
        String site = name(FieldIds.SITE_ID);
        String deviceType = name(FieldIds.DEVICE_TYPE);
        String deviceId = name(FieldIds.DEVICE_ID);
        List<RollupColumn> keys = new ArrayList<>();
        for (String header : List.of(tenant, site, deviceType, deviceId)) {
            keys.add(new RollupColumn(header, source.column(header).orElseThrow().type(), header, Optional.empty()));
        }
        // 키는 NULL이 아니다: 식별자가 없는 레코드는 MV가 거른다(어느 공격인지 모른다).
        keys.add(new RollupColumn(decl.key(), "String", decl.key(), Optional.empty()));

        String eventTime = name(FieldIds.EVENT_TIME);
        List<RollupColumn> metrics = new ArrayList<>();
        metrics.add(new RollupColumn(ATTACK_FIRST_COLUMN, "SimpleAggregateFunction(min, " + TIMESTAMP_TYPE + ")",
                eventTime, Optional.of(MetricKind.MIN)));
        metrics.add(new RollupColumn(ATTACK_LAST_COLUMN, "SimpleAggregateFunction(max, " + TIMESTAMP_TYPE + ")",
                eventTime, Optional.of(MetricKind.MAX)));
        for (String attribute : decl.attributes()) {
            FieldMeta field = requireField(byName, where + "attributes", attribute);
            if (field.type() != FieldType.STRING || source.column(attribute).isEmpty()) {
                throw new IllegalArgumentException(where + "attributes: 원천의 string 필드여야 한다: " + attribute);
            }
            metrics.add(new RollupColumn("max_" + attribute, "SimpleAggregateFunction(max, Nullable(String))",
                    attribute, Optional.of(MetricKind.MAX)));
        }
        StorageHints.Rollup asRollup = new StorageHints.Rollup("attack", List.of(decl.source()), List.of(),
                List.of(), List.of());
        for (String peak : decl.peaks()) {
            metrics.add(new RollupColumn("max_" + peak, "SimpleAggregateFunction(max, "
                    + orderedType(List.of(source), peak, asRollup, "peaks") + ")", peak, Optional.of(MetricKind.MAX)));
        }
        metrics.add(new RollupColumn(ATTACK_PHASES_COLUMN, "SimpleAggregateFunction(groupBitOr, UInt8)",
                decl.phase(), Optional.empty()));
        metrics.add(new RollupColumn(COUNT_COLUMN, "SimpleAggregateFunction(sum, UInt64)", "",
                Optional.of(MetricKind.COUNT)));
        String table = decl.source() + "_attack_state";
        Optional<AttackLinkView> link = decl.link().map(l -> buildAttackLink(l, decl, source, byName, table, eventTime));
        return new AttackStateTable(table, decl.source() + "_attacks", VIEW_PREFIX + table, source.name(), decl.key(),
                keys, metrics, decl.phase(), bits, closed, hints.retentionDays(decl.source()), link);
    }

    private AttackLinkView buildAttackLink(StorageHints.AttackLink decl, StorageHints.AttackState attack, Table own,
            Map<String, FieldMeta> byName, String table, String eventTime) {
        String where = "attack.link.";
        if (decl.source().equals(attack.source())) {
            throw new IllegalArgumentException(where + "source: 원천과 같은 카테고리다: " + decl.source());
        }
        Table linked = tableForCategory(decl.source()).orElseThrow(() -> new IllegalArgumentException(
                where + "source: 원본 테이블이 없는 카테고리: " + decl.source()));
        FieldMeta key = requireField(byName, where + "key", decl.key());
        if (key.type() != FieldType.STRING || linked.column(decl.key()).isEmpty()) {
            throw new IllegalArgumentException(where + "key: 연결 원본의 string 필드여야 한다: " + decl.key());
        }
        StorageHints.Rollup ownRollup = new StorageHints.Rollup("attack", List.of(attack.source()), List.of(),
                List.of(), List.of());
        StorageHints.Rollup linkedRollup = new StorageHints.Rollup("attack.link", List.of(decl.source()), List.of(),
                List.of(), List.of());
        Map<String, RollupColumn> peaks = new LinkedHashMap<>();
        decl.peaks().forEach((peak, field) -> {
            requireField(byName, where + "peak." + peak, field);
            String ownType = orderedType(List.of(own), peak, ownRollup, "peaks");
            String linkedType = orderedType(List.of(linked), field, linkedRollup, "peak." + peak);
            // 뷰가 두 값의 greatest를 낸다. 타입이 다르면 결과 타입이 원천 칸과 달라져 읽는 쪽(H) 계약이 흔들린다.
            if (!ownType.equals(linkedType)) {
                throw new IllegalArgumentException(where + "peak." + peak + ": 타입이 원천과 다르다: " + ownType + " vs "
                        + linkedType);
            }
            peaks.put("max_" + peak, new RollupColumn("linked_max_" + peak, "SimpleAggregateFunction(max, " + linkedType
                    + ")", field, Optional.of(MetricKind.MAX)));
        });
        RollupColumn last = new RollupColumn(ATTACK_LINKED_LAST_COLUMN, "SimpleAggregateFunction(max, " + TIMESTAMP_TYPE
                + ")", eventTime, Optional.of(MetricKind.MAX));
        return new AttackLinkView(VIEW_PREFIX + table + "_" + decl.source(), linked.name(), decl.key(), peaks, last);
    }

    // ---------------------------------------------------------------- 개체 상태 표 (F13)

    private EntitySeenTable buildEntitySeen(StorageHints.EntitySeen decl, Map<String, FieldMeta> byName) {
        String tenant = name(FieldIds.TENANT_ID);
        String site = name(FieldIds.SITE_ID);
        String deviceType = name(FieldIds.DEVICE_TYPE);
        String deviceId = name(FieldIds.DEVICE_ID);
        Table any = tables.get(0);
        List<RollupColumn> keys = new ArrayList<>();
        // 키 순서 = 정렬 키. 테넌트 선두(docs/architecture.md §5.1), 그다음 종류·값: 콘텐츠 질의는 늘 종류를 고르고(§4.30),
        // 개체 하나 찾기(옆 패널)는 값으로 찾는다. 날은 끝 — "처음 본 날"은 기간 끝 이전의 모든 날을 읽으므로 날로 좁히는 이득이 적다.
        keys.add(new RollupColumn(tenant, any.column(tenant).orElseThrow().type(), tenant, Optional.empty()));
        keys.add(new RollupColumn(ENTITY_KIND_COLUMN, "LowCardinality(String)", "", Optional.empty()));
        keys.add(new RollupColumn(ENTITY_VALUE_COLUMN, "String", "", Optional.empty()));
        // 원본 테이블에서는 상수(ALIAS)라 옮길 칸이 없다 — field를 비워 두고 MV가 종류의 카테고리 상수를 넣는다.
        keys.add(new RollupColumn(hints.categoryField(), "LowCardinality(String)", "", Optional.empty()));
        for (String header : List.of(site, deviceType, deviceId)) {
            keys.add(new RollupColumn(header, any.column(header).orElseThrow().type(), header, Optional.empty()));
        }
        keys.add(new RollupColumn(ENTITY_DAY_COLUMN, "Date", "", Optional.empty()));

        String eventTime = name(FieldIds.EVENT_TIME);
        List<RollupColumn> values = List.of(
                // 타입 칸은 키(종류·값)의 함수라 같은 키의 행은 늘 같은 값이다. 그래도 정렬 키 밖의 칸은 집계 함수여야 한다
                // (26.10이 거절한다 — 병합이 아무 값이나 남기므로). max는 같은 값끼리면 그 값이고 NULL은 NULL로 남는다.
                new RollupColumn(ENTITY_IP_COLUMN, "SimpleAggregateFunction(max, Nullable(IPv6))", "",
                        Optional.of(MetricKind.MAX)),
                new RollupColumn(ENTITY_PORT_COLUMN, "SimpleAggregateFunction(max, Nullable(Int32))", "",
                        Optional.of(MetricKind.MAX)),
                new RollupColumn(ENTITY_EVENTS_COLUMN, "SimpleAggregateFunction(sum, UInt64)", "",
                        Optional.of(MetricKind.COUNT)),
                new RollupColumn(ENTITY_FIRST_COLUMN, "SimpleAggregateFunction(min, " + TIMESTAMP_TYPE + ")", eventTime,
                        Optional.of(MetricKind.MIN)),
                new RollupColumn(ENTITY_LAST_COLUMN, "SimpleAggregateFunction(max, " + TIMESTAMP_TYPE + ")", eventTime,
                        Optional.of(MetricKind.MAX)));

        List<EntityKindView> kinds = new ArrayList<>();
        for (StorageHints.EntityKind kind : decl.kinds()) {
            kinds.add(buildEntityKind(kind, byName));
        }
        return new EntitySeenTable(ENTITY_TABLE, ENTITY_VIEW, keys, values, kinds, decl.retentionDays());
    }

    private EntityKindView buildEntityKind(StorageHints.EntityKind kind, Map<String, FieldMeta> byName) {
        String where = "entity.kinds: " + kind.id() + ": ";
        if (kind.category().equals(RAW_CATEGORY)) {
            throw new IllegalArgumentException(where + "원문 테이블에는 필드 값이 없다");
        }
        Table source = tableForCategory(kind.category()).orElseThrow(() -> new IllegalArgumentException(
                where + "원본 테이블이 없는 카테고리"));
        FieldMeta field = requireField(byName, "entity.kinds", kind.field());
        // 헤더 칸(장비·테넌트·시각)은 이미 키이거나 개체가 아니다. 카테고리 칸은 테이블 상수다.
        if (field.inHeader() || field.name().equals(hints.categoryField())
                || source.column(kind.field()).filter(c -> c.source() == Source.FIELD).isEmpty()) {
            throw new IllegalArgumentException(where + "원천 테이블의 공통·카테고리 필드가 아니다");
        }
        EntityValueShape shape = switch (field.type()) {
            case IP -> EntityValueShape.IP;
            // spec/ir/README.md §3.4: 이름이 _port로 끝나는 int32만 entity_port에 둔다.
            case INT32 -> kind.field().endsWith("_port") ? EntityValueShape.PORT : EntityValueShape.INTEGER;
            case INT64 -> EntityValueShape.INTEGER;
            case STRING, COUNTRY -> EntityValueShape.TEXT;
            // 실수·참거짓·시각은 "처음 본 값"이 뜻이 없고, 목록은 원소마다 펴야 해서 행 수를 예측할 수 없다.
            case DOUBLE, BOOL, TIMESTAMP, STRING_LIST, INT64_LIST -> throw new IllegalArgumentException(
                    where + "개체로 모을 수 없는 타입: " + field.type());
        };
        String actionValue = "";
        if (!kind.actions().isEmpty()) {
            StoredColumn action = source.column(ENTITY_ACTION_FIELD).orElseThrow(() -> new IllegalArgumentException(
                    where + "원천에 " + ENTITY_ACTION_FIELD + " 칸이 없다"));
            // 값은 SQL 상수가 된다(StorageHints가 이름 꼴만 받았다). 엔진은 리터럴을 비교 키로 접어 비교하므로(H5) 설정 값이 이미
            // 비교 키 꼴이어야 같은 레코드를 고른다 — 아니면 조건이 조용히 아무것도 고르지 않는다.
            for (String value : kind.actions()) {
                String key = EqualityKeys.rule(ENTITY_ACTION_FIELD).key(
                        dev.clipsplatform.data.query.FieldValueType.STRING, value);
                if (!key.equals(value)) {
                    throw new IllegalArgumentException(where + "조치 값이 비교 키 꼴(" + key + ")이 아니다: " + value);
                }
            }
            actionValue = source.keyColumn(action.name())
                    .map(k -> "ifNull(" + ClickHouseDdl.q(k.name()) + ", " + ClickHouseDdl.q(action.name()) + ")")
                    .orElse(ClickHouseDdl.q(action.name()));
        }
        return new EntityKindView(VIEW_PREFIX + ENTITY_TABLE + "_" + kind.category() + "_" + kind.field(),
                kind.category(), source.name(), kind.field(), shape, kind.actions(), actionValue);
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
