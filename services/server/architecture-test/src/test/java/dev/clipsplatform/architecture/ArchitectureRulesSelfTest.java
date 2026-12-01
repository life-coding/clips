package dev.clipsplatform.architecture;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import dev.clipsplatform.architecture.fixture.app.other.OtherApp;
import dev.clipsplatform.architecture.fixture.data.query.LeakyQueryService;
import dev.clipsplatform.architecture.fixture.nolayer.StrayClass;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * 규칙이 실제로 위반을 잡는지 검사한다.
 *
 * <p>server 모듈에 Java 소스가 아직 없어 {@link LayerDependencyTest}와 {@link PackageNamingTest}는
 * 검사할 클래스가 없는 상태로 통과한다. 그래서 같은 규칙을 일부러 규칙을 어기는 fixture 패키지에
 * 적용해 규칙이 살아 있는지 확인한다.
 */
class ArchitectureRulesSelfTest {

    /** fixture 패키지 루트. {@code <...>.fixture.nolayer}의 앞부분이다. */
    private static final String FIXTURE_ROOT = packageRootOfFixtures();

    /** fixture는 테스트 소스셋에 있으므로 테스트를 제외하지 않고 import한다. */
    private static final JavaClasses FIXTURE_CLASSES = new ClassFileImporter().importPackages(FIXTURE_ROOT);

    @Test
    @DisplayName("계층 규칙은 아래 계층이 위 계층에 의존하는 것을 잡는다")
    void layerRuleDetectsUpwardDependency() {
        String message = violationMessageOf(ArchitectureRules.layerDependenciesPointDownwards(FIXTURE_ROOT));
        assertTrue(message.contains(LeakyQueryService.class.getSimpleName()), message);
    }

    @Test
    @DisplayName("제품 앱 규칙은 앱끼리의 직접 의존을 잡는다")
    void appSliceRuleDetectsAppToAppDependency() {
        String message = violationMessageOf(ArchitectureRules.productAppsDoNotDependOnEachOther(FIXTURE_ROOT));
        assertTrue(message.contains(OtherApp.class.getSimpleName()), message);
    }

    @Test
    @DisplayName("패키지 이름 규칙은 계층이 없는 패키지를 잡는다")
    void namingRuleDetectsPackageWithoutLayer() {
        String message = violationMessageOf(ArchitectureRules.classesResideInConventionalPackages(FIXTURE_ROOT));
        assertTrue(message.contains(StrayClass.class.getName()), message);
    }

    private static String violationMessageOf(ArchRule rule) {
        AssertionError error = assertThrows(AssertionError.class, () -> rule.check(FIXTURE_CLASSES));
        return error.getMessage();
    }

    private static String packageRootOfFixtures() {
        String packageName = StrayClass.class.getPackageName();
        return packageName.substring(0, packageName.lastIndexOf('.'));
    }
}
