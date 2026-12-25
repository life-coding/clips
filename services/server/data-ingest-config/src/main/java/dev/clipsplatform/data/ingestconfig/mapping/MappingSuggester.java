package dev.clipsplatform.data.ingestconfig.mapping;

// POST /api/v1/ingest/suggestion·sample-suggestion: 샘플에서 매핑 제안(규칙 기반, ADR-0011 결정 9). log-onboarding.yaml MappingSuggestion.
//
// 칸별 제안은 **A7 제안 엔진 하나**가 낸다(SuggestEngine → dev.clipsplatform.schema.suggest, log-onboarding-ops.md LO-R7·LO-D18).
// 예전 v0 별칭 표(J5 목 suggest.ts 포팅)는 지웠다 — 같은 칸에 두 엔진이 다른 답을 내지 않게. 이 클래스는 엔진 입력을 샘플에서
// 만들고(필드 모으기·값 모양·CSV 칸 이름 줄), 엔진 답을 고른 class의 카탈로그(MappingContent)에 맞춰 spec 모양으로 옮긴다:
// 승격 대상이 그 class에 없으면 unmapped로 낮추고, dict 변환은 샘플 값이 모두 들어 있는 내장 사전 표를 고른다(LO-R7 ② 사전 값 일치).
// 엔진 규칙은 장비 이름을 보지 않는다(ADR-0009). 제안도 샘플도 저장하지 않는다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.device.registry.IpAddresses;
import dev.clipsplatform.schema.suggest.Confidence;
import dev.clipsplatform.schema.suggest.FieldInput;
import dev.clipsplatform.schema.suggest.FieldSuggestion;
import dev.clipsplatform.schema.suggest.InputLimits;
import dev.clipsplatform.schema.suggest.ModuleInput;
import dev.clipsplatform.schema.suggest.ModuleSuggestion;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 제안. 상태가 없고 스레드 안전하다(엔진·카탈로그가 불변이다). */
public final class MappingSuggester {

    /** spec SourceField.sample_values: 서로 다른 값 5개, 각 256자. */
    private static final int MAX_SAMPLE_VALUES = 5;
    private static final int MAX_VALUE_CHARS = 256;
    /** spec FieldSuggestion.reasons·ClassSuggestion.reasons maxItems. */
    private static final int MAX_REASONS = 16;
    /** spec MappingSuggestion.class_candidates maxItems. */
    private static final int MAX_CLASSES = 8;
    /** 엔진에 넣는 모듈 키. 붙여넣은 샘플에는 원천 모듈 키가 없다 — 키는 결과를 잇는 데만 쓴다(ModuleInput). */
    private static final String MODULE_KEY = "sample";
    /** 엔진이 고른 class가 없을 때(카테고리 근거 없음) 기본 class. 방화벽 세션 로그가 가장 흔하다(예전 v0와 같다). */
    private static final long DEFAULT_CLASS = 4001L;

    /**
     * 형식 표준이 정한 짧은 키 → 엔진이 아는 관례 이름(공통·카테고리 필드 이름). CEF(ArcSight CEF 확장 사전)와 LEEF 2.0의
     * 미리 정한 속성 이름이다 — 장비가 아니라 형식의 지식이다(ADR-0009에 걸리지 않는다). 엔진의 판단을 바꾸지 않고
     * CSV 칸 이름 줄처럼 searchIndex 단서로만 준다(제안 엔진은 하나, LO-D18). 예전 v0 별칭 표가 맞히던 키를 잃지 않으려는 것이다.
     * TODO(J44): schema/model/aliases.json 또는 suggest-rules.json의 이름 규칙으로 옮긴다(흐름 A) — 옮기면 이 표를 지운다.
     */
    private static final Map<String, String> FORMAT_KEYS = Map.ofEntries(
            Map.entry("src", "src_ip"), Map.entry("dst", "dst_ip"),
            Map.entry("spt", "src_port"), Map.entry("dpt", "dst_port"),
            Map.entry("srcport", "src_port"), Map.entry("dstport", "dst_port"),
            Map.entry("smac", "src_mac"), Map.entry("dmac", "dst_mac"),
            Map.entry("srcmac", "src_mac"), Map.entry("dstmac", "dst_mac"),
            Map.entry("shost", "src_hostname"), Map.entry("dhost", "dst_hostname"),
            Map.entry("act", "action"), Map.entry("suser", "user"), Map.entry("usrname", "user"),
            Map.entry("rt", "event_time"), Map.entry("devtime", "event_time"), Map.entry("sev", "severity"),
            Map.entry("in", "rx_bytes"), Map.entry("out", "tx_bytes"),
            Map.entry("srcbytes", "tx_bytes"), Map.entry("dstbytes", "rx_bytes"),
            Map.entry("srcpackets", "tx_pkts"), Map.entry("dstpackets", "rx_pkts"),
            Map.entry("request", "url"), Map.entry("app", "app"));

    private final MappingContent content;
    private final SuggestEngine engine;

    /**
     * @param content 카탈로그(승격 대상·사전 표·시각 형식)
     * @param engine  A7 제안 엔진
     */
    public MappingSuggester(MappingContent content, SuggestEngine engine) {
        this.content = content;
        this.engine = engine;
    }

    /** spec ConfidenceLevel 권장 문턱. */
    static String level(double confidence) {
        return confidence >= 0.8 ? "high" : confidence >= 0.5 ? "medium" : "low";
    }

    private static double round2(double value) {
        return Math.round(value * 100) / 100.0;
    }

    /** 원본 필드 하나(spec SourceField). */
    record SourceField(String name, String shape, List<String> sampleValues, double presentRatio) {
    }

    /**
     * 칸 하나의 제안(내부).
     *
     * @param path        OCSF 경로(승격·경로만 매핑). unmapped면 빈 값
     * @param disposition spec FieldDisposition({@code promote|path_only|unmapped})
     * @param sourceLabel CSV 칸 이름 줄에서 읽은 이름
     */
    private record Proposal(String source, Optional<String> path, String disposition, String transform,
            double confidence, List<Json> reasons, Optional<String> table, Optional<String> timeFormat,
            Optional<String> sourceLabel) {
    }

    /** 엔진에 넣기 전 샘플 쪽 입력: 형식·선택 사항·칸 이름 줄·로그 이름. */
    private record Input(List<LogSamples.Sample> samples, String format, double formatConfidence,
            MappingDocument.FormatOptions options, List<String> columnNames, String logName) {
    }

    /**
     * 스트림에서 고른 샘플로 제안한다(POST /api/v1/ingest/suggestion). 형식은 첫 샘플로 판별한다.
     *
     * @param candidateId 샘플이 온 후보
     * @param samples     같은 후보의 원본(1~50건, 호출자가 검사했다)
     * @param classUid    관리자가 먼저 고른 class(카탈로그에 있는 것)
     */
    public JsonObject suggest(Optional<String> candidateId, List<LogSamples.Sample> samples, Optional<Long> classUid) {
        SampleParser.Detection detection = SampleParser.detect(samples.get(0).raw());
        MappingDocument.FormatOptions defaults = new MappingDocument.FormatOptions("auto", Optional.empty(), false,
                "none", Optional.empty(), Optional.empty(), true, "last", "index", 8);
        return build(candidateId, new Input(samples, detection.format(), detection.confidence(), defaults, List.of(), ""),
                classUid);
    }

    /**
     * 붙여넣은 샘플로 제안한다(POST /api/v1/ingest/sample-suggestion). 앞 50건만 쓴다(spec 상한).
     *
     * @param split    {@link PastedSamples#split}의 결과. 샘플이 한 건 이상이어야 한다
     * @param logName  관리자가 붙인 로그 이름(128자 이하, 검사했다). 카테고리 단서다
     * @param classUid 관리자가 먼저 고른 class(카탈로그에 있는 것)
     */
    public JsonObject suggestPasted(PastedSamples.Split split, Optional<String> logName, Optional<Long> classUid) {
        List<LogSamples.Sample> head = split.samples().subList(0,
                Math.min(split.samples().size(), LogSamples.MAX_SUGGEST_SAMPLES));
        return build(Optional.empty(), new Input(head, split.format(), split.formatConfidence(), split.options(),
                split.columnNames(), logName.orElse("")), classUid);
    }

    private JsonObject build(Optional<String> candidateId, Input input, Optional<Long> classUid) {
        List<Map<String, String>> parsed = new ArrayList<>();
        for (LogSamples.Sample sample : input.samples()) {
            SampleParser.parse(sample.raw(), input.format(), input.options()).ifPresent(parsed::add);
        }
        List<SourceField> fields = collect(parsed);
        Optional<ModuleSuggestion> engineAnswer = runEngine(fields, input);

        List<JsonObject> classes = rankClasses(engineAnswer, fields, input.format());
        long chosen = classUid.orElseGet(() -> classes.isEmpty() ? DEFAULT_CLASS
                : ((dev.clipsplatform.data.query.json.JsonNumber) classes.get(0).find("class_uid").orElseThrow())
                        .longValue());
        Optional<MappingContent.OcsfClass> eventClass = content.ocsfClass(chosen);

        List<Json> suggestions = new ArrayList<>();
        List<Json> mappings = new ArrayList<>();
        Set<String> takenFlat = new LinkedHashSet<>();
        Map<String, FieldSuggestion> answers = byName(engineAnswer);
        for (SourceField field : fields) {
            Optional<String> label = label(field.name(), input.columnNames());
            Optional<FieldSuggestion> answer = Optional.ofNullable(answers.get(field.name()));
            Proposal proposal = answer.map(a -> fit(field, label, a, chosen, eventClass, takenFlat))
                    .orElseGet(() -> unmapped(field, label, "엔진에 넣을 수 없는 칸 이름이다(길이 상한) — unmapped로 둔다"));
            Optional<MappingContent.Attribute> attribute = "promote".equals(proposal.disposition())
                    ? proposal.path().flatMap(path -> eventClass.flatMap(c -> c.attribute(path, Optional.empty())))
                    : Optional.empty();
            attribute.ifPresent(a -> takenFlat.add(a.flatName()));
            suggestions.add(suggestion(proposal, attribute));
            mappings.add(fieldMapping(proposal, attribute));
        }
        Optional<SourceField> vendor = find(fields, "cef.device_vendor", "leef.vendor");
        Optional<SourceField> product = find(fields, "cef.device_product", "leef.product");
        Optional<SourceField> eventCode = find(fields, "cef.signature_id", "leef.event_id", "eventname", "event_code");
        JsonObject.Builder mapping = JsonObject.builder()
                .put("ocsf_version", MappingContent.OCSF_VERSION)
                .put("format", input.format());
        if ("csv".equals(input.format())) {
            mapping.put("format_options", JsonObject.builder()
                    .put("csv_delimiter", input.options().csvDelimiter().orElse(","))
                    .put("csv_has_header", false).build());
        }
        mapping.put("identification", JsonObject.builder()
                        .put("conditions", conditions(input.samples().get(0), vendor, product)).put("priority", 100).build())
                .put("source", JsonObject.builder()
                        .put("vendor_name", vendor.flatMap(MappingSuggester::firstValue)
                                .orElse(MappingValidator.UNKNOWN_SOURCE))
                        .put("product_name", product.flatMap(MappingSuggester::firstValue)
                                .orElse(MappingValidator.UNKNOWN_SOURCE))
                        .put("log_name", input.logName().isEmpty() ? Json.ofNull() : Json.of(input.logName()))
                        .put("event_code_from", eventCode.map(f -> Json.of(f.name())).orElse(Json.ofNull())).build())
                .put("event_class", JsonObject.builder().put("class_uid", chosen)
                        .put("activity", activity(chosen, fields, eventClass, engineAnswer)).build())
                .put("fields", new JsonArray(mappings))
                .put("unlisted_fields", "unmapped");
        List<Json> sourceFields = new ArrayList<>();
        for (SourceField field : fields) {
            List<Json> values = new ArrayList<>();
            field.sampleValues().forEach(v -> values.add(Json.of(v)));
            sourceFields.add(JsonObject.builder().put("name", field.name()).put("shape", field.shape())
                    .put("sample_values", new JsonArray(values)).put("present_ratio", Json.of(field.presentRatio()))
                    .build());
        }
        List<Json> sampleIds = new ArrayList<>();
        input.samples().forEach(s -> sampleIds.add(Json.of(s.id())));
        return JsonObject.builder()
                .put("candidate_id", candidateId.map(Json::of).orElse(Json.ofNull()))
                .put("method", "rules")
                .put("ocsf_version", MappingContent.OCSF_VERSION)
                .put("detected_format", input.format())
                .put("format_confidence", Json.of(input.formatConfidence()))
                .put("source_fields", new JsonArray(sourceFields))
                .put("class_candidates", new JsonArray(new ArrayList<>(classes)))
                .put("field_suggestions", new JsonArray(suggestions))
                .put("mapping", mapping.build())
                .put("sample_ids", new JsonArray(sampleIds))
                .build();
    }

    // --- 필드 ---------------------------------------------------------------------------------------------

    static List<SourceField> collect(List<Map<String, String>> parsed) {
        Map<String, List<String>> values = new LinkedHashMap<>();
        Map<String, Integer> present = new LinkedHashMap<>();
        for (Map<String, String> fields : parsed) {
            for (Map.Entry<String, String> entry : fields.entrySet()) {
                if (!values.containsKey(entry.getKey())) {
                    if (values.size() >= SampleParser.MAX_FIELDS) {
                        continue;
                    }
                    values.put(entry.getKey(), new ArrayList<>());
                }
                present.merge(entry.getKey(), 1, Integer::sum);
                List<String> seen = values.get(entry.getKey());
                String clipped = entry.getValue().length() <= MAX_VALUE_CHARS ? entry.getValue()
                        : entry.getValue().substring(0, MAX_VALUE_CHARS);
                if (seen.size() < MAX_SAMPLE_VALUES && !seen.contains(clipped)) {
                    seen.add(clipped);
                }
            }
        }
        int total = Math.max(1, parsed.size());
        List<SourceField> out = new ArrayList<>();
        for (Map.Entry<String, List<String>> entry : values.entrySet()) {
            List<String> all = new ArrayList<>();
            for (Map<String, String> fields : parsed) {
                String v = fields.get(entry.getKey());
                if (v != null && !v.isEmpty()) {
                    all.add(v);
                }
            }
            String leaf = entry.getKey().substring(entry.getKey().lastIndexOf('.') + 1);
            out.add(new SourceField(entry.getKey(), shape(leaf, all), entry.getValue(),
                    round2(present.getOrDefault(entry.getKey(), 0) / (double) total)));
        }
        return out;
    }

    /** spec ValueShape. 목 shapeOf와 같은 판단(정규식 대신 글자 검사). */
    static String shape(String name, List<String> values) {
        if (values.isEmpty()) {
            return "empty";
        }
        if (values.stream().allMatch(v -> v.indexOf(':') < 0 && IpAddresses.normalizeAddress(v).isPresent())) {
            return "ipv4";
        }
        if (values.stream().allMatch(v -> v.indexOf(':') >= 0 && !mac(v) && IpAddresses.normalizeAddress(v).isPresent())) {
            return "ipv6";
        }
        if (values.stream().allMatch(MappingSuggester::mac)) {
            return "mac";
        }
        if (values.stream().allMatch(v -> timeFormat(v).isPresent())) {
            return "timestamp";
        }
        if (values.stream().allMatch(MappingSuggester::digits)) {
            String lower = name.toLowerCase(Locale.ROOT);
            boolean portName = lower.contains("port") || "spt".equals(lower) || "dpt".equals(lower);
            return portName && values.stream().allMatch(v -> v.length() <= 5 && Long.parseLong(v) <= 65_535)
                    ? "port" : "integer";
        }
        if (values.stream().allMatch(MappingSuggester::decimal)) {
            return "number";
        }
        if (values.stream().allMatch(v -> v.startsWith("http://") || v.startsWith("https://"))) {
            return "url";
        }
        if (new LinkedHashSet<>(values).size() <= 4 && values.size() >= 4) {
            return "enum_like";
        }
        return "text";
    }

    /** 시각 모양이면 엔진 형식 이름(epoch_ms·epoch_s), 그 밖의 시각 글자는 rfc3339·datetime(엔진이 아직 모른다). */
    static Optional<String> timeFormat(String value) {
        if (value.length() == 13 && value.charAt(0) == '1' && digits(value)) {
            return Optional.of("epoch_ms");
        }
        if (value.length() == 10 && value.charAt(0) == '1' && digits(value)) {
            return Optional.of("epoch_s");
        }
        if (value.length() >= 19 && value.charAt(4) == '-' && value.charAt(7) == '-' && value.charAt(13) == ':') {
            return Optional.of(value.charAt(10) == 'T' ? "rfc3339" : value.charAt(10) == ' ' ? "datetime" : "rfc3339");
        }
        return Optional.empty();
    }

    private static boolean digits(String value) {
        if (value.isEmpty() || value.length() > 18) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            if (!Character.isDigit(value.charAt(i)) || value.charAt(i) > '9') {
                return false;
            }
        }
        return true;
    }

    private static boolean decimal(String value) {
        try {
            Double.parseDouble(value);
            return !value.isEmpty() && (Character.isDigit(value.charAt(0)) || value.charAt(0) == '-');
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private static boolean mac(String value) {
        if (value.length() != 17) {
            return false;
        }
        for (int i = 0; i < 17; i++) {
            char c = value.charAt(i);
            boolean separator = i % 3 == 2;
            if (separator ? c != ':' && c != '-' : Character.digit(c, 16) < 0) {
                return false;
            }
        }
        return true;
    }

    // --- 엔진 -------------------------------------------------------------------------------------------

    /**
     * 엔진에 묻는다. 칸 이름이 엔진 상한(128자)을 넘는 칸은 넣지 않는다(그 칸은 unmapped). CSV 칸 이름 줄의 이름은
     * 엔진의 searchIndex·displayName으로 준다 — 엔진이 "관례 이름"으로 보고 이름 규칙·별칭을 맞춘다. 점 경로(JSON·
     * syslog)는 마지막 조각을 같은 자리에 준다.
     *
     * @return 칸 이름 → 엔진 답. 엔진이 입력을 거절하면 빈 값(모든 칸 unmapped)
     */
    private Optional<ModuleSuggestion> runEngine(List<SourceField> fields, Input input) {
        List<FieldInput> inputs = new ArrayList<>();
        for (int i = 0; i < fields.size(); i++) {
            SourceField field = fields.get(i);
            if (field.name().isEmpty() || field.name().length() > InputLimits.MAX_NAME_CHARS) {
                continue;
            }
            Optional<String> label = label(field.name(), input.columnNames());
            String hint = label.orElseGet(() -> formatHint(field.name()));
            Optional<String> example = field.sampleValues().stream().filter(v -> !v.isEmpty()).findFirst();
            inputs.add(new FieldInput(i, field.name(), "", label.orElse(""), hint, Optional.empty(), "", example));
        }
        String logName = input.logName().length() <= InputLimits.MAX_MODULE_TEXT_CHARS ? input.logName() : "";
        try {
            return Optional.of(engine.suggest(new ModuleInput(MODULE_KEY, logName, "", inputs)));
        } catch (IllegalArgumentException e) {
            // 위에서 상한을 맞췄으므로 오지 않아야 한다. 와도 요청 전체를 실패시키지 않는다 — 모든 칸이 unmapped로
            // 제안되고 관리자가 편집기에서 고른다. 원본 값은 오류에 넣지 않는다(docs/coding-rules.md §3.5).
            return Optional.empty();
        }
    }

    private static Map<String, FieldSuggestion> byName(Optional<ModuleSuggestion> answer) {
        Map<String, FieldSuggestion> out = new LinkedHashMap<>();
        answer.ifPresent(a -> a.fields().forEach(f -> out.put(f.name(), f)));
        return out;
    }

    /** {@code col_N}이면 칸 이름 줄의 N번째 이름. 비었으면 빈 값. */
    static Optional<String> label(String name, List<String> columnNames) {
        if (!name.startsWith("col_") || columnNames.isEmpty()) {
            return Optional.empty();
        }
        int index;
        try {
            index = Integer.parseInt(name.substring(4)) - 1;
        } catch (NumberFormatException e) {
            // col_ 뒤가 숫자가 아니면 CSV 칸이 아니다(JSON 키일 수 있다). 이름 줄과 잇지 않는다.
            return Optional.empty();
        }
        return index >= 0 && index < columnNames.size() && !columnNames.get(index).isBlank()
                ? Optional.of(columnNames.get(index)) : Optional.empty();
    }

    /** 이름 단서: 형식 표준 키면 그 관례 이름, 점 경로면 마지막 조각, 아니면 없음. */
    static String formatHint(String name) {
        int dot = name.lastIndexOf('.');
        String leaf = dot < 0 ? name : name.substring(dot + 1);
        String known = FORMAT_KEYS.get(leaf.toLowerCase(Locale.ROOT));
        if (known != null) {
            return known;
        }
        return dot < 0 ? "" : leaf;
    }

    /**
     * 엔진 답 하나를 고른 class의 카탈로그에 맞춘다.
     *
     * @param takenFlat 앞 칸이 이미 승격한 저장 이름(한 저장 이름에 두 칸을 담을 수 없다)
     */
    private Proposal fit(SourceField field, Optional<String> label, FieldSuggestion answer, long classUid,
            Optional<MappingContent.OcsfClass> eventClass, Set<String> takenFlat) {
        List<Json> reasons = reasons(answer.evidence());
        double confidence = score(answer.confidence());
        switch (answer.disposition()) {
            case PROMOTE: {
                String path = answer.ocsfPath();
                // 엔진의 OCSF 경로가 비었거나(공통 필드에 ocsf_path가 없는 것) 카탈로그와 다르면 저장 이름으로 찾는다 —
                // 카탈로그가 그 필드의 경로를 안다.
                Optional<MappingContent.Attribute> attribute = eventClass.flatMap(c -> (path.isEmpty() ? Optional.<MappingContent.Attribute>empty()
                        : c.attribute(path, answer.target()).or(() -> c.attribute(path, Optional.empty())))
                        .or(() -> answer.target().flatMap(target -> c.attributes().stream()
                                .filter(a -> a.flatName().equals(target)).findFirst())));
                if (attribute.isEmpty()) {
                    return downgrade(field, label, reasons, answer.target().orElse(path) + "는 고른 class "
                            + classUid + "에서 승격할 수 있는 필드가 아니다");
                }
                if (takenFlat.contains(attribute.get().flatName())) {
                    return downgrade(field, label, reasons, "저장 이름 " + attribute.get().flatName()
                            + "은 앞 칸이 먼저 가졌다");
                }
                return promote(field, label, answer, attribute.get(), confidence, reasons);
            }
            case PATH_ONLY:
                if (!answer.ocsfPath().isEmpty() && content.pathExists(classUid, answer.ocsfPath())) {
                    return new Proposal(field.name(), Optional.of(answer.ocsfPath()), "path_only", "copy", confidence,
                            reasons, Optional.empty(), Optional.empty(), label);
                }
                return downgrade(field, label, reasons, answer.ocsfPath() + "는 고른 class " + classUid
                        + "에 없는 OCSF 경로다");
            default:
                return new Proposal(field.name(), Optional.empty(), "unmapped", "copy", confidence, reasons,
                        Optional.empty(), Optional.empty(), label);
        }
    }

    /** 승격. dict는 샘플 값이 모두 들어 있는 내장 사전 표를 고르고(LO-R7 ②), time은 엔진이 아는 형식을 고른다. */
    private Proposal promote(SourceField field, Optional<String> label, FieldSuggestion answer,
            MappingContent.Attribute attribute, double confidence, List<Json> reasons) {
        String transform = answer.transform().isEmpty() ? "copy" : answer.transform();
        Optional<String> table = Optional.empty();
        Optional<String> timeFormat = Optional.empty();
        double adjusted = confidence;
        if ("dict".equals(transform)) {
            table = matchingTable(attribute.flatName(), field.sampleValues());
            if (table.isPresent()) {
                addReason(reasons, "value_shape", "샘플 값이 모두 내장 사전 표 " + table.get() + "에 있다");
            } else if (alreadyTargetValues(attribute, field.sampleValues())) {
                transform = "copy";
                addReason(reasons, "value_shape", "샘플 값이 이미 " + attribute.flatName() + "의 값이다 — 사전 없이 담는다");
            } else {
                transform = "copy";
                adjusted = Math.min(adjusted, score(Confidence.LOW));
                addReason(reasons, "value_shape", "샘플 값이 맞는 내장 사전 표가 없다 — 사전(dict) 값을 정한다");
            }
        } else if ("time".equals(transform)) {
            List<String> formats = new ArrayList<>();
            if (!answer.timeFormat().isEmpty()) {
                formats.add(answer.timeFormat());
            }
            field.sampleValues().stream().map(MappingSuggester::timeFormat).flatMap(Optional::stream)
                    .forEach(formats::add);
            timeFormat = formats.stream().filter(content.timeFormats()::contains).findFirst();
            if (timeFormat.isEmpty()) {
                timeFormat = Optional.of(formats.isEmpty() ? "rfc3339" : formats.get(0));
                adjusted = Math.min(adjusted, score(Confidence.LOW));
                addReason(reasons, "value_shape", "엔진이 아는 시각 형식에 맞지 않는다 — 형식을 고른다");
            }
        }
        return new Proposal(field.name(), Optional.of(attribute.path()), "promote", transform, adjusted, reasons, table,
                timeFormat, label);
    }

    /** 대상 필드용 내장 사전 표 중 샘플의 (빈 값이 아닌) 값을 모두 키로 가진 첫 표. 대소문자는 가리지 않는다. */
    private Optional<String> matchingTable(String targetField, List<String> values) {
        List<String> present = values.stream().filter(v -> !v.isEmpty()).toList();
        if (present.isEmpty()) {
            return Optional.empty();
        }
        for (String table : content.dictionaryTablesFor(targetField)) {
            Set<String> keys = new LinkedHashSet<>();
            content.dictionaryValues(table).keySet().forEach(k -> keys.add(k.toLowerCase(Locale.ROOT)));
            if (present.stream().allMatch(v -> keys.contains(v.toLowerCase(Locale.ROOT)))) {
                return Optional.of(table);
            }
        }
        return Optional.empty();
    }

    /** 샘플 값이 이미 대상 필드에 담을 수 있는 값인가(닫힌 라벨 목록 안, 또는 정수 필드에 숫자). */
    private static boolean alreadyTargetValues(MappingContent.Attribute attribute, List<String> values) {
        List<String> present = values.stream().filter(v -> !v.isEmpty()).toList();
        if (present.isEmpty()) {
            return false;
        }
        if (!attribute.enumValues().isEmpty()) {
            return attribute.enumValues().containsAll(present);
        }
        boolean integer = "int32".equals(attribute.type()) || "int64".equals(attribute.type());
        return integer && present.stream().allMatch(MappingSuggester::digits);
    }

    private static Proposal downgrade(SourceField field, Optional<String> label, List<Json> engineReasons, String why) {
        List<Json> reasons = new ArrayList<>();
        reasons.add(reason("name_alias", why + " — unmapped로 둔다"));
        engineReasons.stream().limit(MAX_REASONS - 1L).forEach(reasons::add);
        return new Proposal(field.name(), Optional.empty(), "unmapped", "copy", score(Confidence.LOW), reasons,
                Optional.empty(), Optional.empty(), label);
    }

    private static Proposal unmapped(SourceField field, Optional<String> label, String why) {
        return new Proposal(field.name(), Optional.empty(), "unmapped", "copy", score(Confidence.LOW),
                new ArrayList<>(List.of(reason("value_shape", why))), Optional.empty(), Optional.empty(), label);
    }

    /**
     * 엔진 확신도(단계) → spec Confidence 숫자. spec 권장 문턱(high ≥ 0.8, medium ≥ 0.5)의 안쪽 값으로 둔다 —
     * 단계가 같은 제안끼리 숫자로 순서를 매기지 않는다(엔진은 단계만 낸다, schema/generator Confidence).
     */
    static double score(Confidence confidence) {
        return switch (confidence) {
            case HIGH -> 0.9;
            case MEDIUM -> 0.65;
            case LOW -> 0.3;
        };
    }

    /** 엔진 근거 문장 → spec SuggestionReason. 종류는 문장의 근거로 가른다(이름 그대로·이름 규칙·값 모양). */
    private static List<Json> reasons(List<String> evidence) {
        List<Json> out = new ArrayList<>();
        for (String line : evidence) {
            if (out.size() >= MAX_REASONS - 2) {
                // 뒤에 서버가 붙이는 근거(사전·class) 두 줄 자리를 남긴다.
                break;
            }
            out.add(reason(kindOf(line), line));
        }
        return out;
    }

    static String kindOf(String evidence) {
        if (evidence.contains("필드 이름과 같다")) {
            return "name_match";
        }
        if (evidence.contains("모양")) {
            return "value_shape";
        }
        return "name_alias";
    }

    private static void addReason(List<Json> reasons, String kind, String detail) {
        if (reasons.size() < MAX_REASONS) {
            reasons.add(reason(kind, detail));
        }
    }

    // --- class ------------------------------------------------------------------------------------------

    /**
     * class 후보. 첫 번째는 엔진이 고른 class(카테고리 키워드·칸 근거), 그다음은 엔진의 카테고리 점수 순으로 그 카테고리의
     * 첫 class. 카탈로그에 없는 class는 뺀다(플랫폼이 지원하는 class만 고를 수 있다).
     */
    private List<JsonObject> rankClasses(Optional<ModuleSuggestion> answer, List<SourceField> fields, String format) {
        List<JsonObject> out = new ArrayList<>();
        Set<Long> seen = new LinkedHashSet<>();
        if (answer.isEmpty()) {
            return out;
        }
        ModuleSuggestion engineAnswer = answer.get();
        Optional<MappingContent.OcsfClass> top = engineAnswer.classUid().map(Integer::longValue)
                .flatMap(content::ocsfClass);
        if (top.isPresent()) {
            List<Json> reasons = new ArrayList<>();
            for (String line : engineAnswer.classEvidence()) {
                addReason(reasons, "name_alias", line);
            }
            if ("cef".equals(format) || "leef".equals(format)) {
                addReason(reasons, "header_pattern", format.toUpperCase(Locale.ROOT) + " 머리에서 칸 이름을 읽었다");
            }
            Optional<Long> activity = engineAnswer.activityId().map(Integer::longValue)
                    .filter(a -> top.get().activities().containsKey(a)).or(() -> defaultActivity(top.get().uid()));
            out.add(classJson(top.get(), activity, score(engineAnswer.categoryConfidence()), reasons));
            seen.add(top.get().uid());
        }
        int best = engineAnswer.categoryScores().values().stream().max(Comparator.naturalOrder()).orElse(0);
        for (Map.Entry<String, Integer> entry : engineAnswer.categoryScores().entrySet()) {
            if (entry.getValue() <= 0 || out.size() >= MAX_CLASSES) {
                continue;
            }
            Optional<MappingContent.OcsfClass> c = content.classForCategory(entry.getKey()).flatMap(content::ocsfClass);
            if (c.isEmpty() || !seen.add(c.get().uid())) {
                continue;
            }
            // 다음 후보는 1등보다 낮게: 점수 비율의 절반을 넘지 않는다(1등과 단계가 겹치지 않게).
            double confidence = round2(Math.max(0.05, Math.min(0.45, 0.45 * entry.getValue() / Math.max(best, 1))));
            out.add(classJson(c.get(), defaultActivity(c.get().uid()), confidence,
                    List.of(reason("name_alias", "카테고리 " + entry.getKey() + " 점수 " + entry.getValue()))));
        }
        return out;
    }

    private static JsonObject classJson(MappingContent.OcsfClass c, Optional<Long> activity, double confidence,
            List<Json> reasons) {
        return JsonObject.builder().put("class_uid", c.uid()).put("class_name", c.name())
                .put("activity_id", activity.map(Json::of).orElse(Json.ofNull()))
                .put("confidence", Json.of(confidence)).put("level", level(confidence))
                .put("reasons", new JsonArray(new ArrayList<>(reasons))).build();
    }

    private static Optional<Long> defaultActivity(long classUid) {
        if (classUid == 4001) {
            return Optional.of(6L); // Traffic: 방화벽 세션 로그는 대부분 트래픽 기록이다.
        }
        if (classUid == 2004) {
            return Optional.of(1L); // Create: 새 탐지.
        }
        return Optional.empty();
    }

    /**
     * activity: 인증 class는 action 값(login·logout)에서, 그 밖은 엔진이 고른 활동(그 class일 때) → 기본값 → 0 Unknown.
     */
    private static JsonObject activity(long classUid, List<SourceField> fields,
            Optional<MappingContent.OcsfClass> eventClass, Optional<ModuleSuggestion> answer) {
        if (classUid == 3002) {
            Optional<SourceField> action = fields.stream().filter(f -> "action".equalsIgnoreCase(f.name())).findFirst();
            if (action.isPresent()) {
                JsonObject.Builder values = JsonObject.builder();
                for (String value : action.get().sampleValues()) {
                    String lower = value.toLowerCase(Locale.ROOT);
                    if (lower.contains("logout") || lower.contains("logoff")) {
                        values.put(value, 2);
                    } else if (lower.contains("login") || lower.contains("logon")) {
                        values.put(value, 1);
                    }
                }
                return JsonObject.builder().put("mode", "field").put("activity_id", Json.ofNull())
                        .put("from", action.get().name()).put("values", values.build()).build();
            }
        }
        Optional<Long> fromEngine = answer.filter(a -> a.classUid().map(uid -> uid == classUid).orElse(false))
                .flatMap(ModuleSuggestion::activityId).map(Integer::longValue);
        long id = fromEngine.or(() -> defaultActivity(classUid))
                .filter(a -> eventClass.map(c -> c.activities().containsKey(a)).orElse(false)).orElse(0L);
        return JsonObject.builder().put("mode", "const").put("activity_id", id).put("from", Json.ofNull())
                .put("values", Json.ofNull()).build();
    }

    // --- 문서 조각 -------------------------------------------------------------------------------------

    private static Json suggestion(Proposal proposal, Optional<MappingContent.Attribute> attribute) {
        return JsonObject.builder().put("source", clip(proposal.source()))
                .put("target_path", proposal.path().map(Json::of).orElse(Json.ofNull()))
                .put("flat_name", flatName(proposal, attribute).map(Json::of).orElse(Json.ofNull()))
                .put("disposition", proposal.disposition())
                .put("source_label", proposal.sourceLabel().map(Json::of).orElse(Json.ofNull()))
                .put("transform", proposal.transform())
                .put("confidence", Json.of(proposal.confidence())).put("level", level(proposal.confidence()))
                .put("reasons", new JsonArray(proposal.reasons())).build();
    }

    /** 저장 이름: 승격은 카탈로그 이름, 경로만 매핑은 장비 고유 필드 이름({@code dev.<이름>}, ADR-0011 §4-4). */
    private static Optional<String> flatName(Proposal proposal, Optional<MappingContent.Attribute> attribute) {
        return switch (proposal.disposition()) {
            case "promote" -> attribute.map(MappingContent.Attribute::flatName);
            case "path_only" -> Optional.of(deviceFieldName(proposal.source()));
            default -> Optional.empty();
        };
    }

    /**
     * 장비 고유 필드 이름. spec FieldMapping.flat_name 모양({@code ^[a-z][a-z0-9_.]{0,127}$})으로 맞춘다: 소문자로, 그 밖의
     * 글자는 밑줄로. 앞에 {@code dev.}를 붙여 승격한 공통 필드 이름과 겹치지 않게 한다.
     */
    static String deviceFieldName(String source) {
        StringBuilder out = new StringBuilder("dev.");
        String lower = source.toLowerCase(Locale.ROOT);
        for (int i = 0; i < lower.length() && out.length() < 128; i++) {
            char c = lower.charAt(i);
            out.append(c >= 'a' && c <= 'z' || c >= '0' && c <= '9' || c == '_' || c == '.' ? c : '_');
        }
        return out.toString();
    }

    private static Json fieldMapping(Proposal proposal, Optional<MappingContent.Attribute> attribute) {
        List<Json> from = List.of(Json.of(clip(proposal.source())));
        if ("path_only".equals(proposal.disposition()) && proposal.path().isPresent()) {
            return JsonObject.builder().put("from", new JsonArray(from)).put("disposition", "path_only")
                    .put("transform", "copy").put("target_path", proposal.path().get())
                    .put("flat_name", deviceFieldName(proposal.source())).build();
        }
        if (!"promote".equals(proposal.disposition()) || proposal.path().isEmpty() || attribute.isEmpty()) {
            return JsonObject.builder().put("from", new JsonArray(from)).put("disposition", "unmapped")
                    .put("transform", "copy").put("target_path", Json.ofNull()).put("flat_name", Json.ofNull()).build();
        }
        JsonObject.Builder out = JsonObject.builder().put("from", new JsonArray(from)).put("disposition", "promote")
                .put("target_path", proposal.path().get()).put("flat_name", attribute.get().flatName())
                .put("transform", proposal.transform());
        if ("time".equals(proposal.transform())) {
            out.put("time_format", proposal.timeFormat().orElse("rfc3339")).put("timezone", "UTC");
        }
        if ("dict".equals(proposal.transform())) {
            proposal.table().ifPresent(table -> out.put("dict_table", table));
            out.put("on_unknown", "keep_raw");
        }
        return out.build();
    }

    private static JsonArray conditions(LogSamples.Sample sample, Optional<SourceField> vendor,
            Optional<SourceField> product) {
        List<Json> out = new ArrayList<>();
        out.add(JsonObject.builder().put("kind", "listener").put("field", Json.ofNull())
                .put("value", sample.listenerKey()).build());
        vendor.flatMap(MappingSuggester::firstValue).ifPresent(v -> out.add(JsonObject.builder()
                .put("kind", "header_equals").put("field", "device_vendor").put("value", v).build()));
        product.flatMap(MappingSuggester::firstValue).ifPresent(v -> out.add(JsonObject.builder()
                .put("kind", "header_equals").put("field", "device_product").put("value", v).build()));
        return new JsonArray(out);
    }

    private static Optional<SourceField> find(List<SourceField> fields, String... names) {
        Set<String> wanted = Set.of(names);
        return fields.stream().filter(f -> wanted.contains(f.name().toLowerCase(Locale.ROOT))).findFirst();
    }

    private static Optional<String> firstValue(SourceField field) {
        return field.sampleValues().stream().filter(v -> !v.isEmpty()).findFirst()
                .map(v -> v.length() <= 128 ? v : v.substring(0, 128));
    }

    private static Json reason(String kind, String detail) {
        return JsonObject.builder().put("kind", kind).put("detail", detail.length() <= 256 ? detail
                : detail.substring(0, 256)).build();
    }

    private static String clip(String text) {
        return text.length() <= MAX_VALUE_CHARS ? text : text.substring(0, MAX_VALUE_CHARS);
    }
}
