package dev.clipsplatform.data.query;

// 엔진이 원본 레코드를 저장하는 카테고리 (작업 H14). 콘텐츠의 requires "store.category.<카테고리>"
// (spec/content/README.md §4.5)를 판단한다.
//
// 왜 Capabilities에 넣지 않는가: Capabilities는 spec/interfaces/query-engine.md §5가 정한 계약이라 바꾸려면 spec PR이
// 먼저다. 이 값은 엔진 실행과 무관하고 콘텐츠 API만 보는 선택 정보라 구현 쪽 인터페이스로 둔다. 구현하지 않은
// 엔진(기준 구현, 원격 Lucene)은 "모른다"로 보고 위젯을 막지 않는다.

import java.util.Set;

/** {@link QueryEngine}이 선택적으로 구현한다. 만든 뒤 바뀌지 않는 값이어야 한다. */
public interface StoredCategories {

    /** 원본 테이블(또는 색인)이 있는 카테고리 이름. */
    Set<String> storedCategories();
}
