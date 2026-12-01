package dev.clipsplatform.architecture;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 패키지 이름 규칙 {@code <패키지 루트>.<계층>.<도메인>} (ADR-0008). */
class PackageNamingTest {

    private static final String ROOT = ArchitectureConventions.PACKAGE_ROOT;

    @Test
    @DisplayName("모든 제품 클래스는 <패키지 루트>.<계층>.<도메인> 패키지에 있다")
    void productionClassesResideInConventionalPackages() {
        ArchitectureRules.classesResideInConventionalPackages(ROOT)
                .check(ArchitectureConventions.productionClasses());
    }

    @Test
    @DisplayName("패키지 이름 규칙은 계층과 도메인이 모두 있을 때만 통과한다")
    void packageConventionRequiresLayerAndDomain() {
        assertTrue(isConventional(ROOT + ".data.query"));
        assertTrue(isConventional(ROOT + ".platform.authz"));
        assertTrue(isConventional(ROOT + ".app.visibility.search"));
        assertTrue(isConventional(ROOT + "." + ArchitectureConventions.ASSEMBLY), "bootstrap은 조립 모듈이다");

        assertFalse(isConventional(ROOT), "계층과 도메인이 없다");
        assertFalse(isConventional(ROOT + ".data"), "도메인이 없다");
        assertFalse(isConventional(ROOT + ".query"), "계층이 아니다");
        assertFalse(isConventional(ROOT + ".visibility.search"), "계층이 아니다");
        assertFalse(isConventional(ROOT + ".data.Query"), "패키지는 소문자다");
        assertFalse(isConventional("com.example.data.query"), "패키지 루트가 다르다");
    }

    private static boolean isConventional(String packageName) {
        return ArchitectureRules.isConventionalPackage(ROOT, packageName);
    }
}
