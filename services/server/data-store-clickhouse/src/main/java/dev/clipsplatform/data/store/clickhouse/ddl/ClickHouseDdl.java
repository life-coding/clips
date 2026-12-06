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
        for (Rollup rollup : layout.rollups()) {
            statements.add(createRollup(rollup));
        }
        for (Rollup rollup : layout.rollups()) {
            for (String source : rollup.sources()) {
                statements.add(createView(rollup, source));
            }
        }
        return List.copyOf(statements);
    }

    /** 지울 문. MV를 먼저 지운다(원본에 insert가 들어오는 중에 MV 대상이 사라지지 않게). */
    public List<String> dropStatements() {
        List<String> statements = new ArrayList<>();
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
        sql.append("SETTINGS index_granularity = 8192, ttl_only_drop_parts = 1, non_replicated_deduplication_window = ")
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
        for (RollupColumn column : rollup.metricColumns()) {
            MetricKind kind = column.kind().orElseThrow();
            String expression = switch (kind) {
                case COUNT -> "count()";
                case SUM -> "sum(ifNull(" + q(column.field()) + ", 0))";
                case DISTINCT -> "uniqState(" + q(column.field()) + ")";
            };
            select.add("    " + expression + " AS " + q(column.name()));
        }
        sql.append(String.join(",\n", select)).append('\n');
        sql.append("FROM ").append(q(source)).append('\n');
        sql.append("GROUP BY ").append(String.join(", ", groupBy));
        return sql.toString();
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
        out.append(String.join(",\n", rollups)).append("\n  ]\n");
        out.append("}\n");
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
