package dev.clipsplatform.schema.suggest;

import dev.clipsplatform.data.schema.suggest.BoundedJson;
import dev.clipsplatform.data.schema.suggest.Confidence;
import dev.clipsplatform.data.schema.suggest.Disposition;
import dev.clipsplatform.data.schema.suggest.FieldSuggestion;
import dev.clipsplatform.data.schema.suggest.ModuleInput;
import dev.clipsplatform.data.schema.suggest.ModuleSuggestion;

import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 모듈 하나의 매핑 초안 JSON ({@code schema/model/mappings-draft/<모듈>.json}).
 *
 * <p>두 부분이다. {@code mapping_preview}는 확정 매핑과 같은 모양(common·category_fields 줄)이라 사람이 검토한 뒤
 * 그대로 옮겨 다듬을 수 있다. {@code fields}는 칸마다 처리·확신도·근거다. 생성기는 이 디렉터리를 읽지 않는다 —
 * 초안은 빌드에 영향이 없다.
 */
final class DraftWriter {

    private DraftWriter() {
    }

    static String draft(ModuleInput module, ModuleSuggestion suggestion, boolean confirmed) {
        ObjectNode root = BoundedJson.newObject();
        root.put("$comment", "자동 생성 초안(작업 A7) — 확정이 아니다. 사람이 검토한 뒤 schema/model/mappings/로 옮긴다."
                + " 다시 만들기: ./gradlew :schema:generator:mappingDraft. 손으로 고치지 않는다(다시 만들면 덮어쓴다).");
        root.put("module", module.key());
        root.put("module_label", module.logName());
        root.put("device", module.device());
        root.put("confirmed_mapping_exists", confirmed);

        ObjectNode category = root.putObject("category");
        suggestion.category().ifPresentOrElse(c -> category.put("candidate", c), () -> category.putNull("candidate"));
        category.put("confidence", suggestion.categoryConfidence().wireName());
        ObjectNode scores = category.putObject("scores");
        suggestion.categoryScores().forEach(scores::put);

        ObjectNode ocsf = root.putObject("ocsf");
        suggestion.classUid().ifPresentOrElse(uid -> ocsf.put("class_uid", uid), () -> ocsf.putNull("class_uid"));
        suggestion.activityId().ifPresentOrElse(a -> ocsf.put("activity_id", a), () -> ocsf.putNull("activity_id"));
        ArrayNode classEvidence = ocsf.putArray("evidence");
        suggestion.classEvidence().forEach(classEvidence::add);

        ObjectNode summary = root.putObject("summary");
        summary.put("fields", suggestion.fields().size());
        for (Disposition d : Disposition.values()) {
            summary.put(d.wireName(), suggestion.fields().stream().filter(f -> f.disposition() == d).count());
        }
        for (Confidence c : Confidence.values()) {
            summary.put(c.wireName(), suggestion.fields().stream().filter(f -> f.confidence() == c).count());
        }

        writePreview(root.putObject("mapping_preview"), suggestion.fields());

        ArrayNode fields = root.putArray("fields");
        for (FieldSuggestion f : suggestion.fields()) {
            ObjectNode node = fields.addObject();
            node.put("column", f.column());
            node.put("name", f.name());
            f.sourceType().ifPresentOrElse(t -> node.put("source_type", t.wireName()), () -> node.putNull("source_type"));
            node.put("disposition", f.disposition().wireName());
            f.target().ifPresent(t -> node.put("target", t));
            f.targetType().ifPresent(t -> node.put("target_type", t.wireName()));
            node.put("ocsf_path", f.ocsfPath());
            if (!f.transform().isEmpty()) {
                node.put("transform", f.transform());
            }
            if (!f.timeFormat().isEmpty()) {
                node.put("format", f.timeFormat());
            }
            node.put("confidence", f.confidence().wireName());
            f.typeMismatch().ifPresent(m -> node.put("type_mismatch", m));
            if (f.parserHeader()) {
                node.put("parser_header", true);
            }
            ArrayNode evidence = node.putArray("evidence");
            f.evidence().forEach(evidence::add);
        }
        return BoundedJson.write(root);
    }

    /**
     * 승격 칸을 확정 매핑 모양의 줄로 묶는다. 같은 대상의 칸 여럿(날짜 + 시각)은 한 줄의 {@code from} 배열이 된다.
     * 사전 이름은 도구가 모르므로 빈 문자열로 둔다 — 사람이 채우지 않으면 생성기가 실패해 알려 준다.
     */
    private static void writePreview(ObjectNode preview, List<FieldSuggestion> fields) {
        Map<String, List<FieldSuggestion>> byTarget = new LinkedHashMap<>();
        for (FieldSuggestion f : fields) {
            if (f.disposition() == Disposition.PROMOTE && f.target().isPresent()) {
                byTarget.computeIfAbsent(f.target().get(), t -> new java.util.ArrayList<>()).add(f);
            }
        }
        ArrayNode common = preview.putArray("common");
        ArrayNode categoryFields = preview.putArray("category_fields");
        byTarget.forEach((target, group) -> {
            FieldSuggestion first = group.get(0);
            ObjectNode line = ("common".equals(first.targetLayer()) ? common : categoryFields).addObject();
            line.put("target", target);
            line.put("transform", first.transform());
            if (group.size() == 1) {
                line.put("from", first.name());
            } else {
                ArrayNode from = line.putArray("from");
                group.forEach(f -> from.add(f.name()));
            }
            if ("time".equals(first.transform())) {
                line.put("format", first.timeFormat());
            }
            if ("dict".equals(first.transform())) {
                line.put("table", "");
                line.put("on_unknown", "keep_raw");
            }
            line.put("confidence", group.stream().map(FieldSuggestion::confidence)
                    .max(Enum::compareTo).orElse(Confidence.LOW).wireName());
        });
    }
}
