package dev.clipsplatform.data.store.clickhouse.ddl;

import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout.Index;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout.MetricKind;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout.Rollup;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout.RollupColumn;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout.Table;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * {@link StorageLayout}을 SQL 문과 컬럼 대장(JSON)으로 옮긴다.
 *
 * <p><b>DB 이름을 문에 넣지 않는다.</b> 흐름마다 다른 DB(clips_d·clips_e·clips_f)에 같은 DDL을 쓰므로, 적용하는
 * 쪽이 접속의 기본 DB를 정한다(HTTP {@code ?database=}, clickhouse-client {@code --database}). MV 안의 테이블
 * 이름은 만들 때의 기본 DB로 고정된다(26.10에서 확인).
 *
 * <p>문은 <b>세미콜론 + 줄바꿈</b>으로 끝나고 문 안에는 세미콜론이 없다. HTTP 인터페이스는 요청 하나에 문 하나만
 * 받으므로 적용하는 쪽이 이것으로 가른다({@link DdlStatements#split}).
 *
 * <p>상태가 없어 스레드 안전하다.
 */
public final class ClickHouseDdl {

    /** 생성물 파일 이름. */
    public static final String CREATE_FILE = "create.sql";
    public static final String DROP_FILE = "drop.sql";
    public static final String COLUMNS_FILE = "columns.json";
    /** 비교 키 시험 벡터. Go writer(D1)가 같은 키를 만드는지 이 파일로 대조한다. */
    public static final String KEYS_FILE = "equality-keys.json";
    /** 개체 상태 표 채우기(F13). 이미 쌓인 원본을 한 번 옮긴다. README §8. */
    public static final String ENTITY_BACKFILL_FILE = "entity-backfill.sql";
    /** 채우기 문의 매개변수: 이 시각보다 먼저 받은 레코드만 옮긴다(MV가 센 레코드를 두 번 세지 않게). */
    public static final String BACKFILL_BEFORE_PARAM = "before";
    /** 읽는 뷰의 매개변수: 넓힌 날 범위 [from_day, to_day). spec/ir/README.md §3.4 "시간 뜻 — 날 단위". */
    public static final String ENTITY_FROM_DAY_PARAM = "from_day";
    public static final String ENTITY_TO_DAY_PARAM = "to_day";

    private static final String GENERATED_NOTE = "생성물이다. 손으로 고치지 않는다. "
            + "./gradlew :services:server:data-store-clickhouse:generateDdl";

    private final StorageLayout layout;

    public ClickHouseDdl(StorageLayout layout) {
        this.layout = layout;
    }

    /** 생성물 전체: 파일 이름 → 내용. 줄바꿈은 {@code \n}이다(플랫폼과 무관하게 같은 바이트). */
    public Map<String, String> files() {
        Map<String, String> files = new LinkedHashMap<>();
        files.put(CREATE_FILE, createScript());
        files.put(DROP_FILE, dropScript());
        files.put(COLUMNS_FILE, columnsJson());
        files.put(KEYS_FILE, keysJson());
        layout.entitySeen().ifPresent(entity -> files.put(ENTITY_BACKFILL_FILE, entityBackfillScript(entity)));
        return files;
    }

    /** 만들 문. 의존 순서다(원본 → 롤업 → MV). 전부 {@code IF NOT EXISTS}라 다시 돌려도 된다. */
    public List<String> createStatements() {
        List<String> statements = new ArrayList<>();
        for (Table table : layout.tables()) {
            statements.add(createTable(table));
        }
        // 이행(C7): 세대 칸이 생기기 전에 만든 테이블에 칸을 더한다. CREATE … IF NOT EXISTS는 기존 테이블을 바꾸지 않는다.
        // 옛 행은 빈 값('')이다 — 저장소는 빈 세대 행을 "이미 넣음"으로 본다(store-writer.md §4.8). 다시 돌려도 된다.
        for (Table table : layout.tables()) {
            statements.add("ALTER TABLE " + q(table.name()) + " ADD COLUMN IF NOT EXISTS " + q(StorageLayout.GENERATION_COLUMN)
                    + " LowCardinality(String) AFTER " + q(StorageLayout.STREAM_COLUMN));
        }
        // 이행(F11): expand_index 칸이 생기기 전에 만든 테이블에 칸을 더한다. 옛 행은 0 = 펼치지 않은 레코드라 뜻이 맞다.
        for (Table table : layout.tables()) {
            statements.add("ALTER TABLE " + q(table.name()) + " ADD COLUMN IF NOT EXISTS "
                    + q(StorageLayout.EXPAND_INDEX_COLUMN) + " UInt8 AFTER " + q(StorageLayout.FLAGS_COLUMN));
        }
        for (Rollup rollup : layout.rollups()) {
            statements.add(createRollup(rollup));
        }
        for (Rollup rollup : layout.rollups()) {
            for (String source : rollup.sources()) {
                statements.add(createView(rollup, source));
            }
        }
        layout.attackState().ifPresent(attack -> {
            statements.add(createAttackState(attack));
            attack.link().ifPresent(link -> {
                // 이행(F12): F11이 만든 표에 연결 칸을 더하고 보관 식을 바꾼다. 옛 행의 기본값(NULL, 1970-01-01)은
                // "연결 값 없음"과 뜻이 같다. MODIFY TTL은 같은 식이어도 TTL을 다시 계산하지만 표는 공격 수만큼이라 작다.
                for (RollupColumn column : link.peaks().values()) {
                    statements.add("ALTER TABLE " + q(attack.table()) + " ADD COLUMN IF NOT EXISTS " + q(column.name())
                            + " " + column.type());
                }
                statements.add("ALTER TABLE " + q(attack.table()) + " ADD COLUMN IF NOT EXISTS "
                        + q(link.lastColumn().name()) + " " + link.lastColumn().type());
                statements.add("ALTER TABLE " + q(attack.table()) + " MODIFY " + attackTtl(attack));
            });
            statements.add(createAttackStateView(attack));
            attack.link().ifPresent(link -> statements.add(createAttackLinkView(attack, link)));
            statements.add(createAttackView(attack));
        });
        layout.entitySeen().ifPresent(entity -> {
            statements.add(createEntityTable(entity));
            for (StorageLayout.EntityKindView kind : entity.kinds()) {
                statements.add("CREATE MATERIALIZED VIEW IF NOT EXISTS " + q(kind.mv()) + " TO " + q(entity.table())
                        + " AS\n" + entitySelect(entity, kind, ""));
            }
            statements.add(createEntityView(entity));
        });
        return List.copyOf(statements);
    }

    /** 지울 문. MV를 먼저 지운다(원본에 insert가 들어오는 중에 MV 대상이 사라지지 않게). */
    public List<String> dropStatements() {
        List<String> statements = new ArrayList<>();
        layout.entitySeen().ifPresent(entity -> {
            statements.add("DROP VIEW IF EXISTS " + q(entity.view()));
            for (StorageLayout.EntityKindView kind : entity.kinds()) {
                statements.add("DROP VIEW IF EXISTS " + q(kind.mv()));
            }
            statements.add("DROP TABLE IF EXISTS " + q(entity.table()));
        });
        layout.attackState().ifPresent(attack -> {
            statements.add("DROP VIEW IF EXISTS " + q(attack.view()));
            attack.link().ifPresent(link -> statements.add("DROP VIEW IF EXISTS " + q(link.mv())));
            statements.add("DROP VIEW IF EXISTS " + q(attack.mv()));
            statements.add("DROP TABLE IF EXISTS " + q(attack.table()));
        });
        for (Rollup rollup : layout.rollups()) {
            for (String source : rollup.sources()) {
                statements.add("DROP VIEW IF EXISTS " + q(rollup.viewName(source)));
            }
        }
        for (Rollup rollup : layout.rollups()) {
            statements.add("DROP TABLE IF EXISTS " + q(rollup.name()));
        }
        for (Table table : layout.tables()) {
            statements.add("DROP TABLE IF EXISTS " + q(table.name()));
        }
        return List.copyOf(statements);
    }

    private String createScript() {
        StringBuilder out = new StringBuilder();
        out.append("-- ClickHouse DDL (작업 F9). ").append(GENERATED_NOTE).append('\n');
        out.append("-- 입력: :schema:model (schema_version ").append(FieldIds.SCHEMA_VERSION)
                .append(") + schema/ddl/clickhouse/storage.properties\n");
        out.append("-- DB 이름이 없다. 적용할 DB를 접속의 기본 DB로 정하고 돌린다 (README.md).\n\n");
        appendStatements(out, createStatements());
        return out.toString();
    }

    private String dropScript() {
        StringBuilder out = new StringBuilder();
        out.append("-- ClickHouse DDL 되돌리기 (작업 F9). ").append(GENERATED_NOTE).append('\n');
        out.append("-- 접속의 기본 DB 안에서만 지운다. 다른 흐름의 DB에 돌리지 않는다.\n\n");
        appendStatements(out, dropStatements());
        return out.toString();
    }

    private static void appendStatements(StringBuilder out, List<String> statements) {
        for (String statement : statements) {
            if (statement.indexOf(';') >= 0) {
                throw new IllegalStateException("문 안에 세미콜론이 있으면 가를 수 없다: " + statement);
            }
            out.append(statement).append(";\n\n");
        }
    }

    private static String createTable(Table table) {
        StringBuilder sql = new StringBuilder();
        sql.append("CREATE TABLE IF NOT EXISTS ").append(q(table.name())).append("\n(\n");
        List<String> lines = new ArrayList<>();
        for (StoredColumn column : table.columns()) {
            String line = "    " + q(column.name()) + " " + column.type();
            if (column.source() == StoredColumn.Source.ALIAS) {
                line += " ALIAS " + literal(column.alias());
            } else if (column.source() == StoredColumn.Source.RAW) {
                // 원본은 이벤트당 바이트의 대부분이다. 압축률을 기본(LZ4)보다 올린다. 조회는 상세 보기에서만 한다.
                line += " CODEC(ZSTD(3))";
            }
            lines.add(line);
        }
        for (Index index : table.indexes()) {
            lines.add("    INDEX " + q(index.name()) + " " + index.expression() + " TYPE " + index.type()
                    + " GRANULARITY " + index.granularity());
        }
        sql.append(String.join(",\n", lines)).append("\n)\n");
        String eventTime = q(name(FieldIds.EVENT_TIME));
        sql.append("ENGINE = MergeTree\n");
        // 일 단위 파티션: 보관 삭제를 파트 단위로 떨어뜨린다(ttl_only_drop_parts). 시각이 엉뚱한 레코드가
        // 파티션을 마구 만드는 것은 writer가 막는다(insert 블록당 파티션 상한).
        sql.append("PARTITION BY toYYYYMMDD(").append(eventTime).append(")\n");
        // docs/architecture.md §5.1: tenant_id 선두, 시간, 장비. 카테고리는 테이블이 이미 가른다.
        // 시간을 시 단위로 거칠게 두어 같은 시간대 안에서는 장비끼리 모이게 한다.
        sql.append("ORDER BY (").append(q(name(FieldIds.TENANT_ID))).append(", toStartOfHour(").append(eventTime)
                .append("), ").append(q(name(FieldIds.DEVICE_ID))).append(", ").append(eventTime).append(")\n");
        sql.append("TTL toDateTime(").append(eventTime).append(") + INTERVAL ").append(table.retentionDays())
                .append(" DAY\n");
        // non_replicated_deduplication_window: 같은 insert_deduplication_token의 블록을 다시 넣으면 걸러 낸다.
        // 재시도(spec §5 RETRY)가 같은 배치를 다시 넣어도 원본·롤업에 두 번 들어가지 않게 하는 장치다.
        // index_granularity: 그래뉼 하나의 행 수. 작게 두면 보조 인덱스가 거르는 단위도 함께 작아져
        // 조건 검색이 읽는 행이 줄고, 대신 마크·기본 키 색인의 메모리와 디스크가 늘어난다.
        sql.append("SETTINGS index_granularity = ").append(table.indexGranularity())
                .append(", ttl_only_drop_parts = 1, non_replicated_deduplication_window = ")
                .append(StorageLayout.DEDUP_WINDOW_BLOCKS);
        return sql.toString();
    }

    private static String createRollup(Rollup rollup) {
        StringBuilder sql = new StringBuilder();
        sql.append("CREATE TABLE IF NOT EXISTS ").append(q(rollup.name())).append("\n(\n");
        List<String> lines = new ArrayList<>();
        for (RollupColumn column : rollup.keyColumns()) {
            lines.add("    " + q(column.name()) + " " + column.type());
        }
        for (RollupColumn column : rollup.metricColumns()) {
            lines.add("    " + q(column.name()) + " " + column.type());
        }
        sql.append(String.join(",\n", lines)).append("\n)\n");
        sql.append("ENGINE = AggregatingMergeTree\n");
        String bucket = q(StorageLayout.BUCKET_COLUMN);
        sql.append("PARTITION BY ").append(switch (unit(rollup.interval())) {
            case 'm' -> "toYYYYMMDD(" + bucket + ")";
            case 'h' -> "toYYYYMM(" + bucket + ")";
            default -> "toYear(" + bucket + ")";
        }).append('\n');
        sql.append("ORDER BY (").append(rollup.keyColumns().stream().map(c -> q(c.name()))
                .collect(Collectors.joining(", "))).append(")\n");
        sql.append("TTL ").append(bucket).append(" + INTERVAL ").append(rollup.retentionDays()).append(" DAY\n");
        // 차원이 Nullable이다(값이 없는 것과 빈 값을 가른다). 정렬 키에 Nullable을 허용한다.
        sql.append("SETTINGS allow_nullable_key = 1, ttl_only_drop_parts = 1, non_replicated_deduplication_window = ")
                .append(StorageLayout.DEDUP_WINDOW_BLOCKS);
        return sql.toString();
    }

    private static String createView(Rollup rollup, String source) {
        StringBuilder sql = new StringBuilder();
        sql.append("CREATE MATERIALIZED VIEW IF NOT EXISTS ").append(q(rollup.viewName(source)))
                .append(" TO ").append(q(rollup.name())).append(" AS\nSELECT\n");
        List<String> select = new ArrayList<>();
        List<String> groupBy = new ArrayList<>();
        String eventTime = q(name(FieldIds.EVENT_TIME));
        for (RollupColumn column : rollup.keyColumns()) {
            if (column.field().isEmpty() && !column.name().equals(StorageLayout.BUCKET_COLUMN)) {
                // 비교 키 열: 원천의 같은 이름 열을 그대로 옮긴다.
                select.add("    " + q(column.name()));
            } else if (column.name().equals(StorageLayout.BUCKET_COLUMN)) {
                // spec/ir/README.md §3.8: 버킷은 UTC 기준으로 간격에 맞춰 내림한다.
                select.add("    toStartOfInterval(toDateTime(" + eventTime + ", 'UTC'), " + interval(rollup.interval())
                        + ") AS " + q(column.name()));
            } else {
                select.add("    " + q(column.field()));
            }
            groupBy.add(q(column.name()));
        }
        // double 필드: 그 필드의 지표 열 중 하나라도 Float64면 원천이 double이다(건수 열 count_<f>는 UInt64라 따로 알 수 없다).
        java.util.Set<String> doubles = new java.util.TreeSet<>();
        for (RollupColumn column : rollup.metricColumns()) {
            if (column.type().contains("Float64")) {
                doubles.add(column.field());
            }
        }
        for (RollupColumn column : rollup.metricColumns()) {
            MetricKind kind = column.kind().orElseThrow();
            String value = valueOf(column.field(), doubles.contains(column.field()));
            String expression = switch (kind) {
                case COUNT -> "count()";
                case SUM -> "sum(ifNull(" + value + ", 0))";
                case DISTINCT -> "uniqState(" + q(column.field()) + ")";
                case MIN -> "min(" + value + ")";
                case MAX -> "max(" + value + ")";
                // count(식)은 NULL을 세지 않는다. NaN은 valueOf가 NULL로 바꿨다.
                case VALUE_COUNT -> "count(" + value + ")";
            };
            select.add("    " + expression + " AS " + q(column.name()));
        }
        sql.append(String.join(",\n", select)).append('\n');
        sql.append("FROM ").append(q(source)).append('\n');
        sql.append("GROUP BY ").append(String.join(", ", groupBy));
        return sql.toString();
    }

    /**
     * 지표의 입력 값 식. {@code double} 필드는 NaN을 NULL로 바꾼다 — spec/ir/README.md 3.24(NaN은 없는 값), 그리고 NaN 하나가
     * 합을 NaN으로 만들지 않게. ingest가 NaN을 막지만(expand.md §3.3) 롤업은 원본과 같은 규칙이어야 한다. 정수·시각 필드는 그대로다.
     */
    private static String valueOf(String fieldName, boolean isDouble) {
        if (fieldName.isEmpty()) {
            return "";
        }
        String field = q(fieldName);
        if (isDouble) {
            return "if(isNaN(ifNull(" + field + ", 0)), NULL, " + field + ")";
        }
        return field;
    }

    // ---------------------------------------------------------------- 공격 단위 상태 표 (F11)

    private static String createAttackState(StorageLayout.AttackStateTable attack) {
        StringBuilder sql = new StringBuilder();
        sql.append("CREATE TABLE IF NOT EXISTS ").append(q(attack.table())).append("\n(\n");
        List<String> lines = new ArrayList<>();
        for (RollupColumn column : attack.keyColumns()) {
            lines.add("    " + q(column.name()) + " " + column.type());
        }
        for (RollupColumn column : attack.metricColumns()) {
            lines.add("    " + q(column.name()) + " " + column.type());
        }
        attack.link().ifPresent(link -> {
            for (RollupColumn column : link.peaks().values()) {
                lines.add("    " + q(column.name()) + " " + column.type());
            }
            lines.add("    " + q(link.lastColumn().name()) + " " + link.lastColumn().type());
        });
        sql.append(String.join(",\n", lines)).append("\n)\n");
        sql.append("ENGINE = AggregatingMergeTree\n");
        // 파티션을 두지 않는다: 공격 하나가 날·달 경계를 넘으면 행이 다른 파티션에 갈려 영원히 합쳐지지 않는다. 표는 공격 수만큼만
        // 행이 있어 작다. 읽는 쪽(뷰)이 늘 GROUP BY로 합치므로 병합 전이어도 결과는 같다.
        sql.append("ORDER BY (").append(attack.keyColumns().stream().map(c -> q(c.name()))
                .collect(Collectors.joining(", "))).append(")\n");
        sql.append(attackTtl(attack)).append('\n');
        sql.append("SETTINGS non_replicated_deduplication_window = ").append(StorageLayout.DEDUP_WINDOW_BLOCKS);
        return sql.toString();
    }

    /**
     * 보관: 마지막으로 보인 시각 + 원천 카테고리 보관 기간. 원본 로그가 지워진 공격은 표에서도 빠진다. 연결 레코드(S9)가 있으면
     * 그 마지막 시각도 본다 — 연결 행은 원천 마지막 시각이 0(중립값)이라, 원천 행과 합쳐지기 전에 TTL 병합이 돌면 바로 지워진다
     * (탐지 로그가 시작 로그보다 먼저 올 수 있다).
     */
    private static String attackTtl(StorageLayout.AttackStateTable attack) {
        String last = q(StorageLayout.ATTACK_LAST_COLUMN);
        String time = attack.link().map(l -> "greatest(" + last + ", " + q(l.lastColumn().name()) + ")").orElse(last);
        return "TTL toDateTime(" + time + ") + INTERVAL " + attack.retentionDays() + " DAY";
    }

    /**
     * 연결된 레코드 → 상태 표(S9). 연결 칸과 연결 마지막 시각만 값을 내고, 원천 칸은 합쳐도 결과가 바뀌지 않는 중립값이다:
     * 처음 시각은 DateTime64가 담는 가장 늦은 시각(min에 지지 않는다), 마지막 시각은 0(max에 지지 않는다), 속성·최고치 NULL,
     * 단계 0, 건수 0. 그래서 원천 레코드가 있는 공격의 시각·단계·건수는 그대로이고, 원천 레코드가 없는 키는 건수 0이라 뷰가 거른다.
     * 시간 조건을 두지 않는다 — 공격 구간 밖의 연결 레코드도 센다(S9).
     */
    private static String createAttackLinkView(StorageLayout.AttackStateTable attack,
            StorageLayout.AttackLinkView link) {
        List<String> select = new ArrayList<>();
        List<String> groupBy = new ArrayList<>();
        for (RollupColumn column : attack.keyColumns()) {
            String expression = column.name().equals(attack.keyField())
                    ? "assumeNotNull(" + q(link.keyField()) + ") AS " + q(column.name()) : q(column.field());
            select.add("    " + expression);
            groupBy.add(q(column.name()));
        }
        for (RollupColumn column : attack.metricColumns()) {
            String expression = switch (column.name()) {
                case StorageLayout.ATTACK_FIRST_COLUMN -> "toDateTime64('" + MAX_TIMESTAMP + "', 6, 'UTC')";
                case StorageLayout.ATTACK_LAST_COLUMN -> "toDateTime64(0, 6, 'UTC')";
                case StorageLayout.ATTACK_PHASES_COLUMN -> "toUInt8(0)";
                case StorageLayout.COUNT_COLUMN -> "toUInt64(0)";
                default -> "CAST(NULL, '" + innerType(column.type()) + "')";
            };
            select.add("    " + expression + " AS " + q(column.name()));
        }
        for (RollupColumn column : link.peaks().values()) {
            select.add("    max(" + q(column.field()) + ") AS " + q(column.name()));
        }
        select.add("    max(" + q(link.lastColumn().field()) + ") AS " + q(link.lastColumn().name()));
        String key = q(link.keyField());
        return "CREATE MATERIALIZED VIEW IF NOT EXISTS " + q(link.mv()) + " TO " + q(attack.table()) + " AS\nSELECT\n"
                + String.join(",\n", select) + "\nFROM " + q(link.source())
                + "\nWHERE " + key + " IS NOT NULL AND " + key + " != ''"
                + "\nGROUP BY " + String.join(", ", groupBy);
    }

    // DateTime64(6)가 담는 가장 늦은 시각(ClickHouse 범위 끝). 연결 행의 처음 시각 중립값이다.
    private static final String MAX_TIMESTAMP = "2299-12-31 23:59:59.999999";

    // SimpleAggregateFunction(max, T) → T
    private static String innerType(String stateType) {
        int comma = stateType.indexOf(", ");
        return stateType.substring(comma + 2, stateType.length() - 1);
    }

    private static String createAttackStateView(StorageLayout.AttackStateTable attack) {
        List<String> select = new ArrayList<>();
        List<String> groupBy = new ArrayList<>();
        for (RollupColumn column : attack.keyColumns()) {
            String expression = column.name().equals(attack.keyField())
                    ? "assumeNotNull(" + q(column.field()) + ") AS " + q(column.name()) : q(column.field());
            select.add("    " + expression);
            groupBy.add(q(column.name()));
        }
        for (RollupColumn column : attack.metricColumns()) {
            String field = column.field().isEmpty() ? "" : q(column.field());
            String expression;
            if (column.name().equals(StorageLayout.ATTACK_PHASES_COLUMN)) {
                List<String> labels = new ArrayList<>();
                List<String> bits = new ArrayList<>();
                attack.phaseBits().forEach((label, bit) -> {
                    labels.add(literal(label));
                    bits.add(Integer.toString(bit));
                });
                // 단계 값은 사전 라벨(소문자)로 저장된다. 목록에 없는 값·NULL은 0 = 비트 없음.
                expression = "groupBitOr(toUInt8(transform(ifNull(" + field + ", ''), [" + String.join(", ", labels)
                        + "], [" + String.join(", ", bits) + "], 0)))";
            } else {
                expression = switch (column.kind().orElseThrow()) {
                    case COUNT -> "count()";
                    case MIN -> "min(" + field + ")";
                    case MAX -> column.type().contains("Nullable(String)")
                            ? "max(CAST(" + field + ", 'Nullable(String)'))" : "max(" + field + ")";
                    default -> throw new IllegalStateException("상태 표에 쓰지 않는 지표: " + column.name());
                };
            }
            select.add("    " + expression + " AS " + q(column.name()));
        }
        String key = q(attack.keyField());
        return "CREATE MATERIALIZED VIEW IF NOT EXISTS " + q(attack.mv()) + " TO " + q(attack.table()) + " AS\nSELECT\n"
                + String.join(",\n", select) + "\nFROM " + q(attack.source())
                // 식별자가 없으면 어느 공격인지 모른다. 빈 문자열도 같다.
                + "\nWHERE " + key + " IS NOT NULL AND " + key + " != ''"
                + "\nGROUP BY " + String.join(", ", groupBy);
    }

    /**
     * 읽는 뷰: 병합 전 행을 공격마다 합쳐 최종 값으로 보인다. 출력 이름은 상태 컬럼과 겹치지 않게 짓는다 — ClickHouse는 SELECT의
     * 별칭을 같은 SELECT의 집계 인자에서도 보므로 {@code max(x) AS x}가 집계 안의 집계가 된다.
     */
    private static String createAttackView(StorageLayout.AttackStateTable attack) {
        List<String> inner = new ArrayList<>();
        List<String> groupBy = new ArrayList<>();
        for (RollupColumn column : attack.keyColumns()) {
            inner.add("        " + q(column.name()));
            groupBy.add(q(column.name()));
        }
        List<String> outer = new ArrayList<>();
        for (RollupColumn column : attack.keyColumns()) {
            outer.add("    " + q(column.name()));
        }
        Map<String, RollupColumn> linked = attack.link().map(StorageLayout.AttackLinkView::peaks).orElse(Map.of());
        String events = null;
        for (RollupColumn column : attack.metricColumns()) {
            String state = q(column.name());
            String out = attackOutputName(attack, column);
            String expression = switch (column.name()) {
                case StorageLayout.ATTACK_PHASES_COLUMN -> "groupBitOr(" + state + ")";
                case StorageLayout.COUNT_COLUMN -> "sum(" + state + ")";
                default -> (column.kind().orElseThrow() == MetricKind.MIN ? "min(" : "max(") + state + ")";
            };
            if (column.name().equals(StorageLayout.COUNT_COLUMN)) {
                events = q(out);
            }
            RollupColumn link = linked.get(column.name());
            if (link == null) {
                inner.add("        " + expression + " AS " + q(out));
                outer.add("    " + q(out));
                continue;
            }
            // 최고치 = 원천 최고치와 연결 최고치 중 큰 값(S9). 한쪽만 있으면 그 값, 둘 다 없으면 NULL — greatest의 NULL 처리가
            // ClickHouse 버전마다 달라 coalesce로 양쪽을 채운다.
            String own = q("own_" + out);
            String other = q("linked_" + out);
            inner.add("        " + expression + " AS " + own);
            inner.add("        max(" + q(link.name()) + ") AS " + other);
            outer.add("    greatest(coalesce(" + own + ", " + other + "), coalesce(" + other + ", " + own + ")) AS "
                    + q(out));
        }
        String bits = q(attackOutputName(attack, attack.metricColumns().stream()
                .filter(c -> c.name().equals(StorageLayout.ATTACK_PHASES_COLUMN)).findFirst().orElseThrow()));
        outer.add("    toUInt8(bitCount(" + bits + ")) AS " + q("phases"));
        outer.add("    if(bitAnd(" + bits + ", " + attack.closedBit() + ") != 0, 'closed', 'open') AS "
                + q("attack_state"));
        // 연결 레코드만 있는 키(원천 건수 0)는 공격 행이 아니다(S9: 행의 존재는 원천 레코드가 정한다).
        String having = attack.link().isPresent() ? "\n    HAVING " + events + " > 0" : "";
        // OR REPLACE: 보통 뷰는 데이터가 없어 바꿔도 잃는 것이 없다. IF NOT EXISTS면 기존 DB의 뷰가 옛 정의로 남는다(F12 이행).
        return "CREATE OR REPLACE VIEW " + q(attack.view()) + " AS\nSELECT\n" + String.join(",\n", outer)
                + "\nFROM\n(\n    SELECT\n" + String.join(",\n", inner) + "\n    FROM " + q(attack.table())
                + "\n    GROUP BY " + String.join(", ", groupBy) + having + "\n)";
    }

    /**
     * 뷰의 출력 이름. 콘텐츠 위젯(M-DD1·M-DD2·A-DD3)이 쓰는 별칭과 맞춘다: 시작 {@code started_at}, 마지막
     * {@code last_seen}, 최고치 {@code peak_<f>}, 속성은 필드 이름 그대로, 단계 비트 {@code phase_bits}, 건수 {@code events}.
     */
    public static String attackOutputName(StorageLayout.AttackStateTable attack, RollupColumn column) {
        return switch (column.name()) {
            case StorageLayout.ATTACK_FIRST_COLUMN -> "started_at";
            case StorageLayout.ATTACK_LAST_COLUMN -> "last_seen";
            case StorageLayout.ATTACK_PHASES_COLUMN -> "phase_bits";
            case StorageLayout.COUNT_COLUMN -> "events";
            default -> {
                String field = column.field();
                boolean attribute = column.type().contains("Nullable(String)");
                yield attribute ? field : "peak_" + field;
            }
        };
    }

    // ---------------------------------------------------------------- 개체 상태 표 (F13)

    private static String createEntityTable(StorageLayout.EntitySeenTable entity) {
        List<String> lines = new ArrayList<>();
        for (RollupColumn column : entity.keyColumns()) {
            lines.add("    " + q(column.name()) + " " + column.type());
        }
        for (RollupColumn column : entity.valueColumns()) {
            lines.add("    " + q(column.name()) + " " + column.type());
        }
        String day = q(StorageLayout.ENTITY_DAY_COLUMN);
        // 날이 키라 다른 날의 행은 어차피 합쳐지지 않는다. 날 파티션이면 보관 삭제가 파트 단위로 떨어진다(ttl_only_drop_parts) —
        // 원본 테이블과 같은 방식. 보관 90일이면 파티션 90개다.
        return "CREATE TABLE IF NOT EXISTS " + q(entity.table()) + "\n(\n" + String.join(",\n", lines) + "\n)\n"
                + "ENGINE = AggregatingMergeTree\n"
                + "PARTITION BY toYYYYMMDD(" + day + ")\n"
                + "ORDER BY (" + entity.keyColumns().stream().map(c -> q(c.name())).collect(Collectors.joining(", "))
                + ")\n"
                + "TTL " + day + " + INTERVAL " + entity.retentionDays() + " DAY\n"
                + "SETTINGS ttl_only_drop_parts = 1, non_replicated_deduplication_window = "
                + StorageLayout.DEDUP_WINDOW_BLOCKS;
    }

    /**
     * 종류 하나의 SELECT(MV 본문, 채우기 문). 값이 없거나(NULL·빈 문자열) 지정되지 않은 주소(0.0.0.0, {@code ::})면 모으지 않는다
     * (spec/ir/README.md §3.4 "무엇을"). {@code extraWhere}는 채우기 문이 더하는 조건이다(MV는 빈 문자열).
     */
    private static String entitySelect(StorageLayout.EntitySeenTable entity, StorageLayout.EntityKindView kind,
            String extraWhere) {
        String field = q(kind.field());
        String text = "toString(assumeNotNull(" + field + "))";
        String value = switch (kind.shape()) {
            // IPv4는 IPv4-mapped로 저장된다(README §4). 글자는 점 십진으로 되돌린다 — toString은 ::ffff:a.b.c.d를 낸다.
            case IP -> "if(startsWith(" + text + ", '::ffff:') AND position(" + text + ", '.') > 0, substring(" + text
                    + ", 8), " + text + ")";
            case PORT, INTEGER, TEXT -> text;
        };
        String present = switch (kind.shape()) {
            case IP -> field + " IS NOT NULL AND " + field + " NOT IN (toIPv6('::ffff:0.0.0.0'), toIPv6('::'))";
            case PORT, INTEGER -> field + " IS NOT NULL";
            case TEXT -> field + " IS NOT NULL AND " + field + " != ''";
        };
        String eventTime = q(name(FieldIds.EVENT_TIME));
        List<String> select = new ArrayList<>();
        List<String> groupBy = new ArrayList<>();
        for (RollupColumn column : entity.keyColumns()) {
            String expression = switch (column.name()) {
                case StorageLayout.ENTITY_KIND_COLUMN -> literal(kind.field());
                case StorageLayout.ENTITY_VALUE_COLUMN -> value;
                // spec/ir/README.md §3.4: 날은 UTC.
                case StorageLayout.ENTITY_DAY_COLUMN -> "toDate(" + eventTime + ", 'UTC')";
                // 헤더 칸은 그대로 옮기고, 옮길 칸이 없는 카테고리 칸(field 빈 값)은 종류의 카테고리 상수다.
                default -> column.field().isEmpty() ? literal(kind.category()) : "";
            };
            select.add("    " + (expression.isEmpty() ? q(column.name()) : expression + " AS " + q(column.name())));
            groupBy.add(q(column.name()));
        }
        select.add("    " + (kind.shape() == StorageLayout.EntityValueShape.IP ? field : "CAST(NULL, 'Nullable(IPv6)')")
                + " AS " + q(StorageLayout.ENTITY_IP_COLUMN));
        select.add("    " + (kind.shape() == StorageLayout.EntityValueShape.PORT ? field : "CAST(NULL, 'Nullable(Int32)')")
                + " AS " + q(StorageLayout.ENTITY_PORT_COLUMN));
        groupBy.add(q(StorageLayout.ENTITY_IP_COLUMN));
        groupBy.add(q(StorageLayout.ENTITY_PORT_COLUMN));
        select.add("    count() AS " + q(StorageLayout.ENTITY_EVENTS_COLUMN));
        select.add("    min(" + eventTime + ") AS " + q(StorageLayout.ENTITY_FIRST_COLUMN));
        select.add("    max(" + eventTime + ") AS " + q(StorageLayout.ENTITY_LAST_COLUMN));
        String where = present;
        if (!kind.actions().isEmpty()) {
            where += " AND " + kind.actionValue() + " IN ("
                    + kind.actions().stream().map(ClickHouseDdl::literal).collect(Collectors.joining(", ")) + ")";
        }
        return "SELECT\n" + String.join(",\n", select) + "\nFROM " + q(kind.source()) + "\nWHERE " + where + extraWhere
                + "\nGROUP BY " + String.join(", ", groupBy);
    }

    /**
     * 읽는 매개변수 뷰: 날 범위 [{@code from_day}, {@code to_day})를 받아 spec/ir/README.md §3.4의 행(개체 하나 = 행 하나)을 낸다.
     * {@code entity_first_seen}만 {@code from_day}로 자르지 않는다(기간 끝 이전의 보관된 모든 날). 범위 안 날에 레코드가 없는 개체는
     * 행이 없다. 테넌트 조건은 읽는 쪽이 바깥 WHERE로 붙인다(키 칸이라 안으로 내려간다).
     */
    private static String createEntityView(StorageLayout.EntitySeenTable entity) {
        String day = q(StorageLayout.ENTITY_DAY_COLUMN);
        String from = "{" + ENTITY_FROM_DAY_PARAM + ":Date}";
        String to = "{" + ENTITY_TO_DAY_PARAM + ":Date}";
        String inRange = day + " >= " + from;
        List<String> keys = new ArrayList<>();
        for (RollupColumn column : entity.keyColumns()) {
            if (!column.name().equals(StorageLayout.ENTITY_DAY_COLUMN)) {
                keys.add(q(column.name()));
            }
        }
        // 타입 칸은 키의 함수다. 묶음 키에 넣으면 집계 함수 없이 그대로 나온다.
        keys.add(q(StorageLayout.ENTITY_IP_COLUMN));
        keys.add(q(StorageLayout.ENTITY_PORT_COLUMN));
        List<String> select = new ArrayList<>();
        for (String key : keys) {
            select.add("    " + key);
        }
        // 출력 이름(entity_*)은 상태 칸 이름과 다르다 — 같으면 ClickHouse가 별칭을 집계 인자에서도 봐 집계 안의 집계가 된다.
        select.add("    min(" + q(StorageLayout.ENTITY_FIRST_COLUMN) + ") AS " + q("entity_first_seen"));
        select.add("    maxIf(" + q(StorageLayout.ENTITY_LAST_COLUMN) + ", " + inRange + ") AS " + q("entity_last_seen"));
        select.add("    toInt64(sumIf(" + q(StorageLayout.ENTITY_EVENTS_COLUMN) + ", " + inRange + ")) AS "
                + q("entity_events"));
        select.add("    toInt32(uniqExactIf(" + day + ", " + inRange + ")) AS " + q("entity_days"));
        return "CREATE OR REPLACE VIEW " + q(entity.view()) + " AS\nSELECT\n" + String.join(",\n", select)
                + "\nFROM " + q(entity.table()) + "\nWHERE " + day + " < " + to
                + "\nGROUP BY " + String.join(", ", keys)
                + "\nHAVING " + q("entity_events") + " > 0";
    }

    /** 읽는 뷰의 출력 칸(spec/ir/sources.json {@code entities}의 칸 + {@code tenant_id}·{@code site_id}). */
    public static List<String> entityViewColumns(StorageLayout.EntitySeenTable entity) {
        List<String> columns = new ArrayList<>();
        for (RollupColumn column : entity.keyColumns()) {
            if (!column.name().equals(StorageLayout.ENTITY_DAY_COLUMN)) {
                columns.add(column.name());
            }
        }
        columns.addAll(List.of(StorageLayout.ENTITY_IP_COLUMN, StorageLayout.ENTITY_PORT_COLUMN, "entity_first_seen",
                "entity_last_seen", "entity_events", "entity_days"));
        return List.copyOf(columns);
    }

    /**
     * 채우기 문(README §8). 종류마다 MV와 같은 SELECT를 원본에서 돌려 넣는다. {@code before}(받은 시각)보다 먼저 받은 레코드만 —
     * MV를 만든 뒤 들어온 레코드는 MV가 이미 셌다. 보관 기간 밖의 날은 넣자마자 TTL이 지우므로 옮기지 않는다.
     * <b>한 번만 돌린다</b> — 다시 돌리면 건수가 두 번 더해진다(처음·마지막 시각은 그대로).
     */
    private String entityBackfillScript(StorageLayout.EntitySeenTable entity) {
        String recvTime = q(name(FieldIds.RECV_TIME));
        String eventTime = q(name(FieldIds.EVENT_TIME));
        String extra = "\n    AND " + recvTime + " < {" + BACKFILL_BEFORE_PARAM + ":DateTime64(6, 'UTC')}"
                + "\n    AND toDate(" + eventTime + ", 'UTC') > today() - " + entity.retentionDays();
        List<String> statements = new ArrayList<>();
        for (StorageLayout.EntityKindView kind : entity.kinds()) {
            statements.add("INSERT INTO " + q(entity.table()) + "\n" + entitySelect(entity, kind, extra));
        }
        StringBuilder out = new StringBuilder();
        out.append("-- 개체 상태 표 채우기 (작업 F13). ").append(GENERATED_NOTE).append('\n');
        out.append("-- 이미 쌓인 원본을 entity_seen_daily에 한 번 옮긴다. 절차·주의: README.md §8. 다시 돌리면 건수가 두 번 더해진다.\n");
        out.append("-- 매개변수 ").append(BACKFILL_BEFORE_PARAM)
                .append(": 이 시각보다 먼저 받은(recv_time) 레코드만. 예: clickhouse-client --param_before='2026-12-10 00:00:00'\n\n");
        appendStatements(out, statements);
        return out.toString();
    }

    private String columnsJson() {
        StringBuilder out = new StringBuilder();
        out.append("{\n");
        out.append("  \"$comment\": ").append(json("ClickHouse 컬럼 대장 (작업 F9). " + GENERATED_NOTE
                + " writer(D1 Go, E1·F9 Java)가 Journal 레코드의 어디를 어느 컬럼에 넣는지 적는다. 규칙은 schema/ddl/clickhouse/README.md")).append(",\n");
        out.append("  \"schema_version\": ").append(FieldIds.SCHEMA_VERSION).append(",\n");
        out.append("  \"device_maps\": [\n");
        List<String> maps = new ArrayList<>();
        for (DeviceMap map : DeviceMap.values()) {
            List<String> types = new ArrayList<>();
            for (FieldIds.FieldType type : FieldIds.FieldType.values()) {
                if (DeviceMap.forType(type) == map) {
                    types.add(json(type.name()));
                }
            }
            maps.add("    { \"column\": " + json(map.column()) + ", \"value_type\": " + json(map.valueType())
                    + ", \"field_types\": [" + String.join(", ", types) + "] }");
        }
        out.append(String.join(",\n", maps)).append("\n  ],\n");
        out.append("  \"device_key_maps\": { \"string\": ").append(json(DeviceMap.STR_KEY_COLUMN))
                .append(", \"string_list\": ").append(json(DeviceMap.STR_LIST_KEY_COLUMN)).append(" },\n");
        out.append("  \"device_fields\": [\n");
        List<String> devices = new ArrayList<>();
        for (dev.clipsplatform.data.schema.Modules.Module module : dev.clipsplatform.data.schema.Modules.MODULES) {
            for (dev.clipsplatform.data.schema.Parsers.Column column
                    : dev.clipsplatform.data.schema.Parsers.columnsOf(module.id())) {
                dev.clipsplatform.data.query.FieldValueType valueType = EqualityKeys.valueType(column.type());
                boolean text = !column.mapped() && (valueType == dev.clipsplatform.data.query.FieldValueType.STRING
                        || valueType == dev.clipsplatform.data.query.FieldValueType.COUNTRY
                        || valueType == dev.clipsplatform.data.query.FieldValueType.STRING_LIST);
                devices.add("    { \"module_id\": " + module.id() + ", \"field_id\": " + column.fieldId()
                        + ", \"raw_field_id\": " + column.rawFieldId()
                        + ", \"query_name\": " + json(column.queryName())
                        + ", \"source_name\": " + json(column.name())
                        + ", \"map\": " + json(DeviceMap.forType(column.type()).column())
                        + ", \"key\": " + json(!text ? "none" : EqualityKeys.fold(
                                EqualityKeys.rule(column.queryName()), valueType).name().toLowerCase(java.util.Locale.ROOT))
                        + " }");
            }
        }
        out.append(String.join(",\n", devices)).append("\n  ],\n");
        out.append("  \"tables\": [\n");
        List<String> tables = new ArrayList<>();
        for (Table table : layout.tables()) {
            StringBuilder t = new StringBuilder();
            t.append("    {\n");
            t.append("      \"name\": ").append(json(table.name())).append(",\n");
            t.append("      \"category\": ").append(json(table.category())).append(",\n");
            t.append("      \"retention_days\": ").append(table.retentionDays()).append(",\n");
            t.append("      \"columns\": [\n");
            List<String> columns = new ArrayList<>();
            for (StoredColumn column : table.columns()) {
                StringBuilder c = new StringBuilder();
                c.append("        { \"name\": ").append(json(column.name()))
                        .append(", \"type\": ").append(json(column.type()))
                        .append(", \"source\": ").append(json(column.source().name().toLowerCase(java.util.Locale.ROOT)));
                if (column.source() == StoredColumn.Source.FIELD_KEY) {
                    c.append(", \"key_of\": ").append(json(column.name().substring(0,
                            column.name().length() - EqualityKeys.KEY_SUFFIX.length())));
                }
                if (column.fieldId() != 0) {
                    c.append(", \"field_id\": ").append(column.fieldId());
                }
                if (column.source() == StoredColumn.Source.ALIAS) {
                    c.append(", \"value\": ").append(json(column.alias()));
                }
                c.append(" }");
                columns.add(c.toString());
            }
            t.append(String.join(",\n", columns)).append("\n      ]\n    }");
            tables.add(t.toString());
        }
        out.append(String.join(",\n", tables)).append("\n  ],\n");
        out.append("  \"rollups\": [\n");
        List<String> rollups = new ArrayList<>();
        for (Rollup rollup : layout.rollups()) {
            StringBuilder r = new StringBuilder();
            r.append("    { \"name\": ").append(json(rollup.name()))
                    .append(", \"interval\": ").append(json(rollup.interval()))
                    .append(", \"retention_days\": ").append(rollup.retentionDays())
                    .append(", \"sources\": [")
                    .append(rollup.sources().stream().map(ClickHouseDdl::json).collect(Collectors.joining(", ")))
                    .append("], \"dimensions\": [")
                    .append(rollup.keyColumns().stream().map(c -> json(c.name())).collect(Collectors.joining(", ")))
                    .append("], \"metrics\": [")
                    .append(rollup.metricColumns().stream().map(c -> json(c.name())).collect(Collectors.joining(", ")))
                    .append("] }");
            rollups.add(r.toString());
        }
        out.append(String.join(",\n", rollups)).append("\n  ]");
        layout.attackState().ifPresent(attack -> {
            out.append(",\n  \"attack_state\": { \"table\": ").append(json(attack.table()))
                    .append(", \"view\": ").append(json(attack.view()))
                    .append(", \"source\": ").append(json(attack.source()))
                    .append(", \"retention_days\": ").append(attack.retentionDays())
                    .append(", \"keys\": [")
                    .append(attack.keyColumns().stream().map(c -> json(c.name())).collect(Collectors.joining(", ")))
                    .append("], \"view_columns\": [")
                    .append(attack.metricColumns().stream().map(c -> json(attackOutputName(attack, c)))
                            .collect(Collectors.joining(", ")))
                    .append(", \"phases\", \"attack_state\"]");
            attack.link().ifPresent(link -> out.append(", \"link\": { \"source\": ").append(json(link.source()))
                    .append(", \"key\": ").append(json(link.keyField()))
                    .append(", \"peaks\": { ")
                    .append(link.peaks().entrySet().stream()
                            .map(e -> json(e.getKey().substring("max_".length())) + ": " + json(e.getValue().field()))
                            .collect(Collectors.joining(", ")))
                    .append(" } }"));
            out.append(" }");
        });
        layout.entitySeen().ifPresent(entity -> {
            out.append(",\n  \"entity_seen\": { \"table\": ").append(json(entity.table()))
                    .append(", \"view\": ").append(json(entity.view()))
                    .append(", \"view_params\": [").append(json(ENTITY_FROM_DAY_PARAM)).append(", ")
                    .append(json(ENTITY_TO_DAY_PARAM)).append("]")
                    .append(", \"retention_days\": ").append(entity.retentionDays())
                    .append(", \"keys\": [")
                    .append(entity.keyColumns().stream().map(c -> json(c.name())).collect(Collectors.joining(", ")))
                    .append("], \"values\": [")
                    .append(entity.valueColumns().stream().map(c -> json(c.name())).collect(Collectors.joining(", ")))
                    .append("], \"view_columns\": [")
                    .append(entityViewColumns(entity).stream().map(ClickHouseDdl::json).collect(Collectors.joining(", ")))
                    .append("],\n    \"kinds\": [\n");
            List<String> kinds = new ArrayList<>();
            for (StorageLayout.EntityKindView kind : entity.kinds()) {
                kinds.add("      { \"category\": " + json(kind.category()) + ", \"entity_kind\": " + json(kind.field())
                        + ", \"shape\": " + json(kind.shape().name().toLowerCase(java.util.Locale.ROOT))
                        + ", \"actions\": [" + kind.actions().stream().map(ClickHouseDdl::json)
                                .collect(Collectors.joining(", ")) + "] }");
            }
            out.append(String.join(",\n", kinds)).append("\n    ] }");
        });
        out.append("\n}\n");
        return out.toString();
    }

    /**
     * 비교 키 시험 벡터: 방식(lower·upper_ascii)마다 (입력, {@code StringEquality.key} 결과). 다른 언어의 writer가
     * 같은 규칙을 옮겼는지 대조하는 데 쓴다. 표본은 Java {@code toLowerCase(Locale.ROOT)}의 특수 규칙(İ, 어말 시그마)과
     * ClickHouse lowerUTF8과 갈리는 글자(Kelvin 기호)를 담는다.
     */
    private String keysJson() {
        // 표본은 유니코드 이스케이프로 적는다: Kelvin 기호(U+212A), 어말 시그마, 점 있는 대문자 I(U+0130)가 섞여 있다.
        List<String> samples = List.of("allow", "Allow", "ALLOW", "deny", "Straße", "STRASSE",
                "Kelvin", "İptal", "İİ", "ΟΔΟΣ", "Σ", "aΣ b",
                "ΣΑΣ x", "ǅ", "cn", "Kr", "T1059:2", "SQL Injection", "한글 ABC",
                "Été");
        Map<String, FieldValueTypeAndName> folds = new LinkedHashMap<>();
        folds.put("lower", new FieldValueTypeAndName(dev.clipsplatform.data.query.FieldValueType.STRING, "action"));
        folds.put("upper_ascii", new FieldValueTypeAndName(dev.clipsplatform.data.query.FieldValueType.COUNTRY,
                "src_country"));
        StringBuilder out = new StringBuilder("{\n  \"$comment\": ").append(json("비교 키 시험 벡터 (F9). "
                + GENERATED_NOTE + " 방식마다 [입력, StringEquality.key 결과]. Go writer가 같은 키를 만드는지 대조한다"))
                .append(",\n");
        List<String> blocks = new ArrayList<>();
        for (Map.Entry<String, FieldValueTypeAndName> fold : folds.entrySet()) {
            var rule = EqualityKeys.rule(fold.getValue().name());
            if (!EqualityKeys.fold(rule, fold.getValue().type()).name().equalsIgnoreCase(fold.getKey())) {
                throw new IllegalStateException("표본 필드의 방식이 다르다: " + fold.getValue().name());
            }
            List<String> pairs = new ArrayList<>();
            for (String sample : samples) {
                pairs.add("    [" + json(sample) + ", " + json(rule.key(fold.getValue().type(), sample)) + "]");
            }
            blocks.add("  " + json(fold.getKey()) + ": [\n" + String.join(",\n", pairs) + "\n  ]");
        }
        return out.append(String.join(",\n", blocks)).append("\n}\n").toString();
    }

    private record FieldValueTypeAndName(dev.clipsplatform.data.query.FieldValueType type, String name) {
    }

    private static char unit(String interval) {
        return interval.charAt(interval.length() - 1);
    }

    private static String interval(String interval) {
        String amount = interval.substring(0, interval.length() - 1);
        return "INTERVAL " + amount + switch (unit(interval)) {
            case 'm' -> " MINUTE";
            case 'h' -> " HOUR";
            case 'd' -> " DAY";
            default -> throw new IllegalArgumentException("모르는 간격: " + interval);
        };
    }

    private static String name(int fieldId) {
        return FieldIds.metaById(fieldId).orElseThrow().name();
    }

    // 식별자는 StorageLayout이 [a-z][a-z0-9_]* 꼴만 통과시킨다. 그래도 `user` 같은 함수 이름과 헷갈리지 않게 늘 감싼다.
    static String q(String identifier) {
        if (identifier.indexOf('`') >= 0 || identifier.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("식별자에 쓸 수 없는 문자: " + identifier);
        }
        return "`" + identifier + "`";
    }

    private static String literal(String value) {
        if (value.indexOf('\'') >= 0 || value.indexOf('\\') >= 0) {
            throw new IllegalArgumentException("상수에 쓸 수 없는 문자: " + value);
        }
        return "'" + value + "'";
    }

    private static String json(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format(java.util.Locale.ROOT, "\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }
}
