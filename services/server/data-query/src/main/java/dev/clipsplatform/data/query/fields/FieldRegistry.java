package dev.clipsplatform.data.query.fields;

import java.util.List;
import java.util.Optional;

/**
 * 검색에 쓸 수 있는 필드 목록. IR 좌변의 이름이 유효한지 판단하는 유일한 출처다
 * (spec/ir/README.md §6: 필드 이름은 A 흐름이 소유한다).
 *
 * <p>구현은 <b>스레드 안전해야 한다.</b> 여러 요청이 동시에 읽는다.
 *
 * <p>검색 조건 검증({@code QueryValidator})과 {@code GET /api/v1/logs/fields}가 같은 목록을 본다.
 * 둘이 다른 것을 보면 화면이 제안한 필드를 서버가 거절하는 일이 생긴다.
 */
public interface FieldRegistry {

    /**
     * 이름 또는 별칭으로 찾는다.
     *
     * @param nameOrAlias 필드 이름 또는 장비 고유 별칭
     * @return 없으면 빈 값. {@code null}을 돌려주지 않는다
     */
    Optional<FieldDefinition> find(String nameOrAlias);

    /** 모든 필드. 이름 순이다. */
    List<FieldDefinition> all();

    /**
     * 이 목록을 만든 콘텐츠(스키마 레지스트리) 버전.
     *
     * <p>Journal 레코드의 {@code schema_version}과 같은 값 공간이다. 모르면 빈 값이고, 그것은 0과 다르다
     * (spec/openapi/common.yaml §6).
     */
    Optional<Integer> schemaVersion();

    /**
     * 범위 필터 값을 푼다. 해석은 <b>사전 데이터로만</b> 한다(장비 이름·모듈 키를 코드에 쓰지 않는다, ADR-0009).
     *
     * <p>여러 값을 주면 교집합이다({@link FieldScope}).
     *
     * @param category 카테고리 이름
     * @param deviceType 장비 유형 코드. 그 유형이 내는 모듈들의 합집합으로 푼다
     * @param moduleId 모듈 코드
     * @return 아무 값도 없으면 {@link FieldScope#everything()}
     * @throws FieldScopeException 사전에 없는 값이거나, 사전에는 있지만 필드 매핑이 없는 값이다
     */
    FieldScope scope(Optional<String> category, Optional<Long> deviceType, Optional<Long> moduleId)
            throws FieldScopeException;
}
