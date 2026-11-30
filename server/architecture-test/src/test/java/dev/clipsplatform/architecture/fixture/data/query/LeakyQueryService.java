package dev.clipsplatform.architecture.fixture.data.query;

import dev.clipsplatform.architecture.fixture.app.visibility.VisibilitySearchApi;

/** 규칙 위반 fixture: 데이터 플랫폼 계층이 위쪽 제품 앱 계층에 의존한다. */
public final class LeakyQueryService {

    private final VisibilitySearchApi searchApi;

    public LeakyQueryService(VisibilitySearchApi searchApi) {
        this.searchApi = searchApi;
    }

    public String describe() {
        return searchApi.name();
    }
}
