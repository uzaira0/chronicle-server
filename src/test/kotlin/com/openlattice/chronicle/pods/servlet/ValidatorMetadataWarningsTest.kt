package com.openlattice.chronicle.pods.servlet

import com.openlattice.chronicle.ScopedLogCapture
import com.openlattice.chronicle.android.ChronicleUsageEvent
import com.openlattice.chronicle.controllers.StudyV4Controller
import com.openlattice.chronicle.notifications.StudyNotificationSettings
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import com.openlattice.chronicle.study.StudyUpdate
import java.util.UUID
import org.apache.logging.log4j.Level
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider
import org.springframework.core.type.filter.TypeFilter

/**
 * hibernate-validator warns (`HV0…`) while it reads a class whose constraint mapping it will stop honouring. The
 * server builds that description for the upload controller as it starts and for every other class at its first
 * request, so one deprecated mapping is a warning in every start log (HV000271, 14 Dec 2026: `@Valid` on a list
 * parameter instead of on the list's type argument).
 */
class ValidatorMetadataWarningsTest {
    private val validator = controllerValidator().apply { afterPropertiesSet() }

    private fun chronicleClasses(): List<Class<*>> {
        val scanner = object : ClassPathScanningCandidateComponentProvider(false) {
            // Every class, not only the concrete top-level ones a component scan keeps.
            override fun isCandidateComponent(
                definition: org.springframework.beans.factory.annotation.AnnotatedBeanDefinition,
            ) = true
        }
        scanner.addIncludeFilter(TypeFilter { _, _ -> true })
        return scanner.findCandidateComponents("com.openlattice.chronicle").mapNotNull { definition ->
            // A class whose optional dependency is absent from the test classpath cannot be a request type either.
            runCatching { Class.forName(definition.beanClassName, false, javaClass.classLoader) }.getOrNull()
        }
    }

    @Test
    fun noChronicleClassMakesTheValidatorWarn() {
        val classes = chronicleClasses()
        assertTrue("the scan found ${classes.size} classes", classes.size > 500 && StudyV4Controller::class.java in classes)

        val warnings = ScopedLogCapture("org.hibernate.validator", Level.WARN, pattern = "%m").use { log ->
            // Its own capture proves the logger is the one hibernate-validator writes to.
            class Deprecated(@field:jakarta.validation.Valid val rows: List<String>)
            validator.getConstraintsForClass(Deprecated::class.java)
            assertTrue(log.messages.toString(), log.messages.single().startsWith("HV000271"))
            log.messages.clear()

            classes.forEach { type ->
                try {
                    validator.getConstraintsForClass(type)
                } catch (_: LinkageError) {
                    // Described without its missing optional dependency; nothing to validate.
                }
            }
            log.messages.toList()
        }

        assertEquals("hibernate-validator warned about ${warnings.size} mappings", emptyList<String>(), warnings)
    }

    /**
     * `ChronicleData` and `AclKey` are lists themselves, so a parameter of either type has no type argument to carry
     * `@Valid`, and `@Valid` on the parameter is the deprecated form. Their elements declare no constraint, so no
     * cascade is needed. When one gains a constraint, validate the rows where the controller receives them.
     */
    @Test
    fun theElementsOfListClassesWithoutATypeArgumentDeclareNoConstraints() {
        for (element in listOf(ChronicleUsageEvent::class.java, UUID::class.java)) {
            assertFalse("${element.simpleName} gained a constraint that no controller applies",
                validator.getConstraintsForClass(element).isBeanConstrained)
        }
    }

    /**
     * `StudySettings` is a map class too, but its values declare constraints, so a study's settings are still
     * checked one by one: through `settingsByType`, whose type argument carries `@Valid`.
     */
    @Test
    fun aSettingInsideAStudyIsStillValidated() {
        val settings = StudySettings(mapOf(StudySettingType.Notifications to
            StudyNotificationSettings(labFriendlyName = "Lab", studyFriendlyName = "Study", gapFactor = 0)))

        val update = validator.validate(StudyUpdate(settings = settings))
        assertEquals(update.toString(), listOf("gapFactor"), update.map { it.propertyPath.last().name })
        val study = validator.validate(Study(title = "Study", contact = "team@example.org", settings = settings))
        assertEquals(study.toString(), listOf("gapFactor"), study.map { it.propertyPath.last().name })
        assertTrue(validator.validate(StudyUpdate(settings = StudySettings(mapOf(StudySettingType.Notifications to
            StudyNotificationSettings(labFriendlyName = "Lab", studyFriendlyName = "Study"))))).isEmpty())
    }
}
