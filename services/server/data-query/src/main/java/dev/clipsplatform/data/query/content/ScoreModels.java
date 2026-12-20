package dev.clipsplatform.data.query.content;

// 위험 점수 모델 풀기 (작업 H17). 규칙: spec/content/README.md §4.23, 계약: spec/openapi/content.yaml Widget.viz 설명(S11).
// 위젯 viz.score는 항목의 값을 어디서 읽는지만 적고, 몇 점인지(가중치)는 constants.json scores.<model>에만 있다(SC2-R5 —
// 운영하며 상수 파일만 고친다). 화면은 상수 파일을 모르므로 server가 펼칠 때 항목마다 label·tiers 또는 per·max_points·min을
// 넣고 score.max를 둔다(§4.12 derive where 상수 풀기와 같은 방식).
//
// 숨는 항목(§4.23 "DDoS 장비가 없으면 DDoS 관여는 빠진다")은 테넌트 장비 대장에 기대므로 요청마다 뺀다(hide). 모델 풀기는
// 테넌트와 무관해 만들 때 한 번 한다. 이 클래스에는 장비 유형·항목 이름이 없다(ADR-0009) — 이름은 모두 콘텐츠에서 온다.

import static dev.clipsplatform.data.query.content.ContentJson.array;
import static dev.clipsplatform.data.query.content.ContentJson.object;
import static dev.clipsplatform.data.query.content.ContentJson.optionalNumber;
import static dev.clipsplatform.data.query.content.ContentJson.text;
import static dev.clipsplatform.data.query.content.ContentJson.texts;
import static dev.clipsplatform.data.query.content.ContentJson.with;

import dev.clipsplatform.data.query.json.Json;
import dev.clipsplatform.data.query.json.JsonArray;
import dev.clipsplatform.data.query.json.JsonNumber;
import dev.clipsplatform.data.query.json.JsonObject;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/** 점수 모델 풀기. 만든 뒤 불변이라 스레드 안전하다. */
final class ScoreModels {

    /** constants.schema.json {@code ScoreModel.max} 기본값(SC2-R5 — 0~100 정수 점수). */
    static final long DEFAULT_MAX = 100;

    /** constants.schema.json {@code ScoreFactorRule.min} 기본값 — 값이 1보다 작으면 0점. */
    static final long DEFAULT_MIN = 1;

    /** widget.schema.json {@code Score.factors.maxItems}. */
    private static final int MAX_FACTORS = 8;

    private final Map<String, JsonObject> models;

    /** @param models 묶음의 {@code scores}(모델 이름 → 원천 객체) */
    ScoreModels(Map<String, JsonObject> models) {
        this.models = Map.copyOf(models);
    }

    /**
     * 모델을 푼 viz.
     *
     * @param viz 위젯 {@code viz} 원천
     * @param factorTypes 항목의 {@code device_types}(장비 유형 이름) → 코드. 사전에 없는 이름이면 기동 실패를 던진다
     * @return {@code score}가 없으면 viz 그대로·숨김 규칙 없음
     * @throws IllegalStateException 모델이 없다, 항목이 모델에 없다, 모델 항목의 규칙 모양이 다르다(tiers 하나 또는
     *     per + max_points)
     */
    Resolved resolve(JsonObject viz, Function<String, Long> factorTypes, String where) {
        Optional<JsonObject> score = viz.find("score").filter(JsonObject.class::isInstance).map(JsonObject.class::cast);
        if (score.isEmpty()) {
            return new Resolved(viz, List.of());
        }
        String scoreWhere = where + ".viz.score";
        String name = text(score.get(), "model", scoreWhere);
        JsonObject model = models.get(name);
        if (model == null) {
            // V23. 가중치가 없으면 점수 뜻이 없다 — 0점 표를 조용히 그리지 않는다. 생성기가 scores를 묶기 전(A17b)에
            // 점수 위젯을 넣으면 여기서 막힌다.
            throw new IllegalStateException(scoreWhere + ": constants.json scores에 없는 점수 모델 " + name);
        }
        JsonObject rules = object(model.find("factors").orElse(null), "점수 모델 " + name + ".factors");
        List<Json> sourceFactors = array(score.get(), "factors", scoreWhere);
        if (sourceFactors.isEmpty() || sourceFactors.size() > MAX_FACTORS) {
            throw new IllegalStateException(scoreWhere + ": 항목 수가 1~" + MAX_FACTORS + "가 아니다");
        }
        List<Json> factors = new ArrayList<>();
        List<Set<Long>> hiding = new ArrayList<>();
        for (Json json : sourceFactors) {
            JsonObject factor = object(json, scoreWhere + ".factors");
            String factorName = text(factor, "factor", scoreWhere + ".factors");
            JsonObject rule = rules.find(factorName).filter(JsonObject.class::isInstance).map(JsonObject.class::cast)
                    .orElseThrow(() -> new IllegalStateException(
                            scoreWhere + ": 점수 모델 " + name + "에 없는 항목 " + factorName));
            factors.add(resolveFactor(factor, rule, name + "." + factorName));
            List<Long> codes = new ArrayList<>();
            for (String type : texts(factor, "device_types", scoreWhere + ".factors." + factorName)) {
                codes.add(factorTypes.apply(type));
            }
            hiding.add(Set.copyOf(codes));
        }
        long max = optionalNumber(model, "max").orElse(DEFAULT_MAX);
        JsonObject resolved = with(with(score.get(), "max", Json.of(max)), "factors", JsonArray.of(factors));
        boolean anyHiding = hiding.stream().anyMatch(codes -> !codes.isEmpty());
        return new Resolved(with(viz, "score", resolved), anyHiding ? List.copyOf(hiding) : List.of());
    }

    /** 항목 하나 = 위젯 항목(값을 읽는 곳) + 모델 규칙(label, tiers 또는 per·max_points·min). */
    private static JsonObject resolveFactor(JsonObject factor, JsonObject rule, String what) {
        Map<String, Json> out = new LinkedHashMap<>(factor.members());
        out.put("label", Json.of(text(rule, "label", "점수 모델 " + what)));
        boolean tiers = rule.has("tiers");
        boolean per = rule.has("per") && rule.has("max_points");
        if (tiers == per) {
            // constants.schema.json ScoreFactorRule oneOf. 둘 다 있거나 둘 다 없으면 화면이 계산을 고를 수 없다.
            throw new IllegalStateException("점수 모델 " + what + ": tiers 또는 per + max_points 중 하나여야 한다");
        }
        if (tiers) {
            out.put("tiers", rule.find("tiers").orElseThrow());
        } else {
            out.put("per", rule.find("per").orElseThrow());
            out.put("max_points", rule.find("max_points").orElseThrow());
            out.put("min", rule.find("min").filter(JsonNumber.class::isInstance).orElse(Json.of(DEFAULT_MIN)));
        }
        return new JsonObject(out);
    }

    /**
     * 모델을 푼 viz와 숨김 규칙.
     *
     * @param factorTypes 항목마다(순서 = {@code score.factors}) 그 항목이 뜻을 갖는 장비 유형 코드. 빈 집합 = 늘 보인다.
     *     어느 항목도 장비 유형이 없으면 빈 목록
     */
    record Resolved(JsonObject viz, List<Set<Long>> factorTypes) {

        /**
         * 테넌트에 맞춘 viz: 항목의 장비 유형이 하나도 등록되지 않았으면 그 항목을 뺀다(§4.23). 대장을 모르면(빈 값) 빼지
         * 않는다 — "모른다"는 "없다"가 아니다(화면 enabled와 같은 방침).
         */
        JsonObject forTenant(Optional<Set<Long>> registered) {
            if (factorTypes.isEmpty() || registered.isEmpty()) {
                return viz;
            }
            JsonObject score = (JsonObject) viz.find("score").orElseThrow();
            List<Json> factors = ((JsonArray) score.find("factors").orElseThrow()).items();
            List<Json> kept = new ArrayList<>();
            for (int i = 0; i < factors.size(); i++) {
                Set<Long> types = factorTypes.get(i);
                if (types.isEmpty() || types.stream().anyMatch(registered.get()::contains)) {
                    kept.add(factors.get(i));
                }
            }
            if (kept.size() == factors.size()) {
                return viz;
            }
            return with(viz, "score", with(score, "factors", JsonArray.of(kept)));
        }
    }
}
