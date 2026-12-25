package com.carettafriends.data

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.os.Build
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer

actual fun decodeImageBytes(bytes: ByteArray, maxPx: Int): ImageBitmap? = runCatching {
    // Two passes: read the dimensions without allocating, then decode with the smallest
    // power-of-two subsample that still covers [maxPx].
    val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, probe)
    val longest = maxOf(probe.outWidth, probe.outHeight)
    var sample = 1
    while (longest / sample > maxPx) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)?.asImageBitmap()
}.getOrNull()

private const val SHARED_MAX_PX = 4096

actual fun reencodeAsJpeg(bytes: ByteArray): ByteArray? = runCatching {
    val bitmap = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        // Reads HEIC and turns the picture upright.
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > SHARED_MAX_PX) {
                decoder.setTargetSize(
                    (info.size.width * SHARED_MAX_PX / longest).coerceAtLeast(1),
                    (info.size.height * SHARED_MAX_PX / longest).coerceAtLeast(1),
                )
            }
        }
    } else {
        // Android 8: no HEIC there, but PNG and WebP open.
        val probe = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, probe)
        var sample = 1
        while (maxOf(probe.outWidth, probe.outHeight) / sample > SHARED_MAX_PX) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@runCatching null
    }
    val out = ByteArrayOutputStream()
    if (bitmap.compress(Bitmap.CompressFormat.JPEG, 90, out)) out.toByteArray() else null
}.getOrNull()
