package dev.clipsplatform.data.store.clickhouse.query;

// IR 원천 attacks(spec/ir/README.md §3.3) → ClickHouse 공격 뷰(schema/ddl/clickhouse/README.md §7). 칸 대응은 엔진 안에만 둔다 —
// 뷰 칸 이름(started_at, phase_bits …)은 IR에 나가지 않는다.

import dev.clipsplatform.data.query.ExecutionContext;
import dev.clipsplatform.data.query.FieldValueType;
import dev.clipsplatform.data.query.fields.StringEquality;
import dev.clipsplatform.data.query.ir.Source;
import dev.clipsplatform.data.query.ir.TimeRange;
import dev.clipsplatform.data.query.source.AttackSource;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout;
import dev.clipsplatform.data.store.clickhouse.query.FieldLocator.Location;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 공격 행 집합의 SQL과 필드 자리.
 *
 * <p>{@link #rows}는 뷰에서 테넌트·site·기간 겹침({@code started_at < to AND last_seen >= from})을 건 행을 IR 타입의 칸
 * ({@code a_<필드>})으로 내는 부분 질의다. 필터는 그 위에서 {@link #compiler}로 건다 — 겹침과 필터의 순서가 기준 구현과 같다.
 *
 * <p>칸 이름에 접두어를 붙이는 이유: 뷰 칸과 같은 이름의 별칭(예: {@code toInt32(device_type) AS device_type})은 ClickHouse의
 * 별칭 치환이 같은 SELECT의 다른 식에서 뷰 칸 대신 별칭을 보게 만든다.
 *
 * <p>불변이고 스레드 안전하다.
 */
final class AttackRows implements SourceRows {

    /** 칸 이름 접두어. */
    private static final String PREFIX = "a_";
    /** 존의 비교 키 칸(ci). 기록 경로가 키를 저장하지 않는 뷰라 질의 때 만든다. */
    private static final String ZONE_KEY = PREFIX + "zone__k";

    /**
     * 공격 키를 한 글자열로: 고정 폭 숫자(device_type 10자, device_id 20자, site 10자) + attack_id. 코드 포인트 순서가 곧
     * (device_type, device_id, site, attack_id) 순서다 — 기준 구현 MemoryAttacks의 행 순서와 같아 커서·tiebreaker가 같은
     * 결과를 낸다(spec/ir/README.md §3.3 "검색").
     */
    static final String KEY_EXPRESSION = "concat(leftPad(toString(`a_device_type`), 10, '0'), "
            + "leftPad(toString(`a_device_id`), 20, '0'), leftPad(toString(`a_site`), 10, '0'), `a_attack_id`)";

    private final StorageLayout.AttackStateTable table;
    private final Map<String, Location> locations;

    /** 칸 하나: IR 필드, 뷰에서 만드는 식, 값 타입, NULL 가능. */
    private record Column(String field, String expression, FieldValueType type, boolean nullable) {
        String alias() {
            return PREFIX + field;
        }
    }

    private final List<Column> columns;

    /**
     * @param table 저장소의 공격 상태 표 설정(뷰 이름, 단계 비트)
     */
    AttackRows(StorageLayout.AttackStateTable table) {
        this.table = table;
        // 단계 비트 → 라벨 목록(enum 순서, sources.json). 저장소가 모르는 라벨은 행에 나타날 수 없다.
        List<String> phaseParts = new ArrayList<>();
        for (String label : AttackSource.PHASE_LABELS) {
            Integer bit = table.phaseBits().get(label);
            if (bit != null) {
                // 라벨은 StorageHints가 이름 꼴만 받은 상수다(SQL 상수로 써도 안전하다).
                phaseParts.add("if(bitAnd(`phase_bits`, " + bit + ") != 0, '" + label + "', '')");
            }
        }
        this.columns = List.of(
                new Column(AttackSource.DEVICE_TYPE, "toInt32(`device_type`)", FieldValueType.INT32, false),
                new Column(AttackSource.DEVICE_ID, "toInt64(`device_id`)", FieldValueType.INT64, false),
                new Column(AttackSource.ATTACK_ID, "`attack_id`", FieldValueType.STRING, false),
                new Column(AttackSource.ZONE, "`zone`", FieldValueType.STRING, true),
                new Column(AttackSource.STARTED_AT, "`started_at`", FieldValueType.TIMESTAMP, false),
                new Column(AttackSource.LAST_SEEN, "`last_seen`", FieldValueType.TIMESTAMP, false),
                new Column(AttackSource.PEAK_RATE, "`peak_rate`", FieldValueType.INT64, true),
                new Column(AttackSource.PHASES, "arrayFilter(x -> x != '', [" + String.join(", ", phaseParts) + "])",
                        FieldValueType.STRING_LIST, false),
                new Column(AttackSource.PHASE_COUNT, "toInt32(`phases`)", FieldValueType.INT32, false),
                new Column(AttackSource.STATE, "`attack_state`", FieldValueType.STRING, false),
                new Column(AttackSource.EVENTS, "toInt64(`events`)", FieldValueType.INT64, false));
        Map<String, Location> out = new LinkedHashMap<>();
        for (Column column : columns) {
            StringEquality rule = StringEquality.of(AttackSource.REGISTRY.find(column.field()));
            String keyColumn = column.field().equals(AttackSource.ZONE) ? ZONE_KEY : null;
            out.put(column.field(), new Location(column.alias(), null, column.type(), column.nullable(), false,
                    List.of(), rule, keyColumn));
        }
        this.locations = java.util.Collections.unmodifiableMap(out);
    }

    @Override
    public Source source() {
        return Source.ATTACKS;
    }

    @Override
    public String keyExpression() {
        return KEY_EXPRESSION;
    }

    @Override
    public String rowTimeField() {
        return AttackSource.STARTED_AT;
    }

    @Override
    public Set<String> alwaysFields() {
        return Set.of(AttackSource.STARTED_AT, AttackSource.LAST_SEEN);
    }

    @Override
    public String cursorFormat() {
        return "a1";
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

    /**
     * 테넌트·site·기간 겹침을 건 공격 행. 칸: {@code a_<필드>}, {@code a_zone__k}(존 비교 키), {@code a_site}.
     */
    @Override
    public String rows(TimeRange range, ExecutionContext ctx, SqlParams params) {
        List<String> select = new ArrayList<>();
        for (Column column : columns) {
            select.add(column.expression() + " AS `" + column.alias() + "`");
        }
        // 존 비교 키(ci): 기준 구현 StringEquality.lower와 같은 소문자 접기. 값이 없으면 NULL이라 keyed()가 값으로 떨어진다.
        select.add("lowerUTF8(`zone`) AS `" + ZONE_KEY + "`");
        select.add("`site_id` AS `a_site`");
        StringBuilder where = new StringBuilder();
        // 테넌트가 가장 먼저다. IR이 아니라 실행 맥락에서만 온다(ADR-0002).
        where.append("`tenant_id` = ").append(params.add("UInt32", Integer.toUnsignedString(ctx.tenantId())));
        if (!ctx.siteIds().isEmpty()) {
            List<String> sites = new ArrayList<>();
            for (Integer site : new TreeSet<>(ctx.siteIds())) {
                sites.add(Integer.toUnsignedString(site));
            }
            where.append(" AND `site_id` IN ").append(params.add("Array(UInt32)", "[" + String.join(",", sites) + "]"));
        }
        where.append(" AND `started_at` < fromUnixTimestamp64Micro(")
                .append(params.add("Int64", Long.toString(micros(range.to())))).append(", 'UTC')");
        where.append(" AND `last_seen` >= fromUnixTimestamp64Micro(")
                .append(params.add("Int64", Long.toString(micros(range.from())))).append(", 'UTC')");
        return "SELECT " + String.join(", ", select) + " FROM `" + table.view() + "` WHERE " + where;
    }

    private static long micros(java.time.Instant instant) {
        return instant.getEpochSecond() * 1_000_000L + instant.getNano() / 1_000L;
    }
}
