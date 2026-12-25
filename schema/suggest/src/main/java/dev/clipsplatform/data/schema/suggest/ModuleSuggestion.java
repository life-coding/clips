package dev.clipsplatform.data.schema.suggest;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * 모듈 하나에 대한 제안: 카테고리·OCSF 분류와 칸별 제안 (작업 A7 산출물 1).
 *
 * @param moduleKey          모듈 키
 * @param category           카테고리 후보(categories.json의 이름). 근거가 없으면 비어 있다 — 그때는 공통 필드만 제안한다
 * @param categoryConfidence 카테고리 후보의 확신도
 * @param categoryScores     카테고리별 점수(규칙 이름·로그 이름 키워드 + 칸 표). 점수 높은 순, 같으면 categories.json 순서
 * @param classUid           OCSF class_uid 후보. 카테고리가 없으면 비어 있다
 * @param activityId         activity_id 후보(고정값). 클래스가 없으면 비어 있다
 * @param classEvidence      카테고리·클래스·활동을 고른 근거
 * @param fields             칸별 제안. 칸 순서대로
 */
public record ModuleSuggestion(
        String moduleKey,
        Optional<String> category,
        Confidence categoryConfidence,
        Map<String, Integer> categoryScores,
        Optional<Integer> classUid,
        Optional<Integer> activityId,
        List<String> classEvidence,
        List<FieldSuggestion> fields) {

    public ModuleSuggestion {
        // 순서가 보고서 순서다. Map.copyOf는 순서를 버리므로 LinkedHashMap으로 감싼다(결정성).
        categoryScores = java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(categoryScores));
        classEvidence = List.copyOf(classEvidence);
        fields = List.copyOf(fields);
    }
}
