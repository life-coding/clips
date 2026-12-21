package dev.clipsplatform.data.alerting;

// 알람 상세의 주의 문장 (core-flow CF-D13 "주의 상자", 작업 S30). 계산 규칙은 alerting.yaml `AlertCaution`, 무엇을 셀지는 룰 콘텐츠
// `caution`(alert-rule.schema.json `Caution`)이다 — 장비 지식은 콘텐츠의 필드·값에만 있고 여기는 세기만 한다(ADR-0009).
//
// 근거 범위(같은 기간·대상·묶음 키 값)에서 룰 filter 대신 caution.filter로 센다. 주의 상자는 덧붙이는 정보라 질의 경로가 알리는 실패
// (QueryException — 거절·시간 초과·실행 실패)와 모르는 필드·질의 경로 없음은 상세를 막지 않고 빈 칸(null)이다. 그 밖의 예외는 버그라 삼키지 않는다.

import dev.clipsplatform.data.query.QueryException;
import dev.clipsplatform.data.query.ir.CountQuery;
import dev.clipsplatform.data.query.ir.IrReader;
import dev.clipsplatform.data.query.ir.LiteralType;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import java.text.NumberFormat;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/** 주의 문장 계산기. 상태가 없고(주입받은 함수만 든다) 스레드 안전하다 — 상세 요청 스레드 여럿이 함께 부른다. */
final class AlertCautions {

    private static final System.Logger LOG = System.getLogger(AlertCautions.class.getName());

    /** 문구 틀의 자리표시(alert-rule.schema.json {@code Caution.text}). */
    static final String COUNT_PLACEHOLDER = "{count}";

    /** 세는 기간 상한(alerting.yaml AlertCaution #2): 오래 열린 알람이 상세마다 큰 질의를 내지 않게 끝에서 7일만 센다. */
    static final Duration MAX_RANGE = Duration.ofDays(7);

    /** 질의 하나의 시간 상한(alerting.yaml AlertCaution #3). 상세 응답을 기다리게 하는 길이라 짧게 둔다. */
    static final Duration TIMEOUT = Duration.ofSeconds(2);

    /** 채운 문장 길이 상한(alerting.yaml AlertCaution.text maxLength). 틀 160자 + 숫자라 넘지 않지만 계약을 지킨다. */
    static final int TEXT_MAX = 256;

    /** 테넌트 건수 질의(조립이 QueryExecutor로 잇는다 — 테넌트 주입은 그쪽의 유일한 지점이 한다, ADR-0002). */
    @FunctionalInterface
    interface Counter {
        long count(long tenantId, CountQuery query, Duration timeout) throws QueryException;
    }

    /** 필드 이름 → 리터럴 타입. 묶음 키 값은 문자열로 저장돼 있어 IR 리터럴로 되돌릴 때 필드 타입이 필요하다(IR README §4.3). */
    @FunctionalInterface
    interface FieldTypes {
        Optional<LiteralType> literalOf(String field);
    }

    /**
     * 알람 하나의 근거 범위.
     *
     * @param tenantId 테넌트
     * @param scopeType 대상 종류({@code device}·{@code site}면 그 칸으로 거른다)
     * @param scopeId 대상 값
     * @param groupValues 묶음 키 값
     * @param from 근거 구간 시작(포함, 수신 시각)
     * @param to 근거 구간 끝(제외)
     */
    record Scope(long tenantId, String scopeType, String scopeId, List<Firing.GroupValue> groupValues, Instant from,
            Instant to) {

        Scope {
            groupValues = List.copyOf(groupValues);
        }
    }

    private final Counter counter;
    private final FieldTypes types;

    AlertCautions(Counter counter, FieldTypes types) {
        this.counter = counter;
        this.types = types;
    }

    /**
     * 주의 문장(alerting.yaml AlertCaution)을 센다. 예외를 던지지 않는다.
     *
     * @return {@code AlertCaution} 객체, 또는 보일 것이 없으면 JSON {@code null}(건수 미만·실패·시간 초과)
     */
    Json compute(RuleDefinition.Caution caution, Scope scope) {
        Instant from = scope.from();
        if (Duration.between(from, scope.to()).compareTo(MAX_RANGE) > 0) {
            from = scope.to().minus(MAX_RANGE);
        }
        Optional<JsonObject> filter = scopedFilter(caution.filter(), scope);
        if (filter.isEmpty()) {
            return Json.ofNull();
        }
        JsonObject timeRange = JsonObject.builder().put("field", "recv_time").put("from", from.toString())
                .put("to", scope.to().toString()).build();
        long count;
        try {
            CountQuery query = IrReader.readSearchQuery(JsonObject.builder().put("version", "v0")
                    .put("time_range", timeRange)
                    .put("filter", filter.get()).build(), "").toCountQuery();
            count = counter.count(scope.tenantId(), query, TIMEOUT);
        } catch (QueryException e) {
            // IrException(모양 오류)도 여기로 온다 — 콘텐츠는 생성기가 봤지만 판이 바뀌었을 수 있다.
            // 주의 상자는 덧붙이는 정보다 — 상세는 그대로 주고 빈 칸으로 둔다(alerting.yaml AlertCaution #3).
            // 값(IP 등)이 든 질의 본문은 찍지 않는다(coding-rules §3.5). 문제 종류만 남긴다.
            LOG.log(System.Logger.Level.DEBUG, "주의 문장 계산 실패 — 빈 칸으로 둔다: {0}", e.problemType());
            return Json.ofNull();
        }
        if (count < caution.countGte()) {
            return Json.ofNull();
        }
        String text = caution.text().replace(COUNT_PLACEHOLDER, NumberFormat.getIntegerInstance(Locale.ROOT).format(count));
        if (text.length() > TEXT_MAX) {
            text = text.substring(0, TEXT_MAX);
        }
        return JsonObject.builder().put("text", text).put("count", count).put("time_range", timeRange)
                .put("filter", filter.get()).build();
    }

    /**
     * 근거 범위의 조건: caution.filter + 대상(장비·사이트) + 묶음 키 값 {@code eq}. 룰 filter는 넣지 않는다(alerting.yaml AlertCaution #1).
     *
     * @return 조건. 묶음 키 필드의 타입을 모르거나 값이 그 타입으로 읽히지 않으면 빈 값 — 틀린 리터럴로 세면 엉뚱한 0이 나온다
     */
    Optional<JsonObject> scopedFilter(JsonObject cautionFilter, Scope scope) {
        List<Json> nodes = new ArrayList<>();
        nodes.add(cautionFilter);
        Optional<String> scopeField = switch (scope.scopeType()) {
            case "device" -> Optional.of("device_id");
            case "site" -> Optional.of("site_id");
            default -> Optional.empty();
        };
        if (scopeField.isPresent()) {
            Optional<JsonObject> eq = eq(scopeField.get(), scope.scopeId());
            if (eq.isEmpty()) {
                return Optional.empty();
            }
            nodes.add(eq.get());
        }
        for (Firing.GroupValue value : scope.groupValues()) {
            Optional<JsonObject> eq = eq(value.field(), value.value());
            if (eq.isEmpty()) {
                return Optional.empty();
            }
            nodes.add(eq.get());
        }
        return Optional.of(nodes.size() == 1 ? cautionFilter
                : JsonObject.builder().put("op", "and").put("nodes", JsonArray.of(nodes)).build());
    }

    private Optional<JsonObject> eq(String field, String text) {
        return types.literalOf(field).flatMap(type -> literal(type, text))
                .map(literal -> JsonObject.builder().put("op", "eq").put("field", field).put("value", literal).build());
    }

    /** 저장된 문자열 → IR 리터럴(spec/ir common.schema.json Literal). 읽히지 않으면 빈 값. */
    static Optional<JsonObject> literal(LiteralType type, String text) {
        JsonObject.Builder literal = JsonObject.builder().put("type", type.wireName());
        try {
            switch (type) {
                case STRING, IP, COUNTRY, TIMESTAMP -> literal.put("value", text);
                case INT64 -> literal.put("value", Long.parseLong(text));
                case DOUBLE -> {
                    double number = Double.parseDouble(text);
                    if (!Double.isFinite(number)) {
                        return Optional.empty();
                    }
                    literal.put("value", Json.of(number));
                }
                case BOOL -> {
                    if (!"true".equals(text) && !"false".equals(text)) {
                        return Optional.empty();
                    }
                    literal.put("value", Boolean.parseBoolean(text));
                }
                // 대역은 묶음 키 값이 될 수 없다(엔진도 아직 평가하지 않는다 — LiteralType.CIDR).
                case CIDR -> {
                    return Optional.empty();
                }
            }
        } catch (NumberFormatException e) {
            // 필드 타입과 맞지 않는 저장 값 — 세지 않는다(빈 칸). 값은 찍지 않는다.
            return Optional.empty();
        }
        return Optional.of(literal.build());
    }
}
