package dev.clipsplatform.data.query.saved;

import java.util.Objects;

/**
 * 저장된 검색 API를 부른 사람. 조립(bootstrap)이 세션의 주체에서 만든다 — 본문에서 받지 않는다(ADR-0002).
 *
 * @param userId 계정 ID(주인 판단)
 * @param displayName 표시 이름(목록의 "만든 사람")
 * @param canShare 공유 검색을 만들·바꿀 수 있다 = 권한 집합에 {@code change}가 있다(읽기 관리자는 거짓, J42)
 */
public record SavedSearchActor(String userId, String displayName, boolean canShare) {

    public SavedSearchActor {
        Objects.requireNonNull(userId, "userId");
        Objects.requireNonNull(displayName, "displayName");
        if (userId.isEmpty()) {
            throw new IllegalArgumentException("userId가 비었다");
        }
    }
}
