package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.ModelField;
import dev.clipsplatform.data.schema.suggest.content.StandardType;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 정규화 매핑을 엔진이 바로 쓸 수 있는 모양으로 푼 표 (작업 A4). Go·Java 생성기가 같은 표를 찍는다.
 *
 * <p>왜 생성 시점에 푸는가: 데이터 경로에서 칸 이름·필드 이름으로 찾지 않게 하려고 칸은 칸 번호로,
 * 대상은 field_id로, 상수는 대상 타입 값으로 미리 바꿔 둔다. 두 언어의 ingest가 JSON 콘텐츠를 각자
 * 해석하지 않고 같은 생성물 계약을 쓴다 (ADR-0009).
 *
 * <p>콘텐츠가 표로 옮길 수 없는 모양이면(없는 사전, 닫힌 목록 밖의 형식, 대상 타입으로 바뀌지 않는 상수)
 * 생성을 실패시킨다. 엔진이 실행 중에 만날 일을 생성 시점으로 당긴다.
 */
final class MappingTable {

    /** {@code time} 변환의 입력 형식. 목록은 {@code schema/model/transforms.json}의 formats다. */
    enum TimeFormat {
        NONE("", "None"),
        EPOCH_S("epoch_s", "EpochS"),
        EPOCH_MS("epoch_ms", "EpochMs"),
        YYYYMMDD_HHMMSS("yyyymmdd_hhmmss", "YYYYMMDDHHMMSS"),
        BASIC_ISO_MS("basic_iso_ms", "BasicISOMs");

        final String contentName;
        final String goSuffix;

        TimeFormat(String contentName, String goSuffix) {
            this.contentName = contentName;
            this.goSuffix = goSuffix;
        }

        static TimeFormat of(String contentName, String where) {
            for (TimeFormat format : values()) {
                if (format != NONE && format.contentName.equals(contentName)) {
                    return format;
                }
            }
            throw new IllegalStateException(where + ": transforms.json에 없는 time 형식 '" + contentName + "'");
        }
    }

    /**
     * 매핑 한 줄을 푼 것.
     *
     * @param targetFieldId 대상 공통·카테고리 필드의 field_id
     * @param inHeader      true면 대상이 JournalRecord 헤더 칸이다(event_time → event_time_us)
     * @param from          원천 칸 번호(모듈 칸 표의 인덱스). {@code const}는 비어 있다
     * @param rawFieldIds   {@code from}과 같은 자리의 {@code raw.<칸>} field_id. 변환 실패 때 원래 값을 담는다
     * @param constInt      {@code const}이고 대상이 정수·시각일 때의 값. bool이면 1(true)·0(false)
     * @param constString   {@code const}이고 대상이 문자열일 때의 값
     * @param dict          {@code dict}가 쓰는 사전 이름
     * @param timezone      {@code time}의 타임존. 매핑에 없으면 파서 기본값으로 이미 채웠다
     */
    record Row(
            int targetFieldId,
            String targetName,
            StandardType targetType,
            boolean inHeader,
            ModuleMapping.Transform transform,
            List<Integer> from,
            List<Integer> rawFieldIds,
            long constInt,
            String constString,
            String dict,
            TimeFormat timeFormat,
            String timezone) {

        Row {
            from = List.copyOf(from);
            rawFieldIds = List.copyOf(rawFieldIds);
        }
    }

    /**
     * 펼치기 표의 차원·값 필드 하나 (spec/journal/expand.md §2.1).
     *
     * @param fieldId 대상 공통·카테고리 필드의 field_id
     * @param name    진단용 이름
     * @param type    대상의 표준 타입
     */
    record ExpandField(int fieldId, String name, StandardType type) {
    }

    /**
     * 펼칠 줄 하나를 푼 것. 자리는 {@link ExpandTable#dimensions()}·{@link ExpandTable#values()}와 같다.
     *
     * @param setInt      차원 자리마다: 대상이 int32·int64면 그 값, bool이면 1(true)·0(false), 문자열이면 0
     * @param setString   차원 자리마다: 대상이 문자열이면 그 값, 아니면 빈 문자열
     * @param from        값 자리마다: 원천 칸 번호(모듈 칸 표의 인덱스)
     * @param rawFieldIds 값 자리마다: 그 칸 값이 수가 아니거나 음수일 때 원문을 담을 {@code raw.<칸>} field_id
     */
    record ExpandRow(List<Long> setInt, List<String> setString, List<Integer> from, List<Integer> rawFieldIds) {

        ExpandRow {
            setInt = List.copyOf(setInt);
            setString = List.copyOf(setString);
            from = List.copyOf(from);
            rawFieldIds = List.copyOf(rawFieldIds);
        }
    }

    /**
     * 모듈 하나의 펼치기 표. 검사(E1~E8)는 {@link Registry}가 레지스트리를 만들 때 이미 마쳤다.
     *
     * @param rows 콘텐츠의 rows 순서. 낸 줄에 이 순서대로 expand_index를 붙인다(expand.md §3.2)
     */
    record ExpandTable(List<ExpandField> dimensions, List<ExpandField> values, List<ExpandRow> rows) {

        ExpandTable {
            dimensions = List.copyOf(dimensions);
            values = List.copyOf(values);
            rows = List.copyOf(rows);
        }
    }

    private MappingTable() {
    }

    /** 모듈 키 → 펼치기 표. 펼치기가 있는 모듈만, registry의 PoC 순서로. */
    static Map<String, ExpandTable> buildExpands(Registry registry) {
        Map<String, ExpandTable> table = new LinkedHashMap<>();
        for (Registry.ResolvedModule module : registry.resolvedModules()) {
            ModuleMapping.Expand expand = module.mapping().expand();
            if (expand == null) {
                continue;
            }
            List<ExpandField> dimensions = new ArrayList<>();
            for (String name : expand.dimensions()) {
                dimensions.add(expandField(registry, module, name));
            }
            List<ExpandField> values = new ArrayList<>();
            for (String name : expand.values()) {
                values.add(expandField(registry, module, name));
            }
            List<ExpandRow> rows = new ArrayList<>();
            for (ModuleMapping.Row row : expand.rows()) {
                List<Long> setInt = new ArrayList<>();
                List<String> setString = new ArrayList<>();
                for (ExpandField dimension : dimensions) {
                    ModuleMapping.SetValue value = row.set().get(dimension.name());
                    switch (dimension.type()) {
                        case STRING -> {
                            setInt.add(0L);
                            setString.add(value.text());
                        }
                        case INT32, INT64 -> {
                            setInt.add(Long.parseLong(value.text()));
                            setString.add("");
                        }
                        case BOOL -> {
                            setInt.add(Boolean.parseBoolean(value.text()) ? 1L : 0L);
                            setString.add("");
                        }
                        default -> throw new IllegalStateException(module.moduleKey() + ": 처리하지 않은 차원 타입 "
                                + dimension.type());
                    }
                }
                List<Integer> from = new ArrayList<>();
                List<Integer> raw = new ArrayList<>();
                for (ExpandField value : values) {
                    String columnName = row.from().get(value.name());
                    Registry.ResolvedColumn column = module.column(columnName).orElseThrow(() ->
                            new IllegalStateException(module.moduleKey() + " / expand: 원천 칸 '" + columnName + "'이 없다"));
                    from.add(module.columns().indexOf(column));
                    raw.add(registry.deviceRawFieldId(module.moduleKey(), columnName));
                }
                rows.add(new ExpandRow(setInt, setString, from, raw));
            }
            table.put(module.moduleKey(), new ExpandTable(dimensions, values, rows));
        }
        return Content.ordered(table);
    }

    private static ExpandField expandField(Registry registry, Registry.ResolvedModule module, String name) {
        Optional<ModelField> common = registry.commonField(name);
        if (common.isPresent()) {
            return new ExpandField(registry.commonFieldId(name), name, common.get().type());
        }
        ModelField field = registry.model().category(module.category()).fields().stream()
                .filter(f -> f.name().equals(name))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException(module.moduleKey() + " / expand: 필드 '" + name + "'이 없다"));
        return new ExpandField(registry.categoryFieldId(module.category(), name), name, field.type());
    }

    /** 모듈 키 → 매핑 줄. 모듈 순서는 registry의 PoC 순서, 줄 순서는 매핑 파일의 common → category_fields 순서다. */
    static Map<String, List<Row>> build(Registry registry) {
        Map<String, List<Row>> table = new LinkedHashMap<>();
        for (Registry.ResolvedModule module : registry.resolvedModules()) {
            List<Row> rows = new ArrayList<>();
            for (ModuleMapping.Entry entry : module.mapping().common()) {
                ModelField target = registry.commonField(entry.target()).orElseThrow(() ->
                        new IllegalStateException(module.moduleKey() + ": 공통 필드 '" + entry.target() + "'이 없다"));
                rows.add(row(registry, module, entry, target, registry.commonFieldId(target.name())));
            }
            for (ModuleMapping.Entry entry : module.mapping().categoryFields()) {
                ModelField target = registry.model().category(module.category()).fields().stream()
                        .filter(f -> f.name().equals(entry.target()))
                        .findFirst()
                        .orElseThrow(() -> new IllegalStateException(module.moduleKey() + ": 카테고리 필드 '"
                                + entry.target() + "'이 " + module.category() + "에 없다"));
                rows.add(row(registry, module, entry, target,
                        registry.categoryFieldId(module.category(), target.name())));
            }
            table.put(module.moduleKey(), List.copyOf(rows));
        }
        return Content.ordered(table);
    }

    /**
     * 모듈 원천 logId → module_id (LEEF 헤더 eventid로 모듈을 고를 때 쓴다).
     * 겹치면 고를 수 없으므로 생성을 실패시킨다.
     */
    static Map<String, Integer> moduleIdBySourceLogId(Registry registry) {
        Map<String, Integer> index = new LinkedHashMap<>();
        for (Registry.ResolvedModule module : registry.resolvedModules()) {
            String logId = module.sourceModule().logId();
            if (logId.isEmpty()) {
                throw new IllegalStateException(module.moduleKey() + ": 원천 logId가 비어 있어 모듈을 고를 수 없다");
            }
            Integer previous = index.put(logId, module.moduleId());
            if (previous != null) {
                throw new IllegalStateException("원천 logId '" + logId + "'가 두 모듈(" + previous + ", "
                        + module.moduleId() + ")에 있다. 문자열로 모듈을 고를 수 없다");
            }
        }
        return Content.ordered(index);
    }

    private static Row row(Registry registry,
                           Registry.ResolvedModule module,
                           ModuleMapping.Entry entry,
                           ModelField target,
                           int targetFieldId) {
        String where = module.moduleKey() + " / " + entry.target();
        List<Integer> from = new ArrayList<>();
        List<Integer> raw = new ArrayList<>();
        for (String columnName : entry.from()) {
            Registry.ResolvedColumn column = module.column(columnName).orElseThrow(() ->
                    new IllegalStateException(where + ": 원천 칸 '" + columnName + "'이 없다"));
            from.add(module.columns().indexOf(column));
            raw.add(registry.deviceRawFieldId(module.moduleKey(), columnName));
        }

        long constInt = 0;
        String constString = "";
        String dict = "";
        TimeFormat timeFormat = TimeFormat.NONE;
        String timezone = "";
        switch (entry.transform()) {
            case CONST -> {
                switch (target.type()) {
                    case INT32, INT64, TIMESTAMP -> {
                        try {
                            constInt = Long.parseLong(entry.constValue());
                        } catch (NumberFormatException e) {
                            throw new IllegalStateException(where + ": const 값 '" + entry.constValue()
                                    + "'이 대상 타입 " + target.type().wireName() + "으로 바뀌지 않는다", e);
                        }
                        if (target.type() == StandardType.INT32
                                && (constInt < Integer.MIN_VALUE || constInt > Integer.MAX_VALUE)) {
                            throw new IllegalStateException(where + ": const 값이 int32 범위 밖이다");
                        }
                    }
                    case BOOL -> {
                        // bool 상수는 정수 1(true)·0(false)로 담는다 — 펼치기 차원(ExpandRow.setInt)과 같은 표기다(D5).
                        // 값이 true/false인지는 Registry.checkEnumValue가 이미 봤다.
                        constInt = Boolean.parseBoolean(entry.constValue()) ? 1L : 0L;
                    }
                    case STRING -> constString = entry.constValue();
                    case COUNTRY -> constString = entry.constValue().toUpperCase(Locale.ROOT);
                    default -> throw new IllegalStateException(where + ": " + target.type().wireName()
                            + " 대상의 const는 아직 표로 옮기지 않는다. 필요하면 MappingTable을 먼저 늘린다");
                }
            }
            case DICT -> {
                if (!"keep_raw".equals(entry.onUnknown())) {
                    throw new IllegalStateException(where + ": on_unknown은 keep_raw만 있다(transforms.json). 값='"
                            + entry.onUnknown() + "'");
                }
                if (registry.dictionaries().table(entry.table()).isEmpty()) {
                    throw new IllegalStateException(where + ": 사전 '" + entry.table() + "'이 없다");
                }
                dict = entry.table();
            }
            case TIME -> {
                timeFormat = TimeFormat.of(entry.format(), where);
                timezone = entry.timezone().isEmpty() ? module.parser().defaultTimezone() : entry.timezone();
            }
            case COPY, SUM -> {
                // 칸 번호와 보존 field_id만 있으면 된다.
            }
            default -> throw new IllegalStateException(where + ": 처리하지 않은 변환 " + entry.transform());
        }
        return new Row(targetFieldId, target.name(), target.type(), !target.storedAsField(), entry.transform(),
                from, raw, constInt, constString, dict, timeFormat, timezone);
    }
}
