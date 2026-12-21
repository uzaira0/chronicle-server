package com.openlattice.chronicle.e2e.scenarios

import com.openlattice.chronicle.ChronicleServerTests
import com.openlattice.chronicle.services.studies.bundleJson
import org.junit.rules.ExternalResource
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/** Only for the disposable replay. The self-host drill separately runs the actual backup writer and signer. */
class ReplayConsentFixture : ExternalResource() {
    private val worker = Executors.newSingleThreadScheduledExecutor()
    private val socket = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    private val path = Path.of(checkNotNull(System.getenv("CHRONICLE_RECEIPT_SOCKET")))
    private val db = ChronicleServerTests.hds.connection
    private val response = signingResponse()
    private val identity = db.createStatement().use { sql ->
        sql.executeQuery("SELECT system_identifier, timeline, current_database() FROM public.chronicle_coverage()").use {
            check(it.next())
            "${it.getLong(1)} ${it.getInt(2)} ${it.getString(3)}".toByteArray()
        }
    }
    private lateinit var task: ScheduledFuture<*>

    override fun before() {
        check(System.getProperty("chronicle.android.replay") == "true")
        Files.createDirectory(path.parent, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        socket.configureBlocking(false)
        socket.bind(UnixDomainSocketAddress.of(path))
        db.createStatement().use { it.execute("CREATE TEMP TABLE replay_copy AS TABLE consent_recovery_outbox WITH NO DATA") }
        task = worker.scheduleWithFixedDelay(::copyAndSign, 0, 50, TimeUnit.MILLISECONDS)
    }

    private fun copyAndSign() {
        db.createStatement().use { sql ->
            sql.executeUpdate(
                """WITH copied AS (
                    UPDATE consent_recovery_outbox SET durable_at = clock_timestamp()
                    WHERE durable_at IS NULL AND kind IN ('ENROLLMENT', 'DECISION') RETURNING *
                ) INSERT INTO replay_copy SELECT * FROM copied""",
            )
        }
        socket.accept()?.use { peer ->
            val input = ByteBuffer.allocate(identity.size + 1)
            while (input.hasRemaining()) {
                if (peer.read(input) == -1) break
            }
            check(input.flip() == ByteBuffer.wrap(identity))
            val output = ByteBuffer.wrap(response)
            while (output.hasRemaining()) peer.write(output)
        }
    }

    private fun signingResponse(): ByteArray {
        val id = UUID.randomUUID()
        val pair = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val data = bundleJson(pair.private.encoded, pair.public.encoded, activeId = id).toByteArray()
        return ByteBuffer.allocate(56 + data.size).putLong(1).putLong(id.mostSignificantBits)
            .putLong(id.leastSignificantBits).put(MessageDigest.getInstance("SHA-256").digest(data)).put(data).array()
    }

    override fun after() {
        task.cancel(false)
        worker.shutdown()
        socket.close()
        if (!worker.awaitTermination(5, TimeUnit.SECONDS)) worker.shutdownNow()
        db.close()
        response.fill(0)
        Files.delete(path)
        Files.delete(path.parent)
        if (!task.isCancelled) task.get()
    }
}
