package dev.clipsplatform.architecture;

import com.tngtech.archunit.core.domain.JavaClass;
import com.tngtech.archunit.lang.ArchCondition;
import com.tngtech.archunit.lang.ArchRule;
import com.tngtech.archunit.lang.ConditionEvents;
import com.tngtech.archunit.lang.SimpleConditionEvent;
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition;
import com.tngtech.archunit.library.Architectures;
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition;
import java.util.regex.Pattern;

/**
 * 아키텍처 규칙 정의. 패키지 루트를 인자로 받으므로 실제 패키지 루트와 자기 검사용 fixture 루트에
 * 같은 규칙을 적용할 수 있다({@link ArchitectureRulesSelfTest}).
 */
final class ArchitectureRules {

    private static final String APPS = "Apps";
    private static final String DATA = "DataPlatform";
    private static final String DEVICE = "Device";
    private static final String PLATFORM = "Platform";
    private static final String ASSEMBLY = "Assembly";

    private ArchitectureRules() {
    }

    /**
     * 계층 의존은 위에서 아래로만 한다: app → data → device → platform (ADR-0001).
     * bootstrap은 모듈을 조립하므로 모든 계층에 의존할 수 있고, 아무도 bootstrap에 의존하지 않는다.
     *
     * <p>모듈에 아직 Java 소스가 없어 비어 있는 계층이 있으므로 {@code optionalLayer}로 둔다.
     * 소스가 채워지면 {@code layer}로 바꿔 계층이 비는 것 자체를 실패로 잡는다(README 참고).
     */
    static ArchRule layerDependenciesPointDownwards(String packageRoot) {
        return Architectures.layeredArchitecture()
                .consideringOnlyDependenciesInLayers()
                .optionalLayer(APPS).definedBy(layerPackageIdentifier(packageRoot, "app"))
                .optionalLayer(DATA).definedBy(layerPackageIdentifier(packageRoot, "data"))
                .optionalLayer(DEVICE).definedBy(layerPackageIdentifier(packageRoot, "device"))
                .optionalLayer(PLATFORM).definedBy(layerPackageIdentifier(packageRoot, "platform"))
                .optionalLayer(ASSEMBLY).definedBy(assemblyPackageIdentifier(packageRoot))
                .whereLayer(ASSEMBLY).mayNotBeAccessedByAnyLayer()
                .whereLayer(APPS).mayOnlyBeAccessedByLayers(ASSEMBLY)
                .whereLayer(DATA).mayOnlyBeAccessedByLayers(APPS, ASSEMBLY)
                .whereLayer(DEVICE).mayOnlyBeAccessedByLayers(APPS, DATA, ASSEMBLY)
                .whereLayer(PLATFORM).mayOnlyBeAccessedByLayers(APPS, DATA, DEVICE, ASSEMBLY);
    }

    /** 같은 계층의 제품 앱(app.&lt;도메인&gt;)끼리는 직접 의존하지 않는다 (ADR-0001). */
    static ArchRule productAppsDoNotDependOnEachOther(String packageRoot) {
        return SlicesRuleDefinition.slices()
                .matching(packageRoot + ".app.(*)..")
                .should().notDependOnEachOther();
    }

    /** 패키지 이름은 {@code <패키지 루트>.<계층>.<도메인>} 형식이다 (ADR-0008). */
    static ArchRule classesResideInConventionalPackages(String packageRoot) {
        return ArchRuleDefinition.classes().should(resideInConventionalPackage(packageRoot));
    }

    /** 패키지 이름이 ADR-0008 형식인지 본다. */
    static boolean isConventionalPackage(String packageRoot, String packageName) {
        return layerPackagePattern(packageRoot).matcher(packageName).matches()
                || assemblyPackagePattern(packageRoot).matcher(packageName).matches();
    }

    private static ArchCondition<JavaClass> resideInConventionalPackage(String packageRoot) {
        String allowed = packageRoot + ".{" + String.join("|", ArchitectureConventions.LAYERS) + "}.<도메인> 또는 "
                + packageRoot + "." + ArchitectureConventions.ASSEMBLY;
        return new ArchCondition<>("패키지 이름이 " + allowed + " 형식이다") {
            @Override
            public void check(JavaClass javaClass, ConditionEvents events) {
                String packageName = javaClass.getPackageName();
                boolean satisfied = isConventionalPackage(packageRoot, packageName);
                events.add(new SimpleConditionEvent(
                        javaClass,
                        satisfied,
                        javaClass.getName() + " 의 패키지 " + packageName + " 가 형식에 맞지 않는다. 허용: " + allowed));
            }
        };
    }

    /** ArchUnit 패키지 식별자: 한 계층과 그 하위 전체. */
    private static String layerPackageIdentifier(String packageRoot, String layer) {
        return packageRoot + "." + layer + "..";
    }

    /** ArchUnit 패키지 식별자: 조립 패키지와 그 하위 전체. */
    private static String assemblyPackageIdentifier(String packageRoot) {
        return packageRoot + "." + ArchitectureConventions.ASSEMBLY + "..";
    }

    /** {@code <루트>.<계층>.<도메인>[.<하위>...]} */
    private static Pattern layerPackagePattern(String packageRoot) {
        return Pattern.compile("^" + Pattern.quote(packageRoot)
                + "\\.(?:" + String.join("|", ArchitectureConventions.LAYERS) + ")"
                + "\\.[a-z][a-z0-9]*(?:\\.[a-z][a-z0-9]*)*$");
    }

    /** {@code <루트>.bootstrap[.<하위>...]} */
    private static Pattern assemblyPackagePattern(String packageRoot) {
        return Pattern.compile("^" + Pattern.quote(packageRoot)
                + "\\." + ArchitectureConventions.ASSEMBLY + "(?:\\.[a-z][a-z0-9]*)*$");
    }
}
