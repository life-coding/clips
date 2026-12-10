package dev.clipsplatform.data.store.clickhouse.query;

// IR 원천 entities(spec/ir/README.md §3.4, S12) → ClickHouse 개체 상태 표(schema/ddl/clickhouse/README.md §8, F13). 칸 대응은 엔진
// 안에만 둔다 — 상태 칸 이름(first_time, events …)은 IR에 나가지 않는다.

import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.source.EntitySource;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.query.FieldLocator.Location;
import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 개체 행 집합의 SQL과 필드 자리.
 *
 * <p><b>매개변수 뷰 {@code entity_seen}이 아니라 상태 표를 직접 읽는다.</b> 뷰와 같은 식(F13 {@code createEntityView})에 보관 지평
 * {@code day >= 오늘 − 보관 일}을 더하기 위해서다: 지평은 {@code entity_first_seen}의 min 범위도 줄여야 하는데, 뷰 밖의 WHERE는
 * 이미 모은 값에 걸려 그것을 못 한다(F13 "H가 읽을 것 — 보관"). 뷰에는 질의 시각에 따라 바뀌는 식을 두지 않는다는 F13 결정을
 * 그대로 두고, "오늘"은 기준 구현과 같은 시계로 엔진이 정한다. 상태 표는 병합 전 행이 (키, 날)마다 여럿이라 늘 GROUP BY 한다.
 *
 * <p>칸 이름에 접두어({@code e_})를 붙이는 이유는 {@link AttackRows}와 같다(별칭 치환). 모은 값의 별칭({@code x_*})이 상태 칸
 * 이름과 다른 이유: 같으면 ClickHouse가 별칭을 집계 인자에서도 봐 집계 안의 집계가 된다(F13 뷰와 같은 이유).
 *
 * <p>불변이고 스레드 안전하다.
 */
final class EntityRows implements SourceRows {

    /** 칸 이름 접두어. */
    private static final String PREFIX = "e_";
    private static final String SITE = PREFIX + "site";

    /**
     * 개체 키를 한 글자열로: 고정 폭 숫자(device_type 10자, device_id 20자, site 10자) + category·entity_kind·entity_value를
     * {@code \0}으로 이은 것. 앞 둘은 식별자라 {@code \0}이 없어, 코드 포인트 순서가 곧 (device_type, device_id, site, category,
     * entity_kind, entity_value) 순서다 — 기준 구현 MemoryEntities의 행 순서와 같다.
     */
    private static final String KEY_EXPRESSION = "concat(leftPad(toString(`e_device_type`), 10, '0'), "
            + "leftPad(toString(`e_device_id`), 20, '0'), leftPad(toString(`" + SITE + "`), 10, '0'), "
            + "`e_category`, '\\0', `e_entity_kind`, '\\0', `e_entity_value`)";

    /** 칸 하나: IR 필드, 모은 행에서 만드는 식, 값 타입, NULL 가능. */
    private record Column(String field, String expression, FieldValueType type, boolean nullable) {
        String alias() {
            return PREFIX + field;
        }
    }

    private final StorageLayout.EntitySeenTable table;
    private final Clock clock;
    private final List<Column> columns;
    private final Map<String, Location> locations;

    /**
     * @param table 저장소의 개체 상태 표 설정(표 이름, 보관 일)
     * @param clock 보관 지평의 "오늘"(UTC)
     */
    EntityRows(StorageLayout.EntitySeenTable table, Clock clock) {
        this.table = table;
        this.clock = clock;
        this.columns = List.of(
                new Column(EntitySource.DEVICE_TYPE, "toInt32(`device_type`)", FieldValueType.INT32, false),
                new Column(EntitySource.DEVICE_ID, "toInt64(`device_id`)", FieldValueType.INT64, false),
                // 상태 표의 카테고리는 저장소 설정의 카테고리 이름(키 꼴 — 소문자)이라 ci 비교 키 칸이 따로 필요 없다.
                new Column(EntitySource.CATEGORY, "toString(`category`)", FieldValueType.STRING, false),
                new Column(EntitySource.KIND, "toString(`entity_kind`)", FieldValueType.STRING, false),
                new Column(EntitySource.VALUE, "`entity_value`", FieldValueType.STRING, false),
                new Column(EntitySource.IP, "`entity_ip`", FieldValueType.IP, true),
                new Column(EntitySource.PORT, "`entity_port`", FieldValueType.INT32, true),
                new Column(EntitySource.FIRST_SEEN, "`x_first`", FieldValueType.TIMESTAMP, false),
                new Column(EntitySource.LAST_SEEN, "`x_last`", FieldValueType.TIMESTAMP, false),
                new Column(EntitySource.EVENTS, "toInt64(`x_events`)", FieldValueType.INT64, false),
                new Column(EntitySource.DAYS, "toInt32(`x_days`)", FieldValueType.INT32, false));
        Map<String, Location> out = new LinkedHashMap<>();
        for (Column column : columns) {
            StringEquality rule = StringEquality.of(EntitySource.REGISTRY.find(column.field()));
            out.put(column.field(), new Location(column.alias(), null, column.type(), column.nullable(), false,
                    List.of(), rule, null));
        }
        this.locations = Collections.unmodifiableMap(out);
    }

    @Override
    public Source source() {
        return Source.ENTITIES;
    }

    @Override
    public List<String> fields() {
        List<String> out = new ArrayList<>();
        for (Column column : columns) {
            out.add(column.field());
        }
        return out;
    }

    @Override
    public Optional<Location> locate(String field) {
        return Optional.ofNullable(locations.get(field));
    }

    @Override
    public FilterCompiler compiler(SqlParams params) {
        return new FilterCompiler(name -> locations.containsKey(name) ? List.of(locations.get(name)) : List.of(),
                params);
    }

    @Override
    public String keyExpression() {
        return KEY_EXPRESSION;
    }

    @Override
    public String rowTimeField() {
        return EntitySource.FIRST_SEEN;
    }

    @Override
    public Set<String> alwaysFields() {
        return Set.of(EntitySource.FIRST_SEEN, EntitySource.LAST_SEEN);
    }

    @Override
    public String cursorFormat() {
        return "e1";
    }

    /** 실제로 읽는 구간(응답 {@code meta.covered}). {@link #rows}와 같은 시계·같은 날 계산이다. */
    Optional<TimeRange> covered(TimeRange range) {
        return EntitySource.covered(range, LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC), table.retentionDays());
    }

    /**
     * 테넌트·site·넓힌 날 범위·보관 지평을 건 개체 행(spec/ir/README.md §3.4 표). 칸: {@code e_<필드>}, {@code e_site}.
     */
    @Override
    public String rows(TimeRange range, ExecutionContext ctx, SqlParams params) {
        LocalDate today = LocalDate.ofInstant(clock.instant(), ZoneOffset.UTC);
        LocalDate horizon = EntitySource.horizonDay(today, table.retentionDays());
        LocalDate fromDay = EntitySource.fromDay(range.from());
        if (fromDay.isBefore(horizon)) {
            fromDay = horizon;
        }
        String day = "`" + StorageLayout.ENTITY_DAY_COLUMN + "`";
        String from = params.add("Date", fromDay.toString());
        String inRange = day + " >= " + from;
        StringBuilder where = new StringBuilder();
        // 테넌트가 가장 먼저다. IR이 아니라 실행 맥락에서만 온다(ADR-0002). 정렬 키의 첫 칸이라 그 범위만 읽는다.
        where.append("`tenant_id` = ").append(params.add("UInt32", Integer.toUnsignedString(ctx.tenantId())));
        if (!ctx.siteIds().isEmpty()) {
            List<String> sites = new ArrayList<>();
            for (Integer site : new TreeSet<>(ctx.siteIds())) {
                sites.add(Integer.toUnsignedString(site));
            }
            where.append(" AND `site_id` IN ").append(params.add("Array(UInt32)", "[" + String.join(",", sites) + "]"));
        }
        where.append(" AND ").append(day).append(" >= ").append(params.add("Date", horizon.toString()));
        where.append(" AND ").append(day).append(" < ").append(params.add("Date",
                EntitySource.toDay(range.to()).toString()));
        String keys = "`tenant_id`, `site_id`, `device_type`, `device_id`, `category`, `entity_kind`, `entity_value`, "
                + "`entity_ip`, `entity_port`";
        // F13 뷰와 같은 식: 처음 본 날만 기간 시작으로 자르지 않는다(지평 안, to 이전 전체).
        String state = "SELECT " + keys
                + ", min(`" + StorageLayout.ENTITY_FIRST_COLUMN + "`) AS `x_first`"
                + ", maxIf(`" + StorageLayout.ENTITY_LAST_COLUMN + "`, " + inRange + ") AS `x_last`"
                + ", sumIf(`" + StorageLayout.ENTITY_EVENTS_COLUMN + "`, " + inRange + ") AS `x_events`"
                + ", uniqExactIf(" + day + ", " + inRange + ") AS `x_days`"
                + " FROM `" + table.table() + "` WHERE " + where
                + " GROUP BY " + keys + " HAVING `x_events` > 0";
        List<String> select = new ArrayList<>();
        for (Column column : columns) {
            select.add(column.expression() + " AS `" + column.alias() + "`");
        }
        select.add("`site_id` AS `" + SITE + "`");
        return "SELECT " + String.join(", ", select) + " FROM (" + state + ")";
    }
}
