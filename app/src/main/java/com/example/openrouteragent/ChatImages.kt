package com.example.openrouteragent

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ImageDecoder
import android.net.Uri
import android.os.Build
import com.caverock.androidsvg.SVG
import kotlinx.serialization.Serializable
import okio.buffer
import okio.source
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.Base64
import java.util.UUID

internal const val MAX_CHAT_IMAGES = 4
internal const val MAX_CHAT_IMAGE_BYTES = 4L * 1024 * 1024
internal const val MAX_GENERATED_IMAGE_BYTES = 24L * 1024 * 1024
private val rasterTypes = setOf("image/png", "image/jpeg", "image/webp", "image/gif")
private val imageDataHeader = Regex("data:(image/[a-z0-9+.-]+);base64,", RegexOption.IGNORE_CASE)
private val imageId = Regex("[a-f0-9-]{36}")
private const val MAX_IMPORTED_IMAGE_BYTES = 24L * 1024 * 1024

@Serializable
data class ChatImage(val owner: String, val id: String, val name: String, val mimeType: String)

/** Stores image bytes outside the chat database. The transcript only contains references. */
internal class ChatImageStore(context: Context, temporary: Boolean = false) {
    private val root = File(if (temporary) context.cacheDir else context.noBackupFilesDir, "chat-images")
    private val resolver = context.contentResolver

    fun import(owner: String, uri: Uri, bytesRemaining: Long): ChatImage {
        if (bytesRemaining <= 0) throw IOException("Attached images must total 4 MiB or less.")
        val bytes = resolver.openDocumentInput(uri).source().buffer().use {
            if (it.request(MAX_IMPORTED_IMAGE_BYTES + 1)) throw IOException("Choose an image smaller than 24 MiB.")
            it.readByteArray()
        }
        val mime = rasterMime(bytes)
        val name = runCatching { resolver.documentDisplayName(uri)?.take(180) }.getOrNull()
        if (mime in rasterTypes && bytes.size <= bytesRemaining) {
            val type = checkNotNull(mime)
            return write(owner, name ?: "Attachment.${extension(type)}", type, bytes)
        }
        val bitmap = try {
            if (Build.VERSION.SDK_INT >= 28) {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(ByteBuffer.wrap(bytes))) { decoder, info, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    decoder.setTargetSampleSize(sampleSize(info.size.width, info.size.height, 1800))
                }
            } else {
                val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
                options.inJustDecodeBounds = false
                options.inSampleSize = sampleSize(options.outWidth, options.outHeight, 1800)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
            }
        } catch (_: IOException) {
            null
        } ?: throw IOException("Android could not read this image. Choose a JPEG, PNG, WebP, or GIF.")
        val resized = ByteArrayOutputStream()
        try {
            bitmap.compress(Bitmap.CompressFormat.WEBP, 85, resized)
        } finally {
            bitmap.recycle()
        }
        if (resized.size() == 0 || resized.size() > bytesRemaining) {
            throw IOException("Attached images must total 4 MiB or less.")
        }
        return write(owner, "${name?.substringBeforeLast('.') ?: "Attachment"}.webp", "image/webp", resized.toByteArray())
    }

    fun generated(owner: String, dataUrl: String): ChatImage {
        val header = imageDataHeader.find(dataUrl)?.takeIf { it.range.first == 0 }
            ?: throw IOException("OpenRouter returned an unsupported image format.")
        val start = header.range.last + 1
        if (dataUrl.length - start > ((MAX_GENERATED_IMAGE_BYTES + 2) / 3) * 4) {
            throw IOException("OpenRouter returned an image larger than 24 MiB.")
        }
        val bytes = try {
            Base64.getDecoder().decode(dataUrl.substring(start))
        } catch (_: IllegalArgumentException) {
            throw IOException("OpenRouter returned invalid image data.")
        }
        if (bytes.isEmpty() || bytes.size > MAX_GENERATED_IMAGE_BYTES) {
            throw IOException("OpenRouter returned an empty or oversized image.")
        }
        val mime = rasterMime(bytes)?.takeIf { it in rasterTypes }
            ?: header.groupValues[1].lowercase().takeIf { it == "image/svg+xml" }
            ?: throw IOException("OpenRouter returned an unsupported image format.")
        val id = UUID.randomUUID().toString()
        return write(owner, "image-${id.take(8)}.${extension(mime)}", mime, bytes, id)
    }

    fun size(image: ChatImage): Long = file(image).length()

    fun dataUrl(image: ChatImage): String {
        val encoded = Base64.getEncoder().encodeToString(file(image).readBytes())
        return "data:${image.mimeType};base64,$encoded"
    }

    fun delete(image: ChatImage) { file(image).delete() }

    fun deleteOwner(owner: String) {
        if (!imageId.matches(owner)) return
        folder(owner).listFiles()?.forEach { it.delete() }
        folder(owner).delete()
    }

    fun export(image: ChatImage, destination: Uri) {
        file(image).inputStream().use { input ->
            resolver.openDocumentOutput(destination).use { input.copyTo(it) }
        }
    }

    fun preview(image: ChatImage, maxEdge: Int): Bitmap? {
        val file = file(image)
        if (image.mimeType == "image/svg+xml") {
            val svg = file.inputStream().use(SVG::getFromInputStream)
            val ratio = svg.documentAspectRatio.takeIf { it.isFinite() && it > 0 } ?: 1f
            val width = (maxEdge * minOf(ratio, 1f)).toInt().coerceAtLeast(1)
            val height = (maxEdge / maxOf(ratio, 1f)).toInt().coerceAtLeast(1)
            val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
            Canvas(bitmap).drawPicture(svg.renderToPicture(width, height))
            return bitmap
        }
        if (Build.VERSION.SDK_INT >= 28) {
            return ImageDecoder.decodeBitmap(ImageDecoder.createSource(file)) { decoder, info, _ ->
                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                decoder.setTargetSampleSize(sampleSize(info.size.width, info.size.height, maxEdge))
            }
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        options.inJustDecodeBounds = false
        options.inSampleSize = sampleSize(options.outWidth, options.outHeight, maxEdge)
        return BitmapFactory.decodeFile(file.path, options)
    }

    private fun write(owner: String, name: String, mime: String, bytes: ByteArray,
        id: String = UUID.randomUUID().toString()): ChatImage {
        val image = ChatImage(owner, id, name, mime)
        val file = file(image)
        file.parentFile?.mkdirs()
        try {
            file.writeBytes(bytes)
        } catch (error: IOException) {
            file.delete()
            throw error
        }
        return image
    }

    private fun file(image: ChatImage): File {
        require(imageId.matches(image.id))
        return File(folder(image.owner), image.id)
    }

    private fun folder(owner: String): File {
        require(imageId.matches(owner))
        return File(root, owner)
    }
}

private fun sampleSize(width: Int, height: Int, maxEdge: Int): Int {
    var sample = 1
    while (maxOf(width, height) / sample > maxEdge) sample *= 2
    return sample
}

private fun rasterMime(bytes: ByteArray): String? {
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    return options.outMimeType?.takeIf { options.outWidth > 0 && options.outHeight > 0 }
}

private fun extension(mime: String): String = when (mime) {
    "image/jpeg" -> "jpg"
    "image/svg+xml" -> "svg"
    else -> mime.substringAfter('/')
}
