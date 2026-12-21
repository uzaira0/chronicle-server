package com.openlattice.chronicle.storage

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN

/**
 * The row supplies codec, reading_count and value_count. Each frame starts with a little-endian
 * uint32 byte length. PCO stores one frame per axis then one for offsets. ZSTD stores those same
 * little-endian planes in one frame. Both end with (unsigned LEB128 run length, int8 accuracy) pairs.
 * A trimmed burst prefixes the frames with a zero length marker, uint16 original count
 * and a little-endian bitmap of retained positions. A clock reversal can leave holes.
 * Axis words are raw IEEE 754 bits throughout, including signaling NaNs.
 */
internal object SensorBurstCodec {
    const val PCO = 1
    const val ZSTD = 2
    private const val MAX_OFFSET_US = 30_000_000L
    private const val MAX_PAYLOAD = 3_000_000 // 32,000 × (16 × 4 + 8) plus framing and accuracy.

    class Decoded(val offsetsUs: LongArray, val axes: List<IntArray>, val accuracy: IntArray,
                  val positions: IntArray?, val originalCount: Int)
    class Encoded(val codec: Int, val payload: ByteArray)
    private class CompressionFailed : IllegalStateException("Sensor compression failed")

    fun compressFrame(raw: ByteArray, width: Int) = transform(raw, width, 0)

    fun compress(offsetsUs: LongArray, axes: List<IntArray>, accuracy: IntArray,
                 positions: IntArray? = null, originalCount: Int = offsetsUs.size,
                 compressor: (ByteArray, Int) -> ByteArray? = ::compressFrame): Encoded {
        fun attempt(codec: Int) = Encoded(codec, encode(offsetsUs, axes, accuracy, codec, positions, originalCount, compressor))
        return try {
            attempt(PCO)
        } catch (_: CompressionFailed) {
            attempt(ZSTD)
        }
    }

    init {
        val jar = File(javaClass.protectionDomain.codeSource.location.toURI())
        val library = File(jar.parentFile, System.mapLibraryName("chronicle_sensor"))
        System.load(System.getProperty("chronicle.sensor.library", library.absolutePath))
    }

    fun interface ParquetSource {
        fun nextBatch(): ByteArray?
    }

    external fun writeParquet(source: ParquetSource, output: java.io.OutputStream): Boolean

    private external fun transform(bytes: ByteArray, width: Int, outputSize: Int): ByteArray?

    private fun checkShape(n: Int, axes: Int, codec: Int) {
        require(n in 1..32_000 && axes in 1..16 && (codec == PCO || codec == ZSTD))
    }

    fun encode(offsetsUs: LongArray, axes: List<IntArray>, accuracy: IntArray, codec: Int = PCO,
               positions: IntArray? = null, originalCount: Int = offsetsUs.size,
               compressor: (ByteArray, Int) -> ByteArray? = ::compressFrame): ByteArray {
        val n = offsetsUs.size
        checkShape(n, axes.size, codec)
        require(axes.all { it.size == n } && accuracy.size == n)
        require(offsetsUs.all { it in 0..MAX_OFFSET_US })
        require(accuracy.all { it in -128..127 })
        val out = ByteArrayOutputStream()
        if (positions == null) {
            require(originalCount == n)
        } else {
            writePositions(out, positions, n, originalCount)
        }
        fun frame(raw: ByteBuffer, width: Int) {
            val bytes = compressor(raw.array(), width) ?: throw CompressionFailed()
            out.write(ByteBuffer.allocate(4).order(LITTLE_ENDIAN).putInt(bytes.size).array())
            out.write(bytes)
        }
        val body = if (codec == ZSTD) ByteBuffer.allocate(n * (axes.size * 4 + 8)).order(LITTLE_ENDIAN) else null
        for (axis in axes) {
            val plane = body ?: ByteBuffer.allocate(n * 4).order(LITTLE_ENDIAN)
            axis.forEach { plane.putInt(it) }
            if (body == null) frame(plane, 4)
        }
        val offsets = body ?: ByteBuffer.allocate(n * 8).order(LITTLE_ENDIAN)
        offsetsUs.forEach { offsets.putLong(it) }
        frame(offsets, if (body == null) 8 else 0)
        writeAccuracyRuns(out, accuracy)
        return out.toByteArray()
    }

    /** A trimmed capture keeps its original count and a bitmap of the retained positions, ahead of the frames. */
    private fun writePositions(out: ByteArrayOutputStream, positions: IntArray, n: Int, originalCount: Int) {
        require(originalCount in n + 1..32_000 && positions.size == n)
        val bitmap = ByteArray((originalCount + 7) / 8)
        positions.forEachIndexed { index, pos ->
            require(pos in 0 until originalCount && (index == 0 || positions[index - 1] < pos))
            bitmap[pos / 8] = (bitmap[pos / 8].toInt() or (1 shl (pos % 8))).toByte()
        }
        out.write(ByteBuffer.allocate(6).order(LITTLE_ENDIAN).putInt(0).putShort(originalCount.toShort()).array())
        out.write(bitmap)
    }

    /** Accuracy as run lengths (7-bit groups, high bit continues) each followed by its value. */
    private fun writeAccuracyRuns(out: ByteArrayOutputStream, accuracy: IntArray) {
        val n = accuracy.size
        var start = 0
        while (start < n) {
            var end = start + 1
            while (end < n && accuracy[end] == accuracy[start]) end++
            var run = end - start
            while (run >= 128) {
                out.write(run or 128)
                run = run ushr 7
            }
            out.write(run)
            out.write(accuracy[start])
            start = end
        }
    }

    fun decode(payload: ByteArray, readingCount: Int, valueCount: Int, codec: Int = PCO): Decoded {
        checkShape(readingCount, valueCount, codec)
        require(payload.size <= MAX_PAYLOAD)
        val input = ByteBuffer.wrap(payload).order(LITTLE_ENDIAN)
        var originalCount = readingCount
        val positions = if (input.remaining() >= 6 && input.getInt(0) == 0) {
            input.int
            originalCount = input.short.toInt()
            require(originalCount in readingCount + 1..32_000)
            val size = (originalCount + 7) / 8
            require(input.remaining() >= size)
            val result = IntArray(readingCount)
            var count = 0
            repeat(size) { byte ->
                val bits = input.get().toInt()
                for (bit in 0..7) if (bits and (1 shl bit) != 0) {
                    val pos = byte * 8 + bit
                    require(count < readingCount && pos < originalCount)
                    result[count++] = pos
                }
            }
            require(count == readingCount)
            result
        } else null
        fun frame(width: Int, size: Int): ByteBuffer {
            require(input.remaining() >= 4)
            val length = input.int
            require(length in 1..input.remaining())
            val bytes = ByteArray(length)
            input.get(bytes)
            val raw = requireNotNull(transform(bytes, width, size)) { "Invalid sensor frame" }
            return ByteBuffer.wrap(raw).order(LITTLE_ENDIAN)
        }
        val body = if (codec == ZSTD) frame(0, readingCount * (valueCount * 4 + 8)) else null
        val axes = List(valueCount) {
            val plane = body ?: frame(4, readingCount * 4)
            IntArray(readingCount) { plane.int }
        }
        val offsets = body ?: frame(8, readingCount * 8)
        val offsetsUs = LongArray(readingCount) { offsets.long.also { require(it in 0..MAX_OFFSET_US) } }
        val accuracy = IntArray(readingCount)
        var start = 0
        while (start < readingCount) {
            var run = 0
            var shift = 0
            do {
                require(input.remaining() >= 2 && shift <= 14)
                val b = input.get().toInt()
                run = run or ((b and 127) shl shift)
                shift += 7
            } while (b < 0)
            require(run in 1..readingCount - start)
            accuracy.fill(input.get().toInt(), start, start + run)
            start += run
        }
        require(!input.hasRemaining())
        return Decoded(offsetsUs, axes, accuracy, positions, originalCount)
    }
}
