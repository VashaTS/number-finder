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

/** Everything kept from a photo, so the query can change and deeper passes can be added without redoing earlier work. */
class ScanData(val photo: PhotoFile, val base: Bitmap, val source: String) {
    val results = ArrayList<TileResult>()
    val stagesDone = LinkedHashSet<Stage>()
    val stageMs = LinkedHashMap<Stage, Long>()
    var failedTiles = 0
    var note = ""            // e.g. extension mode used for the in-app still

    fun remaining(): List<StageSpec> = StagePlan.stages(photo.uprightW, photo.uprightH).filter { it.stage !in stagesDone }
    fun merged(query: String) = ScanMerger.merge(results, query, photo.uprightW, photo.uprightH)
}

/**
 * Runs ML Kit over a photo file in overlapping tiles, pass by pass. Blocking: call from a background thread.
 * Each tile is decoded straight from the file at full resolution (BitmapRegionDecoder: the full picture is never held
 * in memory), rotated upright by us and OCR'd with rotation 0 so the coordinates are unambiguous.
 */
object ScanRunner {
    private const val TAG = "NumberFinder"
    const val OVERVIEW_LONG_SIDE = 2048
    const val BASE_LONG_SIDE = 2048

    fun loadBase(photo: PhotoFile): Bitmap {
        val o = BitmapFactory.Options().apply { inSampleSize = TileGrid.sampleFor(max(photo.rawW, photo.rawH), BASE_LONG_SIDE) }
        val raw = BitmapFactory.decodeFile(photo.path, o) ?: Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)
        return rotate(raw, rotationMatrix(photo.rotation))
    }

    /**
     * Runs [specs] in order and records the results into [data]. After each pass, if [stopWhenFound] and [query] is not
     * empty and something matched, the remaining passes are skipped. [onProgress] gets (stage, done, total).
     */
    fun run(
        data: ScanData,
        specs: List<StageSpec>,
        recognizer: TextRecognizer,
        query: String,
        stopWhenFound: Boolean,
        onProgress: (Stage, Int, Int) -> Unit,
        cancelled: () -> Boolean,
    ) {
        val photo = data.photo
        val rot = rotationMatrix(photo.rotation)
        val decoder = BitmapRegionDecoder.newInstance(photo.path, false)
        try {
            for (spec in specs) {
                if (cancelled()) return
                val t0 = System.currentTimeMillis()
                val tiles = TileGrid.tiles(photo.uprightW, photo.uprightH, spec.tileFull, spec.overlapFull)
                val total = tiles.size + if (spec.overview) 1 else 0
                var done = 0
                Log.i(TAG, "scan pass ${spec.stage}: photo ${photo.rawW}x${photo.rawH} rot=${photo.rotation} sample=${spec.sample} upscale=${spec.upscale} tiles=${tiles.size}")
                onProgress(spec.stage, 0, total)

                if (spec.overview) {
                    val o = BitmapFactory.Options().apply { inSampleSize = TileGrid.sampleFor(max(photo.rawW, photo.rawH), OVERVIEW_LONG_SIDE) }
                    val raw = BitmapFactory.decodeFile(photo.path, o)
                    if (raw != null) {
                        val up = rotate(raw, rot)
                        val lines = ocr(recognizer, up)
                        if (lines != null) {
                            data.results.add(TileResult(IRect(0, 0, photo.uprightW, photo.uprightH),
                                ScanMerger.transformLines(lines, photo.uprightW.toFloat() / up.width, photo.uprightH.toFloat() / up.height, 0f, 0f)))
                        } else data.failedTiles++
                        up.recycle()
                    } else data.failedTiles++
                    onProgress(spec.stage, ++done, total)
                }

                for (t in tiles) {
                    if (cancelled()) return
                    val rr = TileGrid.uprightRectToRaw(t, photo.rawW, photo.rawH, photo.rotation)
                    val o = BitmapFactory.Options().apply { inSampleSize = spec.sample; inPreferredConfig = Bitmap.Config.ARGB_8888 }
                    val raw = try { decoder.decodeRegion(Rect(rr.x, rr.y, rr.right, rr.bottom), o) } catch (e: Exception) { null }
                    if (raw == null) { data.failedTiles++; onProgress(spec.stage, ++done, total); continue }
                    var up = rotate(raw, rot)
                    if (spec.upscale > 1) {
                        val scaled = Bitmap.createScaledBitmap(up, up.width * spec.upscale, up.height * spec.upscale, true)
                        if (scaled !== up) up.recycle()
                        up = scaled
                    }
                    val lines = ocr(recognizer, up)
                    if (lines == null) data.failedTiles++ else {
                        data.results.add(TileResult(t, ScanMerger.transformLines(lines, t.w.toFloat() / up.width, t.h.toFloat() / up.height, t.x.toFloat(), t.y.toFloat())))
                    }
                    up.recycle()
                    onProgress(spec.stage, ++done, total)
                }
                data.stagesDone.add(spec.stage)
                data.stageMs[spec.stage] = System.currentTimeMillis() - t0
                Log.i(TAG, "scan pass ${spec.stage} done in ${data.stageMs[spec.stage]} ms")
                if (stopWhenFound && query.isNotEmpty() && data.merged(query).matches.isNotEmpty()) return
            }
        } finally {
            decoder.recycle()
        }
    }

    private fun ocr(rec: TextRecognizer, bmp: Bitmap): List<OcrLine>? = try {
        MlKitAdapter.toLines(Tasks.await(rec.process(InputImage.fromBitmap(bmp, 0))))
    } catch (e: Exception) {
        Log.w(TAG, "tile OCR failed", e); null
    }

    fun rotationMatrix(rotation: Int) = Matrix().apply { postRotate(rotation.toFloat()) }

    fun rotate(src: Bitmap, m: Matrix): Bitmap {
        val v = FloatArray(9).also { m.getValues(it) }
        if (v[Matrix.MSCALE_X] > 0.999f && v[Matrix.MSCALE_Y] > 0.999f) return src   // identity
        val out = Bitmap.createBitmap(src, 0, 0, src.width, src.height, m, true)
        if (out !== src) src.recycle()
        return out
    }
}
