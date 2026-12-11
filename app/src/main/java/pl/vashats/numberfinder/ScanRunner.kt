package pl.vashats.numberfinder

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.util.Log
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognizer
import kotlin.math.max

/** Everything kept from one high-detail scan, so the query can be changed on the frozen photo without re-running OCR. */
class ScanData(
    val uprightW: Int,
    val uprightH: Int,
    val captureW: Int,
    val captureH: Int,
    val results: List<TileResult>,
    val display: Bitmap,
    val failedTiles: Int,
    val tookMs: Long,
)

/**
 * Runs ML Kit over a full-resolution JPEG in overlapping tiles. Blocking: call from a background thread.
 *
 * Everything is done in the *upright* picture: each tile is decoded from the raw JPEG (BitmapRegionDecoder, no full-size
 * bitmap in memory), rotated upright ourselves and given to ML Kit with rotation 0, so coordinates are unambiguous.
 */
object ScanRunner {
    private const val TAG = "NumberFinder"
    const val TILE = 1280              // tile edge in sampled pixels (digits stay far above ML Kit's ~16-20 px minimum)
    const val OVERLAP = 256            // 20%: a 4-digit number always fits whole inside the overlap
    const val MAX_LONG_SIDE = 4608     // above this the picture is decoded at 1/2 (1/4, ...) to bound the tile count
    const val OVERVIEW_LONG_SIDE = 2048
    const val DISPLAY_LONG_SIDE = 3200

    fun scan(
        jpeg: ByteArray,
        rotation: Int,
        recognizer: TextRecognizer,
        onProgress: (done: Int, total: Int) -> Unit,
        cancelled: () -> Boolean,
    ): ScanData {
        val t0 = System.currentTimeMillis()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, bounds)
        val rawW = bounds.outWidth
        val rawH = bounds.outHeight
        val (uw, uh) = ViewTransform.uprightSize(rawW, rawH, rotation)
        val sample = TileGrid.sampleFor(max(uw, uh), MAX_LONG_SIDE)
        val tiles = TileGrid.tiles(uw, uh, TILE * sample, OVERLAP * sample)
        val total = tiles.size + 1
        Log.i(TAG, "scan: raw ${rawW}x$rawH rotation=$rotation upright ${uw}x$uh sample=$sample tiles=${tiles.size}")

        val rot = Matrix().apply { postRotate(rotation.toFloat()) }
        val results = ArrayList<TileResult>()
        var failed = 0
        var done = 0

        fun ocr(bmp: Bitmap): List<OcrLine>? = try {
            MlKitAdapter.toLines(Tasks.await(recognizer.process(InputImage.fromBitmap(bmp, 0))))
        } catch (e: Exception) {
            Log.w(TAG, "tile OCR failed", e); null
        }

        // 1) overview of the whole picture: catches big text that would be cut by tiles
        run {
            val o = BitmapFactory.Options().apply { inSampleSize = TileGrid.sampleFor(max(rawW, rawH), OVERVIEW_LONG_SIDE) }
            val raw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, o)
            val up = rotate(raw, rot)
            val lines = ocr(up)
            if (lines == null) failed++ else {
                val sx = uw.toFloat() / up.width
                val sy = uh.toFloat() / up.height
                results.add(TileResult(IRect(0, 0, uw, uh), ScanMerger.transformLines(lines, sx, sy, 0f, 0f)))
            }
            up.recycle()
            onProgress(++done, total)
        }

        // 2) detail tiles
        val decoder = BitmapRegionDecoder.newInstance(jpeg, 0, jpeg.size, false)
        try {
            for (t in tiles) {
                if (cancelled()) break
                val rawRect = TileGrid.uprightRectToRaw(t, rawW, rawH, rotation)
                val o = BitmapFactory.Options().apply { inSampleSize = sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
                val raw = decoder.decodeRegion(Rect(rawRect.x, rawRect.y, rawRect.right, rawRect.bottom), o)
                if (raw == null) { failed++; onProgress(++done, total); continue }
                val up = rotate(raw, rot)
                val lines = ocr(up)
                if (lines == null) failed++ else {
                    val sx = t.w.toFloat() / up.width
                    val sy = t.h.toFloat() / up.height
                    results.add(TileResult(t, ScanMerger.transformLines(lines, sx, sy, t.x.toFloat(), t.y.toFloat())))
                }
                up.recycle()
                onProgress(++done, total)
            }
        } finally {
            decoder.recycle()
        }

        // 3) the frozen photo shown to the user
        val dopt = BitmapFactory.Options().apply { inSampleSize = TileGrid.sampleFor(max(rawW, rawH), DISPLAY_LONG_SIDE) }
        val draw = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, dopt)
        val display = rotate(draw, rot)

        return ScanData(uw, uh, rawW, rawH, results, display, failed, System.currentTimeMillis() - t0)
    }

    private fun rotate(src: Bitmap, m: Matrix): Bitmap {
        val deg = FloatArray(9).also { m.getValues(it) }
        if (deg[Matrix.MSCALE_X] > 0.999f && deg[Matrix.MSCALE_Y] > 0.999f) return src   // identity
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (out !== src) src.recycle()
        return out
    }
}
