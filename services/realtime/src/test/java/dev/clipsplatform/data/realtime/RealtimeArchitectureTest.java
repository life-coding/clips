package dev.clipsplatform.data.realtime;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.classes;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;

/**
 * 계층 규칙(ADR-0001)과 장비 중립성(ADR-0009)을 realtime에도 건다. server architecture-test는 services:server 아래만 보므로
 * (그 모듈 build.gradle.kts) 이 모듈은 자기 검사를 둔다.
 */
class RealtimeArchitectureTest {

    /** 패키지 루트 — 이 시험 클래스의 패키지에서 끌어낸다(하드코딩하지 않는다, AGENTS.md §2). */
    private static final String ROOT = RealtimeArchitectureTest.class.getPackageName()
            .substring(0, RealtimeArchitectureTest.class.getPackageName().indexOf(".data."));

    private final JavaClasses classes = new ClassFileImporter()
            .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
            .importPackages(RealtimeArchitectureTest.class.getPackageName());

    @Test
    void realtimeIsInTheDataLayer() {
        classes().should().resideInAPackage(ROOT + ".data.realtime..").check(classes);
    }

    @Test
    void doesNotDependOnUpperLayersOrAssembly() {
        noClasses().should().dependOnClassesThat().resideInAnyPackage(ROOT + ".app..", ROOT + ".bootstrap..")
                .check(classes);
    }

    @Test
    void doesNotReachIntoServerStorageModules() {
        // realtime은 PostgreSQL·알람 저장소를 모른다(realtime-alerting.md §1 경계). 계약(HTTP)으로만 server와 만난다.
        noClasses().should().dependOnClassesThat().resideInAnyPackage(ROOT + ".data.alerting..",
                ROOT + ".data.ingestconfig..", "java.sql..", "org.postgresql..").check(classes);
    }

    @Test
    void usesNoRegularExpressions() {
        // AL-D21·AGENTS.md §5.6: 평가 경로에 정규식을 두지 않는다. 이 모듈 전체에서 쓰지 않는 것으로 지킨다.
        noClasses().should().dependOnClassesThat().resideInAPackage("java.util.regex..").check(classes);
    }
}
