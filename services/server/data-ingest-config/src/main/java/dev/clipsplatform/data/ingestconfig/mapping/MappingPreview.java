package dev.clipsplatform.data.ingestconfig.mapping;

// POST /api/v1/ingest/mapping-preview: 저장하지 않은 매핑을 샘플에 적용해 본다(log-onboarding.yaml PreviewResponse).
//
// 규칙은 J5 목 서버(apply.ts runPreview)와 같다: 형식대로 가르고(failed), 식별 조건을 보고(not_identified), 필드마다
// 변환해(partial = 일부 실패, 원래 값은 raw.<칸>으로 남긴다) 결과를 평탄화 이름으로 보인다. 상수(class_uid·type_uid…)도 담는다.
// spec은 "ingest와 같은 컴파일러"를 바라지만 server는 Java라 같은 코드를 못 쓴다 — 변환 규칙(transforms.json)과 사전은 같은
// 원본을 쓰고, 다를 수 있는 점은 H11.md 남은 문제에 적었다. 상태를 바꾸지 않고 샘플을 남기지 않는다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.device.registry.IpAddresses;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/** 미리보기. 상태가 없고 스레드 안전하다. */
public final class MappingPreview {

    /** spec PreviewRow.errors.maxItems. */
    private static final int MAX_ROW_ERRORS = 64;
    /** 오류 문장에 넣는 원본 조각 길이(목과 같다). 원본은 적대적 입력이라 짧게 자른다. */
    private static final int SNIPPET = 32;

    private final MappingContent content;
    private final MappingValidator validator;

    public MappingPreview(MappingContent content) {
        this.content = content;
        this.validator = new MappingValidator(content);
    }

    /** {@code PreviewResponse}. */
    public JsonObject run(MappingDocument mapping, List<LogSamples.Sample> samples, Instant now) {
        long[][] stats = new long[mapping.fields().size()][3];
        int ok = 0;
        int partial = 0;
        int failed = 0;
        int notIdentified = 0;
        long seen = 0;
        long stored = 0;
        List<Json> rows = new ArrayList<>();
        for (LogSamples.Sample sample : samples) {
            Optional<Map<String, String>> parsed = SampleParser.parse(sample.raw(), mapping.format(), mapping.options());
            if (parsed.isEmpty()) {
                failed++;
                rows.add(row(sample.id(), "failed", Map.of(), new JsonObject(Map.of()), Map.of(),
                        List.of(error("", mapping.format() + " 형식으로 나눌 수 없다"))));
                continue;
            }
            Optional<String> unmatched = firstUnmatched(mapping, parsed.get(), sample);
            if (unmatched.isPresent()) {
                notIdentified++;
                // spec PreviewRow.errors: 미식별 줄도 이유를 한 줄 준다(작업 J44 — 왜 이 매핑에 안 걸리는지 화면이 보인다).
                rows.add(row(sample.id(), "not_identified", parsed.get(), new JsonObject(Map.of()), Map.of(),
                        List.of(error("", unmatched.get()))));
                continue;
            }
            Outcome outcome = apply(mapping, parsed.get(), stats);
            seen += parsed.get().size();
            stored += outcome.stored.size();
            boolean isPartial = !outcome.errors.isEmpty();
            if (isPartial) {
                partial++;
            } else {
                ok++;
            }
            Map<String, Json> output = new LinkedHashMap<>(constants(mapping, parsed.get()));
            output.putAll(outcome.output);
            rows.add(row(sample.id(), isPartial ? "partial" : "ok", parsed.get(), new JsonObject(output),
                    outcome.unmapped, outcome.errors.size() > MAX_ROW_ERRORS
                            ? outcome.errors.subList(0, MAX_ROW_ERRORS) : outcome.errors));
        }
        int identified = ok + partial;
        List<Json> fieldStats = new ArrayList<>();
        for (int i = 0; i < stats.length; i++) {
            fieldStats.add(JsonObject.builder().put("index", i).put("applied", stats[i][0]).put("failed", stats[i][1])
                    .put("empty", stats[i][2]).build());
        }
        JsonObject summary = JsonObject.builder().put("total", samples.size()).put("ok", ok).put("partial", partial)
                .put("failed", failed).put("not_identified", notIdentified)
                .put("mapped_field_ratio", identified == 0 || seen == 0 ? Json.ofNull()
                        : Json.of(Math.round(stored * 1000.0 / seen) / 1000.0))
                .build();
        return JsonObject.builder()
                .put("evaluated_at", now.toString())
                .put("summary", summary)
                .put("field_stats", new JsonArray(fieldStats))
                .put("rows", new JsonArray(rows))
                .put("issues", issues(validator.validate(mapping)))
                .build();
    }

    private static JsonArray issues(List<MappingValidator.Issue> issues) {
        List<Json> items = new ArrayList<>();
        issues.forEach(i -> items.add(JsonObject.builder().put("pointer", i.pointer()).put("severity", i.severity())
                .put("message", i.message()).build()));
        return new JsonArray(items);
    }

    /**
     * 맞지 않는 첫 식별 조건의 설명. 모두 맞으면 빈 값. 조건 값은 관리자가 쓴 글이지만 화면에 글자로만 보이므로 그대로
     * 넣되, 오류 문장 길이에 맞게 자른다(row의 error가 256자에서 자른다).
     */
    private static Optional<String> firstUnmatched(MappingDocument mapping, Map<String, String> parsed,
            LogSamples.Sample sample) {
        List<MappingDocument.Condition> conditions = mapping.conditions();
        for (int i = 0; i < conditions.size(); i++) {
            MappingDocument.Condition condition = conditions.get(i);
            if (!matches(condition, parsed, sample)) {
                String field = condition.field().map(f -> " " + snippet(f)).orElse("");
                String value = condition.value().map(v -> " = " + snippet(v)).orElse("");
                return Optional.of("식별 조건 " + (i + 1) + "(" + condition.kind() + field + value + ")에 맞지 않는다");
            }
        }
        return Optional.empty();
    }

    private static boolean matches(MappingDocument.Condition condition, Map<String, String> parsed,
            LogSamples.Sample sample) {
        String value = condition.value().orElse("");
        String field = condition.field().orElse("");
        return switch (condition.kind()) {
            case "listener" -> value.equals(sample.listenerKey());
            case "sender_cidr" -> inCidr(sample.senderIp(), value);
            case "header_equals" -> value.equals(parsed.getOrDefault("cef." + field, parsed.get("leef." + field)));
            case "field_equals" -> value.equals(parsed.get(field));
            case "field_exists" -> parsed.containsKey(field);
            default -> sample.raw().startsWith(value);
        };
    }

    /** IPv4·IPv6 CIDR 포함 검사(정규화한 바이트로). */
    static boolean inCidr(String ip, String cidr) {
        Optional<String> network = IpAddresses.normalizeAddressOrCidr(cidr);
        Optional<String> address = IpAddresses.normalizeAddress(ip);
        if (network.isEmpty() || address.isEmpty()) {
            return false;
        }
        int slash = network.get().indexOf('/');
        String base = slash < 0 ? network.get() : network.get().substring(0, slash);
        try {
            byte[] a = java.net.InetAddress.getByName(address.get()).getAddress();
            byte[] b = java.net.InetAddress.getByName(base).getAddress();
            int bits = slash < 0 ? b.length * 8 : Integer.parseInt(network.get().substring(slash + 1));
            if (a.length != b.length) {
                return false;
            }
            for (int i = 0; i < bits; i++) {
                int mask = 0x80 >>> (i % 8);
                if ((a[i / 8] & mask) != (b[i / 8] & mask)) {
                    return false;
                }
            }
            return true;
        } catch (java.net.UnknownHostException e) {
            // 정규화한 IP 글자만 넘기므로 이름 조회가 없다. 그래도 실패하면 포함하지 않는다고 본다.
            return false;
        }
    }

    /** 매핑이 만드는 상수(class·category·activity·type_uid·출처). */
    private Map<String, Json> constants(MappingDocument mapping, Map<String, String> parsed) {
        Optional<MappingContent.OcsfClass> eventClass = content.ocsfClass(mapping.classUid());
        long activity;
        if ("const".equals(mapping.activity().mode())) {
            activity = mapping.activity().activityId().orElse(0L);
        } else {
            // 표에 없는 값은 99 Other(spec ActivitySpec).
            activity = mapping.activity().values().getOrDefault(parsed.getOrDefault(mapping.activity().from()
                    .orElse(""), ""), 99L);
        }
        Map<String, Json> out = new LinkedHashMap<>();
        out.put("class_uid", Json.of(mapping.classUid()));
        out.put("category_uid", eventClass.map(c -> Json.of(c.categoryUid())).orElse(Json.ofNull()));
        out.put("activity_id", Json.of(activity));
        // OCSF: type_uid = class_uid × 100 + activity_id.
        out.put("type_uid", Json.of(mapping.classUid() * 100 + activity));
        out.put("vendor_name", Json.of(mapping.source().vendorName()));
        out.put("product_name", Json.of(mapping.source().productName()));
        out.put("log_name", mapping.source().logName().map(Json::of).orElse(Json.ofNull()));
        out.put("event_code", mapping.source().eventCodeFrom().map(parsed::get).map(Json::of).orElse(Json.ofNull()));
        return out;
    }

    /** 필드 적용 결과(요청 하나 안에서만 쓴다). */
    private static final class Outcome {
        private final Map<String, Json> output = new LinkedHashMap<>();
        private final Map<String, String> unmapped = new LinkedHashMap<>();
        private final List<Json> errors = new ArrayList<>();
        private final Set<String> stored = new HashSet<>();
    }

    private Outcome apply(MappingDocument mapping, Map<String, String> parsed, long[][] stats) {
        Outcome outcome = new Outcome();
        Set<String> listed = new HashSet<>();
        for (int i = 0; i < mapping.fields().size(); i++) {
            MappingDocument.FieldMapping field = mapping.fields().get(i);
            listed.addAll(field.from());
            if ("drop".equals(field.disposition())) {
                continue;
            }
            if ("unmapped".equals(field.disposition())) {
                field.from().forEach(name -> Optional.ofNullable(parsed.get(name))
                        .ifPresent(v -> outcome.unmapped.put(name, v)));
                continue;
            }
            List<String> values = field.from().stream().map(parsed::get).toList();
            if (!"const".equals(field.transform()) && values.stream().allMatch(v -> v == null || v.isEmpty())) {
                stats[i][2]++;
                continue;
            }
            Result result = transform(field, values, mapping.classUid());
            String flat = field.flatName().orElse("");
            if (result.ok()) {
                stats[i][0]++;
                if (!flat.isEmpty()) {
                    outcome.output.put(flat, result.value());
                }
                outcome.stored.addAll(field.from());
            } else {
                stats[i][1]++;
                outcome.errors.add(error(field.from().isEmpty() ? flat : String.join("+", field.from()), result.reason()));
                // 원래 값은 보존한다(transforms.json copy.on_invalid와 같은 뜻).
                field.from().forEach(name -> Optional.ofNullable(parsed.get(name))
                        .ifPresent(v -> outcome.output.put("raw." + name, Json.of(v))));
            }
        }
        if ("unmapped".equals(mapping.unlistedFields())) {
            parsed.forEach((name, value) -> {
                if (!listed.contains(name)) {
                    outcome.unmapped.put(name, value);
                }
            });
        }
        return outcome;
    }

    private record Result(boolean ok, Json value, String reason) {

        static Result of(Json value) {
            return new Result(true, value, "");
        }

        static Result fail(String reason) {
            return new Result(false, Json.ofNull(), reason);
        }
    }

    private Result transform(MappingDocument.FieldMapping field, List<String> values, long classUid) {
        String first = values.isEmpty() || values.get(0) == null ? "" : values.get(0);
        return switch (field.transform()) {
            case "copy" -> convert(first, field.targetPath().flatMap(path -> content.ocsfClass(classUid)
                    .flatMap(c -> c.attribute(path, field.flatName()))).map(MappingContent.Attribute::type)
                    .orElse("string"));
            case "const" -> Result.of(field.constValue().orElse(Json.ofNull()));
            case "dict" -> {
                Map<String, String> table = field.dictValues()
                        .orElseGet(() -> field.dictTable().map(content::dictionaryValues).orElse(Map.of()));
                String mapped = table.get(first);
                if (mapped != null) {
                    yield Result.of(Json.of(mapped));
                }
                yield "empty".equals(field.onUnknown()) ? Result.of(Json.ofNull()) : Result.of(Json.of(first));
            }
            case "time" -> time(first, field.timeFormat().orElse(""), field.timezone().orElse("UTC"));
            default -> {
                long total = 0;
                for (String value : values) {
                    try {
                        total = Math.addExact(total, Long.parseLong(value == null ? "0" : value.strip()));
                    } catch (NumberFormatException | ArithmeticException e) {
                        yield Result.fail("숫자가 아니다: " + snippet(String.valueOf(value)));
                    }
                }
                yield Result.of(Json.of(total));
            }
        };
    }

    private static Result convert(String value, String type) {
        return switch (type) {
            case "ip" -> IpAddresses.normalizeAddress(value).isPresent() ? Result.of(Json.of(value))
                    : Result.fail("IP가 아니다: " + snippet(value));
            case "int32", "int64" -> {
                try {
                    yield Result.of(Json.of(Long.parseLong(value)));
                } catch (NumberFormatException e) {
                    yield Result.fail("정수가 아니다: " + snippet(value));
                }
            }
            default -> Result.of(Json.of(value));
        };
    }

    /** transforms.json의 시각 형식. 엔진이 모르는 형식은 실패로 보인다(검사가 error로도 알린다). */
    private static Result time(String value, String format, String timezone) {
        try {
            Instant instant = switch (format) {
                case "epoch_ms" -> value.length() == 13 ? Instant.ofEpochMilli(Long.parseLong(value)) : null;
                case "epoch_s" -> value.length() == 10 ? Instant.ofEpochSecond(Long.parseLong(value)) : null;
                case "yyyymmdd_hhmmss" -> local(value.replace(" ", ""), "yyyyMMddHH:mm:ss", timezone);
                case "basic_iso_ms" -> local(value, "yyyyMMdd'T'HHmmss.SSS", timezone);
                default -> null;
            };
            if (instant == null) {
                return Result.fail(format + " 시각이 아니다: " + snippet(value));
            }
            return Result.of(Json.of(instant.toString()));
        } catch (NumberFormatException | java.time.DateTimeException e) {
            return Result.fail(format + " 시각이 아니다: " + snippet(value));
        }
    }

    private static Instant local(String value, String pattern, String timezone) {
        ZoneId zone = "UTC".equals(timezone) ? ZoneOffset.UTC : ZoneId.of(timezone);
        return LocalDateTime.parse(value, DateTimeFormatter.ofPattern(pattern)).atZone(zone).toInstant();
    }

    private static Json row(String id, String status, Map<String, String> input, JsonObject output,
            Map<String, String> unmapped, List<Json> errors) {
        return JsonObject.builder().put("sample_id", id).put("status", status).put("input", strings(input))
                .put("output", output).put("unmapped", strings(unmapped)).put("errors", new JsonArray(errors)).build();
    }

    private static JsonObject strings(Map<String, String> values) {
        JsonObject.Builder out = JsonObject.builder();
        values.forEach(out::put);
        return out.build();
    }

    private static Json error(String field, String reason) {
        return JsonObject.builder().put("field", field)
                .put("reason", reason.length() <= 256 ? reason : reason.substring(0, 256)).build();
    }

    private static String snippet(String value) {
        return value.length() <= SNIPPET ? value : value.substring(0, SNIPPET);
    }
}
