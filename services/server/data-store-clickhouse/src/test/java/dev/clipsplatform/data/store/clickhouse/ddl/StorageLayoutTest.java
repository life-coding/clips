package dev.clipsplatform.data.store.clickhouse.ddl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.FieldIds.FieldMeta;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;
import dev.clipsplatform.data.store.clickhouse.ddl.StorageLayout.Table;
import dev.clipsplatform.data.store.clickhouse.ddl.StoredColumn.Source;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.Test;

/**
 * 컬럼 대조: 테이블 컬럼이 스키마 생성물({@code :schema:model})과 맞는가.
 *
 * <p>기대값을 손으로 적지 않는다. 스키마 생성물을 다른 길로 읽어 같은 결론이 나오는지 본다 — 이름 목록을 테스트에
 * 복사하면 스키마가 바뀌어도 테스트가 같이 낡는다.
 */
class StorageLayoutTest {

    private final StorageLayout layout = StorageLayout.load();

    @Test
    void everyMappedModuleCategoryHasATable() {
        for (Modules.Module module : Modules.MODULES) {
            assertTrue(layout.tableForCategory(module.category()).isPresent(),
                    module.key() + "의 카테고리 " + module.category() + "에 테이블이 없다");
        }
    }

    @Test
    void modelColumnsAreExactlyCommonPlusCategoryFields() {
        for (Table table : layout.tables()) {
            Map<String, Integer> expected = new TreeMap<>();
            for (FieldMeta field : FieldIds.MODEL_FIELDS) {
                if (field.layer().equals("common") || field.category().equals(table.category())) {
                    expected.put(field.name(), field.id());
                }
            }
            Map<String, Integer> actual = new TreeMap<>();
            for (StoredColumn column : table.columns()) {
                switch (column.source()) {
                    case HEADER, FIELD -> actual.put(column.name(), column.fieldId());
                    case ALIAS -> actual.put(column.name(), FieldIds.idByName(column.name()).orElseThrow());
                    default -> {
                        // 모델 필드가 아닌 컬럼(멱등 키, Map, 원본)은 대조 대상이 아니다.
                    }
                }
            }
            assertEquals(expected, actual, table.name());
        }
    }

    @Test
    void columnTypesFollowTheSchemaType() {
        for (Table table : layout.tables()) {
            for (StoredColumn column : table.columns()) {
                if (column.source() != Source.HEADER && column.source() != Source.FIELD) {
                    continue;
                }
                FieldMeta field = FieldIds.metaById(column.fieldId()).orElseThrow();
                assertEquals(field.name(), column.name());
                String expected = switch (field.type()) {
                    case TIMESTAMP -> field.inHeader() ? "DateTime64(6, 'UTC')" : "Nullable(DateTime64(6, 'UTC'))";
                    case INT32 -> field.inHeader() ? "UInt32" : "Nullable(Int32)";
                    case INT64 -> field.inHeader() ? "UInt64" : "Nullable(Int64)";
                    case DOUBLE -> "Nullable(Float64)";
                    case BOOL -> "Nullable(Bool)";
                    case IP -> "Nullable(IPv6)";
                    case COUNTRY -> "LowCardinality(Nullable(String))";
                    case STRING -> layout.hints().lowCardinality().contains(field.name())
                            ? "LowCardinality(Nullable(String))" : "Nullable(String)";
                    case STRING_LIST, INT64_LIST -> "(목록 필드는 만들지 않는다)";
                };
                assertEquals(expected, column.type(), table.name() + "." + column.name());
                assertEquals(field.inHeader(), column.source() == Source.HEADER, column.name());
            }
        }
    }

    @Test
    void everyDeviceColumnHasAMapForItsType() {
        for (Modules.Module module : Modules.MODULES) {
            Table table = layout.tableForCategory(module.category()).orElseThrow();
            Set<String> columns = table.columns().stream().map(StoredColumn::name).collect(Collectors.toSet());
            assertTrue(columns.contains(DeviceMap.RAW_COLUMN), table.name());
            for (Parsers.Column column : Parsers.columnsOf(module.id())) {
                assertTrue(columns.contains(DeviceMap.forType(column.type()).column()),
                        module.key() + "." + column.name() + " " + column.type());
            }
        }
    }

    @Test
    void idempotencyKeyAndRawAreStored() {
        for (Table table : layout.tables()) {
            assertEquals(Source.JOURNAL_STREAM, table.column(StorageLayout.STREAM_COLUMN).orElseThrow().source());
            assertEquals(Source.JOURNAL_OFFSET, table.column(StorageLayout.OFFSET_COLUMN).orElseThrow().source());
            assertEquals(Source.RAW, table.column(StorageLayout.RAW_COLUMN).orElseThrow().source());
            assertTrue(table.indexes().stream()
                    .anyMatch(i -> i.name().equals("idx_" + StorageLayout.OFFSET_COLUMN)));
        }
    }

    @Test
    void onlyTheCategoryColumnIsNotInsertable() {
        for (Table table : layout.tables()) {
            Set<String> notInsertable = table.columns().stream().filter(c -> !c.insertable())
                    .map(StoredColumn::name).collect(Collectors.toCollection(TreeSet::new));
            assertEquals(Set.of(layout.hints().categoryField()), notInsertable, table.name());
            assertEquals(table.category(), table.column(layout.hints().categoryField()).orElseThrow().alias());
        }
    }

    @Test
    void deviceQueryNamesNeverCollideWithColumns() {
        // A5: 겹치던 칸은 dev.<이름>이다. Map 키(질의 이름)가 컬럼 이름과 같으면 이름 하나가 두 자리를 가리킨다.
        for (Table table : layout.tables()) {
            for (Modules.Module module : Modules.MODULES) {
                if (!module.category().equals(table.category())) {
                    continue;
                }
                for (Parsers.Column column : Parsers.columnsOf(module.id())) {
                    assertTrue(table.column(column.queryName()).isEmpty(), column.queryName());
                }
            }
        }
    }

    @Test
    void keyColumnsExistExactlyForNonIdentityTextFields() {
        for (Table table : layout.tables()) {
            for (StoredColumn column : table.columns()) {
                if (column.source() != Source.FIELD) {
                    continue;
                }
                FieldMeta meta = FieldIds.metaById(column.fieldId()).orElseThrow();
                boolean text = meta.type() == FieldIds.FieldType.STRING || meta.type() == FieldIds.FieldType.COUNTRY;
                boolean expected = text && !EqualityKeys.rule(meta.name())
                        .identity(EqualityKeys.valueType(meta.type()));
                assertEquals(expected, table.keyColumn(column.name()).isPresent(), table.name() + "." + column.name());
            }
        }
        // 식별자(cs)는 키가 없어 bloom 인덱스를 값 그대로 쓴다. 국가(cs + upper_ascii)와 ci 문자열은 키가 있다.
        Table traffic = layout.tableForCategory("traffic").orElseThrow();
        assertTrue(traffic.keyColumn("session_id").isEmpty());
        assertTrue(traffic.keyColumn("src_country").isPresent());
        assertTrue(traffic.keyColumn("action").isPresent());
    }

    @Test
    void rollupsCoverTenantSiteAndBucket() {
        assertFalse(layout.rollups().isEmpty());
        String tenant = FieldIds.metaById(FieldIds.TENANT_ID).orElseThrow().name();
        String site = FieldIds.metaById(FieldIds.SITE_ID).orElseThrow().name();
        for (StorageLayout.Rollup rollup : layout.rollups()) {
            assertEquals(tenant, rollup.keyColumns().get(0).name(), rollup.name());
            assertEquals(StorageLayout.BUCKET_COLUMN, rollup.keyColumns().get(1).name(), rollup.name());
            assertEquals(site, rollup.keyColumns().get(2).name(), rollup.name());
            assertEquals(StorageLayout.COUNT_COLUMN, rollup.metricColumns().get(0).name(), rollup.name());
        }
        int expected = layout.hints().rollups().stream()
                .mapToInt(r -> r.intervalsOr(layout.hints().intervals()).size()).sum();
        assertEquals(expected, layout.rollups().size(), "롤업마다 자기 간격(없으면 전체 간격)만큼 테이블이 생긴다");
        assertTrue(layout.rollups().stream().anyMatch(r -> r.name().equals("rollup_device_types_1d")), "A8 일 단위 장비 유형 요약");
        assertTrue(layout.rollups().stream().noneMatch(r -> r.name().equals("rollup_device_types_1m")), "요약은 1d만 만든다");
    }

    @Test
    void everyTableKeepsTheExpandIndex() {
        // F11(spec/journal/expand.md §6): 펼친 레코드의 머리(원문)를 찾는 칸. 테이블마다 모양을 같게 모든 원본 테이블에 둔다.
        for (Table table : layout.tables()) {
            StoredColumn column = table.column(StorageLayout.EXPAND_INDEX_COLUMN).orElseThrow(() -> new AssertionError(table.name()));
            assertEquals(Source.EXPAND_INDEX, column.source(), table.name());
            assertEquals("UInt8", column.type(), table.name());
        }
    }

    @Test
    void counterRollupReadsOnlyMetricsAndKeepsMinMaxAvgStates() {
        StorageLayout.Rollup counter = layout.rollups().stream().filter(r -> r.name().equals("rollup_counter_1m"))
                .findFirst().orElseThrow();
        assertEquals(java.util.List.of("log_metrics"), counter.sources());
        Set<String> metrics = counter.metricColumns().stream().map(StorageLayout.RollupColumn::name)
                .collect(Collectors.toSet());
        // IR 3.29: avg는 합과 값 있는 수를 따로 둔다.
        assertTrue(metrics.containsAll(Set.of("sum_bytes", "sum_pkts", "min_cpu_usage", "max_cpu_usage", "sum_cpu_usage",
                "count_cpu_usage")), metrics.toString());
        // 이벤트 롤업은 카운터 레코드를 세지 않는다(expand.md §6).
        for (StorageLayout.Rollup rollup : layout.rollups()) {
            if (!rollup.rollup().equals("counter")) {
                assertFalse(rollup.sources().contains("log_metrics"), rollup.name());
            }
        }
    }

    @Test
    void attackPhasesMatchTheSchemaEnum() throws java.io.IOException {
        // 생성물(Java)에 enum이 없어 categories.json 글을 직접 읽어 대조한다. 비트 순서가 어긋나면 진행 상태가 틀린다.
        java.nio.file.Path categories = java.nio.file.Path.of(System.getProperty("clips.ddlDir"))
                .resolve("../../model/categories.json").normalize();
        String text = java.nio.file.Files.readString(categories);
        java.util.regex.Matcher m = java.util.regex.Pattern.compile(
                "\"name\":\\s*\"attack_phase\"[^}]*?\"enum\":\\s*\\[([^\\]]*)\\]").matcher(text);
        assertTrue(m.find(), "categories.json에 attack_phase enum이 없다");
        java.util.List<String> values = java.util.Arrays.stream(m.group(1).split(","))
                .map(v -> v.strip().replace("\"", "")).toList();
        StorageLayout.AttackStateTable attack = layout.attackState().orElseThrow();
        assertEquals(values, java.util.List.copyOf(attack.phaseBits().keySet()));
        assertEquals(4, attack.closedBit(), "end = 세 번째 단계");
    }
}
