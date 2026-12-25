package dev.clipsplatform.data.schema.suggest;

import dev.clipsplatform.data.schema.suggest.content.StandardType;

import java.util.List;
import java.util.Optional;

/**
 * 칸 하나에 대한 제안 (작업 A7 산출물 1). 확정이 아니다 — 사람이 검토한 뒤 {@code schema/model/mappings/}로 옮긴다.
 *
 * @param column       원천 칸 번호
 * @param name         원천 칸 이름(매핑의 {@code from})
 * @param sourceType   칸의 표준 타입. 모르면 비어 있다
 * @param disposition  승격·경로만 매핑·unmapped (ADR-0011 §5)
 * @param target       {@link Disposition#PROMOTE}일 때 대상 공통·카테고리 필드 이름
 * @param targetType   대상 필드의 표준 타입
 * @param targetLayer  {@code common} | {@code category} | 빈 문자열(승격 아님)
 * @param ocsfPath     OCSF 경로. 승격이면 대상 필드의 경로, 경로만 매핑이면 규칙이 고른 경로(스냅샷으로 검사함),
 *                     unmapped면 {@code unmapped.<이름>}. 대상 필드에 경로가 없으면 빈 문자열
 * @param transform    {@code copy} | {@code dict} | {@code time}. 승격이 아니면 빈 문자열
 * @param timeFormat   {@code time} 변환의 형식 후보(transforms.json의 formats). 모르면 빈 문자열
 * @param confidence   확신도
 * @param evidence     근거. 사람이 읽는 문장이고 판단 순서대로다
 * @param typeMismatch 칸 타입과 대상 타입이 어긋나면 그 설명
 * @param parserHeader 파서가 모듈 선택·장비 식별에 쓰는 헤더 칸인가. 그렇다면 승격 후보로 보지 않는다
 */
public record FieldSuggestion(
        int column,
        String name,
        Optional<StandardType> sourceType,
        Disposition disposition,
        Optional<String> target,
        Optional<StandardType> targetType,
        String targetLayer,
        String ocsfPath,
        String transform,
        String timeFormat,
        Confidence confidence,
        List<String> evidence,
        Optional<String> typeMismatch,
        boolean parserHeader) {

    public FieldSuggestion {
        evidence = List.copyOf(evidence);
    }
}
