package pl.vashats.numberfinder

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.net.Uri
import android.util.Log
import androidx.exifinterface.media.ExifInterface
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max

/** A photo on disk (always a JPEG/PNG the region decoder can read) plus how to turn it upright. Never held fully in memory. */
class PhotoFile(val path: String, val rawW: Int, val rawH: Int, val rotation: Int) {
    val uprightW: Int get() = ViewTransform.uprightSize(rawW, rawH, rotation).first
    val uprightH: Int get() = ViewTransform.uprightSize(rawW, rawH, rotation).second
    val megapixels: Float get() = rawW.toFloat() * rawH / 1_000_000f
}

object Photo {
    private const val TAG = "NumberFinder"

    fun dir(context: Context): File = File(context.cacheDir, "photos").apply { mkdirs() }

    fun clearOld(context: Context, keep: String? = null) {
        dir(context).listFiles()?.forEach { if (it.absolutePath != keep) it.delete() }
    }

    /** Copies any picked / shared / captured Uri into our cache and reads size + EXIF rotation. Returns null if unreadable. */
    fun fromUri(context: Context, uri: Uri, name: String = "photo-${System.currentTimeMillis()}.jpg"): PhotoFile? {
        val dest = File(dir(context), name)
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(dest).use { input.copyTo(it) }
            } ?: return null
            open(context, dest)
        } catch (e: Exception) {
            Log.w(TAG, "could not import $uri", e)
            null
        }
    }

    /** Reads bounds and EXIF orientation of a file; converts to JPEG if the region decoder cannot handle the format (e.g. HEIC). */
    fun open(context: Context, file: File): PhotoFile? {
        val rotation = try {
            ExifRotation.fromOrientation(ExifInterface(file.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL))
        } catch (e: Exception) { 0 }
        val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, b)
        if (b.outWidth > 0 && b.outHeight > 0 && regionDecoderOk(file)) {
            Log.i(TAG, "photo ${b.outWidth}x${b.outHeight} exifRotation=$rotation ${file.length() / 1024} KB")
            return PhotoFile(file.absolutePath, b.outWidth, b.outHeight, rotation)
        }
        return convertToJpeg(context, file, rotation)
    }

    private fun regionDecoderOk(file: File): Boolean = try {
        BitmapRegionDecoder.newInstance(file.absolutePath, false)?.also { it.recycle() } != null
    } catch (e: Exception) { false }

    /** Fallback for formats BitmapRegionDecoder cannot read: decode (at most ~8192 px long side), bake the rotation in, save as JPEG. */
    private fun convertToJpeg(context: Context, src: File, rotation: Int): PhotoFile? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(src.absolutePath, bounds)
        if (bounds.outWidth <= 0) return null
        val opts = BitmapFactory.Options().apply { inSampleSize = TileGrid.sampleFor(max(bounds.outWidth, bounds.outHeight), 8192) }
        val bmp = BitmapFactory.decodeFile(src.absolutePath, opts) ?: return null
        val up = if (rotation == 0) bmp else Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)
        val out = File(dir(context), "converted-${System.currentTimeMillis()}.jpg")
        FileOutputStream(out).use { up.compress(Bitmap.CompressFormat.JPEG, 95, it) }
        val w = up.width; val h = up.height
        if (up !== bmp) bmp.recycle()
        up.recycle()
        src.delete()
        Log.i(TAG, "converted unsupported image to JPEG ${w}x$h")
        return PhotoFile(out.absolutePath, w, h, 0)
    }
}
