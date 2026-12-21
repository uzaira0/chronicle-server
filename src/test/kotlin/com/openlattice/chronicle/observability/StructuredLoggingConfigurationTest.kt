package com.openlattice.chronicle.observability

import com.fasterxml.jackson.databind.ObjectMapper
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.core.impl.Log4jLogEvent
import org.apache.logging.log4j.core.layout.PatternLayout
import org.apache.logging.log4j.core.config.DefaultConfiguration
import org.apache.logging.log4j.message.SimpleMessage
import org.apache.logging.log4j.util.SortedArrayStringMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import javax.xml.parsers.DocumentBuilderFactory
import org.w3c.dom.Document

internal fun productionLoggingConfiguration(document: Document): DefaultConfiguration = DefaultConfiguration().apply {
    pluginPackages.add("com.openlattice.chronicle.util")
    val properties = document.getElementsByTagName("Property")
    for (index in 0 until properties.length) {
        val property = properties.item(index)
        getProperties()[property.attributes.getNamedItem("name").nodeValue] = property.textContent
    }
}

class StructuredLoggingConfigurationTest {
    private val document: Document = requireNotNull(javaClass.classLoader.getResourceAsStream("log4j2.xml"))
        .use { DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(it) }

    /** One line as the self-host JSON console writes it. */
    private fun render(context: Map<String, String>, thrown: Throwable?, message: String = "fixture"): String {
        val consoles = document.getElementsByTagName("Console")
        val jsonConsole = (0 until consoles.length)
            .map { consoles.item(it) }
            .first { it.attributes.getNamedItem("name").nodeValue == "JsonConsole" }
        val layouts = jsonConsole.childNodes
        val pattern = (0 until layouts.length)
            .map { layouts.item(it) }
            .first { it.nodeName == "PatternLayout" }
            .attributes.getNamedItem("pattern").nodeValue
        val event = Log4jLogEvent.newBuilder()
            .setLoggerName("chronicle.fixture")
            .setLevel(Level.ERROR)
            .setMessage(SimpleMessage(message))
            .setContextData(SortedArrayStringMap().apply { context.forEach { (name, value) -> putValue(name, value) } })
            .setThrown(thrown)
            .build()
        val configuration = productionLoggingConfiguration(document)
        return PatternLayout.newBuilder().withConfiguration(configuration)
            .withPattern(configuration.strSubstitutor.replace(pattern)).build().toSerializable(event)
    }

    @Test
    fun `a refused request line carries its status, error id and exception class as fields`() {
        // What ExceptionLogging.withErrorFields puts in the thread context around its line.
        val refused = ObjectMapper().readTree(render(mapOf(
            "httpStatus" to "400",
            "errorId" to "error-safe-1",
            "errorClass" to "org.springframework.http.converter.HttpMessageNotReadableException",
            "errorCause" to "com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException",
        ), thrown = null))
        assertEquals("400", refused["status"].asText())
        assertEquals("error-safe-1", refused["error_id"].asText())
        assertEquals("org.springframework.http.converter.HttpMessageNotReadableException", refused["error_class"].asText())
        assertEquals("com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException", refused["error_cause"].asText())
        assertEquals("", refused["error_stack"].asText())

        // A line that only passes an exception to the logger names that exception's class, not where it was thrown.
        val thrown = ObjectMapper().readTree(render(emptyMap(), IllegalStateException("private exception message")))
        assertEquals("java.lang.IllegalStateException", thrown["error_class"].asText())
        assertEquals("", thrown["status"].asText())
        assertEquals("", thrown["error_id"].asText())

        // Both: the handler's class wins and the two are never run together.
        val both = ObjectMapper().readTree(render(mapOf("errorClass" to "java.io.IOException"), IllegalStateException("x")))
        assertEquals("java.io.IOException", both["error_class"].asText())

        val quiet = ObjectMapper().readTree(render(emptyMap(), thrown = null))
        for (field in listOf("status", "error_id", "error_class", "error_cause", "error_stack")) {
            assertEquals(field, "", quiet[field].asText())
        }
    }

    @Test
    fun `self-host JSON console envelope is valid and carries only explicit context fields`() {
        val rendered = render(
            mapOf("requestId" to "request-safe-1", "httpMethod" to "POST", "httpPath" to "/chronicle/v3/study/{id}"),
            IllegalStateException("private exception message"), message = "quoted=\"value\"\nsecond-line",
        )
        val json = ObjectMapper().readTree(rendered)

        assertEquals("backend", json["service"].asText())
        assertEquals("ERROR", json["severity"].asText())
        assertEquals("request-safe-1", json["request_id"].asText())
        assertEquals("POST", json["method"].asText())
        assertEquals("/chronicle/v3/study/{id}", json["route"].asText())
        assertEquals("quoted=\"value\"\nsecond-line", json["message"].asText())
        assertFalse(json.has("studyId"))
        assertFalse(json.has("participantId"))
        assertFalse(json.has("userId"))
        assertFalse(json.has("clientIp"))
        assertTrue(rendered, rendered.contains(StructuredLoggingConfigurationTest::class.java.name))
        assertTrue(rendered, rendered.contains("IllegalStateException"))
        assertFalse(rendered.contains("private exception message"))
    }
}
