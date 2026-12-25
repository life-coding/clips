package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.StandardType;

import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.clipsplatform.data.schema.Dicts;
import dev.clipsplatform.data.schema.Expands;
import dev.clipsplatform.data.schema.FieldIds;
import dev.clipsplatform.data.schema.Mappings;
import dev.clipsplatform.data.schema.Modules;
import dev.clipsplatform.data.schema.Parsers;

import java.time.DateTimeException;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * **생성된 표만 보고** 정규화를 실행하는 작은 참조 실행기 (작업 A4).
 *
 * <p>{@link ReferenceMapper}는 콘텐츠 JSON(매핑 파일)을 이름으로 해석한다. 이 실행기는 그 대신
 * {@code :schema:model}의 생성물({@link Mappings}, {@link Parsers#columnsOf(int)}, {@link Dicts},
 * {@link Modules})만 쓴다 — 칸은 칸 번호로, 대상은 field_id로. 둘의 결과가 같으면 엔진(D1·E1)이 생성물만으로
 * 골든을 재현할 수 있다는 증명이 된다.
 *
 * <p>값 변환 규칙(문자열 → 표준 타입)은 매핑 표가 아니라 types.json의 몫이라 {@link ReferenceMapper}의 것을 쓴다.
 */
final class TableMapper {

    /** 실행 결과. field_id → 값 비교용 문자열, 헤더 event_time, 플래그. */
    record Result(Map<Integer, String> fields, long eventTimeUs, Set<String> flags) {
    }

    private TableMapper() {
    }

    /**
     * @param moduleId 고른 로그 종류
     * @param values   파서가 가른 칸 값. 인덱스가 {@link Parsers#columnsOf(int)}의 칸 번호이고, 빈 칸은 null
     * @param partial  파서가 이미 FLAG_PARSE_PARTIAL을 세웠는가
     */
    static Result map(int moduleId, String[] values, boolean partial) {
        List<Parsers.Column> columns = Parsers.columnsOf(moduleId);
        Map<Integer, String> fields = new TreeMap<>();
        Set<String> flags = new TreeSet<>();
        if (partial) {
            flags.add("FLAG_PARSE_PARTIAL");
        }
        long eventTimeUs = 0;

        for (Mappings.Mapping mapping : Mappings.of(moduleId)) {
            StandardType targetType = StandardType.valueOf(mapping.targetType().name());
            Outcome outcome = apply(mapping, targetType, values);
            if (outcome.failedSlot >= 0) {
                // on_invalid·on_unknown = keep_raw: 대상은 비우고 실패한 칸의 원래 값을 raw.<칸>으로.
                fields.put(mapping.rawFieldIds().get(outcome.failedSlot),
                        canonical(StandardType.STRING, values[mapping.from().get(outcome.failedSlot)]));
                flags.add("FLAG_PARSE_PARTIAL");
                continue;
            }
            if (outcome.value == null) {
                continue;
            }
            if (mapping.inHeader()) {
                eventTimeUs = (long) outcome.value;
                continue;
            }
            fields.put(mapping.target(), canonical(targetType, outcome.value));
        }

        // category는 매핑 표가 아니라 모듈이 정한다.
        String category = Modules.byId(moduleId).orElseThrow().category();
        fields.put(FieldIds.idByName("category").orElseThrow(), canonical(StandardType.STRING, category));

        // 매핑이 쓰지 않은 칸은 장비 고유 필드(3계층).
        for (int i = 0; i < columns.size(); i++) {
            Parsers.Column column = columns.get(i);
            if (column.mapped() || values[i] == null) {
                continue;
            }
            StandardType type = StandardType.valueOf(column.type().name());
            Optional<Object> converted = type == StandardType.TIMESTAMP
                    ? ReferenceMapper.convertTime(values[i], column.timeFormat())
                    : ReferenceMapper.convert(values[i], type);
            if (converted.isEmpty()) {
                fields.put(column.rawFieldId(), canonical(StandardType.STRING, values[i]));
                flags.add("FLAG_PARSE_PARTIAL");
                continue;
            }
            fields.put(column.fieldId(), canonical(type, converted.get()));
        }
        return new Result(fields, eventTimeUs, flags);
    }

    /**
     * 펼친 레코드 하나 (작업 A11).
     *
     * @param expandIndex 0부터. 펼치지 않은 레코드(낼 줄 0개)는 0
     * @param expandCount 낸 줄 수 N. 펼치지 않은 레코드는 0
     * @param hasRaw      원문을 담는가(머리만)
     */
    record Expanded(Map<Integer, String> fields, Set<String> flags, int expandIndex, int expandCount, boolean hasRaw) {
    }

    /**
     * 생성된 펼치기 표({@link Expands})와 칸 표만으로 줄 하나를 펼친다(spec/journal/expand.md §3).
     * {@link ReferenceMapper#expand}와 같은 결과여야 한다 — 그러면 엔진(D5)이 생성물만으로 펼칠 수 있다는 증명이다.
     */
    static List<Expanded> expand(int moduleId, String[] values, boolean partial) {
        Expands.Expand table = Expands.of(moduleId).orElseThrow();
        // 펼치기가 읽는 칸은 장비 고유 필드로 담지 않는다(expand.md §2.3). 칸 표의 mapped도 그 칸을 포함하지만(D5) 표 하나만
        // 보고도 같은 결과가 나와야 하므로 여기서도 지운다.
        String[] base = values.clone();
        Set<Integer> expandColumns = new TreeSet<>();
        table.rows().forEach(row -> expandColumns.addAll(row.from()));
        expandColumns.forEach(i -> base[i] = null);
        Result line = map(moduleId, base, partial);

        Map<Integer, String> shared = new TreeMap<>();
        Map<Integer, String> headOnly = new TreeMap<>();
        // 장비 고유·보존(raw.*) field_id는 장비 블록에 있다(schema/README.md §4). 그 필드는 머리에만 담는다.
        int deviceBlockFrom = FieldIdLedger.DEVICE_BLOCK_FROM;
        line.fields().forEach((id, value) -> (id >= deviceBlockFrom ? headOnly : shared).put(id, value));

        List<Map<Integer, String>> rows = new java.util.ArrayList<>();
        List<Boolean> rowPartial = new java.util.ArrayList<>();
        for (Expands.Row row : table.rows()) {
            Map<Integer, String> fields = new TreeMap<>();
            boolean any = false;
            boolean failed = false;
            for (int slot = 0; slot < table.values().size(); slot++) {
                String raw = values[row.from().get(slot)];
                if (raw == null) {
                    continue;
                }
                any = true;
                Expands.Field target = table.values().get(slot);
                StandardType type = StandardType.valueOf(target.type().name());
                Optional<Object> value = ReferenceMapper.expandValue(raw, type);
                if (value.isEmpty()) {
                    fields.put(row.rawFieldIds().get(slot), canonical(StandardType.STRING, raw));
                    failed = true;
                    continue;
                }
                fields.put(target.fieldId(), canonical(type, value.get()));
            }
            if (!any) {
                continue;
            }
            for (int d = 0; d < table.dimensions().size(); d++) {
                Expands.Field dimension = table.dimensions().get(d);
                StandardType type = StandardType.valueOf(dimension.type().name());
                Object value = switch (type) {
                    case STRING -> row.setString().get(d);
                    case BOOL -> row.setInt().get(d) != 0;
                    default -> row.setInt().get(d);
                };
                fields.put(dimension.fieldId(), canonical(type, value));
            }
            rows.add(fields);
            rowPartial.add(failed);
        }

        List<Expanded> out = new java.util.ArrayList<>();
        if (rows.isEmpty()) {
            Set<String> flags = new TreeSet<>(line.flags());
            flags.add("FLAG_PARSE_PARTIAL");
            Map<Integer, String> all = new TreeMap<>(line.fields());
            out.add(new Expanded(all, flags, 0, 0, true));
            return out;
        }
        for (int k = 0; k < rows.size(); k++) {
            Set<String> flags = new TreeSet<>(line.flags());
            if (rowPartial.get(k)) {
                flags.add("FLAG_PARSE_PARTIAL");
            }
            Map<Integer, String> fields = new TreeMap<>(shared);
            if (k == 0) {
                fields.putAll(headOnly);
            }
            fields.putAll(rows.get(k));
            out.add(new Expanded(fields, flags, k, rows.size(), k == 0));
        }
        return out;
    }

    /** 값을 골든 파일과 같은 JSON 모양으로 찍어 비교용 문자열로 만든다. */
    static String canonical(StandardType type, Object value) {
        ObjectNode node = Content.newObject();
        ReferenceMapper.putValue(node, type, value);
        return node.has("value_us") ? node.get("value_us").toString() : node.get("value").toString();
    }

    /** 한 줄의 결과. failedSlot ≥ 0이면 from의 그 자리에서 실패했다. */
    private record Outcome(Object value, int failedSlot) {
        static final Outcome EMPTY = new Outcome(null, -1);

        static Outcome of(Object value) {
            return new Outcome(value, -1);
        }

        static Outcome failed(int slot) {
            return new Outcome(null, slot);
        }
    }

    private static Outcome apply(Mappings.Mapping mapping, StandardType targetType, String[] values) {
        switch (mapping.transform()) {
            case CONST -> {
                return Outcome.of(switch (targetType) {
                    case INT32, INT64, TIMESTAMP -> (Object) mapping.constInt();
                    case BOOL -> (Object) (mapping.constInt() != 0);
                    default -> mapping.constString();
                });
            }
            case COPY -> {
                String raw = values[mapping.from().get(0)];
                if (raw == null) {
                    return Outcome.EMPTY;
                }
                return ReferenceMapper.convert(raw, targetType).map(Outcome::of).orElse(Outcome.failed(0));
            }
            case DICT -> {
                String raw = values[mapping.from().get(0)];
                if (raw == null) {
                    return Outcome.EMPTY;
                }
                Optional<String> mapped = Dicts.byName(mapping.dict()).orElseThrow().lookup(raw);
                if (mapped.isEmpty()) {
                    return Outcome.failed(0);
                }
                return ReferenceMapper.convert(mapped.get(), targetType).map(Outcome::of).orElse(Outcome.failed(0));
            }
            case SUM -> {
                long total = 0;
                boolean any = false;
                for (int slot = 0; slot < mapping.from().size(); slot++) {
                    String raw = values[mapping.from().get(slot)];
                    if (raw == null) {
                        continue;
                    }
                    Optional<Object> parsed = ReferenceMapper.convert(raw, StandardType.INT64);
                    if (parsed.isEmpty()) {
                        return Outcome.failed(slot);
                    }
                    try {
                        total = Math.addExact(total, (long) parsed.get());
                    } catch (ArithmeticException e) {
                        return Outcome.failed(slot);
                    }
                    any = true;
                }
                return any ? Outcome.of(total) : Outcome.EMPTY;
            }
            case TIME -> {
                return time(mapping, values);
            }
            default -> throw new IllegalStateException("처리하지 않은 변환: " + mapping.transform());
        }
    }

    private static Outcome time(Mappings.Mapping mapping, String[] values) {
        String first = values[mapping.from().get(0)];
        if (first == null) {
            return Outcome.EMPTY;
        }
        if (!"UTC".equals(mapping.timezone())) {
            throw new IllegalStateException("아직 지원하지 않는 타임존: " + mapping.timezone());
        }
        try {
            switch (mapping.timeFormat()) {
                case EPOCH_S, EPOCH_MS, BASIC_ISO_MS -> {
                    String format = mapping.timeFormat().name().toLowerCase(java.util.Locale.ROOT);
                    return ReferenceMapper.convertTime(first, format).map(Outcome::of).orElse(Outcome.failed(0));
                }
                case YYYYMMDD_HHMMSS -> {
                    String timeText = mapping.from().size() > 1 ? values[mapping.from().get(1)] : null;
                    if (timeText == null) {
                        return Outcome.failed(0);
                    }
                    LocalDate date = LocalDate.of(
                            Integer.parseInt(first.substring(0, 4)),
                            Integer.parseInt(first.substring(4, 6)),
                            Integer.parseInt(first.substring(6, 8)));
                    long micros = date.atTime(LocalTime.parse(timeText)).toInstant(ZoneOffset.UTC).getEpochSecond()
                            * 1_000_000L;
                    String millis = mapping.from().size() > 2 ? values[mapping.from().get(2)] : null;
                    if (millis != null) {
                        micros += Long.parseLong(millis) * 1_000L;
                    }
                    return Outcome.of(micros);
                }
                default -> throw new IllegalStateException("처리하지 않은 time 형식: " + mapping.timeFormat());
            }
        } catch (NumberFormatException | DateTimeException | ArithmeticException
                 | IndexOutOfBoundsException e) {
            return Outcome.failed(0);
        }
    }
}
