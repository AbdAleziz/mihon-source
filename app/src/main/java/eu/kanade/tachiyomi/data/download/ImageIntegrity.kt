package eu.kanade.tachiyomi.data.download

/**
 * Detects truncated image files. A half downloaded image often still has a valid header, so checking
 * the type alone is not enough: each format is walked until its end.
 * Unknown formats are reported as complete, the caller checks the type separately.
 */
internal object ImageIntegrity {

    fun isComplete(data: ByteArray): Boolean = when {
        data.size < 12 -> false
        data.u8(0) == 0xFF && data.u8(1) == 0xD8 -> isJpegComplete(data)
        data.u8(0) == 0x89 && data.ascii(1, "PNG") -> isPngComplete(data)
        data.ascii(0, "GIF8") -> data.lastOrNull { it != 0.toByte() } == 0x3B.toByte()
        data.ascii(0, "RIFF") && data.ascii(8, "WEBP") -> data.le32(4) + 8 <= data.size
        data.ascii(4, "ftyp") -> isIsoMediaComplete(data)
        else -> true
    }

    private fun isJpegComplete(data: ByteArray): Boolean {
        var i = 2
        // Skip header segments by their length, so an embedded thumbnail's end marker is not counted
        while (i + 3 < data.size) {
            if (data.u8(i) != 0xFF) break
            val marker = data.u8(i + 1)
            if (marker == 0xFF) {
                i++
                continue
            }
            if (marker == 0xDA) break
            i += 2 + ((data.u8(i + 2) shl 8) or data.u8(i + 3))
        }
        while (i + 1 < data.size) {
            if (data.u8(i) == 0xFF && data.u8(i + 1) == 0xD9) return true
            i++
        }
        return false
    }

    private fun isPngComplete(data: ByteArray): Boolean {
        var i = 8L
        while (i + 12 <= data.size) {
            val length = data.be32(i.toInt())
            if (data.ascii(i.toInt() + 4, "IEND")) return true
            i += 12 + length
        }
        return false
    }

    private fun isIsoMediaComplete(data: ByteArray): Boolean {
        var i = 0L
        while (i + 8 <= data.size) {
            var size = data.be32(i.toInt())
            if (size == 0L) return true
            if (size == 1L) {
                if (i + 16 > data.size) return false
                size = (data.be32(i.toInt() + 8) shl 32) or data.be32(i.toInt() + 12)
            }
            if (size < 8 || size > data.size - i) return false
            i += size
        }
        return i == data.size.toLong()
    }

    private fun ByteArray.u8(i: Int): Int = this[i].toInt() and 0xFF

    private fun ByteArray.be32(i: Int): Long =
        (u8(i).toLong() shl 24) or (u8(i + 1).toLong() shl 16) or (u8(i + 2).toLong() shl 8) or u8(i + 3).toLong()

    private fun ByteArray.le32(i: Int): Long =
        (u8(i + 3).toLong() shl 24) or (u8(i + 2).toLong() shl 16) or (u8(i + 1).toLong() shl 8) or u8(i).toLong()

    private fun ByteArray.ascii(offset: Int, text: String): Boolean =
        offset + text.length <= size && text.indices.all { this[offset + it] == text[it].code.toByte() }
}
