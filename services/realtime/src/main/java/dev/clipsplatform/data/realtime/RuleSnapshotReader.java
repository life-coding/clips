package dev.clipsplatform.data.realtime;

// 실시간 룰 스냅샷 본문 → RuleSet (alerting.yaml RealtimeRuleSnapshot·RealtimeRule, realtime-alerting.md §2 "적용").
// 받기 → digest 확인(틀리면 통째로 거절, 지금 룰 유지) → 룰마다 IR 검사·컴파일(범위 밖은 그 룰만 error로 보이고 나머지는 싣는다).
// 본문은 server가 준 것이지만 다른 프로세스의 입력이다 — 크기·개수·모양을 확인한다(docs/coding-rules.md §3.1).

import dev.clipsplatform.data.query.ir.IrException;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNull;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/** 스냅샷 읽기. 상태가 없다. */
final class RuleSnapshotReader {

    /** 본문 상한. 룰 1만 개(alerting.yaml rules.maxItems) × 룰 하나 수 KB를 넉넉히 덮는다. 넘으면 받지 않는다. */
    static final int MAX_BODY_BYTES = 64 << 20;

    /** alerting.yaml RealtimeRuleSnapshot.rules.maxItems. */
    static final int MAX_RULES = 10_000;

    /** alerting.yaml key_limit.maximum. */
    static final int MAX_KEY_LIMIT = 1_000_000;

    /** 실시간 룰 창 상한 15분(alerting.md §4.3.1 "window ≤ 15분이면 realtime") = 1초 칸 900개. */
    static final int MAX_WINDOW_SECONDS = 15 * 60;

    /** alerting.yaml Threshold.count_gte.maximum. */
    static final long MAX_COUNT_GTE = 100_000_000L;

    /** alerting.yaml RealtimeRule.group_by.maxItems. */
    static final int MAX_GROUP_BY = 2;

    /** alerting.yaml RealtimeRule.device_type_codes.maxItems. */
    static final int MAX_DEVICE_TYPES = 32;

    /** 스냅샷 전체를 받을 수 없다(digest 불일치·모양 위반). 메시지는 상태 API last_error(1,024자)로 간다. */
    static final class SnapshotRejected extends Exception {

        private static final long serialVersionUID = 1L;

        SnapshotRejected(String reason) {
            super(reason);
        }
    }

    private RuleSnapshotReader() {
    }

    /**
     * @param body 응답 본문(UTF-8 글자)
     * @throws SnapshotRejected JSON이 아니다, 필수 칸이 없다, digest가 다르다
     */
    static RuleSet read(String body) throws SnapshotRejected {
        if (body.length() > MAX_BODY_BYTES) {
            throw new SnapshotRejected("스냅샷 본문이 상한을 넘는다");
        }
        JsonObject snapshot;
        try {
            if (!(Json.parse(body) instanceof JsonObject object)) {
                throw new SnapshotRejected("스냅샷이 JSON 객체가 아니다");
            }
            snapshot = object;
        } catch (JsonParseException e) {
            throw new SnapshotRejected("스냅샷이 JSON이 아니다");
        }
        verifyDigest(snapshot);
        long revision = integer(snapshot, "revision").filter(value -> value >= 0)
                .orElseThrow(() -> new SnapshotRejected("revision이 없거나 음수다"));
        long keyLimit = integer(snapshot, "key_limit").filter(value -> value >= 1 && value <= MAX_KEY_LIMIT)
                .orElseThrow(() -> new SnapshotRejected("key_limit이 없거나 1~" + MAX_KEY_LIMIT + " 밖이다"));
        if (!(snapshot.find("rules").orElse(null) instanceof JsonArray rules) || rules.size() > MAX_RULES) {
            throw new SnapshotRejected("rules가 없거나 " + MAX_RULES + "개를 넘는다");
        }
        List<CompiledRule> compiled = new ArrayList<>();
        List<RuleStatus> errors = new ArrayList<>();
        for (int i = 0; i < rules.size(); i++) {
            if (!(rules.get(i) instanceof JsonObject rule)) {
                throw new SnapshotRejected("rules[" + i + "]가 객체가 아니다");
            }
            String ruleId = text(rule, "rule_id").orElseThrow(() -> new SnapshotRejected("rule_id가 없는 룰이 있다"));
            int ruleVersion = integer(rule, "rule_version").filter(value -> value >= 1 && value <= Integer.MAX_VALUE)
                    .map(Long::intValue).orElseThrow(() -> new SnapshotRejected("rule_version이 틀린 룰이 있다"));
            long tenantId = integer(rule, "tenant_id").filter(value -> value >= 0 && value <= 0xFFFF_FFFFL)
                    .orElseThrow(() -> new SnapshotRejected("tenant_id가 틀린 룰이 있다"));
            try {
                compiled.add(compile(rule, ruleId, ruleVersion, tenantId, "/rules/" + i));
            } catch (FilterCompiler.RuleRejected e) {
                errors.add(RuleStatus.error(ruleId, ruleVersion, tenantId, e.getMessage()));
            }
        }
        return new RuleSet(revision, (int) keyLimit, compiled, errors);
    }

    /** ingest-config.yaml "무결성": digest 멤버를 뺀 객체의 JCS 바이트 SHA-256. */
    static void verifyDigest(JsonObject snapshot) throws SnapshotRejected {
        String digest = text(snapshot, "digest").orElseThrow(() -> new SnapshotRejected("digest가 없다"));
        JsonObject.Builder rest = JsonObject.builder();
        snapshot.members().forEach((name, value) -> {
            if (!"digest".equals(name)) {
                rest.put(name, value);
            }
        });
        if (!CanonicalJson.sha256(CanonicalJson.write(rest.build())).equals(digest)) {
            throw new SnapshotRejected("digest_mismatch: 스냅샷 digest가 본문과 다르다");
        }
    }

    private static CompiledRule compile(JsonObject rule, String ruleId, int ruleVersion, long tenantId, String pointer)
            throws FilterCompiler.RuleRejected {
        CompiledRule.Scope scope = CompiledRule.Scope.of(text(rule, "scope").orElse(""));
        Optional<int[]> deviceTypes = deviceTypes(rule);
        Condition filter = FilterCompiler.compile(readFilter(rule.find("filter"), pointer + "/filter")
                .orElseThrow(() -> new FilterCompiler.RuleRejected("filter가 없다")));
        Optional<Condition> clearFilter = Optional.empty();
        Optional<Json> clear = rule.find("clear_filter").filter(value -> !(value instanceof JsonNull));
        if (clear.isPresent()) {
            clearFilter = Optional.of(FilterCompiler.compile(readFilter(clear, pointer + "/clear_filter")
                    .orElseThrow(() -> new FilterCompiler.RuleRejected("clear_filter가 객체가 아니다"))));
        }
        if (!(rule.find("threshold").orElse(null) instanceof JsonObject threshold)) {
            throw new FilterCompiler.RuleRejected("threshold가 없다");
        }
        int window = windowSeconds(text(threshold, "window").orElse(""));
        long countGte = integer(threshold, "count_gte").filter(value -> value >= 1 && value <= MAX_COUNT_GTE)
                .orElseThrow(() -> new FilterCompiler.RuleRejected("count_gte는 1~" + MAX_COUNT_GTE + "이다"));
        long suppress = integer(rule, "suppress_seconds").filter(value -> value >= 1)
                .orElseThrow(() -> new FilterCompiler.RuleRejected("suppress_seconds는 1 이상이다"));
        return new CompiledRule(ruleId, ruleVersion, tenantId, scope, deviceTypes, filter, clearFilter, window,
                countGte, groupBy(rule), suppress);
    }

    private static Optional<dev.clipsplatform.data.query.ir.FilterNode> readFilter(Optional<Json> json, String pointer)
            throws FilterCompiler.RuleRejected {
        if (json.isEmpty() || !(json.get() instanceof JsonObject)) {
            return Optional.empty();
        }
        try {
            return Optional.of(IrReader.readFilter(json.get(), pointer));
        } catch (IrException e) {
            throw new FilterCompiler.RuleRejected("IR 필터 모양이 틀렸다: " + SafeText.clip(e.getMessage(), 200));
        }
    }

    private static Optional<int[]> deviceTypes(JsonObject rule) throws FilterCompiler.RuleRejected {
        Optional<Json> value = rule.find("device_type_codes");
        if (value.isEmpty() || value.get() instanceof JsonNull) {
            return Optional.empty();
        }
        if (!(value.get() instanceof JsonArray codes) || codes.size() > MAX_DEVICE_TYPES) {
            throw new FilterCompiler.RuleRejected("device_type_codes는 null이거나 " + MAX_DEVICE_TYPES + "개 이하 배열이다");
        }
        int[] out = new int[codes.size()];
        for (int i = 0; i < out.length; i++) {
            if (!(codes.get(i) instanceof JsonNumber number) || !number.integral() || number.longValue() < 1
                    || number.longValue() > 0xFFFF_FFFFL) {
                throw new FilterCompiler.RuleRejected("장비 유형 코드는 1 이상 정수다");
            }
            // 레코드 헤더 device_type은 uint32를 int로 담는다(JournalRecordView) — 같은 비트로 맞춘다.
            out[i] = (int) number.longValue();
        }
        return Optional.of(out);
    }

    private static FieldRef[] groupBy(JsonObject rule) throws FilterCompiler.RuleRejected {
        Optional<Json> value = rule.find("group_by");
        if (value.isEmpty()) {
            return new FieldRef[0];
        }
        if (!(value.get() instanceof JsonArray names) || names.size() > MAX_GROUP_BY) {
            throw new FilterCompiler.RuleRejected("group_by는 " + MAX_GROUP_BY + "개 이하다");
        }
        FieldRef[] fields = new FieldRef[names.size()];
        for (int i = 0; i < fields.length; i++) {
            if (!(names.get(i) instanceof JsonString name)) {
                throw new FilterCompiler.RuleRejected("group_by 항목은 필드 이름이다");
            }
            FieldRef field = FieldRef.resolve(name.value()).orElseThrow(() -> new FilterCompiler.RuleRejected(
                    "realtime이 모르는 묶음 키 필드다: " + SafeText.clip(name.value())));
            if (field.isList()) {
                throw new FilterCompiler.RuleRejected("목록 필드는 묶음 키가 될 수 없다(IR §3.16): " + SafeText.clip(name.value()));
            }
            fields[i] = field;
        }
        return fields;
    }

    /**
     * 기간 표기(alert-rule.schema.json Duration {@code ^[1-9][0-9]{0,3}[smhd]$})를 초로. 정규식 없이 읽는다(AL-D21의 정신 —
     * 이 모듈에 정규식을 두지 않는다).
     */
    static int windowSeconds(String text) throws FilterCompiler.RuleRejected {
        int length = text.length();
        if (length < 2 || length > 5 || text.charAt(0) < '1' || text.charAt(0) > '9') {
            throw new FilterCompiler.RuleRejected("threshold.window 표기가 틀렸다");
        }
        long amount = 0;
        for (int i = 0; i < length - 1; i++) {
            char c = text.charAt(i);
            if (c < '0' || c > '9') {
                throw new FilterCompiler.RuleRejected("threshold.window 표기가 틀렸다");
            }
            amount = amount * 10 + (c - '0');
        }
        long seconds = switch (text.charAt(length - 1)) {
            case 's' -> amount;
            case 'm' -> amount * 60;
            case 'h' -> amount * 3600;
            case 'd' -> amount * 86_400;
            default -> throw new FilterCompiler.RuleRejected("threshold.window 표기가 틀렸다");
        };
        if (seconds > MAX_WINDOW_SECONDS) {
            throw new FilterCompiler.RuleRejected("실시간 룰의 창은 15분 이하다(alerting.md §4.3.1)");
        }
        return (int) seconds;
    }

    private static Optional<String> text(JsonObject object, String name) {
        return object.find(name).filter(JsonString.class::isInstance).map(value -> ((JsonString) value).value());
    }

    private static Optional<Long> integer(JsonObject object, String name) {
        return object.find(name).filter(JsonNumber.class::isInstance).map(JsonNumber.class::cast)
                .filter(JsonNumber::integral).map(JsonNumber::longValue);
    }
}
