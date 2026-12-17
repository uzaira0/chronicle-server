package com.openlattice.chronicle.storage

/** Run from the installed JAR so JNI must resolve beside it, including in the target container. */
internal object SensorCodecCheck {
    @JvmStatic
    fun main(args: Array<String>) {
        require(args.isEmpty() && System.getProperty("chronicle.sensor.library") == null)
        val bits = intArrayOf(0, Int.MIN_VALUE, 0x7f800001, 0x7fc12345, -1, 1, 0x7f800000, -0x800000)
        val offsets = longArrayOf(0, 7, 7, 3, 4, 10, 20, 30_000_000)
        val accuracy = intArrayOf(-128, -1, -1, 0, 1, 2, 3, 127)
        for (codec in listOf(SensorBurstCodec.PCO, SensorBurstCodec.ZSTD)) {
            val encoded = SensorBurstCodec.compress(offsets, listOf(bits), accuracy) { raw, width ->
                // Simulate PCO failure to exercise the real fallback and its persisted codec ID.
                if (codec == SensorBurstCodec.ZSTD && width != 0) null else SensorBurstCodec.compressFrame(raw, width)
            }
            check(encoded.codec == codec)
            val decoded = SensorBurstCodec.decode(encoded.payload, bits.size, 1, encoded.codec)
            check(decoded.axes.single().contentEquals(bits))
            check(decoded.offsetsUs.contentEquals(offsets))
            check(decoded.accuracy.contentEquals(accuracy))
        }
    }
}
