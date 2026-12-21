package dev.clipsplatform.data.alerting;

// 알람의 근거 범위(대상 + 묶음 키 값)를 IR 조건으로 만든다 (작업 H34 — S30 AlertCautions에서 옮겼다). 근거 구간 필터(AlertEvidence)와
// 주의 문장(AlertCaution)이 같은 함수를 쓴다. 묶음 키 값은 문자열로 저장되지만 질의 검증은 필드 타입과 맞는 리터럴만 받는다
// (spec/ir/README.md §4.3) — ip 필드에 string 리터럴을 넣으면 거절돼 근거 로그가 비었다(#342).

import dev.clipsplatform.data.query.ir.LiteralType;
import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/** 필드 타입에 맞춘 조건 만들기. 상태가 없고(주입받은 함수만 든다) 스레드 안전하다. */
final class TypedConditions {

    /** 필드 이름 → 리터럴 타입. 구현은 스레드 안전해야 한다(상세 요청 스레드·발동 받기가 함께 부른다). */
    @FunctionalInterface
    interface FieldTypes {
        Optional<LiteralType> literalOf(String field);
    }

    private final FieldTypes types;

    TypedConditions(FieldTypes types) {
        this.types = types;
    }

    /** 대상 종류의 IR 필드(realtime-alerting.md "대상·키"). {@code tenant}는 필드가 없다. */
    static Optional<String> scopeField(String scopeType) {
        return switch (scopeType) {
            case "device" -> Optional.of("device_id");
            case "site" -> Optional.of("site_id");
            default -> Optional.empty();
        };
    }

    /**
     * 근거 범위의 조건 목록: 대상(장비·사이트) {@code eq} + 묶음 키 값 {@code eq}, 이 순서.
     *
     * @return 조건들(비어 있을 수 있다 — 테넌트 대상·묶음 키 없음). 한 값이라도 타입을 모르거나 그 타입으로 읽히지 않으면 빈 값
     */
    Optional<List<Json>> scope(String scopeType, String scopeId, List<Firing.GroupValue> groupValues) {
        List<Json> nodes = new ArrayList<>();
        Optional<String> field = scopeField(scopeType);
        if (field.isPresent()) {
            Optional<JsonObject> eq = eq(field.get(), scopeId);
            if (eq.isEmpty()) {
                return Optional.empty();
            }
            nodes.add(eq.get());
        }
        for (Firing.GroupValue value : groupValues) {
            Optional<JsonObject> eq = eq(value.field(), value.value());
            if (eq.isEmpty()) {
                return Optional.empty();
            }
            nodes.add(eq.get());
        }
        return Optional.of(nodes);
    }

    /** {@code field eq text}를 필드 타입의 리터럴로. 타입을 모르거나 읽히지 않으면 빈 값. */
    Optional<JsonObject> eq(String field, String text) {
        return types.literalOf(field).flatMap(type -> literal(type, text)).map(literal -> eqNode(field, literal));
    }

    /**
     * H34 전에 저장된 근거 필터를 읽을 때 고친다: 필드 타입이 문자열이 아닌데 string 리터럴을 든 {@code eq}를 그 타입의 리터럴로.
     * 옛 저장 모양(룰 filter 하나, 또는 {@code and}[룰 filter, 묶음 키 eq…])의 맨 위와 그 바로 아래만 본다 — 룰 filter 안쪽은
     * 저장 때 검증돼 이미 맞다. 고칠 수 없는 값은 그대로 둔다(질의가 거절해 화면이 실패를 알린다 — 엉뚱한 값으로 바꾸지 않는다).
     *
     * @return 고친 필터. 고칠 것이 없으면 같은 객체
     */
    JsonObject repair(JsonObject filter) {
        if (Fields.text(filter, "op").filter("and"::equals).isPresent()) {
            Optional<JsonArray> nodes = Fields.array(filter, "nodes");
            if (nodes.isEmpty()) {
                return filter;
            }
            List<Json> repaired = new ArrayList<>(nodes.get().size());
            boolean changed = false;
            for (Json node : nodes.get().items()) {
                Json fixed = node instanceof JsonObject object ? repairEq(object) : node;
                changed |= fixed != node;
                repaired.add(fixed);
            }
            if (!changed) {
                return filter;
            }
            JsonObject.Builder out = JsonObject.builder();
            for (Map.Entry<String, Json> member : filter.members().entrySet()) {
                out.put(member.getKey(), "nodes".equals(member.getKey()) ? JsonArray.of(repaired) : member.getValue());
            }
            return out.build();
        }
        return repairEq(filter);
    }

    private JsonObject repairEq(JsonObject node) {
        Optional<String> field = Fields.text(node, "field");
        Optional<JsonObject> value = Fields.object(node, "value");
        if (Fields.text(node, "op").filter("eq"::equals).isEmpty() || field.isEmpty() || value.isEmpty()
                || Fields.text(value.get(), "type").filter("string"::equals).isEmpty()
                || !(value.get().find("value").orElse(null) instanceof JsonString text)) {
            return node;
        }
        Optional<LiteralType> type = types.literalOf(field.get());
        if (type.isEmpty() || type.get() == LiteralType.STRING) {
            return node;
        }
        return literal(type.get(), text.value()).map(literal -> eqNode(field.get(), literal)).orElse(node);
    }

    private static JsonObject eqNode(String field, JsonObject literal) {
        return JsonObject.builder().put("op", "eq").put("field", field).put("value", literal).build();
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
            // 필드 타입과 맞지 않는 저장 값 — 조건을 만들지 않는다. 값은 찍지 않는다(coding-rules §3.5).
            return Optional.empty();
        }
        return Optional.of(literal.build());
    }
}
