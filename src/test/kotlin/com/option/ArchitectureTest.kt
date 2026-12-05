package com.option

import com.tngtech.archunit.core.importer.ClassFileImporter
import com.tngtech.archunit.core.importer.ImportOption
import com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses
import com.tngtech.archunit.core.domain.JavaClass
import com.tngtech.archunit.core.domain.JavaClasses
import com.tngtech.archunit.library.dependencies.SlicesRuleDefinition.slices
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

class ArchitectureTest {
    @Test
    fun `도메인 패키지 사이에 순환 의존이 없다`() {
        val classes = ClassFileImporter()
            .withImportOption(ImportOption.DoNotIncludeTests())
            .importPackages("com.option")

        slices().matching("com.option.domain.(*)..").should().beFreeOfCycles().check(classes)
    }

    @Test
    fun `컨트롤러는 레포지토리를 직접 쓰지 않는다`() {
        val classes = ClassFileImporter()
            .withImportOption(ImportOption.DoNotIncludeTests())
            .importPackages("com.option")

        noClasses().that().resideInAPackage("..controller..")
            .should().dependOnClassesThat().resideInAPackage("..repository..")
            .check(classes)
    }

    @Test
    fun `컨트롤러가 쓰는 서비스는 클래스에 읽기 전용 트랜잭션을 건다`() {
        val apiServices = apiServices(importMain())
        assertThat(apiServices).isNotEmpty
        val missing = apiServices.filterNot { it.tryGetAnnotationOfType(Transactional::class.java).map { tx -> tx.readOnly }.orElse(false) }
        assertThat(missing.map { it.simpleName }).isEmpty()
    }

    // 작업 서비스는 외부 호출을 트랜잭션 밖에 두고 저장만 jobRunner.inTransaction으로 짧게 묶는다
    @Test
    fun `작업 서비스에는 트랜잭션 어노테이션을 쓰지 않는다`() {
        val classes = importMain()
        val apiServices = apiServices(classes)
        val annotated = classes
            .filter { it.isAnnotatedWith(Service::class.java) && it !in apiServices }
            .filter { it.isAnnotatedWith(Transactional::class.java) || it.methods.any { m -> m.isAnnotatedWith(Transactional::class.java) } }
        assertThat(annotated.map { it.simpleName }).isEmpty()
    }

    private fun importMain(): JavaClasses = ClassFileImporter()
        .withImportOption(ImportOption.DoNotIncludeTests())
        .importPackages("com.option")

    private fun apiServices(classes: JavaClasses): Set<JavaClass> = classes
        .filter { it.packageName.contains(".controller") }
        .flatMap { controller -> controller.directDependenciesFromSelf.map { it.targetClass } }
        .filter { it.isAnnotatedWith(Service::class.java) }
        .toSet()
}
