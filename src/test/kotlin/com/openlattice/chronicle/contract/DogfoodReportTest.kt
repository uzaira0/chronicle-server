package com.openlattice.chronicle.contract

import java.nio.file.Files
import java.nio.file.Path
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.testcontainers.utility.MountableFile

/**
 * The dogfood report runs every query through `docker exec -i <postgres container> psql ...`. The test
 * runs the script inside the database container itself, with a `docker` on PATH that performs exactly
 * that exec locally, so it needs only the Testcontainers API and not a Docker CLI in the test's
 * environment (the dependency sandbox and the gate images have none).
 */
class DogfoodReportTest {
    @Test fun reportRunsAgainstTheCurrentDeviceSchema() {
        val postgres = ChronicleContractTestSchema.sharedPostgres
        val root = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .first { Files.isRegularFile(it.resolve("scripts/chronicle-dogfood-report.sh")) }
        postgres.copyFileToContainer(MountableFile.forHostPath(root.resolve("scripts/chronicle-dogfood-report.sh"), 0x1ed),
            "$WORK/scripts/chronicle-dogfood-report.sh")
        postgres.copyFileToContainer(MountableFile.forClasspathResource("dogfood-report/docker-exec-shim.sh", 0x1ed),
            "$WORK/bin/docker")
        val result = postgres.execInContainer("env", "PATH=$WORK/bin:/usr/local/bin:/usr/bin:/bin",
            "CHRONICLE_STUDY_ID=${UUID.randomUUID()}", "CHRONICLE_PARTICIPANT_ID=synthetic-report",
            "CHRONICLE_POSTGRES_CONTAINER=${postgres.containerId}", "POSTGRES_USER=${postgres.username}",
            "POSTGRES_DB=${postgres.databaseName}", "POSTGRES_PASSWORD=${postgres.password}",
            "bash", "$WORK/scripts/chronicle-dogfood-report.sh")
        val output = result.stdout + result.stderr
        assertEquals(output, 0, result.exitCode)
        assertTrue(output, output.contains("App Version / Device Inventory"))
    }

    private companion object {
        const val WORK = "/opt/chronicle-dogfood"
    }
}
