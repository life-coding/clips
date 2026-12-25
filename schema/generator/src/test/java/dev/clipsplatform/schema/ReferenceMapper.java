package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.ModelField;
import dev.clipsplatform.data.schema.suggest.content.StandardType;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;

/**
 * 정규화 매핑을 그대로 해석하는 **기준 구현**. {@link ReferenceParser}와 같은 이유로 테스트 전용이다.
 *
 * <p>변환에 실패하거나 사전에 없는 코드를 만나면 값을 버리지 않는다. 원래 문자열을
 * {@code raw.<칸 이름>} 장비 고유 필드로 옮기고 {@code FLAG_PARSE_PARTIAL}을 세운다
 * (schema/model/transforms.json).
 */
final class ReferenceMapper {

    /** 골든 기대값에 담을 테넌트·사이트·장비 ID. 실제 값은 ingest와 장비 계층이 채운다. */
    private static final int TEST_TENANT_ID = 0;
    private static final int TEST_SITE_ID = 0;
    private static final int TEST_DEVICE_ID = 0;

    private final Registry registry;

    ReferenceMapper(Registry registry) {
        this.registry = registry;
    }

    /**
     * 파싱 결과를 공통 모델로 옮긴다.
     *
     * @param outcome 거절되지 않은 파싱 결과
     * @return 사람이 읽을 수 있는 기대값 JSON. 골든 파일과 글자 단위로 비교한다
     */
    ObjectNode map(ReferenceParser.Outcome outcome) {
        return mapLine(outcome, Set.of());
    }

    /**
     * 줄 하나를 펼친다 (spec/journal/expand.md §3). 펼치기 엔진(D5)이 내야 하는 레코드 N개의 기준이다.
     *
     * <p>바탕 필드는 {@link #map}과 같은 줄 단위 처리지만, 펼치기가 읽는 칸은 장비 고유 필드로 담지 않는다
     * (expand.md §2.3 — 그 값은 펼친 레코드에 있다). 공통·카테고리 바탕 필드는 모든 레코드에, 장비 고유 필드와
     * 바탕 필드의 {@code raw.<칸>}·원문은 머리(expand_index 0)에만 담는다.
     *
     * @param outcome 거절되지 않은 파싱 결과. 모듈에 펼치기가 있어야 한다
     * @return {@code records} 배열을 가진 기대값 JSON. 골든 {@code expanded.json}과 글자 단위로 비교한다
     */
    ObjectNode expand(ReferenceParser.Outcome outcome) {
        Registry.ResolvedModule module = outcome.module();
        ModuleMapping.Expand expand = module.mapping().expand();
        if (expand == null) {
            throw new IllegalArgumentException(module.moduleKey() + ": 펼치기가 없는 모듈이다");
        }
        ObjectNode base = mapLine(outcome, Set.copyOf(expand.columns()));
        Set<String> lineFlags = new LinkedHashSet<>();
        base.path("journal_header").path("flags").forEach(f -> lineFlags.add(f.asText()));
        Map<Integer, ObjectNode> shared = new TreeMap<>();
        Map<Integer, ObjectNode> headOnly = new TreeMap<>();
        for (var field : base.path("fields")) {
            String layer = field.path("layer").asText();
            boolean device = layer.equals("device") || layer.equals("device_raw");
            (device ? headOnly : shared).put(field.path("field_id").asInt(), (ObjectNode) field);
        }

        // 낼 줄을 고른다(expand.md §3.3). 값 칸이 모두 비면 내지 않고, 하나라도 값이 있거나 실패하면 낸다.
        List<Map<Integer, ObjectNode>> rowFields = new ArrayList<>();
        List<Boolean> rowPartial = new ArrayList<>();
        for (ModuleMapping.Row row : expand.rows()) {
            Map<Integer, ObjectNode> fields = new TreeMap<>();
            boolean any = false;
            boolean partial = false;
            for (String valueName : expand.values()) {
                String column = row.from().get(valueName);
                String raw = outcome.columns().get(column);
                if (raw == null) {
                    continue;
                }
                any = true;
                ExpandTarget target = expandTarget(module, valueName);
                Optional<Object> value = expandValue(raw, target.field().type());
                if (value.isEmpty()) {
                    addRawField(fields, module, column, raw);
                    partial = true;
                    continue;
                }
                fields.put(target.fieldId(), fieldNode(target.fieldId(), valueName, target.layer(), target.field(), value.get()));
            }
            if (!any) {
                continue;
            }
            for (String dimension : expand.dimensions()) {
                ExpandTarget target = expandTarget(module, dimension);
                ModuleMapping.SetValue set = row.set().get(dimension);
                Object value = switch (target.field().type()) {
                    case INT32, INT64 -> Long.parseLong(set.text());
                    case BOOL -> Boolean.parseBoolean(set.text());
                    default -> set.text();
                };
                fields.put(target.fieldId(), fieldNode(target.fieldId(), dimension, target.layer(), target.field(), value));
            }
            rowFields.add(fields);
            rowPartial.add(partial);
        }

        ObjectNode root = Content.newObject();
        root.put("$comment", "펼치기 골든 기대값 (작업 A11, spec/journal/expand.md §3). 생성물이 아니라 사람이 검토한 뒤 "
                + "커밋한 파일이다. 같은 디렉터리의 input.txt 한 줄을 펼친 레코드 N개다. 펼치기 엔진(D5)이 같은 값을 내야 "
                + "한다. has_raw는 레코드에 원문이 있는가(머리만 true). 펼치기 모듈에는 expected.json이 없다(D5).");
        root.put("module", module.moduleKey());
        root.put("category", module.category());
        int count = rowFields.size();
        root.put("expand_count", count);
        ArrayNode records = root.putArray("records");
        if (count == 0) {
            // 낼 줄이 없다: 펼치지 않은 레코드 하나(바탕 필드 + 원문, PARTIAL). 원문을 잃지 않는다(expand.md §3.3).
            Set<String> flags = new LinkedHashSet<>(lineFlags);
            flags.add("FLAG_PARSE_PARTIAL");
            Map<Integer, ObjectNode> all = new TreeMap<>(shared);
            all.putAll(headOnly);
            records.add(record(base, 0, 0, flags, true, all));
            return root;
        }
        for (int k = 0; k < count; k++) {
            Set<String> flags = new LinkedHashSet<>(lineFlags);
            if (rowPartial.get(k)) {
                flags.add("FLAG_PARSE_PARTIAL");
            }
            Map<Integer, ObjectNode> fields = new TreeMap<>(shared);
            if (k == 0) {
                fields.putAll(headOnly);
            }
            fields.putAll(rowFields.get(k));
            records.add(record(base, k, count, flags, k == 0, fields));
        }
        return root;
    }

    private ObjectNode record(ObjectNode base, int index, int count, Set<String> flags, boolean hasRaw,
                              Map<Integer, ObjectNode> fields) {
        ObjectNode record = Content.newObject();
        ObjectNode header = base.path("journal_header").deepCopy();
        header.put("expand_index", index);
        header.put("expand_count", count);
        ArrayNode flagsNode = header.putArray("flags");
        // 플래그 순서를 정해 둔다 — 골든 파일 비교가 글자 단위라서다.
        new java.util.TreeSet<>(flags).forEach(flagsNode::add);
        record.set("journal_header", header);
        record.put("has_raw", hasRaw);
        ArrayNode fieldArray = record.putArray("fields");
        fields.values().forEach(fieldArray::add);
        return record;
    }

    /** 펼치기 차원·값 필드 하나의 정의와 field_id. */
    private record ExpandTarget(ModelField field, int fieldId, String layer) {
    }

    private ExpandTarget expandTarget(Registry.ResolvedModule module, String name) {
        Optional<ModelField> common = registry.commonField(name);
        if (common.isPresent()) {
            return new ExpandTarget(common.get(), registry.commonFieldId(name), "common");
        }
        ModelField field = registry.model().category(module.category()).fields().stream()
                .filter(f -> f.name().equals(name)).findFirst().orElseThrow();
        return new ExpandTarget(field, registry.categoryFieldId(module.category(), name), "category:" + module.category());
    }

    /**
     * 펼치기 값 칸을 읽는다(expand.md §3.3). 값은 구간 양이라 음수·NaN·무한대도 실패다 — 음수 하나가 sum을 조용히 깎는다.
     *
     * @return 빈 값이면 실패. 호출자가 원문을 raw.&lt;칸&gt;으로 담는다
     */
    static Optional<Object> expandValue(String raw, StandardType type) {
        Optional<Object> parsed = convert(raw, type);
        if (parsed.isEmpty()) {
            return parsed;
        }
        if (type == StandardType.DOUBLE) {
            double d = (double) parsed.get();
            return Double.isFinite(d) && d >= 0 ? parsed : Optional.empty();
        }
        return (long) parsed.get() >= 0 ? parsed : Optional.empty();
    }

    /**
     * 줄 단위 처리. {@code excludedDeviceColumns}의 칸은 장비 고유 필드로 담지 않는다(펼치기가 읽는 칸).
     */
    private ObjectNode mapLine(ReferenceParser.Outcome outcome, Set<String> excludedDeviceColumns) {
        Registry.ResolvedModule module = outcome.module();
        ModuleMapping mapping = module.mapping();
        Set<String> flags = new LinkedHashSet<>();
        if (outcome.partial()) {
            flags.add("FLAG_PARSE_PARTIAL");
        }

        // field_id → 출력 줄. field_id 오름차순으로 담는 것을 권고하므로 TreeMap을 쓴다
        // (spec/journal/record.proto).
        Map<Integer, ObjectNode> fields = new TreeMap<>();
        Set<String> consumed = new LinkedHashSet<>();
        long eventTimeUs = 0;
        boolean eventTimeSet = false;

        for (ModuleMapping.Entry entry : mapping.common()) {
            ModelField target = registry.commonField(entry.target()).orElseThrow();
            consumed.addAll(entry.from());
            Result result = apply(module, entry, target, outcome.columns());
            if (result.failedColumn() != null) {
                addRawField(fields, module, result.failedColumn(), result.failedValue());
                flags.add("FLAG_PARSE_PARTIAL");
                continue;
            }
            if (result.value() == null) {
                continue;
            }
            if (target.journalHeaderField().isPresent()) {
                // 헤더 칸은 Field로 중복해 담지 않는다. event_time만 매핑에서 온다.
                eventTimeUs = (long) result.value();
                eventTimeSet = true;
                continue;
            }
            fields.put(registry.commonFieldId(target.name()),
                    fieldNode(registry.commonFieldId(target.name()), target.name(), "common", target, result.value()));
        }

        for (ModuleMapping.Entry entry : mapping.categoryFields()) {
            ModelField target = registry.model().category(module.category()).fields().stream()
                    .filter(f -> f.name().equals(entry.target()))
                    .findFirst()
                    .orElseThrow();
            consumed.addAll(entry.from());
            Result result = apply(module, entry, target, outcome.columns());
            if (result.failedColumn() != null) {
                addRawField(fields, module, result.failedColumn(), result.failedValue());
                flags.add("FLAG_PARSE_PARTIAL");
                continue;
            }
            if (result.value() == null) {
                continue;
            }
            int fieldId = registry.categoryFieldId(module.category(), target.name());
            fields.put(fieldId, fieldNode(fieldId, target.name(), "category:" + module.category(), target, result.value()));
        }

        // category는 module_id로 정해지는 공통 필드다. ingest가 채운다.
        ModelField categoryField = registry.commonField("category").orElseThrow();
        int categoryFieldId = registry.commonFieldId("category");
        fields.put(categoryFieldId,
                fieldNode(categoryFieldId, "category", "common", categoryField, module.category()));

        // 매핑이 쓰지 않은 칸은 원래 이름을 유지한 장비 고유 필드가 된다 (3계층).
        for (Registry.ResolvedColumn column : module.columns()) {
            String name = column.source().uniqueName();
            if (column.mapped() || consumed.contains(name) || excludedDeviceColumns.contains(name)) {
                continue;
            }
            String raw = outcome.columns().get(name);
            if (raw == null) {
                continue;
            }
            Optional<Object> converted = column.type() == StandardType.TIMESTAMP
                    ? convertTime(raw, column.timeFormat())
                    : convert(raw, column.type());
            if (converted.isEmpty()) {
                addRawField(fields, module, name, raw);
                flags.add("FLAG_PARSE_PARTIAL");
                continue;
            }
            // 저장 이름은 질의 이름이다. 공통·카테고리·헤더와 겹치는 칸은 dev.<이름>이 된다 (README §4).
            fields.put(column.fieldId(), deviceFieldNode(column.fieldId(), column.queryName(), column.type(), converted.get()));
        }

        ObjectNode root = Content.newObject();
        root.put("$comment", "골든 기대값. 생성물이 아니라 사람이 검토한 뒤 커밋한 파일이다. "
                + "GoldenTest가 input.txt를 파서 정의로 읽어 이 값과 비교한다. "
                + "D·E 흐름의 파서 구현도 같은 값을 내야 한다.");
        root.put("module", module.moduleKey());
        root.put("category", module.category());

        ObjectNode header = root.putObject("journal_header");
        header.put("$comment", "JournalRecord의 고정 헤더. recv_time_us는 수신 시각이라 기대값에 두지 않는다. "
                + "tenant_id·site_id·device_id는 테스트 기준값이고 실제 값은 ingest와 장비 계층이 채운다.");
        header.put("event_time_us", eventTimeUs);
        header.put("event_time_iso", eventTimeSet ? Instant.ofEpochSecond(0, eventTimeUs * 1_000L).toString() : "");
        header.put("tenant_id", TEST_TENANT_ID);
        header.put("site_id", TEST_SITE_ID);
        header.put("device_id", TEST_DEVICE_ID);
        header.put("device_type", deviceTypeCodeOf(module));
        header.put("module_id", module.moduleId());
        header.put("schema_version", registry.schemaVersion());
        ArrayNode flagsNode = header.putArray("flags");
        flags.forEach(flagsNode::add);

        ObjectNode columns = root.putObject("parsed_columns");
        columns.put("$comment", "파서가 가른 칸 → 원문 토막. 빈 칸은 담지 않는다.");
        for (Registry.ResolvedColumn column : module.columns()) {
            String value = outcome.columns().get(column.source().uniqueName());
            if (value != null) {
                columns.put(column.source().uniqueName(), value);
            }
        }

        ArrayNode fieldArray = root.putArray("fields");
        fields.values().forEach(fieldArray::add);
        return root;
    }

    /** 파서 정의의 첫 장비 종류 코드. 실제 레코드의 device_type은 장비 계층이 정한다. */
    private int deviceTypeCodeOf(Registry.ResolvedModule module) {
        String name = module.parser().deviceTypes().get(0);
        return registry.deviceTypes().all().stream()
                .filter(d -> d.name().equals(name))
                .findFirst()
                .orElseThrow()
                .code();
    }

    private ObjectNode fieldNode(int fieldId, String name, String layer, ModelField target, Object value) {
        ObjectNode node = Content.newObject();
        node.put("field_id", fieldId);
        node.put("name", name);
        node.put("layer", layer);
        node.put("type", target.type().wireName());
        putValue(node, target.type(), value);
        return node;
    }

    private ObjectNode deviceFieldNode(int fieldId, String name, StandardType type, Object value) {
        ObjectNode node = Content.newObject();
        node.put("field_id", fieldId);
        node.put("name", name);
        node.put("layer", "device");
        node.put("type", type.wireName());
        putValue(node, type, value);
        return node;
    }

    private void addRawField(Map<Integer, ObjectNode> fields,
                             Registry.ResolvedModule module,
                             String columnName,
                             String rawValue) {
        int fieldId = registry.deviceRawFieldId(module.moduleKey(), columnName);
        ObjectNode node = Content.newObject();
        node.put("field_id", fieldId);
        node.put("name", "raw." + columnName);
        node.put("layer", "device_raw");
        node.put("type", StandardType.STRING.wireName());
        node.put("value", rawValue);
        node.put("$comment", "변환 또는 사전 조회 실패. 원래 값을 보존하고 FLAG_PARSE_PARTIAL을 세웠다");
        fields.put(fieldId, node);
    }

    static void putValue(ObjectNode node, StandardType type, Object value) {
        switch (type) {
            case TIMESTAMP -> {
                long us = (long) value;
                node.put("value_us", us);
                node.put("value_iso", Instant.ofEpochSecond(0, us * 1_000L).toString());
            }
            case IP -> {
                byte[] bytes = (byte[]) value;
                node.put("value", ipText(bytes));
                node.put("byte_length", bytes.length);
            }
            case INT32, INT64 -> node.put("value", (long) value);
            case DOUBLE -> node.put("value", (double) value);
            case BOOL -> node.put("value", (boolean) value);
            case STRING_LIST, INT64_LIST -> {
                ArrayNode values = node.putArray("value");
                // convert()가 목록 타입에 List<String>만 담는다. 비검사 캐스트를 피해 원소마다 확인한다.
                for (Object item : (List<?>) value) {
                    values.add(String.valueOf(item));
                }
            }
            default -> node.put("value", (String) value);
        }
    }

    private static String ipText(byte[] bytes) {
        try {
            return InetAddress.getByAddress(bytes).getHostAddress();
        } catch (UnknownHostException e) {
            // 길이를 이미 검사했으므로 여기 오면 구현 실수다.
            throw new IllegalStateException("IP 바이트 길이가 4도 16도 아니다: " + bytes.length, e);
        }
    }

    /** 변환 한 번의 결과. 실패하면 어느 칸의 어떤 값이 남았는지 함께 돌려준다. */
    private record Result(Object value, String failedColumn, String failedValue) {

        static Result empty() {
            return new Result(null, null, null);
        }

        static Result of(Object value) {
            return new Result(value, null, null);
        }

        static Result failed(String column, String value) {
            return new Result(null, column, value);
        }
    }

    private Result apply(Registry.ResolvedModule module,
                         ModuleMapping.Entry entry,
                         ModelField target,
                         Map<String, String> columns) {
        switch (entry.transform()) {
            case CONST -> {
                return Result.of(constValue(target, entry.constValue()));
            }
            case COPY -> {
                String column = entry.from().get(0);
                String raw = columns.get(column);
                if (raw == null) {
                    return Result.empty();
                }
                return convert(raw, target.type())
                        .map(Result::of)
                        .orElseGet(() -> Result.failed(column, raw));
            }
            case DICT -> {
                String column = entry.from().get(0);
                String raw = columns.get(column);
                if (raw == null) {
                    return Result.empty();
                }
                Optional<String> mapped = registry.dictionaries().table(entry.table()).orElseThrow().lookup(raw);
                if (mapped.isEmpty()) {
                    return Result.failed(column, raw);
                }
                return convert(mapped.get(), target.type())
                        .map(Result::of)
                        .orElseGet(() -> Result.failed(column, raw));
            }
            case SUM -> {
                long total = 0;
                boolean any = false;
                for (String column : entry.from()) {
                    String raw = columns.get(column);
                    if (raw == null) {
                        continue;
                    }
                    Optional<Object> parsed = convert(raw, StandardType.INT64);
                    if (parsed.isEmpty()) {
                        return Result.failed(column, raw);
                    }
                    try {
                        total = Math.addExact(total, (long) parsed.get());
                    } catch (ArithmeticException e) {
                        // 적대적 입력이 합계를 넘치게 할 수 있다. 그 필드만 비우고 원값을 남긴다.
                        return Result.failed(column, raw);
                    }
                    any = true;
                }
                return any ? Result.of(total) : Result.empty();
            }
            case TIME -> {
                return time(module, entry, columns);
            }
            default -> throw new IllegalStateException("처리하지 않은 변환: " + entry.transform());
        }
    }

    private Object constValue(ModelField target, String value) {
        return switch (target.type()) {
            case INT32, INT64 -> Long.parseLong(value);
            case TIMESTAMP -> Long.parseLong(value);
            case BOOL -> Boolean.parseBoolean(value);
            default -> value;
        };
    }

    private Result time(Registry.ResolvedModule module,
                        ModuleMapping.Entry entry,
                        Map<String, String> columns) {
        String primaryColumn = entry.from().get(0);
        String first = columns.get(primaryColumn);
        if (first == null) {
            return Result.empty();
        }
        ZoneOffset zone = ZoneOffset.UTC;
        String declaredZone = entry.timezone().isEmpty() ? module.parser().defaultTimezone() : entry.timezone();
        if (!"UTC".equals(declaredZone)) {
            // v0에서는 UTC만 쓴다. 장비별 타임존은 장비 레지스트리가 들어온 뒤에 붙인다.
            throw new IllegalStateException("아직 지원하지 않는 타임존: " + declaredZone
                    + " (모듈 " + module.moduleKey() + ")");
        }
        try {
            switch (entry.format()) {
                case "epoch_s" -> {
                    return Result.of(Math.multiplyExact(Long.parseLong(first), 1_000_000L));
                }
                case "epoch_ms" -> {
                    return Result.of(Math.multiplyExact(Long.parseLong(first), 1_000L));
                }
                case "yyyymmdd_hhmmss" -> {
                    String timeText = entry.from().size() > 1 ? columns.get(entry.from().get(1)) : null;
                    if (timeText == null) {
                        return Result.failed(primaryColumn, first);
                    }
                    LocalDate date = LocalDate.of(
                            Integer.parseInt(first.substring(0, 4)),
                            Integer.parseInt(first.substring(4, 6)),
                            Integer.parseInt(first.substring(6, 8)));
                    LocalTime time = LocalTime.parse(timeText);
                    long micros = date.atTime(time).toInstant(zone).getEpochSecond() * 1_000_000L;
                    String millisColumn = entry.from().size() > 2 ? columns.get(entry.from().get(2)) : null;
                    if (millisColumn != null) {
                        micros += Long.parseLong(millisColumn) * 1_000L;
                    }
                    return Result.of(micros);
                }
                case "basic_iso_ms" -> {
                    // 'YYYYMMDDThhmmss.SSS'
                    LocalDateTime parsed = LocalDateTime.of(
                            Integer.parseInt(first.substring(0, 4)),
                            Integer.parseInt(first.substring(4, 6)),
                            Integer.parseInt(first.substring(6, 8)),
                            Integer.parseInt(first.substring(9, 11)),
                            Integer.parseInt(first.substring(11, 13)),
                            Integer.parseInt(first.substring(13, 15)));
                    long micros = parsed.toInstant(zone).getEpochSecond() * 1_000_000L;
                    if (first.length() > 16 && first.charAt(15) == '.') {
                        micros += Long.parseLong(first.substring(16)) * 1_000L;
                    }
                    return Result.of(micros);
                }
                default -> throw new IllegalStateException("처리하지 않은 time 형식: " + entry.format());
            }
        } catch (NumberFormatException | DateTimeException | ArithmeticException
                 | IndexOutOfBoundsException e) {
            // 깨진 시각 문자열은 흔하다. 그 필드만 비우고 원값을 보존한다.
            return Result.failed(primaryColumn, first);
        }
    }

    /**
     * 매핑되지 않은 timestamp 칸을 읽는다. 형식은 types.json의 notation_formats가 정한다.
     *
     * @return 빈 값이면 형식이 없거나 읽지 못했다. 호출자가 원래 값을 보존해야 한다
     */
    static Optional<Object> convertTime(String raw, String format) {
        if (format.isEmpty()) {
            return Optional.empty();
        }
        try {
            if ("basic_iso_ms".equals(format)) {
                LocalDateTime parsed = LocalDateTime.of(
                        Integer.parseInt(raw.substring(0, 4)),
                        Integer.parseInt(raw.substring(4, 6)),
                        Integer.parseInt(raw.substring(6, 8)),
                        Integer.parseInt(raw.substring(9, 11)),
                        Integer.parseInt(raw.substring(11, 13)),
                        Integer.parseInt(raw.substring(13, 15)));
                long micros = parsed.toInstant(ZoneOffset.UTC).getEpochSecond() * 1_000_000L;
                if (raw.length() > 16 && raw.charAt(15) == '.') {
                    micros += Long.parseLong(raw.substring(16)) * 1_000L;
                }
                return Optional.of(micros);
            }
            if ("epoch_s".equals(format)) {
                return Optional.of(Math.multiplyExact(Long.parseLong(raw), 1_000_000L));
            }
            if ("epoch_ms".equals(format)) {
                return Optional.of(Math.multiplyExact(Long.parseLong(raw), 1_000L));
            }
            // yyyymmdd_hhmmss는 칸이 둘 필요해서 매핑(time 변환)에서만 쓴다.
            return Optional.empty();
        } catch (NumberFormatException | DateTimeException | ArithmeticException
                 | IndexOutOfBoundsException e) {
            return Optional.empty();
        }
    }

    /**
     * 원문 토막을 표준 타입으로 바꾼다.
     *
     * @return 빈 값이면 변환 실패다. 호출자가 원래 값을 보존해야 한다
     */
    static Optional<Object> convert(String raw, StandardType type) {
        try {
            switch (type) {
                case STRING -> {
                    return Optional.of(raw);
                }
                case COUNTRY -> {
                    String upper = raw.toUpperCase(java.util.Locale.ROOT);
                    if (upper.length() != 2 || upper.charAt(0) < 'A' || upper.charAt(0) > 'Z'
                            || upper.charAt(1) < 'A' || upper.charAt(1) > 'Z') {
                        return Optional.empty();
                    }
                    return Optional.of(upper);
                }
                case INT32 -> {
                    long value = Long.parseLong(raw);
                    if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
                        return Optional.empty();
                    }
                    return Optional.of(value);
                }
                case INT64, TIMESTAMP -> {
                    return Optional.of(Long.parseLong(raw));
                }
                case DOUBLE -> {
                    return Optional.of(Double.parseDouble(raw));
                }
                case BOOL -> {
                    if ("1".equals(raw) || "true".equalsIgnoreCase(raw)) {
                        return Optional.of(Boolean.TRUE);
                    }
                    if ("0".equals(raw) || "false".equalsIgnoreCase(raw)) {
                        return Optional.of(Boolean.FALSE);
                    }
                    return Optional.empty();
                }
                case IP -> {
                    return ipBytes(raw);
                }
                case STRING_LIST -> {
                    return Optional.of(splitList(raw));
                }
                case INT64_LIST -> {
                    List<String> items = splitList(raw);
                    for (String item : items) {
                        Long.parseLong(item);
                    }
                    return Optional.of(items);
                }
                default -> throw new IllegalStateException("처리하지 않은 표준 타입: " + type);
            }
        } catch (NumberFormatException e) {
            return Optional.empty();
        }
    }

    private static List<String> splitList(String raw) {
        List<String> items = new ArrayList<>();
        for (String item : raw.split(",")) {
            String trimmed = item.trim();
            if (!trimmed.isEmpty()) {
                items.add(trimmed);
            }
        }
        return items;
    }

    /**
     * IP 문자열을 바이트로 바꾼다. 이름 조회를 하지 않도록 숫자 주소만 받는다
     * (적대적 입력으로 DNS를 때리지 않는다, docs/coding-rules.md §3.1).
     */
    private static Optional<Object> ipBytes(String raw) {
        if (raw.isEmpty() || raw.length() > 45) {
            return Optional.empty();
        }
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            boolean allowed = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F')
                    || c == '.' || c == ':';
            if (!allowed) {
                return Optional.empty();
            }
        }
        try {
            return Optional.of(InetAddress.getByName(raw).getAddress());
        } catch (UnknownHostException e) {
            return Optional.empty();
        }
    }
}
