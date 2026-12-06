package dev.clipsplatform.data.ingestconfig.mapping;

// POST /api/v1/ingest/suggestion: 샘플에서 매핑 제안(규칙 기반, ADR-0011 결정 9). log-onboarding.yaml MappingSuggestion.
//
// 흐름과 확신도 계산은 J5 목 서버(suggest.ts)와 같다: 필드 모으기(값 모양) → 이름 별칭 → 값 모양 → class 점수 → 매핑 문서.
// 다른 점: 목의 작은 손 카탈로그 대신 실제 카탈로그(MappingContent)에 있는 경로만 제안한다. 그래서 별칭 표도 실제 공통·
// 카테고리 필드의 OCSF 경로로 옮겼다(예: act → action 라벨, proto → connection_info.protocol_num + 사전 proto_labels).
// 규칙은 장비 이름을 보지 않는다(ADR-0009) — 필드 이름의 일반 별칭과 값 모양만 본다. 제안도 샘플도 저장하지 않는다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.device.registry.IpAddresses;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 제안. 상태가 없고 스레드 안전하다. */
public final class MappingSuggester {

    /** spec SourceField.sample_values: 서로 다른 값 5개, 각 256자. */
    private static final int MAX_SAMPLE_VALUES = 5;
    private static final int MAX_VALUE_CHARS = 256;

    /**
     * 별칭 하나: 소문자 이름 → 카탈로그 경로와 변환.
     *
     * @param dict 원본 값(소문자) → 결과(dict 변환). 샘플에 나온 값만 남긴다
     * @param table 기존 사전 표(dict 변환)
     */
    private record Alias(String path, String transform, Map<String, String> dict, Optional<String> table) {

        static Alias copy(String path) {
            return new Alias(path, "copy", Map.of(), Optional.empty());
        }
    }

    private static final Map<String, Alias> ALIASES = aliases();

    private static Map<String, Alias> aliases() {
        Map<String, Alias> out = new LinkedHashMap<>();
        for (String name : List.of("src", "srcip", "src_ip", "sourceipaddress", "sourceaddress", "client_ip")) {
            out.put(name, Alias.copy("src_endpoint.ip"));
        }
        for (String name : List.of("dst", "dstip", "dst_ip", "destinationaddress")) {
            out.put(name, Alias.copy("dst_endpoint.ip"));
        }
        for (String name : List.of("spt", "srcport", "src_port", "sourceport")) {
            out.put(name, Alias.copy("src_endpoint.port"));
        }
        for (String name : List.of("dpt", "dstport", "dst_port", "destinationport")) {
            out.put(name, Alias.copy("dst_endpoint.port"));
        }
        for (String name : List.of("proto", "protocol")) {
            out.put(name, new Alias("connection_info.protocol_num", "dict", Map.of(), Optional.of("proto_labels")));
        }
        for (String name : List.of("in", "bytesin", "rcvd", "rx_bytes")) {
            out.put(name, Alias.copy("traffic.bytes_in"));
        }
        for (String name : List.of("out", "bytesout", "sent", "tx_bytes")) {
            out.put(name, Alias.copy("traffic.bytes_out"));
        }
        out.put("bytes", Alias.copy("traffic.bytes"));
        out.put("pkts", Alias.copy("traffic.packets"));
        out.put("act", new Alias("action", "dict", Map.of("allow", "allow", "accept", "allow", "permit", "allow",
                "pass", "allow", "deny", "deny", "drop", "deny", "block", "deny", "reject", "deny", "reset", "reset"),
                Optional.empty()));
        out.put("action", out.get("act"));
        for (String name : List.of("rt", "time", "timestamp", "eventtime", "ts")) {
            out.put(name, new Alias("time", "time", Map.of(), Optional.empty()));
        }
        for (String name : List.of("msg", "message")) {
            out.put(name, Alias.copy("message"));
        }
        for (String name : List.of("user", "username", "suser", "useridentity.username")) {
            out.put(name, Alias.copy("actor.user.name"));
        }
        for (String name : List.of("severity", "sev", "cef.severity", "priority")) {
            out.put(name, Alias.copy("severity_id"));
        }
        for (String name : List.of("rule", "rule_name", "policy_name")) {
            out.put(name, Alias.copy("firewall_rule.name"));
        }
        for (String name : List.of("sessionid", "session_id")) {
            out.put(name, Alias.copy("connection_info.session.uid"));
        }
        out.put("cef.name", Alias.copy("finding_info.title"));
        out.put("cef.signature_id", Alias.copy("finding_info.uid"));
        out.put("signature", Alias.copy("finding_info.title"));
        return Map.copyOf(out);
    }

    /** class를 가리키는 일반 단어(장비 이름이 아니다). */
    private static final Map<Long, List<String>> CLASS_HINTS = Map.of(
            3002L, List.of("login", "logon", "logout", "auth"),
            2004L, List.of("signature", "alert", "attack", "threat"),
            4001L, List.of("act", "dpt", "spt", "proto"));

    private final MappingContent content;

    public MappingSuggester(MappingContent content) {
        this.content = content;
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

    /** 제안 하나(내부). */
    private record Proposal(String source, Optional<String> path, String transform, double confidence,
            List<Json> reasons, Map<String, String> dict, Optional<String> table, Optional<String> timeFormat) {
    }

    /**
     * 제안한다.
     *
     * @param candidateId 샘플이 온 후보
     * @param samples 같은 후보의 원본
     * @param classUid 관리자가 먼저 고른 class
     */
    public JsonObject suggest(Optional<String> candidateId, List<LogSamples.Sample> samples, Optional<Long> classUid) {
        SampleParser.Detection detection = SampleParser.detect(samples.get(0).raw());
        MappingDocument.FormatOptions defaults = new MappingDocument.FormatOptions("auto", Optional.empty(), false,
                "none", Optional.empty(), Optional.empty(), true, "last", "index", 8);
        List<Map<String, String>> parsed = new ArrayList<>();
        for (LogSamples.Sample sample : samples) {
            SampleParser.parse(sample.raw(), detection.format(), defaults).ifPresent(parsed::add);
        }
        List<SourceField> fields = collect(parsed);
        Set<String> taken = new HashSet<>();
        Map<String, Proposal> byName = new LinkedHashMap<>();
        for (SourceField field : fields) {
            Optional<Proposal> proposal = byName(field);
            if (proposal.isPresent() && taken.add(proposal.get().path().orElseThrow())) {
                byName.put(field.name(), proposal.get());
            }
        }
        List<Proposal> proposals = new ArrayList<>();
        for (SourceField field : fields) {
            Proposal proposal = Optional.ofNullable(byName.get(field.name())).or(() -> byShape(field, taken))
                    .orElseGet(() -> unmapped(field));
            proposal.path().ifPresent(taken::add);
            proposals.add(proposal);
        }
        List<JsonObject> classes = scoreClasses(proposals, fields, detection.format());
        long chosen = classUid.orElseGet(() -> classes.isEmpty() ? 4001L
                : ((dev.clipsplatform.data.query.json.JsonNumber) classes.get(0).find("class_uid").orElseThrow())
                        .longValue());
        Optional<MappingContent.OcsfClass> eventClass = content.ocsfClass(chosen);

        List<Json> suggestions = new ArrayList<>();
        List<Json> mappings = new ArrayList<>();
        for (Proposal proposal : proposals) {
            Optional<MappingContent.Attribute> attribute = proposal.path()
                    .flatMap(path -> eventClass.flatMap(c -> c.attribute(path, Optional.empty())));
            // 고른 class에 없는 속성은 제안하지 않는다(unmapped로 낮춘다, 목 suggest.ts와 같다).
            Proposal effective = proposal;
            if (proposal.path().isPresent() && attribute.isEmpty()) {
                List<Json> reasons = new ArrayList<>(proposal.reasons());
                reasons.add(reason("name_alias", proposal.path().get() + "는 고른 class에 없다"));
                effective = new Proposal(proposal.source(), Optional.empty(), "copy", 0.3, reasons, Map.of(),
                        Optional.empty(), Optional.empty());
            }
            suggestions.add(suggestion(effective, attribute));
            mappings.add(fieldMapping(effective, attribute));
        }
        Optional<SourceField> vendor = find(fields, "cef.device_vendor", "leef.vendor");
        Optional<SourceField> product = find(fields, "cef.device_product", "leef.product");
        Optional<SourceField> eventCode = find(fields, "cef.signature_id", "leef.event_id", "eventname", "event_code");
        JsonObject.Builder mapping = JsonObject.builder()
                .put("ocsf_version", MappingContent.OCSF_VERSION)
                .put("format", detection.format());
        if ("csv".equals(detection.format())) {
            mapping.put("format_options", JsonObject.builder().put("csv_delimiter", ",").put("csv_has_header", false)
                    .build());
        }
        mapping.put("identification", JsonObject.builder()
                        .put("conditions", conditions(samples.get(0), vendor, product)).put("priority", 100).build())
                .put("source", JsonObject.builder()
                        .put("vendor_name", vendor.flatMap(MappingSuggester::firstValue)
                                .orElse(MappingValidator.UNKNOWN_SOURCE))
                        .put("product_name", product.flatMap(MappingSuggester::firstValue)
                                .orElse(MappingValidator.UNKNOWN_SOURCE))
                        .put("log_name", Json.ofNull())
                        .put("event_code_from", eventCode.map(f -> Json.of(f.name())).orElse(Json.ofNull())).build())
                .put("event_class", JsonObject.builder().put("class_uid", chosen)
                        .put("activity", activity(chosen, fields, eventClass)).build())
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
        samples.forEach(s -> sampleIds.add(Json.of(s.id())));
        return JsonObject.builder()
                .put("candidate_id", candidateId.map(Json::of).orElse(Json.ofNull()))
                .put("method", "rules")
                .put("ocsf_version", MappingContent.OCSF_VERSION)
                .put("detected_format", detection.format())
                .put("format_confidence", Json.of(detection.confidence()))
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

    private Optional<Proposal> byName(SourceField field) {
        String lower = field.name().toLowerCase(Locale.ROOT);
        String leaf = lower.substring(lower.lastIndexOf('.') + 1);
        Alias exact = ALIASES.get(lower);
        Alias alias = exact != null ? exact : ALIASES.get(leaf);
        if (alias == null) {
            return Optional.empty();
        }
        List<Json> reasons = new ArrayList<>();
        reasons.add(lower.equals(alias.path()) ? reason("name_match", "이름이 OCSF 속성 " + alias.path() + "와 같다")
                : reason("name_alias", "'" + clip(field.name()) + "'는 " + alias.path() + "의 알려진 별칭이다"));
        double confidence = exact != null ? 0.85 : 0.7;
        Optional<Boolean> fits = shapeAgrees(alias.path(), field.shape());
        if (fits.isPresent() && fits.get()) {
            confidence += 0.1;
            reasons.add(reason("value_shape", "값 모양(" + field.shape() + ")이 대상과 맞다"));
        } else if (fits.isPresent()) {
            confidence -= 0.35;
            reasons.add(reason("value_shape", "값 모양(" + field.shape() + ")이 대상 타입과 다르다"));
        }
        Map<String, String> dict = new LinkedHashMap<>();
        if (!alias.dict().isEmpty()) {
            List<String> unknown = new ArrayList<>();
            for (String value : field.sampleValues()) {
                String mapped = alias.dict().get(value.toLowerCase(Locale.ROOT));
                if (mapped != null) {
                    dict.put(value, mapped);
                } else {
                    unknown.add(clip(value));
                }
            }
            if (!unknown.isEmpty()) {
                confidence -= 0.2;
                reasons.add(reason("value_shape", "사전에 없는 값이 있다: "
                        + String.join(", ", unknown.subList(0, Math.min(3, unknown.size())))));
            }
        }
        // proto: 숫자로 오면 사전 없이 바로 담는다(proto는 정수 필드다).
        boolean numeric = "integer".equals(field.shape()) || "port".equals(field.shape());
        String transform = alias.table().isPresent() && numeric ? "copy" : alias.transform();
        Optional<String> timeFormat = "time".equals(transform)
                ? field.sampleValues().stream().map(MappingSuggester::timeFormat).flatMap(Optional::stream).findFirst()
                        .or(() -> Optional.of("rfc3339"))
                : Optional.empty();
        double capped = round2(Math.min(0.97, Math.max(0.05, confidence)));
        return Optional.of(new Proposal(field.name(), Optional.of(alias.path()), transform, capped, reasons, dict,
                "copy".equals(transform) ? Optional.empty() : alias.table(), timeFormat));
    }

    private static Optional<Boolean> shapeAgrees(String path, String shape) {
        if (path.endsWith(".ip")) {
            return Optional.of("ipv4".equals(shape) || "ipv6".equals(shape));
        }
        if (path.endsWith(".port")) {
            return Optional.of("port".equals(shape) || "integer".equals(shape));
        }
        if ("time".equals(path)) {
            return Optional.of("timestamp".equals(shape));
        }
        if (path.startsWith("traffic.")) {
            return Optional.of("integer".equals(shape));
        }
        return Optional.empty();
    }

    private static Optional<Proposal> byShape(SourceField field, Set<String> taken) {
        if ("timestamp".equals(field.shape()) && !taken.contains("time")) {
            return Optional.of(new Proposal(field.name(), Optional.of("time"), "time", 0.6,
                    List.of(reason("value_shape", "값이 시각 모양이고 시각 매핑이 아직 없다")), Map.of(), Optional.empty(),
                    field.sampleValues().stream().map(MappingSuggester::timeFormat).flatMap(Optional::stream)
                            .findFirst()));
        }
        if ("ipv4".equals(field.shape()) || "ipv6".equals(field.shape())) {
            if (!taken.contains("src_endpoint.ip")) {
                return Optional.of(new Proposal(field.name(), Optional.of("src_endpoint.ip"), "copy", 0.45,
                        List.of(reason("value_shape", "이름 단서 없이 IP 모양만 맞다(첫 번째 IP)")), Map.of(),
                        Optional.empty(), Optional.empty()));
            }
            if (!taken.contains("dst_endpoint.ip")) {
                return Optional.of(new Proposal(field.name(), Optional.of("dst_endpoint.ip"), "copy", 0.4,
                        List.of(reason("value_shape", "이름 단서 없이 IP 모양만 맞다(두 번째 IP)")), Map.of(),
                        Optional.empty(), Optional.empty()));
            }
        }
        return Optional.empty();
    }

    private static Proposal unmapped(SourceField field) {
        return new Proposal(field.name(), Optional.empty(), "copy", 0.3,
                List.of(reason("value_shape", "맞는 OCSF 속성을 찾지 못했다 — unmapped로 둔다")), Map.of(),
                Optional.empty(), Optional.empty());
    }

    // --- class ------------------------------------------------------------------------------------------

    private List<JsonObject> scoreClasses(List<Proposal> proposals, List<SourceField> fields, String format) {
        record Scored(MappingContent.OcsfClass c, double score, List<Json> reasons) {
        }
        List<String> names = fields.stream().map(f -> f.name().toLowerCase(Locale.ROOT)).toList();
        List<Scored> ranked = new ArrayList<>();
        for (long uid : List.of(4001L, 2004L, 3002L)) {
            Optional<MappingContent.OcsfClass> c = content.ocsfClass(uid);
            if (c.isEmpty()) {
                continue;
            }
            double score = 0;
            int matched = 0;
            for (Proposal proposal : proposals) {
                Optional<MappingContent.Attribute> attribute = proposal.path()
                        .flatMap(path -> c.get().attribute(path, Optional.empty()));
                // 공통 필드는 모든 class에 있어 구분에 쓰지 않는다 — 카테고리 필드만 센다.
                if (attribute.flatMap(MappingContent.Attribute::category).isPresent()) {
                    matched++;
                    score += proposal.confidence();
                }
            }
            List<Json> reasons = new ArrayList<>();
            if (matched > 0) {
                reasons.add(reason("name_alias", "제안한 속성 " + matched + "개가 이 class에 있다"));
            }
            List<String> hinted = new ArrayList<>();
            for (String word : CLASS_HINTS.getOrDefault(uid, List.of())) {
                boolean hit = names.stream().anyMatch(n -> n.equals(word) || n.endsWith("." + word))
                        || fields.stream().anyMatch(f -> f.sampleValues().stream()
                                .anyMatch(v -> v.toLowerCase(Locale.ROOT).equals(word)));
                if (hit) {
                    hinted.add(word);
                }
            }
            if (!hinted.isEmpty()) {
                score += 0.8 * hinted.size();
                reasons.add(reason("name_alias", "단서 단어: " + String.join(", ", hinted)));
            }
            if ("cef".equals(format) && uid == 4001 && names.contains("act")) {
                reasons.add(reason("header_pattern", "CEF 확장에 act(허용·차단)가 있다"));
            }
            ranked.add(new Scored(c.get(), score, reasons));
        }
        ranked.sort(Comparator.comparingDouble(Scored::score).reversed());
        double top = ranked.isEmpty() ? 0 : ranked.get(0).score();
        double second = ranked.size() > 1 ? ranked.get(1).score() : 0;
        List<JsonObject> out = new ArrayList<>();
        for (int i = 0; i < ranked.size(); i++) {
            Scored entry = ranked.get(i);
            if (entry.score() <= 0) {
                continue;
            }
            // 1등과 2등의 차이가 클수록 확신한다. 단서가 적으면 낮게 둔다(목 suggest.ts와 같은 식).
            double margin = top > 0 ? (entry.score() - (i == 0 ? second : top)) / top : 0;
            double base = i == 0 ? 0.45 + Math.min(0.5, margin * 0.6 + Math.min(entry.score(), 4) * 0.05)
                    : 0.2 * (entry.score() / Math.max(top, 1));
            double confidence = round2(Math.min(0.95, Math.max(0.05, base)));
            Optional<Long> activity = defaultActivity(entry.c().uid());
            out.add(JsonObject.builder().put("class_uid", entry.c().uid()).put("class_name", entry.c().name())
                    .put("activity_id", activity.map(Json::of).orElse(Json.ofNull()))
                    .put("confidence", Json.of(confidence)).put("level", level(confidence))
                    .put("reasons", new JsonArray(entry.reasons())).build());
        }
        return out;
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

    /** activity: 인증 class는 action 값(login·logout)에서, 그 밖은 기본값(없으면 0 Unknown). */
    private static JsonObject activity(long classUid, List<SourceField> fields,
            Optional<MappingContent.OcsfClass> eventClass) {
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
        long id = defaultActivity(classUid).filter(a -> eventClass.map(c -> c.activities().containsKey(a))
                .orElse(false)).orElse(0L);
        return JsonObject.builder().put("mode", "const").put("activity_id", id).put("from", Json.ofNull())
                .put("values", Json.ofNull()).build();
    }

    // --- 문서 조각 -------------------------------------------------------------------------------------

    private static Json suggestion(Proposal proposal, Optional<MappingContent.Attribute> attribute) {
        return JsonObject.builder().put("source", clip(proposal.source()))
                .put("target_path", proposal.path().map(Json::of).orElse(Json.ofNull()))
                .put("flat_name", attribute.filter(a -> proposal.path().isPresent()).map(a -> Json.of(a.flatName()))
                        .orElse(Json.ofNull()))
                .put("transform", proposal.transform())
                .put("confidence", Json.of(proposal.confidence())).put("level", level(proposal.confidence()))
                .put("reasons", new JsonArray(proposal.reasons())).build();
    }

    private static Json fieldMapping(Proposal proposal, Optional<MappingContent.Attribute> attribute) {
        List<Json> from = List.of(Json.of(clip(proposal.source())));
        if (proposal.path().isEmpty() || attribute.isEmpty()) {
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
            if (proposal.table().isPresent()) {
                out.put("dict_table", proposal.table().get());
            } else {
                JsonObject.Builder values = JsonObject.builder();
                proposal.dict().forEach(values::put);
                out.put("dict_values", values.build());
            }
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
