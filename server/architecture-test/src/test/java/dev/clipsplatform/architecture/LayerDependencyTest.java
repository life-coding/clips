package dev.clipsplatform.architecture;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * server 모듈의 계층 의존 규칙 (ADR-0001, docs/target-architecture.md §2.2).
 *
 * <p>규칙 정의는 {@link ArchitectureRules}에 있고, 규칙이 실제로 위반을 잡는지는
 * {@link ArchitectureRulesSelfTest}에서 검사한다.
 */
class LayerDependencyTest {

    @Test
    @DisplayName("계층 의존은 app → data → device → platform 방향만 허용한다")
    void layerDependenciesPointDownwardsOnly() {
        ArchitectureRules.layerDependenciesPointDownwards(ArchitectureConventions.PACKAGE_ROOT)
                .check(ArchitectureConventions.productionClasses());
    }

    @Test
    @DisplayName("같은 계층의 제품 앱끼리는 직접 의존하지 않는다")
    void productAppsDoNotDependOnEachOther() {
        ArchitectureRules.productAppsDoNotDependOnEachOther(ArchitectureConventions.PACKAGE_ROOT)
                .check(ArchitectureConventions.productionClasses());
    }
}
