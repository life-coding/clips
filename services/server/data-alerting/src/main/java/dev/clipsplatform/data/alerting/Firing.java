package dev.clipsplatform.data.alerting;

// 발동 한 건 (alerting.yaml Firing, realtime-alerting.md §3). realtime·상태 평가기·스케줄러가 같은 모양으로 넘긴다.
//
// 본문은 realtime이 만든 것이지만 그 안의 묶음 키 값은 장비 로그에서 왔다 — 적대적 입력이다(docs/coding-rules.md §3.1).
// 그래서 길이·개수를 다시 본다. 모르는 칸은 무시한다(realtime-alerting.md §7: server와 realtime은 따로 올라간다).

import dev.clipsplatform.data.query.ir.IrSchema;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonParseException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.regex.Pattern;

/**
 * 발동 한 건. 불변이다.
 *
 * @param firingId 멱등 키
 * @param kind {@code fire}·{@code update}·{@code clear}
 * @param ruleId 룰 ID
 * @param ruleVersion 판정에 쓴 룰 판
 * @param tenantId 테넌트
 * @param siteId 사이트
 * @param scopeId 룰 대상의 값
 * @param groupValues 묶음 키 값(정규화된 문자열)
 * @param count 건수({@code fire}: 창 안, {@code update}: 더 온 것, {@code clear}: 0)
 * @param firstRecvTime 이 보고가 덮는 첫 로그의 수신 시각(5초 측정의 t0)
 * @param lastRecvTime 마지막 로그의 수신 시각
 * @param evaluatedAt 판정 시각
 * @param late 늦은 판정
 * @param memo {@code clear}의 사유 한 줄
 * @param severity 단계별 심각도 룰(alert-rule.schema.json HealthRef.levels)에서 판정기가 고른 심각도 이름. 비면 룰의
 *     {@code severity}다. 같은 프로세스의 상태 평가기만 채운다 — 내부 HTTP 발동(FiringBatch)에는 이 칸이 없다(빈 값)
 */
public record Firing(String firingId, Kind kind, String ruleId, int ruleVersion, long tenantId, OptionalLong siteId,
        String scopeId, List<GroupValue> groupValues, long count, Instant firstRecvTime, Instant lastRecvTime,
        Instant evaluatedAt, boolean late, Optional<String> memo, Optional<String> severity) {

    /** 묶음(FiringBatch.firings) 상한. */
    static final int MAX_FIRINGS = 1000;

    /** 본문 상한 1 MiB(alerting.yaml postRealtimeFirings). */
    public static final int MAX_BATCH_BYTES = 1 << 20;

    /** 묶음 키 값 길이 상한(alerting.yaml GroupValue). 넘으면 자른다 — 발동을 잃는 것보다 낫다. */
    static final int MAX_GROUP_VALUE_CHARS = 256;

    private static final int MAX_GROUP_VALUES = 4;
    private static final long MAX_TENANT = 4_294_967_295L;
    private static final Pattern FIRING_ID = Pattern.compile("^[\\x21-\\x7e]{1,64}$");
    private static final Pattern FIELD_NAME = Pattern.compile(IrSchema.FIELD_NAME_PATTERN);

    /** 발동 종류. */
    public enum Kind {
        FIRE, UPDATE, CLEAR
    }

    /** 묶음 키 값 하나. */
    public record GroupValue(String field, String value) {
    }

    public Firing {
        groupValues = List.copyOf(groupValues);
    }

    /** 정규화한 묶음 키 문자열 — 열린 알람 유일 색인의 칸이다(§4.8 group_key). 구분자는 이스케이프한다. */
    String groupKey() {
        return groupKey(groupValues);
    }

    /** {@link #groupKey()}와 같은 규칙. 발동을 만들기 전에 키를 가르는 판정기(주기 룰)가 쓴다. */
    static String groupKey(List<GroupValue> values) {
        StringBuilder key = new StringBuilder();
        for (GroupValue value : values) {
            if (!key.isEmpty()) {
                key.append('|');
            }
            escape(value.field(), key);
            key.append('=');
            escape(value.value(), key);
        }
        return key.toString();
    }

    private static void escape(String text, StringBuilder out) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (c == '\\' || c == '|' || c == '=') {
                out.append('\\');
            }
            out.append(c);
        }
    }

    /**
     * {@code FiringBatch} 본문을 읽는다.
     *
     * @return 발동 목록(순서 유지)
     * @throws Rejection 400(모양이 틀렸다) 또는 413(상한)
     */
    static List<Firing> parseBatch(String body) throws Rejection {
        if (body.length() > MAX_BATCH_BYTES) {
            throw new Rejection(413, "common.payload-too-large", "요청 본문이 너무 크다",
                    "발동 묶음 본문 상한은 " + MAX_BATCH_BYTES + "바이트다", List.of());
        }
        JsonObject batch;
        try {
            if (!(Json.parse(body) instanceof JsonObject object)) {
                throw Rejection.badRequest("본문이 JSON 객체가 아니다");
            }
            batch = object;
        } catch (JsonParseException e) {
            throw Rejection.badRequest("본문이 JSON이 아니다");
        }
        if (Fields.text(batch, "process").isEmpty()) {
            throw Rejection.badRequest("/process", "process가 없다");
        }
        if (Fields.integer(batch, "rule_revision").filter(value -> value >= 0).isEmpty()) {
            throw Rejection.badRequest("/rule_revision", "0 이상의 정수다");
        }
        JsonArray items = Fields.array(batch, "firings").filter(array -> array.size() >= 1)
                .orElseThrow(() -> Rejection.badRequest("/firings", "발동이 1개 이상 있어야 한다"));
        if (items.size() > MAX_FIRINGS) {
            throw new Rejection(413, "common.payload-too-large", "요청 본문이 너무 크다",
                    "발동 묶음은 " + MAX_FIRINGS + "개까지다", List.of());
        }
        List<Firing> firings = new ArrayList<>(items.size());
        for (int i = 0; i < items.size(); i++) {
            String pointer = "/firings/" + i;
            if (!(items.get(i) instanceof JsonObject item)) {
                throw Rejection.badRequest(pointer, "발동은 객체다");
            }
            firings.add(read(item, pointer));
        }
        return firings;
    }

    private static Firing read(JsonObject item, String pointer) throws Rejection {
        String firingId = Fields.text(item, "firing_id").filter(text -> FIRING_ID.matcher(text).matches())
                .orElseThrow(() -> Rejection.badRequest(pointer + "/firing_id", "1~64자의 보이는 ASCII다"));
        Kind kind = switch (Fields.text(item, "kind").orElse("")) {
            case "fire" -> Kind.FIRE;
            case "update" -> Kind.UPDATE;
            case "clear" -> Kind.CLEAR;
            default -> throw Rejection.badRequest(pointer + "/kind", "fire·update·clear 중 하나다");
        };
        String ruleId = Fields.text(item, "rule_id").filter(text -> BuiltinRules.RULE_ID.matcher(text).matches())
                .orElseThrow(() -> Rejection.badRequest(pointer + "/rule_id", "룰 ID 모양이 틀렸다"));
        int ruleVersion = Fields.integer(item, "rule_version").filter(v -> v >= 1 && v <= Integer.MAX_VALUE)
                .map(Long::intValue).orElseThrow(() -> Rejection.badRequest(pointer + "/rule_version", "1 이상이다"));
        long tenantId = Fields.integer(item, "tenant_id").filter(v -> v >= 0 && v <= MAX_TENANT)
                .orElseThrow(() -> Rejection.badRequest(pointer + "/tenant_id", "0~4294967295다"));
        OptionalLong siteId = OptionalLong.empty();
        if (Fields.present(item, "site_id")) {
            long site = Fields.integer(item, "site_id").filter(v -> v >= 0 && v <= MAX_TENANT)
                    .orElseThrow(() -> Rejection.badRequest(pointer + "/site_id", "0~4294967295다"));
            siteId = OptionalLong.of(site);
        }
        String scopeId = Fields.text(item, "scope_id").filter(text -> text.length() <= 128).map(text -> storable(text, 128))
                .orElseThrow(() -> Rejection.badRequest(pointer + "/scope_id", "128자까지의 문자열이다"));
        List<GroupValue> groupValues = groupValues(item, pointer);
        long count = Fields.integer(item, "count").filter(v -> v >= 0)
                .orElseThrow(() -> Rejection.badRequest(pointer + "/count", "0 이상의 정수다"));
        Instant first = time(item, "first_recv_time", pointer);
        Instant last = time(item, "last_recv_time", pointer);
        Instant evaluated = time(item, "evaluated_at", pointer);
        boolean late = Fields.bool(item, "late").orElse(false);
        Optional<String> memo = Fields.text(item, "memo").map(text -> storable(text, 512));
        return new Firing(firingId, kind, ruleId, ruleVersion, tenantId, siteId, scopeId, groupValues, count, first,
                last, evaluated, late, memo, Optional.empty());
    }

    private static List<GroupValue> groupValues(JsonObject item, String pointer) throws Rejection {
        JsonArray array = Fields.array(item, "group_values")
                .orElseThrow(() -> Rejection.badRequest(pointer + "/group_values", "배열이다"));
        if (array.size() > MAX_GROUP_VALUES) {
            throw Rejection.badRequest(pointer + "/group_values", "4개까지다");
        }
        List<GroupValue> values = new ArrayList<>(array.size());
        for (int i = 0; i < array.size(); i++) {
            String at = pointer + "/group_values/" + i;
            if (!(array.get(i) instanceof JsonObject value)) {
                throw Rejection.badRequest(at, "객체다");
            }
            String field = Fields.text(value, "field").filter(text -> text.length() <= 128
                    && FIELD_NAME.matcher(text).matches())
                    .orElseThrow(() -> Rejection.badRequest(at + "/field", "필드 이름 모양이 틀렸다"));
            String text = Fields.text(value, "value").orElseThrow(() -> Rejection.badRequest(at + "/value", "문자열이다"));
            values.add(new GroupValue(field, storable(text, MAX_GROUP_VALUE_CHARS)));
        }
        return values;
    }

    /**
     * 저장할 수 있는 글자로: 상한에서 자르고 NUL은 대체 문자(U+FFFD)로 바꾼다. 로그에서 온 값이라 NUL이 섞일 수 있는데
     * PostgreSQL text는 NUL을 받지 않는다 — 그대로 두면 그 묶음 전체가 저장 실패(503)로 끝없이 다시 온다.
     */
    static String storable(String text, int maxChars) {
        String cut = text.length() > maxChars ? text.substring(0, maxChars) : text;
        return cut.indexOf('\u0000') < 0 ? cut : cut.replace('\u0000', '�');
    }

    private static Instant time(JsonObject item, String name, String pointer) throws Rejection {
        String text = Fields.text(item, name)
                .orElseThrow(() -> Rejection.badRequest(pointer + "/" + name, "RFC 3339 시각이다"));
        try {
            return OffsetDateTime.parse(text).toInstant();
        } catch (DateTimeParseException e) {
            throw Rejection.badRequest(pointer + "/" + name, "RFC 3339 시각이다");
        }
    }
}
