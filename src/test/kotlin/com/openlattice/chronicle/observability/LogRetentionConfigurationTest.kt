package com.openlattice.chronicle.observability

import org.apache.logging.log4j.core.LoggerContext
import org.apache.logging.log4j.core.appender.RollingFileAppender
import org.apache.logging.log4j.core.appender.rolling.DefaultRolloverStrategy
import org.apache.logging.log4j.core.config.ConfigurationSource
import org.apache.logging.log4j.core.config.xml.XmlConfiguration
import org.apache.logging.log4j.core.impl.Log4jLogEvent
import org.apache.logging.log4j.message.SimpleMessage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.time.ZonedDateTime
import java.util.zip.GZIPInputStream

class LogRetentionConfigurationTest {
    @get:Rule
    val temporary = TemporaryFolder()

    private fun configuration(): XmlConfiguration {
        val dir = temporary.root.toPath()
        val xml = requireNotNull(javaClass.classLoader.getResource("log4j2.xml")).readText()
            .replace("\${env:LOG_DIR:-/var/log/chronicle}", dir.toString())
            .replace("\${env:AUDIT_LOG_DIR:-/var/log/chronicle}", dir.toString())
            .replace("size=\"10GB\"", "size=\"1KB\"")
        return XmlConfiguration(LoggerContext("log-retention-test"), ConfigurationSource(xml.byteInputStream()))
    }

    @Test
    fun `audit keeps both size rotations and the daily archive`() {
        val config = configuration()
        val now = ZonedDateTime.now()
        val midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
        config.start()
        try {
            val audit = config.getAppender<RollingFileAppender>("AuditFile")
            fun write(at: ZonedDateTime, message: String) {
                audit.append(Log4jLogEvent.newBuilder().setTimeMillis(at.toInstant().toEpochMilli())
                    .setMessage(SimpleMessage(message)).build())
            }
            write(now, "first " + "a".repeat(1024))
            write(now, "second " + "b".repeat(1024))
            write(now, "before-midnight")
            write(midnight.plusSeconds(1), "after-midnight")
        } finally {
            config.stop()
        }
        val archives = temporary.root.listFiles()!!.filter { it.name.startsWith("audit.") && it.name.endsWith(".log.gz") }
        val markers = archives.sorted().map { archive ->
            GZIPInputStream(archive.inputStream()).bufferedReader().use { it.readLines().single().substringBefore(' ') }
        }
        assertEquals(listOf("first", "second", "before-midnight"), markers)
        assertEquals(listOf("after-midnight"), temporary.root.resolve("audit.log").readLines())
    }

    @Test
    fun `file log retention removes raw rollover leftovers and caps application logs but never audit`() {
        val dir = temporary.root.toPath()
        val config = configuration()
        config.initialize()
        try {
            val now = System.currentTimeMillis()
            // Sparse files: logical sizes count toward IfAccumulatedFileSize without using disk.
            fun file(name: String, ageDays: Long, bytes: Long = 1): String {
                val path = dir.resolve(name)
                RandomAccessFile(path.toFile(), "rw").use { it.setLength(bytes) }
                Files.setLastModifiedTime(path, FileTime.fromMillis(now - ageDays * 86_400_000L))
                return name
            }
            val gb = 1L shl 30
            val kept = listOf(
                file("chronicle-json.log", 40), // active file, never matched
                file("chronicle-09-30-26-00-00-00-2.log", 0), // recent raw leftover
                file("chronicle-09-29-26-00-00-00-1.log.gz", 1, 6 * gb),
                file("audit.2025-01-01.log.gz", 400, 20 * gb), // no size cap on audit
                file("audit.2025-01-01.1.log.gz", 2189),
                file("audit.2025-01-01.2.log", 2189),
                file("audit.2019-01-01.other.log.gz", 2200), // unrelated file
            )
            val deleted = listOf(
                file("chronicle-json-09-28-26-00-00-00-1.log.gz", 2, 6 * gb), // over the 10GB total
                file("chronicle-01-01-26-00-00-00-1.log", 40), // raw leftover past 30 days
                file("audit.2019-01-01.log.gz", 2200),
                file("audit.2019-01-01.10.log.gz", 2190),
                file("audit.2019-01-01.11.log", 2200),
                file("audit.2019-01-02.log", 2200), // raw audit leftover past 6 years
            )
            for (name in listOf("RollingFile", "AuditFile")) {
                val appender = config.getAppender<RollingFileAppender>(name)
                (appender.manager.rolloverStrategy as DefaultRolloverStrategy).customActions.forEach { it.execute() }
            }
            val present = (kept + deleted).filter { Files.exists(dir.resolve(it)) }
            assertEquals(kept, present)
        } finally {
            config.stop()
        }
    }
}
