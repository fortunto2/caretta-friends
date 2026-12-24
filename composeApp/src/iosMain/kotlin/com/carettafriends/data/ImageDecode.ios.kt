package com.carettafriends.data

import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.autoreleasepool
import kotlinx.cinterop.useContents
import kotlinx.cinterop.usePinned
import org.jetbrains.skia.Image
import org.jetbrains.skia.Surface
import org.jetbrains.skia.Rect
import org.jetbrains.skia.SamplingMode
import platform.CoreGraphics.CGRectMake
import platform.CoreGraphics.CGSizeMake
import platform.Foundation.NSData
import platform.Foundation.create
import platform.UIKit.UIGraphicsImageRenderer
import platform.UIKit.UIGraphicsImageRendererFormat
import platform.UIKit.UIImage
import platform.posix.memcpy

actual fun decodeImageBytes(bytes: ByteArray, maxPx: Int): ImageBitmap? = runCatching {
    val image = Image.makeFromEncoded(bytes)
    val longest = maxOf(image.width, image.height)
    if (longest <= maxPx) return@runCatching image.toComposeImageBitmap()
    // Scale down before handing it to Compose: a 12 MP photo behind a 52dp thumbnail is 48 MB of
    // bitmap either way, and a feed holds a dozen of them.
    val scale = maxPx.toFloat() / longest
    val w = (image.width * scale).toInt().coerceAtLeast(1)
    val h = (image.height * scale).toInt().coerceAtLeast(1)
    val surface = Surface.makeRasterN32Premul(w, h)
    surface.canvas.drawImageRect(
        image,
        Rect.makeWH(image.width.toFloat(), image.height.toFloat()),
        Rect.makeWH(w.toFloat(), h.toFloat()),
        SamplingMode.LINEAR,
        null,
        true,
    )
    surface.makeImageSnapshot().toComposeImageBitmap()
}.getOrNull()

private const val SHARED_MAX_PX = 4096.0

/** Drawn by UIKit: it reads HEIC, which Skia here does not, and turns the picture upright. */
@OptIn(ExperimentalForeignApi::class, kotlinx.cinterop.BetaInteropApi::class)
actual fun reencodeAsJpeg(bytes: ByteArray): ByteArray? = runCatching {
    if (bytes.isEmpty()) return@runCatching null
    autoreleasepool {
        val source = bytes.usePinned { NSData.create(bytes = it.addressOf(0), length = bytes.size.toULong()) }
        val image = UIImage.imageWithData(source) ?: return@autoreleasepool null
        val (width, height) = image.size.useContents { width * image.scale to height * image.scale }
        val scale = minOf(1.0, SHARED_MAX_PX / maxOf(width, height))
        val format = UIGraphicsImageRendererFormat.defaultFormat()
        format.scale = 1.0
        format.opaque = true
        val jpeg = UIGraphicsImageRenderer(size = CGSizeMake(width * scale, height * scale), format = format)
            .JPEGDataWithCompressionQuality(0.9) { image.drawInRect(CGRectMake(0.0, 0.0, width * scale, height * scale)) }
        ByteArray(jpeg.length.toInt()).also { out ->
            if (out.isNotEmpty()) out.usePinned { memcpy(it.addressOf(0), jpeg.bytes, jpeg.length) }
        }
    }
}.getOrNull()
