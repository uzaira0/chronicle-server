package com.openlattice.chronicle.study

import com.openlattice.chronicle.collection.AndroidSourceSetting
import com.openlattice.chronicle.collection.IosCollectionSection
import com.openlattice.chronicle.collection.AndroidCollectionSection
import com.openlattice.chronicle.collection.AndroidCollectionSettings
import com.openlattice.chronicle.collection.IosCollectionSettings
import com.openlattice.chronicle.collection.IosCollectionSource
import com.openlattice.chronicle.collection.CollectionSettings
import com.openlattice.chronicle.collection.AndroidCollectionSource
import com.geekbeast.mappers.mappers.ObjectMappers
import com.openlattice.chronicle.ChronicleServerTests
import com.openlattice.chronicle.authorization.Principal
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The device projections (`settings/collection/android` and `/ios`) are public and narrow even when the caller cannot
 * read the study; each carries one platform's sources only. The full study setting (`settings/type/DataCollection`) is
 * the researcher's.
 */
class PublicCollectionSettingsProjectionTest : ChronicleServerTests() {
    private val http = HttpClient.newHttpClient()
    private val mapper = ObjectMappers.getJsonMapper()
    private val callers = listOf(testUser1, testUser2, null)

    @Test fun ownerOtherResearcherAndAnonymousReceiveTheSameRevisionAndConsentProjection() {
        val study = createStudy()
        clientUser1.studyApi.updateStudySettings(study, StudySettingType.DataCollection, usageSetting(false))
        clientUser1.studyApi.updateStudySettings(study, StudySettingType.DataCollection, usageSetting(true))
        val revision = settingsRevision(study)
        for (caller in callers) {
            val response = get(study, caller)
            assertEquals(response.body(), 200, response.statusCode())
            assertEquals("\"$revision\"", response.headers().firstValue("ETag").orElse(null))
            assertPrivateFieldsAbsent(response.body())
            val setting = mapper.readValue(response.body(), AndroidCollectionSettings::class.java)
            assertEquals(3, setting.settingsVersion)
            assertTrue(setting.sources.getValue(AndroidCollectionSource.USAGE_EVENTS).enabled)
            assertEquals(3, setting.sources.getValue(AndroidCollectionSource.USAGE_EVENTS).consentEpoch)
            assertEquals(AndroidCollectionSource.activeSources.map { it.id }.toSet(), mapper.readTree(response.body())["sources"]
                .properties().map { it.key }.toSet())

            val ios = get(study, caller, IOS)
            assertEquals(ios.body(), 200, ios.statusCode())
            assertEquals("\"$revision\"", ios.headers().firstValue("ETag").orElse(null))
            assertPrivateFieldsAbsent(ios.body())
            val iosSetting = mapper.readValue(ios.body(), IosCollectionSettings::class.java)
            assertEquals(3, iosSetting.settingsVersion)
            assertEquals(IosCollectionSource.activeSources, iosSetting.sources.keys)
            assertEquals(IosCollectionSource.activeSources.map { it.id }.toSet(), mapper.readTree(ios.body())["sources"]
                .properties().map { it.key }.toSet())
        }
        // Reading the public projection does not lend the caller general study access, nor the full study setting.
        assertEquals(403, get(study, testUser2, "settings").statusCode())
        assertEquals(403, get(study, testUser2, FULL_SETTING).statusCode())
        assertEquals(401, get(study, null, FULL_SETTING).statusCode())
        assertEquals(200, get(study, testUser1, FULL_SETTING).statusCode())
    }

    @Test fun featureOffNarrowsStoredChoicesWithoutExposingOrChangingThem() {
        val study = createStudy(featureEnabled = false)
        clientUser1.studyApi.updateStudySettings(study, StudySettingType.DataCollection, usageSetting(true))
        val revision = settingsRevision(study)
        for (caller in callers) {
            val response = get(study, caller)
            assertEquals(response.body(), 200, response.statusCode())
            assertEquals("\"$revision\"", response.headers().firstValue("ETag").orElse(null))
            val setting = mapper.readValue(response.body(), AndroidCollectionSettings::class.java)
            assertFalse(setting.sources.getValue(AndroidCollectionSource.USAGE_EVENTS).enabled)
            assertTrue(setting.sources.getValue(AndroidCollectionSource.UPLOAD_DIAGNOSTICS).enabled)
            val ios = mapper.readValue(get(study, caller, IOS).body(), IosCollectionSettings::class.java)
            // Chronicle Diagnostics stays on with the feature off, on iPhone as on Android.
            assertEquals(setOf(IosCollectionSource.CHRONICLE_DIAGNOSTICS), ios.sources.filterValues { it.enabled }.keys)
            assertPrivateFieldsAbsent(response.body())
        }
        hds.connection.use { connection ->
            connection.prepareStatement("SELECT settings FROM studies WHERE study_id = ?").use { statement ->
                statement.setObject(1, study)
                statement.executeQuery().use { rows ->
                    assertTrue(rows.next())
                    val stored = mapper.readTree(rows.getString(1))
                    // The researcher's choice is kept (stored sparse: a choice equal to the default has no entry).
                    val choices = mapper.treeToValue(stored["DataCollection"], CollectionSettings::class.java)
                    assertTrue(choices.android.effectiveSettings(AndroidCollectionSource.USAGE_EVENTS).enabled)
                }
            }
        }
    }

    @Test fun missingStoredCollectionSettingKeepsTheSafeLegacyFallbackAndRevision() {
        val study = createStudy()
        hds.connection.use { connection ->
            connection.prepareStatement("""
                UPDATE studies SET settings = settings - 'DataCollection', settings_revision = settings_revision + 1
                WHERE study_id = ?
            """.trimIndent()).use { statement ->
                statement.setObject(1, study); assertEquals(1, statement.executeUpdate())
            }
        }
        val revision = settingsRevision(study)
        for (caller in callers) {
            val response = get(study, caller)
            assertEquals(response.body(), 200, response.statusCode())
            assertEquals("\"$revision\"", response.headers().firstValue("ETag").orElse(null))
            val setting = mapper.readValue(response.body(), AndroidCollectionSettings::class.java)
            assertEquals(CollectionSettings.INITIAL_SETTINGS_VERSION, setting.settingsVersion)
            assertTrue(AndroidCollectionSource.activeSources.filter { it.sensorType != null }
                .none { setting.sources.getValue(it).enabled })
            assertTrue(setting.sources.values.all { it.consentEpoch == CollectionSettings.INITIAL_SETTINGS_VERSION })
            assertPrivateFieldsAbsent(response.body())
        }
    }

    // A setting stored by a newer server can carry a source id or option this build does not know, or (hand-edited) an id
    // under the other platform's section. Device reads ignore them; the known sources keep their values.
    @Test fun deviceReadsIgnoreUnknownAndForeignSourceIdsAndUnknownOptions() {
        val study = createStudy()
        clientUser1.studyApi.updateStudySettings(study, StudySettingType.DataCollection, usageSetting(true))
        hds.connection.use { connection ->
            connection.prepareStatement("""
                UPDATE studies SET settings = jsonb_set(jsonb_set(jsonb_set(jsonb_set(settings,
                    '{DataCollection,android,sources,android_future_source}', '{"enabled":true,"required":true}'),
                    '{DataCollection,android,sources,ios_screen_state}', '{"enabled":true}'),
                    '{DataCollection,android,sources,android_usage_events,futureOption}', '42'),
                    '{DataCollection,settingsVersion}', to_jsonb((settings #>> '{DataCollection,settingsVersion}')::int + 1)),
                  settings_revision = settings_revision + 1
                WHERE study_id = ?
            """.trimIndent()).use { statement ->
                statement.setObject(1, study); assertEquals(1, statement.executeUpdate())
            }
        }
        for (caller in callers) {
            val response = get(study, caller)
            assertEquals(response.body(), 200, response.statusCode())
            val ids = mapper.readTree(response.body())["sources"].properties().map { it.key }.toSet()
            assertEquals(AndroidCollectionSource.activeSources.map { it.id }.toSet(), ids)
            assertFalse(response.body().contains("futureOption"))
            val setting = mapper.readValue(response.body(), AndroidCollectionSettings::class.java)
            assertTrue(setting.sources.getValue(AndroidCollectionSource.USAGE_EVENTS).enabled)
            assertEquals(200, get(study, caller, IOS).statusCode())
        }
    }

    @Test fun unknownDeletedQuarantinedAndCompletedErasureStudiesRemainUnavailable() {
        val missing = UUID.randomUUID()
        val deleted = createStudy()
        hds.connection.use { connection ->
            connection.prepareStatement("DELETE FROM studies WHERE study_id = ?").use { statement ->
                statement.setObject(1, deleted); assertEquals(1, statement.executeUpdate())
            }
        }
        val hidden = listOf("QUARANTINED", "COMPLETED").map { status ->
            createStudy().also { study -> recordStudyErasure(study, status) }
        }
        for (study in listOf(missing, deleted) + hidden) {
            for (caller in callers) {
                for (suffix in listOf(ANDROID, IOS)) {
                    val response = get(study, caller, suffix)
                    assertEquals("Hidden study must have no public projection", 404, response.statusCode())
                    assertFalse(response.headers().firstValue("ETag").isPresent)
                    assertFalse(response.body().contains(PRIVATE_SENTINEL))
                }
            }
        }
    }

    private fun createStudy(featureEnabled: Boolean = true): UUID = clientUser1.studyApi.createStudy(Study(
        title = PRIVATE_SENTINEL,
        description = PRIVATE_SENTINEL,
        contact = "private-projection@chronicle.test",
        phoneNumber = "PRIVATE-PHONE",
        modules = if (featureEnabled) mapOf(StudyFeature.CHRONICLE_DATA_COLLECTION to emptyMap<String, Any>()) else emptyMap(),
    ))

    private fun usageSetting(enabled: Boolean): CollectionSettings = CollectionSettings(
        android = AndroidCollectionSection(mapOf(
            AndroidCollectionSource.USAGE_EVENTS to AndroidSourceSetting.defaultFor(AndroidCollectionSource.USAGE_EVENTS).withEnabled(enabled),
        )), ios = IosCollectionSection(),
    )

    private fun get(study: UUID, caller: Principal?, suffix: String = ANDROID): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI("http://localhost:$testHttpPort/chronicle/v3/study/$study/$suffix"))
        caller?.let { request.header("Authorization", "Bearer ${activeFixtureToken(it)}") }
        return http.send(request.GET().build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun settingsRevision(study: UUID): Long = hds.connection.use { connection ->
        connection.prepareStatement("SELECT settings_revision FROM studies WHERE study_id = ?").use { statement ->
            statement.setObject(1, study)
            statement.executeQuery().use { rows -> assertTrue(rows.next()); rows.getLong(1) }
        }
    }

    private fun assertPrivateFieldsAbsent(body: String) {
        assertFalse(body.contains(PRIVATE_SENTINEL))
        val root = mapper.readTree(body)
        for (field in listOf("studyId", "title", "description", "contact", "phoneNumber", "storage", "organizationIds")) {
            assertFalse("Private study field $field must stay absent", root.has(field))
        }
    }

    private fun recordStudyErasure(study: UUID, status: String) {
        hds.connection.use { connection ->
            connection.prepareStatement("""
                INSERT INTO data_deletion_operations
                    (operation_id, study_id, mode, status, requested_by, idempotency_key, registry_version)
                VALUES (?, ?, 'STUDY_ERASURE', ?, 'public-projection-test', ?, 1)
            """.trimIndent()).use { statement ->
                statement.setObject(1, UUID.randomUUID()); statement.setObject(2, study)
                statement.setString(3, status); statement.setObject(4, UUID.randomUUID()); statement.executeUpdate()
            }
        }
    }

    private companion object {
        const val PRIVATE_SENTINEL = "PRIVATE_COLLECTION_PROJECTION_SENTINEL"
        const val ANDROID = "settings/collection/android"
        const val IOS = "settings/collection/ios"
        const val FULL_SETTING = "settings/type/DataCollection"
    }
}
