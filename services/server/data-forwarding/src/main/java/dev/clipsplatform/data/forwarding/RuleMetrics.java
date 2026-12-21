package dev.clipsplatform.data.forwarding;

// forwarder 지표의 규칙 한 행 거르기 (ops-metrics.yaml ForwardRuleMetrics·JournalGap).
//
// 다른 프로세스의 값이라 믿지 않는다(AGENTS.md §5.7): 계약의 칸만 남기고, 타입·범위가 틀린 칸은 null(모른다)로 둔다 — 0으로
// 채우지 않는다(common.yaml §6). last_error는 화면에 글자로 나가므로 제어 문자를 공백으로 바꾸고 512자에서 자른다.

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.regex.Pattern;

/** 거르기. 상태가 없다. */
final class RuleMetrics {

    static final int MAX_GAPS = 20;
    static final int MAX_ERROR = 512;

    /** ForwardRuleState는 열린 값이다(값 추가 허용) — 모양만 본다. */
    private static final Pattern STATE = Pattern.compile("^[a-z][a-z_]{0,31}$");

    /** ops-metrics.yaml JournalGap.generation(S29): 세대 ID, 소문자 16진수 32자. */
    private static final Pattern GENERATION = Pattern.compile("^[0-9a-f]{32}$");

    private static final List<String> COUNTS = List.of("sent_records_total", "sent_bytes_total", "lag_records",
            "send_errors_total", "truncated_records_total", "sanitized_records_total", "filtered_records_total",
            "gaps_total");
    private static final List<String> RATES = List.of("eps", "bytes_per_sec", "lag_seconds", "e2e_latency_p95_ms");

    private RuleMetrics() {
    }

    /** @return 거른 행. {@code rule_id}·{@code state}가 틀리면 빈 값(그 행을 버린다) */
    static Optional<JsonObject> sanitize(Json value) {
        if (!(value instanceof JsonObject row)) {
            return Optional.empty();
        }
        Optional<Long> ruleId = count(row, "rule_id").filter(id -> id >= 1);
        Optional<String> state = row.find("state").filter(JsonString.class::isInstance)
                .map(text -> ((JsonString) text).value()).filter(text -> STATE.matcher(text).matches());
        if (ruleId.isEmpty() || state.isEmpty()) {
            return Optional.empty();
        }
        JsonObject.Builder out = JsonObject.builder().put("rule_id", ruleId.get()).put("state", state.get());
        for (String name : COUNTS) {
            out.put(name, count(row, name).<Json>map(JsonNumber::of).orElse(JsonNull.INSTANCE));
        }
        for (String name : RATES) {
            out.put(name, rate(row, name).<Json>map(JsonNumber::of).orElse(JsonNull.INSTANCE));
        }
        out.put("hold_ratio", rate(row, "hold_ratio").filter(ratio -> ratio <= 1).<Json>map(JsonNumber::of)
                .orElse(JsonNull.INSTANCE));
        out.put("last_error", row.find("last_error").filter(JsonString.class::isInstance)
                .<Json>map(text -> new JsonString(InternalForwardingApi.clip(((JsonString) text).value(), MAX_ERROR)))
                .orElse(JsonNull.INSTANCE));
        out.put("last_error_at", time(row, "last_error_at"));
        out.put("disconnected_since", time(row, "disconnected_since"));
        out.put("gaps", gaps(row));
        return Optional.of(out.build());
    }

    /** 지표 행의 시각 칸(판정 입력). */
    static Optional<Instant> instant(JsonObject row, String name) {
        return row.find(name).filter(JsonString.class::isInstance).flatMap(text -> parse(((JsonString) text).value()));
    }

    static Optional<Long> count(JsonObject row, String name) {
        return row.find(name).filter(JsonNumber.class::isInstance).map(JsonNumber.class::cast)
                .filter(JsonNumber::integral).map(JsonNumber::longValue).filter(number -> number >= 0);
    }

    static Optional<Double> rate(JsonObject row, String name) {
        return row.find(name).filter(JsonNumber.class::isInstance).map(number -> ((JsonNumber) number).doubleValue())
                .filter(number -> number >= 0 && Double.isFinite(number));
    }

    private static Json time(JsonObject row, String name) {
        return instant(row, name).<Json>map(at -> new JsonString(at.toString())).orElse(JsonNull.INSTANCE);
    }

    private static JsonArray gaps(JsonObject row) {
        List<Json> out = new ArrayList<>();
        Optional<Json> value = row.find("gaps");
        if (value.isPresent() && value.get() instanceof JsonArray array) {
            for (Json item : array.items()) {
                if (out.size() >= MAX_GAPS) {
                    break;
                }
                gap(item).ifPresent(out::add);
            }
        }
        return JsonArray.of(out);
    }

    private static Optional<Json> gap(Json value) {
        if (!(value instanceof JsonObject gap)) {
            return Optional.empty();
        }
        Optional<Long> from = count(gap, "from_offset");
        Optional<Long> to = count(gap, "to_offset");
        Optional<Long> records = count(gap, "records");
        Optional<Instant> detected = instant(gap, "detected_at");
        if (from.isEmpty() || to.isEmpty() || records.isEmpty() || detected.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(JsonObject.builder()
                .put("generation", gap.find("generation").filter(JsonString.class::isInstance)
                        .map(id -> ((JsonString) id).value()).filter(id -> GENERATION.matcher(id).matches())
                        .<Json>map(JsonString::new).orElse(JsonNull.INSTANCE))
                .put("from_offset", from.get()).put("to_offset", to.get()).put("records", records.get())
                .put("from_time", time(gap, "from_time")).put("to_time", time(gap, "to_time"))
                .put("detected_at", detected.get().toString()).build());
    }

    private static Optional<Instant> parse(String text) {
        if (text.length() > 64) {
            return Optional.empty();
        }
        try {
            return Optional.of(OffsetDateTime.parse(text).toInstant());
        } catch (DateTimeParseException e) {
            return Optional.empty();
        }
    }
}
