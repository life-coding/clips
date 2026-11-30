package dev.clipsplatform.architecture.fixture.app.other;

import dev.clipsplatform.architecture.fixture.app.visibility.VisibilitySearchApi;

/** 규칙 위반 fixture: 같은 계층의 다른 제품 앱에 직접 의존한다. */
public final class OtherApp {

    private final VisibilitySearchApi searchApi;

    public OtherApp(VisibilitySearchApi searchApi) {
        this.searchApi = searchApi;
    }

    public String describe() {
        return searchApi.name();
    }
}
