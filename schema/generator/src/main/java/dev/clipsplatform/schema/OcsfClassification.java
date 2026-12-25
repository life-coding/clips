package dev.clipsplatform.schema;

import dev.clipsplatform.data.schema.suggest.content.Content;
import dev.clipsplatform.data.schema.suggest.content.Model;
import dev.clipsplatform.data.schema.suggest.content.OcsfSchema;

import com.fasterxml.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 모듈 매핑의 {@code "ocsf"} 블록을 공통 분류 필드의 매핑 줄로 푼다 (작업 A6, ADR-0011 §3).
 *
 * <p>왜 생성 시점에 일반 매핑 줄(const·dict)로 푸는가: ingest가 새 변환 종류를 몰라도 되게 하려고 그렇다.
 * {@code category_uid}는 상수, {@code type_uid}는 상수 또는 "활동 사전을 {@code class_uid * 100 + 값}으로 바꾼"
 * 파생 사전, {@code action_id}·{@code disposition_id}는 action 줄을 {@code dictionaries/action-ocsf.json}으로
 * 합성한 상수 또는 파생 사전이 된다. 그래서 type_uid 계산은 이벤트마다 하지 않고 표 조회 한 번이다
 * (AGENTS.md §5-6). 엔진은 기존 다섯 변환만 구현하면 된다(transforms.json).
 *
 * <p>파생 사전 이름은 {@code <원래 사전>.<대상 필드>}다. 점은 콘텐츠 사전 이름에 쓰지 않으므로 겹치지 않는다.
 */
final class OcsfClassification {

    /** 생성기가 만든 줄의 reason. 사람이 쓴 줄과 구별된다. */
    static final String GENERATED_REASON = "ocsf 블록에서 생성 (작업 A6). 콘텐츠에 직접 쓰지 않는다";

    /** 결과: 분류 줄을 붙인 매핑과, 그 줄이 쓰는 파생 사전 표. */
    record Result(Map<String, ModuleMapping> mappings, Map<String, Dictionaries.Table> derivedTables) {
    }

    /** action 라벨 하나의 OCSF 대응. */
    record ActionCodes(long actionId, long dispositionId, boolean exact, String note) {
    }

    private OcsfClassification() {
    }

    /**
     * {@code dictionaries/action-ocsf.json}을 읽는다. 모든 action 라벨이 있어야 하고 값은 OCSF enum 안이어야 한다.
     */
    static Map<String, ActionCodes> loadActionTable(Path file, List<String> actionLabels, OcsfSchema ocsf) {
        String where = file.toString();
        JsonNode root = Content.read(file);
        if (!"action".equals(Content.requireText(root, "source_field", where))) {
            throw new IllegalStateException(where + ": source_field는 action이다");
        }
        Map<Long, String> actionEnum = ocsf.baseEvent().enumOf("action_id").orElseThrow();
        Map<Long, String> dispositionEnum = ocsf.baseEvent().enumOf("disposition_id").orElseThrow();
        Map<String, ActionCodes> table = new LinkedHashMap<>();
        Content.requireNode(root, "labels", where).properties().forEach(e -> {
            if (Content.isComment(e.getKey())) {
                return;
            }
            String w = where + " / " + e.getKey();
            if (!actionLabels.contains(e.getKey())) {
                throw new IllegalStateException(w + ": action의 닫힌 목록에 없는 라벨이다: " + actionLabels);
            }
            long actionId = Content.requireNode(e.getValue(), "action_id", w).asLong();
            long dispositionId = Content.requireNode(e.getValue(), "disposition_id", w).asLong();
            if (!actionEnum.containsKey(actionId)) {
                throw new IllegalStateException(w + ": action_id " + actionId + "이 OCSF enum에 없다: " + actionEnum);
            }
            if (!dispositionEnum.containsKey(dispositionId)) {
                throw new IllegalStateException(w + ": disposition_id " + dispositionId + "이 OCSF enum에 없다");
            }
            table.put(e.getKey(), new ActionCodes(actionId, dispositionId,
                    e.getValue().path("exact").asBoolean(false), Content.textOrEmpty(e.getValue(), "note")));
        });
        for (String label : actionLabels) {
            if (!table.containsKey(label)) {
                throw new IllegalStateException(where + ": action 라벨 '" + label + "'의 대응이 없다");
            }
        }
        return Content.ordered(table);
    }

    /**
     * 모든 매핑에 분류 줄을 붙인다.
     *
     * @throws IllegalStateException 없는·폐기된 클래스, 카테고리가 허용하지 않는 클래스, 클래스 enum 밖의 값,
     *                               action을 유도할 수 없는 모양(copy)일 때
     */
    static Result expand(Map<String, ModuleMapping> mappings,
                         Model model,
                         Dictionaries dictionaries,
                         OcsfSchema ocsf,
                         Map<String, ActionCodes> actionTable) {
        Map<String, ModuleMapping> out = new LinkedHashMap<>();
        Map<String, Dictionaries.Table> derived = new LinkedHashMap<>();
        Map<Long, String> defaultStatus = ocsf.baseEvent().enumOf("status_id").orElseThrow();
        for (ModuleMapping mapping : mappings.values()) {
            String where = "모듈 '" + mapping.moduleKey() + "' 매핑 / ocsf";
            for (ModuleMapping.Entry entry : mapping.common()) {
                if (isClassificationField(entry.target())) {
                    throw new IllegalStateException(where + ": 분류 필드 '" + entry.target()
                            + "'는 common에 쓰지 않고 ocsf 블록에 쓴다(category_uid·type_uid·action_id·disposition_id는 생성기가 계산한다)");
                }
            }
            ModuleMapping.Ocsf spec = mapping.ocsf();
            OcsfSchema.OcsfClass c = ocsf.requireUsableClass(spec.classUid(), where);
            Model.CategoryDef category = model.category(mapping.category());
            if (!category.ocsfClasses().contains(spec.classUid())) {
                throw new IllegalStateException(where + ": class_uid " + spec.classUid() + "은 카테고리 '"
                        + category.name() + "'의 ocsf_classes " + category.ocsfClasses() + "에 없다");
            }

            List<ModuleMapping.Entry> rows = new ArrayList<>();
            rows.add(constEntry("class_uid", c.uid()));
            rows.add(constEntry("category_uid", c.categoryUid()));

            Map<Long, String> activities = c.enumOf("activity_id").orElseThrow(() ->
                    new IllegalStateException(where + ": 클래스 " + c.uid() + "에 activity_id enum이 없다"));
            ModuleMapping.Source activity = spec.activity();
            if (activity.isConst()) {
                requireIn(activities, activity.constValue(), where + " / activity_id");
                rows.add(constEntry("activity_id", activity.constValue()));
                rows.add(constEntry("type_uid", (long) c.uid() * 100 + activity.constValue()));
            } else {
                Dictionaries.Table table = requireTable(dictionaries, activity.table(), "activity_id", where);
                table.values().forEach((k, v) -> requireIn(activities, parse(v, where), where + " / 사전 '" + table.name() + "' 키 " + k));
                rows.add(dictEntry("activity_id", activity));
                Dictionaries.Table typeTable = derive(table, "type_uid", v -> String.valueOf((long) c.uid() * 100 + parse(v, where)));
                putDerived(derived, typeTable);
                rows.add(dictEntry("type_uid", new ModuleMapping.Source(0, activity.from(), typeTable.name())));
            }

            if (spec.status() != null) {
                Map<Long, String> statuses = c.enumOf("status_id").orElseThrow(() ->
                        new IllegalStateException(where + ": 클래스 " + c.uid() + "에 status_id가 없다"));
                if (!statuses.equals(defaultStatus)) {
                    // 표시용 사전 status_id는 기본 값 집합 하나다. 값 집합이 다른 클래스(Finding 등)에 채우면
                    // 화면이 틀린 라벨을 보인다. 클래스별 status 사전을 만들 때까지 막는다.
                    throw new IllegalStateException(where + ": 클래스 " + c.caption() + "의 status_id 값 집합 "
                            + statuses + "이 기본 집합과 달라 아직 채우지 않는다");
                }
                ModuleMapping.Source status = spec.status();
                if (status.isConst()) {
                    requireIn(statuses, status.constValue(), where + " / status_id");
                    rows.add(constEntry("status_id", status.constValue()));
                } else {
                    Dictionaries.Table table = requireTable(dictionaries, status.table(), "status_id", where);
                    table.values().forEach((k, v) -> requireIn(statuses, parse(v, where), where + " / 사전 '" + table.name() + "' 키 " + k));
                    rows.add(dictEntry("status_id", status));
                }
            }

            actionRows(mapping, c, dictionaries, actionTable, derived, rows, where);
            out.put(mapping.moduleKey(), mapping.withCommonAppended(rows));
        }
        return new Result(Content.ordered(out), Content.ordered(derived));
    }

    private static void actionRows(ModuleMapping mapping,
                                   OcsfSchema.OcsfClass c,
                                   Dictionaries dictionaries,
                                   Map<String, ActionCodes> actionTable,
                                   Map<String, Dictionaries.Table> derived,
                                   List<ModuleMapping.Entry> rows,
                                   String where) {
        Optional<ModuleMapping.Entry> action = mapping.commonEntry("action");
        if (action.isEmpty()) {
            return;
        }
        for (String attr : List.of("action_id", "disposition_id")) {
            if (c.enumOf(attr).isEmpty()) {
                throw new IllegalStateException(where + ": 클래스 " + c.caption() + "에 " + attr
                        + "가 없는데 action을 매핑했다");
            }
        }
        ModuleMapping.Entry entry = action.get();
        switch (entry.transform()) {
            case CONST -> {
                ActionCodes codes = actionTable.get(entry.constValue());
                rows.add(constEntry("action_id", codes.actionId()));
                rows.add(constEntry("disposition_id", codes.dispositionId()));
            }
            case DICT -> {
                Dictionaries.Table source = dictionaries.table(entry.table()).orElseThrow(() ->
                        new IllegalStateException(where + ": action 사전 '" + entry.table() + "'이 없다"));
                Dictionaries.Table actionIds = derive(source, "action_id",
                        label -> String.valueOf(requireAction(actionTable, label, where).actionId()));
                Dictionaries.Table dispositionIds = derive(source, "disposition_id",
                        label -> String.valueOf(requireAction(actionTable, label, where).dispositionId()));
                putDerived(derived, actionIds);
                putDerived(derived, dispositionIds);
                ModuleMapping.Source from = new ModuleMapping.Source(0, entry.from().get(0), "");
                rows.add(dictEntry("action_id", new ModuleMapping.Source(0, from.from(), actionIds.name())));
                rows.add(dictEntry("disposition_id", new ModuleMapping.Source(0, from.from(), dispositionIds.name())));
            }
            default -> throw new IllegalStateException(where + ": action이 " + entry.transform()
                    + " 변환이라 action_id·disposition_id를 유도할 수 없다(const·dict만 된다)");
        }
    }

    private static ActionCodes requireAction(Map<String, ActionCodes> table, String label, String where) {
        ActionCodes codes = table.get(label);
        if (codes == null) {
            throw new IllegalStateException(where + ": action 라벨 '" + label + "'이 action-ocsf.json에 없다");
        }
        return codes;
    }

    /** 공통 분류 필드 이름. 매핑의 common에 직접 쓰면 실패시킨다. */
    static boolean isClassificationField(String name) {
        return switch (name) {
            case "class_uid", "category_uid", "activity_id", "type_uid", "status_id", "action_id", "disposition_id" -> true;
            default -> false;
        };
    }

    private static Dictionaries.Table requireTable(Dictionaries dictionaries, String name, String target, String where) {
        Dictionaries.Table table = dictionaries.table(name).orElseThrow(() ->
                new IllegalStateException(where + ": 사전 표 '" + name + "'이 없다 (schema/dictionaries/)"));
        if (!table.targetField().equals(target)) {
            throw new IllegalStateException(where + ": 사전 표 '" + name + "'의 target_field는 '" + target
                    + "'여야 한다 (지금 '" + table.targetField() + "')");
        }
        return table;
    }

    private static Dictionaries.Table derive(Dictionaries.Table source,
                                             String target,
                                             java.util.function.UnaryOperator<String> valueMap) {
        Map<String, String> values = new LinkedHashMap<>();
        source.values().forEach((k, v) -> values.put(k, valueMap.apply(v)));
        return new Dictionaries.Table(source.name() + "." + target, target, source.keyType(),
                source.caseInsensitive(), values,
                "생성: 사전 '" + source.name() + "'을 " + target + "로 바꾼 파생 사전 (작업 A6)");
    }

    private static void putDerived(Map<String, Dictionaries.Table> derived, Dictionaries.Table table) {
        Dictionaries.Table previous = derived.putIfAbsent(table.name(), table);
        if (previous != null && !previous.equals(table)) {
            throw new IllegalStateException("파생 사전 '" + table.name() + "'이 모듈마다 다르게 만들어진다");
        }
    }

    private static void requireIn(Map<Long, String> allowed, long value, String where) {
        if (!allowed.containsKey(value)) {
            throw new IllegalStateException(where + ": 값 " + value + "이 클래스의 enum에 없다: " + allowed);
        }
    }

    private static long parse(String value, String where) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            throw new IllegalStateException(where + ": 정수가 아닌 사전 값 '" + value + "'", e);
        }
    }

    private static ModuleMapping.Entry constEntry(String target, long value) {
        return new ModuleMapping.Entry(target, ModuleMapping.Transform.CONST, List.of(), "", "keep_raw",
                String.valueOf(value), "", "", GENERATED_REASON);
    }

    private static ModuleMapping.Entry dictEntry(String target, ModuleMapping.Source source) {
        return new ModuleMapping.Entry(target, ModuleMapping.Transform.DICT, List.of(source.from()), source.table(),
                "keep_raw", "", "", "", GENERATED_REASON);
    }
}
