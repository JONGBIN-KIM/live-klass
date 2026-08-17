package io.liveklass.enrollment;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.lang.ArchRule;

@AnalyzeClasses(
        packages = "io.liveklass.enrollment",
        importOptions = ImportOption.DoNotIncludeTests.class
)
class ArchitectureTest {

    @ArchTest
    static final ArchRule COMMON_DOES_NOT_DEPEND_ON_FEATURES = noClasses()
            .that().resideInAPackage("io.liveklass.enrollment.common..")
            .should().dependOnClassesThat().resideInAnyPackage(
                    "io.liveklass.enrollment.course..",
                    "io.liveklass.enrollment.enrollment..",
                    "io.liveklass.enrollment.waitingroom.."
            );

    @ArchTest
    static final ArchRule COURSE_DOES_NOT_DEPEND_ON_ENROLLMENT = noClasses()
            .that().resideInAPackage("io.liveklass.enrollment.course..")
            .should().dependOnClassesThat().resideInAPackage(
                    "io.liveklass.enrollment.enrollment.."
            )
            .orShould().dependOnClassesThat().resideInAPackage(
                    "io.liveklass.enrollment.waitingroom.."
            );

    @ArchTest
    static final ArchRule ENROLLMENT_DOES_NOT_DEPEND_ON_WAITING_ROOM = noClasses()
            .that().resideInAPackage("io.liveklass.enrollment.enrollment..")
            .should().dependOnClassesThat().resideInAPackage(
                    "io.liveklass.enrollment.waitingroom.."
            );

    @ArchTest
    static final ArchRule APPLICATION_DOES_NOT_DEPEND_ON_ADAPTERS = noClasses()
            .that().resideInAnyPackage(
                    "io.liveklass.enrollment.course.application..",
                    "io.liveklass.enrollment.enrollment.application..",
                    "io.liveklass.enrollment.waitingroom.application.."
            )
            .should().dependOnClassesThat().resideInAnyPackage(
                    "io.liveklass.enrollment.course.api..",
                    "io.liveklass.enrollment.course.persistence..",
                    "io.liveklass.enrollment.enrollment.api..",
                    "io.liveklass.enrollment.enrollment.persistence..",
                    "io.liveklass.enrollment.enrollment.scheduler..",
                    "io.liveklass.enrollment.waitingroom.api..",
                    "io.liveklass.enrollment.waitingroom.config..",
                    "io.liveklass.enrollment.waitingroom.persistence..",
                    "io.liveklass.enrollment.waitingroom.web.."
            );

    @ArchTest
    static final ArchRule DOMAIN_DOES_NOT_DEPEND_ON_TRANSPORT_OR_APPLICATION = noClasses()
            .that().resideInAnyPackage(
                    "io.liveklass.enrollment.course.domain..",
                    "io.liveklass.enrollment.enrollment.domain..",
                    "io.liveklass.enrollment.waitingroom.domain.."
            )
            .should().dependOnClassesThat().resideInAnyPackage(
                    "org.springframework..",
                    "io.liveklass.enrollment.course.api..",
                    "io.liveklass.enrollment.course.application..",
                    "io.liveklass.enrollment.course.persistence..",
                    "io.liveklass.enrollment.enrollment.api..",
                    "io.liveklass.enrollment.enrollment.application..",
                    "io.liveklass.enrollment.enrollment.persistence..",
                    "io.liveklass.enrollment.enrollment.scheduler..",
                    "io.liveklass.enrollment.waitingroom.api..",
                    "io.liveklass.enrollment.waitingroom.application..",
                    "io.liveklass.enrollment.waitingroom.config..",
                    "io.liveklass.enrollment.waitingroom.persistence..",
                    "io.liveklass.enrollment.waitingroom.web.."
            );
}
