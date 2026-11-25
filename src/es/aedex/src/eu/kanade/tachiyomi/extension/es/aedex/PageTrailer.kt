package eu.kanade.tachiyomi.extension.es.aedex

import java.security.MessageDigest

internal data class PageTrailer(
    val key: ByteArray,
    val xorKey: Int,
    val gutter: Int,
    val cleanLength: Int,
)

// Metadata is stored after the masked image; the final two bytes are its big-endian length.
internal fun extractTrailer(bytes: ByteArray, trailerKey: String, handle: String): PageTrailer? {
    if (bytes.size < 9) return null
    val length = ((bytes[bytes.size - 2].toInt() and 0xFF) shl 8) or (bytes.last().toInt() and 0xFF)
    if (length !in 7..512 || length + 2 > bytes.size) return null
    val start = bytes.size - length - 2
    val digest = MessageDigest.getInstance("SHA-256")
    val mask = digest.digest("$trailerKey:m0:$handle".toByteArray()) + digest.digest("$trailerKey:m1:$handle".toByteArray())
    val trailer = ByteArray(length) { i -> (bytes[start + i].toInt() xor mask[i % mask.size].toInt()).toByte() }
    return try {
        if (trailer[0] != 0xAE.toByte() || trailer[1] != 0xDE.toByte() || trailer[2] != 0x58.toByte() || trailer[3] != 1.toByte()) return null
        val keyLength = trailer[6].toInt() and 0xFF
        if (keyLength == 0 || keyLength + 7 > length) return null
        PageTrailer(trailer.copyOfRange(7, 7 + keyLength), trailer[4].toInt() and 0xFF, trailer[5].toInt() and 0xFF, start)
    } finally {
        mask.fill(0)
        trailer.fill(0)
    }
}

internal fun ByteArray.scrambleHash(): Int = fold(0) { hash, byte -> hash * 31 + (byte.toInt() and 0xFF) }
