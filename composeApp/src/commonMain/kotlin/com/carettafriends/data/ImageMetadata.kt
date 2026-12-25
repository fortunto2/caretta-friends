package com.carettafriends.data

import okio.Buffer

/**
 * What of a photo may leave the phone: its pixels, as a JPEG. Null when no such copy can be made, and
 * then the photo stays on this phone; the nest itself syncs as usual.
 *
 * A nest photo carries EXIF from the camera — GPS to six decimals, the timestamp, the device. The
 * app already has all of that as *nest data*: the coordinate is a field on the record, where it is
 * covered by the same access rules as the rest of the nest. Keeping a second copy inside the image
 * is how a photo forwarded, exported or cached somewhere quietly becomes a map to a protected
 * nesting beach. So the shared copy carries pixels only; the phone's own file keeps its EXIF.
 *
 * A JPEG keeps its picture data untouched. Anything else the gallery hands over (HEIC, PNG, WebP, a
 * JPEG we can't follow) is decoded and saved anew by [reencode].
 */
internal fun shareableImage(bytes: ByteArray, reencode: (ByteArray) -> ByteArray? = ::reencodeAsJpeg): ByteArray? =
    stripImageMetadata(bytes) ?: reencode(bytes)?.let(::stripImageMetadata)

private const val SOI = 0xD8
private const val EOI = 0xD9
private const val SOS = 0xDA
private val RESTARTS = 0xD0..0xD7

/**
 * A JPEG with only the segments needed to draw it, or null if [bytes] is not a JPEG we can follow.
 *
 * A list of what stays, not of what goes: phones put a location into EXIF and XMP, but also behind the
 * end of the picture, where a motion photo keeps its video and an HDR photo its second image. The
 * photos Worker does the same for apps that are not updated (workers/photos/src/metadata.ts).
 */
internal fun stripImageMetadata(bytes: ByteArray): ByteArray? {
    fun at(i: Int): Int = if (i < bytes.size) bytes[i].toInt() and 0xFF else -1
    fun tagged(i: Int, tag: String) = tag.indices.all { at(i + it) == tag[it].code }

    if (at(0) != 0xFF || at(1) != SOI) return null
    val out = Buffer().write(bytes, 0, 2)
    var i = 2
    var drawn = false
    while (true) {
        // A photo cut short while copying still shows its upper part.
        if (drawn && i >= bytes.size - 1) return out.writeByte(0xFF).writeByte(EOI).readByteArray()
        if (at(i) != 0xFF) return null
        val marker = at(i + 1)
        if (marker == 0xFF) { i++; continue }       // padding
        if (marker == EOI) return if (drawn) out.write(bytes, i, 2).readByteArray() else null
        if (marker < 0xC0 || marker == SOI || marker in RESTARTS) return null

        val body = i + 4
        var end = i + 2 + ((at(i + 2) shl 8) or at(i + 3))
        if (end < body || end > bytes.size) return null
        val keep = when (marker) {
            0xE0 -> tagged(body, "JFIF")
            0xE2 -> tagged(body, "ICC_PROFILE")     // colours
            0xEE -> tagged(body, "Adobe")           // colour transform
            else -> marker <= 0xDF                  // tables, frame and scan headers
        }
        if (marker == SOS) {
            drawn = true
            // The compressed picture runs up to the next real marker.
            while (end < bytes.size && !(at(end) == 0xFF && at(end + 1).let { it != 0 && it != 0xFF && it !in RESTARTS })) end++
        }
        if (keep) out.write(bytes, i, end - i)
        i = end
    }
}
