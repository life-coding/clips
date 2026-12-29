package dev.clipsplatform.data.ingestconfig.mapping;

// 매핑 문서의 뜻 검사 → issues (log-onboarding.yaml MappingIssue). 초안 저장·미리보기 응답에 담고, 적용은 error가 하나라도
// 있으면 422 data.ingest.mapping-invalid로 거절한다.
//
// 규칙은 두 갈래다:
// 1. J5 목 서버(web/mock-server/src/onboarding/apply.ts validateMapping)와 같은 규칙 — 화면이 이미 기대하는 문장·위치
// 2. D3 컴파일러(services/ingest/go/internal/mapcompile)가 거절할 것 — 적용했는데 ingest에서 컴파일 실패로 돌아오지 않게
//    server가 미리 막는다(시각 형식은 transforms.json의 것만, 사전은 keep_raw만, 분류 필드는 ocsf 블록으로, 카테고리 하나)

import dev.clipsplatform.data.schema.Parsers;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 검사. 상태가 없고 스레드 안전하다. */
public final class MappingValidator {

    /** spec MappingVersion.issues.maxItems. */
    static final int MAX_ISSUES = 512;

    /** D3 MaxColumnsPerModule: 모듈당 칸 500(field_id 1,000개 블록에 원래 이름·raw 둘씩). */
    public static final int MAX_COLUMNS = 500;

    /** 목 서버가 제안에 넣는 "모른다" 표시. 그대로 적용하면 OCSF 출처가 비게 된다. */
    static final String UNKNOWN_SOURCE = "확인 필요";

    private final MappingContent content;

    public MappingValidator(MappingContent content) {
        this.content = content;
    }

    /**
     * 문제 하나.
     *
     * @param pointer 매핑 문서 안의 위치(JSON Pointer)
     * @param severity {@code error}·{@code warning}
     * @param message 사람이 읽는 이유
     */
    public record Issue(String pointer, String severity, String message) {

        public boolean error() {
            return "error".equals(severity);
        }
    }

    /** 문서를 검사한다. 문제가 없으면 빈 목록. */
    public List<Issue> validate(MappingDocument mapping) {
        List<Issue> issues = new ArrayList<>();
        Optional<MappingContent.OcsfClass> eventClass = content.ocsfClass(mapping.classUid());
        if (eventClass.isEmpty()) {
            add(issues, "/event_class/class_uid", "error", "지원하지 않는 OCSF class " + mapping.classUid());
        }
        checkActivity(mapping, eventClass, issues);
        checkSource(mapping, issues);
        if (!MappingContent.OCSF_VERSION.equals(mapping.ocsfVersion())) {
            add(issues, "/ocsf_version", "error",
                    "OCSF 버전은 플랫폼 고정값 " + MappingContent.OCSF_VERSION + "이어야 한다(ADR-0011 §2)");
        }
        if ("unknown".equals(mapping.format())) {
            add(issues, "/format", "error", "본문 형식을 정해야 적용할 수 있다(엔진은 형식대로 가른다)");
        }
        checkConditions(mapping, issues);
        mapping.selection().ifPresent(selection -> checkSelection(selection, issues));
        mapping.selection().flatMap(MappingDocument.Selection::formatOf)
                .ifPresent(owner -> checkBuiltinOwnerColumns(owner, mapping, issues));
        Map<String, Integer> flatNames = new LinkedHashMap<>();
        boolean timeMapped = false;
        Set<String> categoriesUsed = new LinkedHashSet<>();
        for (int i = 0; i < mapping.fields().size(); i++) {
            MappingDocument.FieldMapping field = mapping.fields().get(i);
            Optional<MappingContent.Attribute> attribute = checkField(field, i, mapping.classUid(), eventClass, issues);
            attribute.flatMap(MappingContent.Attribute::category).ifPresent(categoriesUsed::add);
            if (field.storesUnderTarget()) {
                String name = field.flatName().orElse("");
                Integer first = flatNames.get(name);
                if (!name.isEmpty() && first != null) {
                    add(issues, "/fields/" + i + "/flat_name", "error", "저장 이름 " + name + "이 " + first + "번 줄과 겹친다");
                } else if (!name.isEmpty()) {
                    flatNames.put(name, i);
                }
            }
            if ("promote".equals(field.disposition()) && field.targetPath().filter("time"::equals).isPresent()) {
                timeMapped = true;
            }
        }
        if (eventClass.isPresent() && category(eventClass.get(), categoriesUsed).isEmpty()) {
            add(issues, "/fields", "error", "승격한 카테고리 필드가 한 카테고리에 모이지 않는다(" + categoriesUsed
                    + "). 엔진 매핑은 카테고리 하나를 정한다");
        }
        checkColumnNames(mapping, issues);
        int columns = SourceColumns.of(mapping).size();
        if (columns == 0) {
            add(issues, "/fields", "error", "원본 필드를 하나 이상 매핑해야 한다(엔진은 칸이 없는 로그 종류를 받지 않는다)");
        }
        if (columns > MAX_COLUMNS) {
            add(issues, "/fields", "error", "원본 필드 " + columns + "개가 상한 " + MAX_COLUMNS + "개를 넘는다");
        }
        if (!timeMapped) {
            add(issues, "/fields", "warning", "OCSF 필수 속성 time이 매핑되지 않았다 — 수신 시각으로 채운다");
        }
        return issues;
    }

    /**
     * 엔진 매핑의 카테고리: 이 class를 쓰는 카테고리 중 승격한 카테고리 필드를 모두 가진 첫 것(categories.json 순서).
     *
     * @return 고를 수 없으면 빈 값
     */
    public static Optional<String> category(MappingContent.OcsfClass eventClass, Set<String> categoriesUsed) {
        if (categoriesUsed.size() > 1) {
            return Optional.empty();
        }
        if (categoriesUsed.size() == 1) {
            String only = categoriesUsed.iterator().next();
            return eventClass.categories().contains(only) ? Optional.of(only) : Optional.empty();
        }
        return eventClass.categories().stream().findFirst();
    }

    private void checkActivity(MappingDocument mapping, Optional<MappingContent.OcsfClass> eventClass,
            List<Issue> issues) {
        MappingDocument.Activity activity = mapping.activity();
        if ("const".equals(activity.mode())) {
            boolean known = activity.activityId().isPresent() && eventClass
                    .map(c -> c.activities().containsKey(activity.activityId().get())).orElse(false);
            if (!known) {
                add(issues, "/event_class/activity/activity_id", "error", "class에 없는 activity_id다");
            }
            return;
        }
        if (activity.from().filter(f -> !f.isEmpty()).isEmpty()) {
            add(issues, "/event_class/activity/from", "error", "activity를 정할 원본 필드가 없다");
        }
        if (activity.values().isEmpty()) {
            // 엔진은 field 방식을 사전(값 → activity_id)으로만 푼다(D3 readClassSource {from, table}).
            add(issues, "/event_class/activity/values", "error", "원본 값 → activity_id 표가 비었다");
        }
        eventClass.ifPresent(c -> activity.values().forEach((value, id) -> {
            if (!c.activities().containsKey(id)) {
                add(issues, "/event_class/activity/values/" + MappingDocument.escape(value), "error",
                        "class에 없는 activity_id " + id + "다");
            }
        }));
    }

    /** CSV 칸은 위치로만 이름이 있다(col_N). 다른 이름은 엔진이 찾을 수 없다. */
    private static void checkColumnNames(MappingDocument mapping, List<Issue> issues) {
        if (!"csv".equals(mapping.format())) {
            return;
        }
        if (mapping.options().csvHasHeader()) {
            add(issues, "/format_options/csv_has_header", "warning",
                    "엔진은 머리 줄을 건너뛰지 않는다 — 머리 줄도 한 건으로 읽힌다");
        }
        for (int i = 0; i < mapping.fields().size(); i++) {
            for (String name : mapping.fields().get(i).from()) {
                if (SourceColumns.csvIndex(name) == 0) {
                    add(issues, "/fields/" + i + "/from", "error", "CSV 칸 이름은 col_1부터의 위치 이름이다");
                }
            }
        }
    }

    private static void checkSource(MappingDocument mapping, List<Issue> issues) {
        String vendor = mapping.source().vendorName().strip();
        if (vendor.isEmpty() || UNKNOWN_SOURCE.equals(vendor)) {
            add(issues, "/source/vendor_name", "error", "벤더 이름(metadata.product.vendor_name)을 적는다 — 로그 유형 식별에 쓴다");
        }
        String product = mapping.source().productName().strip();
        if (product.isEmpty() || UNKNOWN_SOURCE.equals(product)) {
            add(issues, "/source/product_name", "error",
                    "제품 이름(metadata.product.name)을 적는다 — OCSF 1.10.0은 name·uid 중 하나가 있어야 한다");
        }
    }

    /**
     * 고르기 키(S33, ingest-config.md §4.12)의 뜻 검사. 목록 안의 겹침(R5)은 붙이는 곳마다 다르므로 여기서 보지 않는다 — 적용·붙이기가 본다.
     */
    private static void checkSelection(MappingDocument.Selection selection, List<Issue> issues) {
        if (selection.formatOf().isPresent()) {
            // spec SelectionKey: format_of를 주면 형식·줄 모양·종류 칸은 주인 것이다. 적힌 값은 쓰지 않는다.
            if (!selection.when().isEmpty()) {
                add(issues, "/selection/when", "warning", "format_of를 주면 줄 모양 조건은 형식 주인의 것을 쓴다 — 이 값은 쓰지 않는다");
            }
            if (selection.kindField().isPresent()) {
                add(issues, "/selection/kind_field", "warning", "format_of를 주면 종류 칸은 형식 주인의 것을 쓴다 — 이 값은 쓰지 않는다");
            }
            return;
        }
        if (selection.kindValue().isPresent() && selection.kindField().isEmpty()) {
            add(issues, "/selection/kind_value", "error",
                    "자기 형식의 유형이 종류 칸 값을 가지려면 종류 칸(kind_field)을 정한다");
        }
    }

    /**
     * 기본 제공 형식을 빌릴 때(format_of) 원천 칸이 주인의 칸 규칙을 채우나. ingest는 주인의 형식(min_fields·종류 칸 번호)을 이 유형의 원천 칸에
     * 얹어 컴파일하고, 모자라면 그 스냅샷 전체를 거절한다(D9 mapcompile — 시험으로 확인). 적용 전에 여기서 막는다.
     * 사용자 유형 주인은 그 주인의 판을 알아야 해서 여기서 보지 않는다(ingest가 본다).
     */
    private static void checkBuiltinOwnerColumns(String owner, MappingDocument mapping, List<Issue> issues) {
        Optional<Parsers.Parser> parser = Parsers.PARSERS.stream().filter(p -> p.id().equals(owner)).findFirst();
        if (parser.isEmpty()) {
            return;
        }
        if (parser.get().body() != Parsers.BodyKind.DELIMITED) {
            return;
        }
        if (!"csv".equals(mapping.format())) {
            // 구분자 형식은 칸 위치가 뜻이다 — 원천 칸을 col_N으로 적어야 주인의 칸 번호(종류 칸 등)와 맞는다.
            add(issues, "/format", "error", "형식 주인 " + owner + "이 구분자 형식이라 이 유형도 csv(칸 col_N)로 적는다");
            return;
        }
        int columns = SourceColumns.of(mapping).size();
        int needed = Math.max(parser.get().minFields(), parser.get().moduleColumn() + 1);
        if (columns < needed) {
            add(issues, "/selection/format_of", "error", "형식 주인 " + owner + "의 줄은 칸이 " + needed
                    + "개 이상이다 — 원천 칸을 " + needed + "개 이상 적는다(지금 " + columns + "개)");
        }
    }

    private static void checkConditions(MappingDocument mapping, List<Issue> issues) {
        for (int i = 0; i < mapping.conditions().size(); i++) {
            MappingDocument.Condition condition = mapping.conditions().get(i);
            boolean needsField = Set.of("header_equals", "field_equals", "field_exists").contains(condition.kind());
            boolean needsValue = !"field_exists".equals(condition.kind());
            if (needsField && condition.field().filter(f -> !f.isEmpty()).isEmpty()) {
                add(issues, "/identification/conditions/" + i + "/field", "error", "필드 이름이 없다");
            }
            if (needsValue && condition.value().filter(v -> !v.isEmpty()).isEmpty()) {
                add(issues, "/identification/conditions/" + i + "/value", "error", "값이 없다");
            }
        }
    }

    private Optional<MappingContent.Attribute> checkField(MappingDocument.FieldMapping field, int index, long classUid,
            Optional<MappingContent.OcsfClass> eventClass, List<Issue> issues) {
        String at = "/fields/" + index;
        int arity = field.from().size();
        switch (field.transform()) {
            case "const" -> {
                if (arity != 0) {
                    add(issues, at + "/from", "error", "const는 원본 필드를 쓰지 않는다");
                }
                if (field.constValue().isEmpty()) {
                    add(issues, at + "/const_value", "error", "const 값이 없다");
                }
            }
            case "sum" -> {
                if (arity < 2) {
                    add(issues, at + "/from", "error", "sum은 원본 필드가 둘 이상이다");
                }
            }
            default -> {
                if (arity != 1) {
                    add(issues, at + "/from", "error", "원본 필드가 하나여야 한다");
                }
            }
        }
        Optional<MappingContent.Attribute> attribute = Optional.empty();
        if (field.storesUnderTarget()) {
            if (field.targetPath().isEmpty()) {
                add(issues, at + "/target_path", "error", "대상 OCSF 경로를 고른다");
            } else if ("promote".equals(field.disposition())) {
                // ADR-0011 §9-4: 승격은 기존 공통·카테고리 필드로만. 새 공통 필드는 만들 수 없다.
                Optional<MappingContent.Attribute> byPath = eventClass.flatMap(c -> c.attribute(field.targetPath().get(),
                        Optional.empty()));
                attribute = eventClass.flatMap(c -> c.attribute(field.targetPath().get(), field.flatName()));
                if (byPath.isEmpty()) {
                    add(issues, at + "/target_path", "error",
                            field.targetPath().get() + "는 승격할 수 있는 기존 필드가 아니다");
                } else if (attribute.isEmpty()) {
                    add(issues, at + "/flat_name", "error", "승격한 필드의 저장 이름은 " + byPath.get().flatName()
                            + "로 정해져 있다");
                }
            } else if (eventClass.isPresent() && !content.pathExists(classUid, field.targetPath().get())) {
                add(issues, at + "/target_path", "error", field.targetPath().get() + "는 OCSF "
                        + MappingContent.OCSF_VERSION + "의 이 class에 없는 경로다");
            }
            if (field.flatName().isEmpty()) {
                add(issues, at + "/flat_name", "error", "저장 이름이 없다");
            }
        }
        if ("promote".equals(field.disposition())) {
            attribute.ifPresent(a -> checkTransformTarget(field, a, at, issues));
        } else if (!"copy".equals(field.transform()) && !"drop".equals(field.disposition())) {
            // path_only·unmapped는 장비 고유 필드(원본 글자)로 남는다. 엔진은 변환을 공통·카테고리 대상에만 적용한다.
            add(issues, at + "/transform", "error", "변환은 승격(promote)한 필드에만 쓴다. 장비 고유 필드는 원본 그대로(copy)다");
        }
        return attribute;
    }

    private void checkTransformTarget(MappingDocument.FieldMapping field, MappingContent.Attribute target, String at,
            List<Issue> issues) {
        switch (field.transform()) {
            case "time" -> {
                if (field.timeFormat().filter(content.timeFormats()::contains).isEmpty()) {
                    add(issues, at + "/time_format", "error", "시각 형식을 고른다(" + String.join(", ",
                            content.timeFormats()) + " — schema/model/transforms.json)");
                }
                if (!"timestamp".equals(target.type())) {
                    add(issues, at + "/transform", "error", "time 변환의 대상은 시각 필드여야 한다");
                }
            }
            case "sum" -> {
                if (!"int32".equals(target.type()) && !"int64".equals(target.type())) {
                    add(issues, at + "/transform", "error", "sum 변환의 대상은 정수 필드여야 한다");
                }
            }
            case "dict" -> checkDict(field, target, at, issues);
            case "const" -> field.constValue().flatMap(MappingDocument::scalar)
                    .ifPresent(value -> checkValue(value, target, at + "/const_value", issues));
            default -> {
                // copy: 값을 대상 타입으로 바꾸고, 안 되면 원본을 raw.<칸>으로 남긴다(transforms.json copy.on_invalid).
            }
        }
    }

    private void checkDict(MappingDocument.FieldMapping field, MappingContent.Attribute target, String at,
            List<Issue> issues) {
        if ("empty".equals(field.onUnknown())) {
            add(issues, at + "/on_unknown", "error", "엔진은 사전에 없는 값을 버리지 않는다(keep_raw만)");
        }
        if (field.dictTable().isPresent()) {
            Optional<String> tableTarget = content.dictionaryTarget(field.dictTable().get());
            if (tableTarget.isEmpty()) {
                add(issues, at + "/dict_table", "error", "기존 사전에 " + field.dictTable().get() + " 표가 없다");
            } else if (!tableTarget.get().equals(target.flatName())) {
                add(issues, at + "/dict_table", "error", "사전 표 " + field.dictTable().get() + "는 "
                        + tableTarget.get() + " 필드용이다");
            }
            return;
        }
        Map<String, String> values = field.dictValues().orElse(Map.of());
        if (values.isEmpty()) {
            add(issues, at + "/dict_values", "error", "사전 값이 비었다");
        }
        values.forEach((key, value) -> checkValue(value, target, at + "/dict_values/" + MappingDocument.escape(key),
                issues));
    }

    /** 담을 값이 대상 타입·닫힌 목록에 맞는가(D3 checkEnumValue). */
    private static void checkValue(String value, MappingContent.Attribute target, String at, List<Issue> issues) {
        if ("int32".equals(target.type()) || "int64".equals(target.type())) {
            try {
                Long.parseLong(value);
            } catch (NumberFormatException e) {
                add(issues, at, "error", target.flatName() + "는 정수 필드다");
            }
            return;
        }
        if (!target.enumValues().isEmpty() && !target.enumValues().contains(value)) {
            add(issues, at, "error", target.flatName() + "의 값은 " + target.enumValues() + " 중 하나다");
        }
    }

    private static void add(List<Issue> issues, String pointer, String severity, String message) {
        if (issues.size() < MAX_ISSUES) {
            issues.add(new Issue(pointer, severity, message.length() <= 512 ? message : message.substring(0, 512)));
        }
    }
}
