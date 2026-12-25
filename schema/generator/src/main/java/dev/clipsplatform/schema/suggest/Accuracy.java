package dev.clipsplatform.schema.suggest;

import dev.clipsplatform.data.schema.suggest.Disposition;
import dev.clipsplatform.data.schema.suggest.FieldSuggestion;
import dev.clipsplatform.data.schema.suggest.ModuleSuggestion;

import java.util.Optional;
import java.util.Set;

/**
 * 제안과 확정 매핑의 대조 결과 (작업 A7 산출물 3). 모듈 하나 또는 여러 모듈의 합이다.
 *
 * <p>칸 하나는 이렇게 센다. 확정 매핑에서 그 칸이 채우는 대상 집합을 T라 하면:
 * <ul>
 *   <li>일치: T가 비었고 도구도 승격하지 않았다, 또는 도구가 고른 대상이 T 안에 있다</li>
 *   <li>재현율(recall): T가 빈 칸이 아닌 것 중 도구가 T 안의 대상을 고른 비율 — 확정된 승격을 얼마나 찾았나</li>
 *   <li>정밀도(precision): 도구가 승격한 칸 중 대상이 T 안에 있는 비율 — 도구가 낸 승격이 얼마나 맞나</li>
 * </ul>
 * 펼치기(expand) 블록만 쓰는 칸은 세지 않는다(도구가 펼치기를 제안하지 않는다).
 *
 * @param modules        모듈 수
 * @param columns        대조한 칸 수
 * @param agree          일치한 칸 수
 * @param confirmedPromoted 확정 매핑이 승격한 칸 수
 * @param recalled       그중 도구가 맞힌 칸 수
 * @param toolPromoted   도구가 승격한 칸 수
 * @param toolCorrect    그중 맞은 칸 수
 * @param categoryMatch  카테고리가 같은 모듈 수
 * @param classMatch     class_uid가 같은 모듈 수
 * @param activityCompared activity_id가 고정값이라 대조한 모듈 수
 * @param activityMatch  그중 같은 모듈 수
 */
record Accuracy(int modules, int columns, int agree, int confirmedPromoted, int recalled, int toolPromoted,
                int toolCorrect, int categoryMatch, int classMatch, int activityCompared, int activityMatch) {

    static final Accuracy ZERO = new Accuracy(0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0);

    /** 모듈 하나를 대조한다. */
    static Accuracy of(ModuleSuggestion suggestion, ConfirmedMapping confirmed) {
        int columns = 0;
        int agree = 0;
        int confirmedPromoted = 0;
        int recalled = 0;
        int toolPromoted = 0;
        int toolCorrect = 0;
        for (FieldSuggestion field : suggestion.fields()) {
            Set<String> truth = confirmed.targetsByColumn().getOrDefault(field.name(), Set.of());
            if (truth.isEmpty() && confirmed.expandColumns().contains(field.name())) {
                continue;
            }
            columns++;
            Optional<String> chosen = field.disposition() == Disposition.PROMOTE ? field.target() : Optional.empty();
            boolean hit = chosen.map(truth::contains).orElse(false);
            if (truth.isEmpty() && chosen.isEmpty() || hit) {
                agree++;
            }
            if (!truth.isEmpty()) {
                confirmedPromoted++;
                recalled += hit ? 1 : 0;
            }
            if (chosen.isPresent()) {
                toolPromoted++;
                toolCorrect += hit ? 1 : 0;
            }
        }
        boolean categoryMatch = suggestion.category().map(confirmed.category()::equals).orElse(false);
        boolean classMatch = suggestion.classUid().map(uid -> uid == confirmed.classUid()).orElse(false);
        int activityCompared = confirmed.activityId().isPresent() ? 1 : 0;
        boolean activityMatch = confirmed.activityId().isPresent()
                && suggestion.activityId().equals(confirmed.activityId());
        return new Accuracy(1, columns, agree, confirmedPromoted, recalled, toolPromoted, toolCorrect,
                categoryMatch ? 1 : 0, classMatch ? 1 : 0, activityCompared, activityMatch ? 1 : 0);
    }

    Accuracy plus(Accuracy other) {
        return new Accuracy(modules + other.modules, columns + other.columns, agree + other.agree,
                confirmedPromoted + other.confirmedPromoted, recalled + other.recalled, toolPromoted + other.toolPromoted,
                toolCorrect + other.toolCorrect, categoryMatch + other.categoryMatch, classMatch + other.classMatch,
                activityCompared + other.activityCompared, activityMatch + other.activityMatch);
    }

    /** 비율을 백분율 소수 한 자리 문자열로. 분모가 0이면 "-". 정수 연산만 써서 플랫폼·로캘과 상관없이 같다. */
    static String percent(int numerator, int denominator) {
        if (denominator == 0) {
            return "-";
        }
        long tenths = (numerator * 1000L + denominator / 2) / denominator;
        return tenths / 10 + "." + tenths % 10 + "%";
    }
}
