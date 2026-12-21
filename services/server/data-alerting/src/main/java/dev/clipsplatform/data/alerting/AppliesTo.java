package dev.clipsplatform.data.alerting;

// 룰의 장비 유형(applies_to) → 코드 (작업 H35). 실시간 룰 스냅샷(device_type_codes), 주기 룰·미리보기 질의, 근거 구간 필터가 이 한 곳에서
// 같은 범위를 얻는다 — 센 건수와 근거가 어긋나지 않게(alerting.yaml info "주기 룰 실행" 장비 유형 행, AlertEvidence).
// 장비 유형별 지식은 코드표(DeviceTypeCodes — 콘텐츠·data.device_type)에만 있다. 여기서 이름으로 분기하지 않는다(ADR-0009).

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonObject;
import dev.clipsplatform.data.query.json.JsonString;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * 풀린 장비 유형 범위. 불변이다.
 *
 * @param codes 장비 유형 코드(룰에 적힌 순서). 빈 값이면 모든 장비({@code "*"})
 */
record AppliesTo(Optional<List<Long>> codes) {

    /** 모든 장비. */
    static final AppliesTo ALL = new AppliesTo(Optional.empty());

    AppliesTo {
        codes = codes.map(List::copyOf);
    }

    /**
     * 룰의 {@code applies_to}를 푼다.
     *
     * @return 빈 값이면 풀 수 없다 — 이름 하나라도 모르거나(코드표에 없다·폐기됐다) 모양이 틀렸다. 이 룰은 어디서도 평가하지 않는다:
     *     모르는 이름을 빼고 세면 룰 뜻이 바뀌고, 전부 빠지면 "모든 장비"가 된다
     * @throws AlertingStorageException 코드표를 읽을 수 없다(사용자 정의 유형은 DB에 있다)
     */
    static Optional<AppliesTo> resolve(RuleDefinition rule, DeviceTypeCodes deviceTypes) {
        if (!(rule.appliesTo() instanceof JsonArray names)) {
            // "*" — 룰 저장 때 검증했다(alert-rule.schema.json AppliesTo). 배열이 아니면 모든 장비다.
            return Optional.of(ALL);
        }
        if (names.size() == 0) {
            return Optional.empty();
        }
        List<Long> resolved = new ArrayList<>(names.size());
        for (Json name : names.items()) {
            if (!(name instanceof JsonString text)) {
                return Optional.empty();
            }
            OptionalLong code = deviceTypes.codeOf(text.value());
            // 0은 "미지정"이라 장비 유형 코드가 아니다(spec/journal/record.proto device_type).
            if (code.isEmpty() || code.getAsLong() < 1) {
                return Optional.empty();
            }
            resolved.add(code.getAsLong());
        }
        return Optional.of(new AppliesTo(Optional.of(resolved)));
    }

    /** 질의·근거 구간 필터 노드 {@code device_type in [코드…]}. 모든 장비면 빈 값. */
    Optional<JsonObject> filter() {
        return codes.map(list -> {
            List<Json> values = new ArrayList<>(list.size());
            for (long code : list) {
                values.add(JsonObject.builder().put("type", "int64").put("value", code).build());
            }
            return JsonObject.builder().put("op", "in").put("field", "device_type")
                    .put("values", JsonArray.of(values)).build();
        });
    }

    /** alerting.yaml RealtimeRule.device_type_codes: 코드 배열, 모든 장비면 {@code null}. */
    Json wireCodes() {
        return codes.<Json>map(list -> JsonArray.of(list.stream().map(code -> Json.of(code)).toList()))
                .orElse(Json.ofNull());
    }

    /** 룰 필터와 장비 유형 조건을 {@code and}로 묶는다. 둘 다 없으면 빈 값. */
    static Optional<Json> and(Optional<? extends Json> ruleFilter, AppliesTo appliesTo) {
        Optional<JsonObject> devices = appliesTo.filter();
        if (devices.isEmpty()) {
            return ruleFilter.map(Json.class::cast);
        }
        if (ruleFilter.isEmpty()) {
            return Optional.of(devices.get());
        }
        return Optional.of(JsonObject.builder().put("op", "and")
                .put("nodes", JsonArray.of(List.<Json>of(ruleFilter.get(), devices.get()))).build());
    }
}
