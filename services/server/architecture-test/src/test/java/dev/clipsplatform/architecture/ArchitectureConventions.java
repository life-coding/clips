package dev.clipsplatform.architecture;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import java.util.List;

/**
 * 아키텍처 검사가 공유하는 값.
 *
 * <p>Java 패키지 루트 문자열(현재 임시값 {@code dev.clipsplatform})은 저장소 전체에서 바뀔 예정이므로
 * (AGENTS.md §2) 이 클래스가 속한 패키지에서 끌어내 한 곳에만 둔다.
 */
final class ArchitectureConventions {

    /**
     * Java 패키지 루트. 이 클래스의 패키지는 {@code <루트>.architecture}이므로 그 앞부분이 루트다.
     * 패키지를 일괄 변경하면 이 값도 따라 바뀐다.
     */
    static final String PACKAGE_ROOT = parentPackageOf(ArchitectureConventions.class);

    /** 계층 이름. 위에서 아래 순서다(ADR-0001). 패키지 루트 다음 세그먼트가 이 중 하나여야 한다. */
    static final List<String> LAYERS = List.of("app", "data", "device", "platform");

    /** 모듈 조립 전용 패키지(server/bootstrap). 계층이 아니며 모든 계층에 의존할 수 있다. */
    static final String ASSEMBLY = "bootstrap";

    /** 검사 대상 모듈 목록을 넘기는 시스템 속성. build.gradle.kts가 채운다. */
    private static final String INSPECTED_PROJECTS_PROPERTY = "architecture.inspectedProjects";

    private ArchitectureConventions() {
    }

    /**
     * 검사 대상 클래스. 테스트 클래스는 제외하므로 이 모듈 자신의 테스트와 fixture는 들어오지 않는다.
     * 모듈에 아직 소스가 없으면 비어 있을 수 있다(README 참고).
     */
    static JavaClasses productionClasses() {
        return ImportedClasses.PRODUCTION;
    }

    /** 이 테스트가 클래스패스에 올린 server 모듈 목록. */
    static List<String> inspectedProjects() {
        String value = System.getProperty(INSPECTED_PROJECTS_PROPERTY, "");
        return value.isBlank() ? List.of() : List.of(value.split(","));
    }

    private static String parentPackageOf(Class<?> type) {
        String packageName = type.getPackageName();
        int lastDot = packageName.lastIndexOf('.');
        if (lastDot <= 0) {
            throw new IllegalStateException("패키지 루트를 끌어낼 수 없다: " + packageName);
        }
        return packageName.substring(0, lastDot);
    }

    /** import는 비용이 있으므로 처음 쓸 때 한 번만 한다. */
    private static final class ImportedClasses {
        private static final JavaClasses PRODUCTION = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages(PACKAGE_ROOT);

        private ImportedClasses() {
        }
    }
}
