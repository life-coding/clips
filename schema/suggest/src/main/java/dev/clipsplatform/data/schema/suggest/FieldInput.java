package dev.clipsplatform.data.schema.suggest;

import dev.clipsplatform.data.schema.suggest.content.StandardType;

import java.util.Optional;

/**
 * 제안 엔진에 넣는 칸 하나. 일괄 도구는 {@code log-schema.json}에서, 등록 화면은 샘플 로그에서 만든다.
 *
 * <p>생성자가 길이 상한({@link InputLimits})을 검사한다. 넘으면 {@link IllegalArgumentException}.
 *
 * @param column      칸 번호(0부터). 결과를 원천 칸과 잇는 데만 쓴다
 * @param name        모듈 안에서 겹치지 않는 칸 이름. 매핑의 {@code from}에 그대로 들어간다
 * @param section     원천의 section(예: {@code header}). 없으면 빈 문자열
 * @param displayName 사람이 읽는 이름. 없으면 빈 문자열
 * @param searchIndex 원천의 검색 색인 이름(예: {@code sip}). 이름과 다른 관례 이름이라 근거로 쓴다. 없으면 빈 문자열
 * @param sourceType  칸의 표준 타입. 모르면(화면의 샘플, 표준화 못 한 표기) 비어 있다 — 그때는 example 모양으로 본다
 * @param description 원천 설명. 없으면 빈 문자열
 * @param example     example 값 또는 샘플 값
 */
public record FieldInput(
        int column,
        String name,
        String section,
        String displayName,
        String searchIndex,
        Optional<StandardType> sourceType,
        String description,
        Optional<String> example) {

    public FieldInput {
        if (column < 0) {
            throw new IllegalArgumentException("칸 번호가 음수다: " + column);
        }
        InputLimits.requireName(name, "칸 이름");
        if (name.isEmpty()) {
            throw new IllegalArgumentException("칸 이름이 비어 있다(칸 " + column + ")");
        }
        InputLimits.requireName(section, "section");
        InputLimits.requireText(displayName, "displayName");
        InputLimits.requireName(searchIndex, "searchIndex");
        InputLimits.requireText(description, "description");
        if (sourceType == null || example == null) {
            throw new IllegalArgumentException("sourceType·example은 null이 아니라 Optional.empty()로 준다");
        }
        example.ifPresent(value -> InputLimits.requireText(value, "example"));
    }
}
