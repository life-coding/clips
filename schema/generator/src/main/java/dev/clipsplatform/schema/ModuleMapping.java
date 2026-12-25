package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;

import com.fasterxml.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 모듈 하나의 정규화 매핑 ({@code schema/model/mappings/<모듈>.json}).
 * 장비 칸 → 공통·카테고리 필드로 옮기는 규칙만 담고, 코드로 장비를 분기하지 않는다 (ADR-0009).
 *
 * <p>매핑에 쓰이지 않은 칸은 원래 이름을 유지한 장비 고유 필드가 된다(3계층,
 * docs/architecture.md §4.2).
 *
 * @param parserId 이 모듈을 읽는 파서 정의의 id
 * @param category 카테고리 이름. {@code categories.json}의 module_categories와 일치해야 한다
 * @param ocsf     OCSF 분류 지정({@code "ocsf"} 블록, 작업 A6). 생성기가 이것으로 분류 필드 매핑 줄을 만들어
 *                 {@code common} 끝에 붙인다({@link OcsfClassification})
 * @param expand   펼치기({@code "expand"} 블록, S7·A11). 없으면 null — 줄 하나가 레코드 하나다
 *                 (spec/journal/expand.md §2). 검사는 {@link ExpandRules}
 */
public record ModuleMapping(
        String moduleKey,
        String moduleLabel,
        String parserId,
        String category,
        List<Entry> common,
        List<Entry> categoryFields,
        Ocsf ocsf,
        Expand expand) {

    public ModuleMapping {
        // 콘텐츠는 읽은 뒤 바뀌지 않는다. 방어적 복사를 생성자에 두어 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java: 불변을 기본으로 한다).
        common = List.copyOf(common);
        categoryFields = List.copyOf(categoryFields);
    }

    /**
     * 펼치기 블록 (spec/journal/expand.md §2.1). 줄 하나를 {@code rows}의 줄마다 레코드 하나로 편다.
     *
     * @param dimensions 줄마다 고정값을 넣을 대상 필드 이름. 순서가 {@link Row#set()}의 순서다
     * @param values     줄마다 원천 칸에서 읽을 대상 필드 이름. 순서가 {@link Row#from()}의 순서다
     * @param rows       펼칠 줄. 순서가 expand_index를 붙이는 순서다(expand.md §3.2)
     */
    public record Expand(List<String> dimensions, List<String> values, List<Row> rows) {

        public Expand {
            dimensions = List.copyOf(dimensions);
            values = List.copyOf(values);
            rows = List.copyOf(rows);
        }

        /** 이 블록이 읽는 원천 칸 이름 전체(줄 순서, 같은 줄 안은 values 순서). */
        public List<String> columns() {
            List<String> out = new ArrayList<>();
            rows.forEach(row -> out.addAll(row.from().values()));
            return List.copyOf(out);
        }
    }

    /**
     * 펼칠 줄 하나.
     *
     * @param set  차원 이름 → 고정값. 키 순서는 콘텐츠에 적힌 순서다(검사는 {@link ExpandRules})
     * @param from 값 이름 → 원천 칸 이름
     */
    public record Row(Map<String, SetValue> set, Map<String, String> from) {

        public Row {
            // 순서를 지키는 불변 Map이다. Map.copyOf는 반복 순서를 보장하지 않는다(결정성).
            set = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(set));
            from = java.util.Collections.unmodifiableMap(new LinkedHashMap<>(from));
        }
    }

    /**
     * {@code set}의 값 하나. JSON 종류를 그대로 남겨 대상 타입과 맞는지 생성기가 본다(E4) —
     * 문자열 "6"을 정수 필드에 넣는 실수를 조용히 넘기지 않으려고 그렇게 한다.
     *
     * @param kind 값의 JSON 종류
     * @param text 값의 원문(수는 JSON 표기 그대로, bool은 true/false)
     */
    public record SetValue(Kind kind, String text) {

        /** JSON 값 종류. 객체·배열·null은 읽을 때 거절한다. */
        public enum Kind {
            STRING,
            INTEGER,
            DECIMAL,
            BOOL
        }
    }

    /**
     * 모듈 매핑의 OCSF 분류 지정 (ADR-0011 §3).
     *
     * <p>콘텐츠에 쓰는 것은 class_uid(고정), activity_id(고정 또는 사전), status_id(사전, 선택)뿐이다.
     * category_uid·type_uid는 생성기가 계산하고, action_id·disposition_id는 action 줄에서 유도한다 —
     * 같은 값을 사람이 두 곳에 적으면 어긋나기 때문이다.
     *
     * @param classUid OCSF class_uid. 모듈 카테고리의 {@code ocsf_classes} 안에 있어야 한다
     * @param activity 활동. 고정값이면 {@link Source#constValue()}
     * @param status   결과 상태. 없으면 null — 채우지 않는다
     */
    public record Ocsf(int classUid, Source activity, Source status) {
    }

    /**
     * 분류 값 하나의 출처: 고정값 또는 칸 + 사전.
     *
     * @param constValue 고정값. {@code from}이 비어 있을 때만 쓴다
     * @param from       원천 칸 이름
     * @param table      {@code dictionaries/}의 사전 표 이름
     */
    public record Source(long constValue, String from, String table) {
        public boolean isConst() {
            return from.isEmpty();
        }
    }

    /** 생성기가 만든 분류 줄을 공통 매핑 끝에 붙인 사본. 콘텐츠 파일은 바뀌지 않는다. */
    ModuleMapping withCommonAppended(List<Entry> extra) {
        List<Entry> merged = new ArrayList<>(common);
        merged.addAll(extra);
        return new ModuleMapping(moduleKey, moduleLabel, parserId, category, merged, categoryFields, ocsf, expand);
    }

    /** 변환 종류. 목록은 {@code schema/model/transforms.json}이 소유한다. */
    public enum Transform {
        COPY,
        CONST,
        DICT,
        TIME,
        SUM
    }

    /**
     * 매핑 한 줄.
     *
     * @param target    대상 공통·카테고리 필드 이름
     * @param from      원천 칸 이름(중복 해소된 이름). {@code const}는 비어 있다
     * @param table     {@code dict}가 쓰는 사전 표 이름
     * @param constValue {@code const}가 담을 값
     * @param format    {@code time}의 입력 형식
     * @param timezone  {@code time}의 타임존. 비어 있으면 파서 정의의 default_timezone을 쓴다
     * @param reason    자명하지 않은 결정의 근거 (const·sum은 필수)
     */
    public record Entry(
            String target,
            Transform transform,
            List<String> from,
            String table,
            String onUnknown,
            String constValue,
            String format,
            String timezone,
            String reason) {

    public Entry {
        // 콘텐츠는 읽은 뒤 바뀌지 않는다. 방어적 복사를 생성자에 두어 불변을
        // 구조로 보장한다 (docs/coding-rules.md §4 Java: 불변을 기본으로 한다).
        from = List.copyOf(from);
    }
    }

    public static Map<String, ModuleMapping> loadAll(Path mappingsDir) {
        Map<String, ModuleMapping> loaded = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(mappingsDir)) {
            files.filter(p -> Content.fileNameOf(p).endsWith(".json"))
                    .sorted()
                    .forEach(file -> {
                        ModuleMapping mapping = read(file);
                        loaded.put(mapping.moduleKey(), mapping);
                    });
        } catch (IOException e) {
            throw new UncheckedIOException("매핑 디렉터리 읽기 실패: " + mappingsDir, e);
        }
        return Content.ordered(loaded);
    }

    private static ModuleMapping read(Path file) {
        JsonNode root = Content.read(file);
        String where = Content.fileNameOf(file);
        return new ModuleMapping(
                Content.requireText(root, "module", where),
                Content.textOrEmpty(root, "module_label"),
                Content.requireText(root, "parser", where),
                Content.requireText(root, "category", where),
                readEntries(root.path("common"), where + " / common"),
                readEntries(root.path("category_fields"), where + " / category_fields"),
                readOcsf(Content.requireNode(root, "ocsf", where), where + " / ocsf"),
                root.has("expand") ? readExpand(root.get("expand"), where + " / expand") : null);
    }

    /** expand 블록에 쓸 수 있는 키. 모르는 키는 오타일 가능성이 커서 거절한다 — 조용히 무시하면 줄이 빠진다. */
    private static final Set<String> EXPAND_KEYS = Set.of("dimensions", "values", "rows");
    private static final Set<String> ROW_KEYS = Set.of("set", "from");

    /**
     * expand 블록을 읽는다. 모양(객체·배열·문자열)만 여기서 보고, 뜻(E1~E8)은 {@link ExpandRules}가 본다 —
     * 뜻 검사에는 모델·원천이 필요해서다.
     */
    private static Expand readExpand(JsonNode node, String where) {
        if (!node.isObject()) {
            throw new IllegalStateException(where + ": 객체여야 한다");
        }
        checkKeys(node, EXPAND_KEYS, where);
        List<String> dimensions = stringArray(Content.requireNode(node, "dimensions", where), where + " / dimensions");
        List<String> values = stringArray(Content.requireNode(node, "values", where), where + " / values");
        JsonNode rowsNode = Content.requireNode(node, "rows", where);
        if (!rowsNode.isArray()) {
            throw new IllegalStateException(where + " / rows: 배열이어야 한다");
        }
        List<Row> rows = new ArrayList<>();
        for (int i = 0; i < rowsNode.size(); i++) {
            String rowWhere = where + " / rows[" + i + "]";
            JsonNode rowNode = rowsNode.get(i);
            if (!rowNode.isObject()) {
                throw new IllegalStateException(rowWhere + ": 객체여야 한다");
            }
            checkKeys(rowNode, ROW_KEYS, rowWhere);
            JsonNode setNode = Content.requireNode(rowNode, "set", rowWhere);
            JsonNode fromNode = Content.requireNode(rowNode, "from", rowWhere);
            if (!setNode.isObject() || !fromNode.isObject()) {
                throw new IllegalStateException(rowWhere + ": set·from은 객체여야 한다");
            }
            Map<String, SetValue> set = new LinkedHashMap<>();
            setNode.fieldNames().forEachRemaining(name -> set.put(name, setValue(setNode.get(name), rowWhere + " / set / " + name)));
            Map<String, String> from = new LinkedHashMap<>();
            fromNode.fieldNames().forEachRemaining(name -> {
                JsonNode column = fromNode.get(name);
                if (!column.isTextual() || column.asText().isEmpty()) {
                    throw new IllegalStateException(rowWhere + " / from / " + name + ": 원천 칸 이름(문자열)이어야 한다");
                }
                from.put(name, column.asText());
            });
            rows.add(new Row(set, from));
        }
        return new Expand(dimensions, values, rows);
    }

    private static void checkKeys(JsonNode node, Set<String> allowed, String where) {
        node.fieldNames().forEachRemaining(key -> {
            if (!Content.isComment(key) && !allowed.contains(key)) {
                throw new IllegalStateException(where + ": 모르는 키 '" + key + "'. 쓸 수 있는 키: " + allowed);
            }
        });
    }

    private static List<String> stringArray(JsonNode node, String where) {
        if (!node.isArray()) {
            throw new IllegalStateException(where + ": 문자열 배열이어야 한다");
        }
        List<String> out = new ArrayList<>();
        for (JsonNode item : node) {
            if (!item.isTextual() || item.asText().isEmpty()) {
                throw new IllegalStateException(where + ": 빈 이름이나 문자열이 아닌 값이 있다: " + item);
            }
            out.add(item.asText());
        }
        return out;
    }

    private static SetValue setValue(JsonNode node, String where) {
        if (node.isTextual()) {
            return new SetValue(SetValue.Kind.STRING, node.asText());
        }
        if (node.isIntegralNumber()) {
            return new SetValue(SetValue.Kind.INTEGER, node.asText());
        }
        if (node.isNumber()) {
            return new SetValue(SetValue.Kind.DECIMAL, node.asText());
        }
        if (node.isBoolean()) {
            return new SetValue(SetValue.Kind.BOOL, node.asText());
        }
        throw new IllegalStateException(where + ": 문자열·수·true/false만 쓸 수 있다: " + node);
    }

    private static Ocsf readOcsf(JsonNode node, String where) {
        JsonNode classUid = Content.requireNode(node, "class_uid", where);
        if (!classUid.canConvertToInt() || classUid.asInt() <= 0) {
            throw new IllegalStateException(where + ": class_uid는 양의 정수다: " + classUid);
        }
        Source activity = readSource(Content.requireNode(node, "activity_id", where), where + " / activity_id");
        JsonNode status = node.get("status_id");
        return new Ocsf(classUid.asInt(), activity,
                status == null || status.isNull() ? null : readSource(status, where + " / status_id"));
    }

    /** 정수 하나(고정값) 또는 {@code {"from": 칸, "table": 사전}}. */
    private static Source readSource(JsonNode node, String where) {
        if (node.canConvertToLong() && node.isIntegralNumber()) {
            return new Source(node.asLong(), "", "");
        }
        if (node.isObject()) {
            return new Source(0, Content.requireText(node, "from", where), Content.requireText(node, "table", where));
        }
        throw new IllegalStateException(where + ": 정수 또는 {\"from\", \"table\"} 객체다: " + node);
    }

    private static List<Entry> readEntries(JsonNode array, String where) {
        List<Entry> entries = new ArrayList<>();
        for (JsonNode node : array) {
            String target = Content.requireText(node, "target", where);
            Transform transform = Transform.valueOf(
                    Content.requireText(node, "transform", where + " / " + target).toUpperCase(java.util.Locale.ROOT));
            List<String> from = Content.textList(node, "from");
            String reason = Content.textOrEmpty(node, "reason");

            // const와 sum은 장비 로그에 없는 값을 만들어 내는 변환이다. 근거가 없으면 다음 사람이 검증할 수 없다.
            if ((transform == Transform.CONST || transform == Transform.SUM) && reason.isEmpty()) {
                throw new IllegalStateException(where + " / " + target + ": " + transform + " 변환에는 reason이 필요하다");
            }
            if (transform != Transform.CONST && from.isEmpty()) {
                throw new IllegalStateException(where + " / " + target + ": " + transform + " 변환에는 from이 필요하다");
            }
            if (transform == Transform.CONST && !node.hasNonNull("value")) {
                throw new IllegalStateException(where + " / " + target + ": const 변환에는 value가 필요하다");
            }
            if (transform == Transform.DICT && Content.textOrEmpty(node, "table").isEmpty()) {
                throw new IllegalStateException(where + " / " + target + ": dict 변환에는 table이 필요하다");
            }
            if (transform == Transform.TIME && Content.textOrEmpty(node, "format").isEmpty()) {
                throw new IllegalStateException(where + " / " + target + ": time 변환에는 format이 필요하다");
            }

            entries.add(new Entry(
                    target,
                    transform,
                    from,
                    Content.textOrEmpty(node, "table"),
                    node.path("on_unknown").asText("keep_raw"),
                    Content.textOrEmpty(node, "value"),
                    Content.textOrEmpty(node, "format"),
                    Content.textOrEmpty(node, "timezone"),
                    reason));
        }
        return List.copyOf(entries);
    }

    /**
     * 매핑이 소비하는 원천 칸 이름 전체 — common·category_fields가 읽는 칸과 펼치기({@link #expand})가 읽는 칸.
     * 나머지가 장비 고유 필드가 된다.
     *
     * <p>펼치기 칸도 "매핑된 칸"이다(expand.md §2.3): 그 값은 펼친 레코드의 {@code values}에 있으므로 장비 고유
     * 필드로 다시 담지 않는다. A11에서는 ingest가 펼치기를 몰라 빼 두었고, D5(ingest 펼치기)에서 합쳤다.
     */
    public List<String> consumedColumns() {
        List<String> columns = new ArrayList<>(entryColumns());
        columns.addAll(expandColumns());
        return List.copyOf(columns);
    }

    /** common·category_fields가 읽는 원천 칸 이름(펼치기 칸 제외). 검사 E5가 펼치기 칸과의 겹침을 볼 때 쓴다. */
    public List<String> entryColumns() {
        List<String> columns = new ArrayList<>();
        Stream.concat(common.stream(), categoryFields.stream())
                .forEach(entry -> columns.addAll(entry.from()));
        return List.copyOf(columns);
    }

    /** 펼치기가 읽는 원천 칸 이름. 펼치기가 없으면 빈 목록. */
    public List<String> expandColumns() {
        return expand == null ? List.of() : expand.columns();
    }

    public Optional<Entry> commonEntry(String target) {
        return common.stream().filter(e -> e.target().equals(target)).findFirst();
    }
}
