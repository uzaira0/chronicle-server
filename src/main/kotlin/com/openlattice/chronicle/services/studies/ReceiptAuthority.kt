package com.openlattice.chronicle.services.studies

import com.openlattice.chronicle.collection.CollectionAcknowledgmentEntry
import com.openlattice.chronicle.util.SqlFailures
import java.io.IOException
import java.security.MessageDigest
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.SocketChannel
import java.sql.Connection
import java.sql.SQLException
import java.util.HexFormat
import java.util.UUID
import java.util.concurrent.TimeUnit

/** A missing proof is retryable. Never label it as invalid participant evidence. */
internal class ReceiptAuthorityUnavailable : RuntimeException("Receipt authority unavailable")

internal object ReceiptAuthority {
    fun current(db: Connection): CollectionAcknowledgmentSigningBundle = request(db, byteArrayOf()) { reply ->
        require(reply.remaining() > 56)
        val generation = reply.long
        val id = UUID(reply.long, reply.long)
        val digest = HexFormat.of().formatHex(ByteArray(32).also { reply.get(it) })
        val data = ByteArray(reply.remaining()).also { reply.get(it) }
        try {
            CollectionAcknowledgmentSigningBundle.loadVerified(data, digest, generation, id)
        } finally {
            data.fill(0)
        }
    }

    fun decisionDigest(db: Connection, entry: CollectionAcknowledgmentEntry): ByteArray {
        val subject = "${entry.id}\n${entry.studyId}\n${entry.participantId}"
        val lookup = MessageDigest.getInstance("SHA-256").digest(subject.toByteArray())
        return request(db, byteArrayOf('?'.code.toByte()) + lookup) { reply ->
            require(reply.remaining() == 32)
            ByteArray(32).also { reply.get(it) }
        }
    }

    /** Optional proof for a retry, separate from the mandatory single-decision lookup. */
    fun retryHistory(db: Connection, study: UUID, participant: String): ByteArray? {
        val lookup = MessageDigest.getInstance("SHA-256").digest("$study\n$participant".toByteArray())
        return try {
            request(db, byteArrayOf('!'.code.toByte()) + lookup) { reply ->
                require(reply.remaining() == 32)
                ByteArray(32).also { reply.get(it) }
            }
        } catch (_: ReceiptAuthorityUnavailable) {
            null
        }
    }

    private fun <T> request(db: Connection, prefix: ByteArray, decode: (ByteBuffer) -> T): T {
        check(!db.autoCommit)
        val path = System.getenv("CHRONICLE_RECEIPT_SOCKET") ?: throw ReceiptAuthorityUnavailable()
        val query = prefix + fencedIdentity(db).toByteArray()
        return readOrUnavailable(path, query, decode)
    }

    /** [identity] with a lock timeout (55P03) on the fence reported as a retryable unavailable authority. */
    internal fun fencedIdentity(db: Connection): String = try {
        identity(db)
    } catch (e: SQLException) {
        if (e.sqlState == "55P03") throw ReceiptAuthorityUnavailable()
        throw SqlFailures.sanitize(e)
    }

    /** [read] with a socket failure or a malformed reply reported as a retryable unavailable authority. */
    private fun <T> readOrUnavailable(path: String, query: ByteArray, decode: (ByteBuffer) -> T): T = try {
        read(path, query, decode)
    } catch (_: IOException) {
        throw ReceiptAuthorityUnavailable()
    } catch (_: IllegalArgumentException) {
        throw ReceiptAuthorityUnavailable()
    }

    private fun identity(db: Connection): String = db.createStatement().use { sql ->
        // Rotation takes SHARE on this table. Keep the fence until the decision commits.
        sql.execute("LOCK TABLE public.participant_collection_acknowledgment IN ROW EXCLUSIVE MODE NOWAIT")
        sql.executeQuery("SELECT system_identifier, timeline, current_database() FROM public.chronicle_coverage()").use {
            if (!it.next()) throw ReceiptAuthorityUnavailable()
            "${it.getLong(1)} ${it.getInt(2)} ${it.getString(3)}"
        }
    }

    // One deadline for connect, request and the exact activated bytes. No private material on disk.
    private fun <T> read(path: String, query: ByteArray, decode: (ByteBuffer) -> T): T {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25)
        val reply = ByteBuffer.allocate(56 + CollectionAcknowledgmentSigningBundle.MAX_BYTES + 1)
        try {
            SocketChannel.open(StandardProtocolFamily.UNIX).use { socket ->
                socket.configureBlocking(false)
                Selector.open().use { selector -> exchange(socket, selector, path, query, reply, deadline) }
            }
            require(reply.hasRemaining())
            reply.flip()
            return decode(reply)
        } finally {
            reply.array().fill(0)
        }
    }

    /** Connect, send [query] and read the reply into [reply], each step waiting no later than [deadline]. */
    private fun exchange(
        socket: SocketChannel, selector: Selector, path: String, query: ByteArray, reply: ByteBuffer, deadline: Long,
    ) {
        val key = socket.register(selector, SelectionKey.OP_CONNECT)
        fun await(op: Int) {
            val left = deadline - System.nanoTime()
            if (left <= 0) throw ReceiptAuthorityUnavailable()
            key.interestOps(op)
            selector.select(TimeUnit.NANOSECONDS.toMillis(left).coerceAtLeast(1))
            selector.selectedKeys().clear()
        }
        socket.connect(UnixDomainSocketAddress.of(path))
        while (!socket.finishConnect()) await(SelectionKey.OP_CONNECT)
        val request = ByteBuffer.wrap(query)
        while (request.hasRemaining()) if (socket.write(request) == 0) await(SelectionKey.OP_WRITE)
        socket.shutdownOutput()
        while (reply.hasRemaining()) {
            when (socket.read(reply)) {
                -1 -> break
                0 -> await(SelectionKey.OP_READ)
            }
        }
    }
}
