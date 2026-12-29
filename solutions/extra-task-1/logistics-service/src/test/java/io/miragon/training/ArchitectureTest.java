package io.miragon.training;

import com.tngtech.archunit.core.importer.ImportOption;
import com.tngtech.archunit.junit.AnalyzeClasses;
import com.tngtech.archunit.junit.ArchTest;
import com.tngtech.archunit.lang.ArchRule;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;
import static com.tngtech.archunit.library.Architectures.layeredArchitecture;

@AnalyzeClasses(packages = "io.miragon.training", importOptions = ImportOption.DoNotIncludeTests.class)
public class ArchitectureTest {

    @ArchTest
    static final ArchRule hexagonal_architecture = layeredArchitecture()
            .consideringAllDependencies()
            .layer("Domain").definedBy("..domain..")
            .layer("InPorts").definedBy("..application.port.inbound..")
            .layer("OutPorts").definedBy("..application.port.outbound..")
            .layer("Application").definedBy("..application.service..")
            .layer("InAdapters").definedBy("..adapter.inbound..")
            .layer("OutAdapters").definedBy("..adapter.outbound..")
            // bpmn-to-code generated process API constants
            .layer("ProcessApi").definedBy("..adapter.process..")
            .whereLayer("Domain").mayOnlyBeAccessedByLayers("InPorts", "OutPorts", "Application", "InAdapters", "OutAdapters")
            .whereLayer("InPorts").mayOnlyBeAccessedByLayers("Application", "InAdapters")
            .whereLayer("OutPorts").mayOnlyBeAccessedByLayers("Application", "OutAdapters")
            .whereLayer("Application").mayOnlyBeAccessedByLayers("InAdapters")
            .whereLayer("InAdapters").mayNotBeAccessedByAnyLayer()
            .whereLayer("OutAdapters").mayNotBeAccessedByAnyLayer()
            .whereLayer("ProcessApi").mayOnlyBeAccessedByLayers("InAdapters", "OutAdapters");

    /**
     * Same guardrail as in the process-application: the remote adapter replaces the external task
     * client and the typed REST client, so no production class touches CIB seven directly anymore.
     */
    @ArchTest
    static final ArchRule no_class_should_depend_on_cibseven = noClasses()
            .should().dependOnClassesThat().resideInAnyPackage("org.cibseven..");
}
