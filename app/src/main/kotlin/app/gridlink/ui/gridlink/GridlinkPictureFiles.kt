package app.gridlink.ui.gridlink

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import app.gridlink.core.jmap.OutgoingLimits
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

/**
 * The files behind the pictures in the composer (support 12-17-2026). See GridlinkPictures.kt.
 *
 * Each picture gets a folder in the cache named after its Content-ID: the untouched original as the
 * user picked it, and one file per size the moment that size is first wanted. Everything is local
 * and temporary; nothing leaves the phone until the message is sent or saved as a draft, when the
 * sender turns the chosen size's file into an inline part.
 */
object GridlinkPictureFiles {

    private const val DIR = "compose-pictures"
    private const val ORIGINAL = "original"
    private const val JPEG_QUALITY = 85

    /** What [import] learned about a picked picture. */
    data class Imported(val cid: String, val width: Int, val height: Int, val png: Boolean)

    private fun folder(context: Context, cid: String): File {
        val safe = cid.substringBefore('@').filter { it.isLetterOrDigit() || it == '-' }
        // A Content-ID with nothing usable in it still gets a folder of its own, never the parent.
        return File(File(context.cacheDir, DIR), safe.ifEmpty { "cid-" + Integer.toHexString(cid.hashCode()) })
    }

    /**
     * Copy the picture at [uri] in and measure it, the right way up. Throws with no message for a
     * file that is not a picture or cannot be read; the caller shows its own sentence.
     */
    suspend fun import(context: Context, uri: Uri): Imported = withContext(Dispatchers.IO) {
        val cid = "${UUID.randomUUID()}@gridlink"
        val dir = folder(context, cid).apply { mkdirs() }
        val original = File(dir, ORIGINAL)
        val bytes = context.contentResolver.openInputStream(uri)?.use {
            OutgoingLimits.readAtMost(it, OutgoingLimits.ATTACHMENT_MAX_BYTES)
        } ?: error("unreadable")
        original.writeBytes(bytes)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(original.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            dir.deleteRecursively()
            error("not a picture")
        }
        val turned = sideways(rotation(original))
        Imported(
            cid = cid,
            width = if (turned) bounds.outHeight else bounds.outWidth,
            height = if (turned) bounds.outWidth else bounds.outHeight,
            png = bounds.outMimeType == "image/png",
        )
    }

    /**
     * The file to send for [picture] at its size, made once and kept. JPEG at quality 85 for photos;
     * a PNG stays a PNG (screenshots, transparency). Original sends the picked file untouched.
     */
    suspend fun render(context: Context, picture: GridlinkPicture): File = withContext(Dispatchers.IO) {
        val dir = folder(context, picture.cid)
        val original = File(dir, ORIGINAL)
        val png = isPng(original)
        // Original goes out untouched only when it is a JPEG or PNG, which every mail app shows. A
        // HEIC, WebP or other photo is turned into a full-size JPEG instead of being sent under the
        // wrong type to people whose mail app cannot open it.
        val untouched = png || isJpeg(original)
        if (picture.sourceWidth <= 0) return@withContext original
        if (picture.size == GridlinkPictureSize.ORIGINAL && untouched) return@withContext original
        val out = File(dir, picture.size.name.lowercase() + if (png) ".png" else ".jpg")
        if (out.exists() && out.length() > 0) return@withContext out
        val (w, h) = picture.sentWidth to picture.sentHeight
        val bitmap = decodeScaled(original, w, h)
        // Written aside and renamed into place, so a second caller (the size bar measuring while
        // Send reads) never sees a half-written file, and a failed write leaves nothing behind.
        val partial = File.createTempFile(out.name, ".part", dir)
        try {
            partial.outputStream().use {
                bitmap.compress(if (png) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, JPEG_QUALITY, it)
            }
            if (!partial.renameTo(out) && !(out.exists() && out.length() > 0)) error("could not save the picture")
        } finally {
            partial.delete()
            bitmap.recycle()
        }
        out
    }

    /** A bitmap of [picture] no wider than [maxWidthPx], the right way up, for drawing in the composer. */
    suspend fun preview(context: Context, picture: GridlinkPicture, maxWidthPx: Int): Bitmap? =
        withContext(Dispatchers.IO) {
            val original = File(folder(context, picture.cid), ORIGINAL)
            if (!original.exists()) return@withContext null
            val w = picture.sourceWidth.takeIf { it > 0 } ?: return@withContext null
            val target = minOf(w, maxWidthPx.coerceAtLeast(1))
            val h = maxOf(1, (picture.sourceHeight.toLong() * target / w).toInt())
            runCatching { decodeScaled(original, target, h) }.getOrNull()
        }

    /** Whether the picture [cid]'s original is still on the phone. */
    fun has(context: Context, cid: String): Boolean = File(folder(context, cid), ORIGINAL).exists()

    /** The mime type of the file [render] made. */
    fun mimeOf(file: File): String = if (isPng(file)) "image/png" else "image/jpeg"

    /** Remove a picture's files once it is no longer in any composer. */
    fun forget(context: Context, cid: String) {
        folder(context, cid).deleteRecursively()
    }

    /**
     * Keep a file that already IS the picture (a saved draft's inline part, reopened) as its
     * original, and measure it. The draft's own file is the picture now: nothing larger exists.
     */
    suspend fun adopt(context: Context, cid: String, bytes: ByteArray): Imported = withContext(Dispatchers.IO) {
        // A fresh folder: sizes made from an earlier copy of this picture must not be reused.
        val dir = folder(context, cid).apply {
            deleteRecursively()
            mkdirs()
        }
        val original = File(dir, ORIGINAL)
        original.writeBytes(bytes)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(original.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            dir.deleteRecursively()
            error("not a picture")
        }
        val turned = sideways(rotation(original))
        Imported(
            cid = cid,
            width = if (turned) bounds.outHeight else bounds.outWidth,
            height = if (turned) bounds.outWidth else bounds.outHeight,
            png = bounds.outMimeType == "image/png",
        )
    }

    private fun isPng(file: File): Boolean = startsWith(file, PNG_SIGNATURE)

    private fun isJpeg(file: File): Boolean = startsWith(file, JPEG_SIGNATURE)

    private fun startsWith(file: File, signature: ByteArray): Boolean {
        val head = ByteArray(signature.size)
        val read = runCatching { file.inputStream().use { it.read(head) } }.getOrDefault(0)
        return read == head.size && head.contentEquals(signature)
    }

    /** Decode [file] at about [w] x [h] (after rotation), sampling down first so a 48 MP photo fits in memory. */
    private fun decodeScaled(file: File, w: Int, h: Int): Bitmap {
        val degrees = rotation(file)
        val turned = sideways(degrees)
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        val rawW = if (turned) h else w
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= rawW) sample *= 2
        val decoded = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: error("not a picture")
        val matrix = Matrix().apply {
            postRotate(degrees.toFloat())
        }
        val upright = if (degrees != 0) {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
                if (it !== decoded) decoded.recycle()
            }
        } else {
            decoded
        }
        if (upright.width == w && upright.height == h) return upright
        return Bitmap.createScaledBitmap(upright, w, h, true).also { if (it !== upright) upright.recycle() }
    }

    /** How far the camera says the picture must turn to stand upright, in degrees. */
    private fun rotation(file: File): Int = runCatching {
        val tag = ExifInterface(file.path)
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        when (tag) {
            ExifInterface.ORIENTATION_ROTATE_90 -> QUARTER_TURN
            ExifInterface.ORIENTATION_ROTATE_180 -> QUARTER_TURN * 2
            ExifInterface.ORIENTATION_ROTATE_270 -> -QUARTER_TURN
            else -> 0
        }
    }.getOrDefault(0)

    /** A quarter or three-quarter turn swaps width and height. */
    private fun sideways(degrees: Int): Boolean = degrees % (QUARTER_TURN * 2) != 0

    private const val QUARTER_TURN = 90

    private val PNG_SIGNATURE = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
    private val JPEG_SIGNATURE = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
}
