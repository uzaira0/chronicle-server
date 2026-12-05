package com.openlattice.chronicle.contract

import com.codahale.metrics.MetricRegistry
import com.codahale.metrics.health.HealthCheckRegistry
import com.fasterxml.jackson.core.JacksonException
import com.fasterxml.jackson.databind.ObjectMapper
import com.geekbeast.jdbc.DataSourceManager
import com.hazelcast.core.HazelcastInstance
import com.hazelcast.map.IMap
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.CollectionSource
import com.openlattice.chronicle.configuration.ChronicleStorageConfiguration
import com.openlattice.chronicle.configuration.JacksonSecurityConfig
import com.openlattice.chronicle.fixtures.FixtureFamily
import com.openlattice.chronicle.fixtures.FixtureRegistry
import com.openlattice.chronicle.hazelcast.HazelcastMap
import com.openlattice.chronicle.services.studies.StudyManager
import com.openlattice.chronicle.storage.StorageResolver
import com.openlattice.chronicle.storage.tasks.MoveToEventStorageTaskDependencies
import com.openlattice.chronicle.study.Study
import com.openlattice.chronicle.study.StudySettingType
import com.openlattice.chronicle.study.StudySettings
import com.zaxxer.hikari.HikariDataSource
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * What the payload fixture ingestion suites share: the bootstrapped database with the full Flyway corpus, the
 * server's upload-path mapper, the canonical fixture registry of chronicle-models and the seeded studies and
 * participants. [PayloadFixtureIngestionTest] drives the Android families and [IosPayloadFixtureIngestionTest] the iOS
 * ones; each calls [setUp] before its tests and [tearDown] after them.
 */
internal object PayloadFixtureContext {

    /** Scope used for every family whose fixture does not itself carry scoping ids. */
    val SHARED_STUDY_ID: UUID = UUID.fromString("00000000-0000-4000-8000-0000000000f0")

    /** What [setUp] builds and [tearDown] closes; one per suite class, never shared across them. */
    private class Environment(val modelsRoot: File) : AutoCloseable {
        val dataSourceManager = DataSourceManager(
            // Shared bootstrapped container (framework schema + chronicle role + full
            // Flyway corpus): see ChronicleContractTestSchema.sharedPostgres.
            ChronicleContractTestSchema.storageConfigurations(
                ChronicleContractTestSchema.sharedPostgres,
                maximumPoolSize = 5,
            ),
            HealthCheckRegistry(), MetricRegistry(),
        )

        // Real DataSourceManager + StorageResolver, wired exactly the way
        // FlywayMigrationCorpusTest builds them for upload-path services.
        val storageResolver = StorageResolver(dataSourceManager, ChronicleStorageConfiguration()).apply {
            // The study->storage IMap normally comes from Hazelcast; a mock whose
            // executeOnKey returns null makes resolveAndGetFlavor fall back to the
            // default event storage, which is what production does for unmapped studies.
            val studyStorage = mock<IMap<UUID, Study>>()
            val hazelcast = mock<HazelcastInstance>()
            whenever(hazelcast.getMap<UUID, Study>(HazelcastMap.STUDIES.name)).thenReturn(studyStorage)
            setStudyStorage(hazelcast)
        }
        val moverDependencies = MoveToEventStorageTaskDependencies(storageResolver, mock<StudyManager>())
        val mapper: ObjectMapper = JacksonSecurityConfig().secureObjectMapper()

        /**
         * family -> registry entry, parsed and validated by chronicle-models' own
         * FixtureRegistry (the single strict parser: kebab-case, module-id membership,
         * file-under-family-dir, schema version, uniqueness) — no laxer local copy.
         */
        val registryFamilies: Map<String, FixtureFamily> = FixtureRegistry
            .load(modelsRoot, CollectionSource.entries.map { it.id }.toSet())
            .families
            .associateBy { it.family }

        // Only the pools are ours; the shared container is reaped by Ryuk at JVM exit.
        override fun close() = dataSourceManager.dataSources.values.forEach(HikariDataSource::close)
    }

    // A final holder rather than lateinit fields: setUp and tearDown swap one immutable Environment.
    private val current = AtomicReference<Environment?>()

    private fun environment(): Environment =
        checkNotNull(current.get()) { "PayloadFixtureContext.setUp() must run before the suite" }

    val storageResolver: StorageResolver get() = environment().storageResolver
    val moverDependencies: MoveToEventStorageTaskDependencies get() = environment().moverDependencies

    /** The server's real upload-path mapper (Spring MVC message-converter mapper). */
    val mapper: ObjectMapper get() = environment().mapper

    /** Every family of the canonical registry. */
    val families: Collection<FixtureFamily> get() = environment().registryFamilies.values

    /**
     * Locates the chronicle-models checkout that owns the canonical fixtures. Honors
     * -Dchronicle.models.root (the same property chronicle-models' own build.gradle
     * uses) and falls back to the canonical methodic sibling layout.
     */
    fun resolveModelsRoot(): File {
        val candidates = listOfNotNull(
            System.getProperty("chronicle.models.root")?.let(::File),
            File("../chronicle-models"),
            File("chronicle-models"),
        )
        return candidates.firstOrNull { File(it, "fixtures/payloads/registry.json").isFile }
            ?: error(
                "Could not locate chronicle-models/fixtures/payloads/registry.json from " +
                    "cwd=${File(".").absolutePath}; set -Dchronicle.models.root",
            )
    }

    fun setUp() {
        current.getAndSet(Environment(resolveModelsRoot()))?.close()
        seedStudiesAndParticipants()
    }

    /**
     * Seeds the prerequisite study + participant rows for every scope the suite
     * ingests into: the shared study with one participant per family, plus the
     * study/participant each screen-time fixture itself carries (both schemas share the study).
     */
    private fun seedStudiesAndParticipants() {
        val iosEnvelopes = listOf("screen-time-usage", "screen-time-usage-v2").map { mapper.readTree(validFixture(it)) }

        storageResolver.getBootstrapStorage().connection.use { conn ->
            conn.prepareStatement(
                "INSERT INTO studies (study_id, title, settings) VALUES (?, ?, ?::jsonb) ON CONFLICT DO NOTHING",
            ).use { ps ->
                for ((studyId, title) in listOf(
                    SHARED_STUDY_ID to "Fixture Ingestion Study",
                    UUID.fromString(iosEnvelopes[0].path("studyId").asText()) to "Screen Time Fixture Study",
                )) {
                    ps.setObject(1, studyId)
                    ps.setString(2, title)
                    ps.setString(3, mapper.writeValueAsString(StudySettings(mapOf(
                        StudySettingType.DataCollection to CollectionSettings.defaults(),
                    ))))
                    ps.addBatch()
                }
                ps.executeBatch()
            }
            conn.prepareStatement(
                """
                INSERT INTO study_participants (study_id, participant_id, candidate_id, participation_status)
                VALUES (?, ?, ?, 'ENROLLED') ON CONFLICT DO NOTHING
                """.trimIndent(),
            ).use { ps ->
                val participants =
                    environment().registryFamilies.keys.map { SHARED_STUDY_ID to participantFor(it) } +
                        iosEnvelopes.map { envelope ->
                            UUID.fromString(envelope.path("studyId").asText()) to envelope.path("participantId").asText()
                        }
                for ((studyId, participantId) in participants) {
                    ps.setObject(1, studyId)
                    ps.setString(2, participantId)
                    ps.setObject(3, seedCandidate(conn))
                    ps.addBatch()
                }
                ps.executeBatch()
            }
        }
    }

    /** One deterministic participant per family keeps every family's rows isolated. */
    fun participantFor(family: String): String = "fixture-$family"

    fun family(name: String): FixtureFamily =
        environment().registryFamilies[name] ?: error("Family '$name' missing from canonical fixture registry")

    private fun fixtureFiles(name: String): List<File> =
        family(name).fixtureFiles.map { File(environment().modelsRoot, it) }

    fun validFixture(name: String): File =
        fixtureFiles(name).first { it.name == "valid.json" }

    fun invalidFixtures(name: String): List<File> =
        fixtureFiles(name).filter { it.name.startsWith("invalid-") }

    fun tearDown() {
        current.getAndSet(null)?.close()
    }
}

/** The platform database pool of the shared context. */
internal fun hds(): HikariDataSource = PayloadFixtureContext.storageResolver.getPlatformStorage()

internal fun <T> decodeList(file: File, type: Class<T>): List<T> = PayloadFixtureContext.mapper.readValue(
    file,
    PayloadFixtureContext.mapper.typeFactory.constructCollectionType(List::class.java, type),
)

internal fun scopedCount(table: String, studyId: UUID, participantId: String): Int =
    hds().connection.use { c ->
        c.prepareStatement(
            "SELECT count(*) FROM $table WHERE study_id = ? AND participant_id = ?",
        ).use { ps ->
            ps.setObject(1, studyId)
            ps.setString(2, participantId)
            ps.executeQuery().use { rs ->
                rs.next()
                rs.getInt(1)
            }
        }
    }

internal fun assertIngestionRejects(family: String, fixture: File, ingest: (File) -> Int) {
    val thrown: Exception = try {
        ingest(fixture)
        fail("$family: malformed fixture ${fixture.name} must be rejected by the ingestion path")
        return
    } catch (rejected: Exception) {
        rejected
    }
    assertTrue(
        "$family: ${fixture.name} must fail as a decode/validation rejection " +
            "(got ${thrown::class.java.name}: ${thrown.message})",
        thrown is JacksonException || thrown is IllegalArgumentException,
    )
}
