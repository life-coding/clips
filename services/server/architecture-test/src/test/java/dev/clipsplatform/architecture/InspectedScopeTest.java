package dev.clipsplatform.architecture;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tngtech.archunit.core.domain.JavaClass;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** 검사 범위 자체를 지키는 테스트. 규칙이 엉뚱한 클래스를 보거나 아무것도 못 보는 것을 막는다. */
class InspectedScopeTest {

    @Test
    @DisplayName("server의 다른 모듈이 검사 대상 클래스패스에 올라와 있다")
    void serverModulesAreOnTheInspectedClasspath() {
        List<String> inspectedProjects = ArchitectureConventions.inspectedProjects();
        assertFalse(
                inspectedProjects.isEmpty(),
                "검사 대상 모듈이 없다. server/architecture-test/build.gradle.kts의 의존성 구성을 확인한다");
    }

    @Test
    @DisplayName("테스트 클래스는 검사 대상에서 빠진다")
    void testClassesAreExcludedFromInspection() {
        boolean containsOwnTestClass = ArchitectureConventions.productionClasses().stream()
                .map(JavaClass::getName)
                .anyMatch(InspectedScopeTest.class.getName()::equals);
        assertFalse(containsOwnTestClass, "테스트 클래스가 검사 대상에 들어왔다. import 옵션을 확인한다");
    }

    @Test
    @DisplayName("패키지 루트는 이 모듈의 패키지에서 끌어낸다")
    void packageRootIsDerivedFromThisModulePackage() {
        assertTrue(
                InspectedScopeTest.class.getPackageName().startsWith(ArchitectureConventions.PACKAGE_ROOT + "."),
                "패키지 루트 상수가 실제 패키지와 어긋난다");
    }
}
