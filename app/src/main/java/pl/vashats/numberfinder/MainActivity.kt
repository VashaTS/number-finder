package pl.vashats.numberfinder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.widget.ProgressBar
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.util.Size
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import android.widget.ToggleButton
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.camera.view.transform.CoordinateTransform
import androidx.camera.view.transform.ImageProxyTransformFactory
import androidx.camera.view.transform.OutputTransform
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(androidx.camera.view.TransformExperimental::class, androidx.camera.core.ExperimentalGetImage::class)
class MainActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var queryField: EditText
    private lateinit var countView: TextView
    private lateinit var torchButton: ToggleButton
    private lateinit var zoomButton: TextView
    private lateinit var scanPhoto: ScanPhotoView
    private lateinit var bottomPanel: View
    private lateinit var scanButton: Button
    private lateinit var autoToggle: ToggleButton
    private lateinit var scanProgress: ProgressBar
    private lateinit var permissionPanel: View
    private lateinit var permissionText: TextView
    private lateinit var permissionButton: Button

    private var recognizer: TextRecognizer? = null
    private var scanRecognizer: TextRecognizer? = null
    private lateinit var scanExecutor: ExecutorService
    private var imageCapture: ImageCapture? = null
    private val handler = Handler(Looper.getMainLooper())
    @Volatile private var scanBusy = false
    @Volatile private var scanCancelled = false
    private var photoMode = false
    private var scanData: ScanData? = null
    private var autoScan = false
    private var lastCaptureInfo = ""
    @Volatile private var lastOcrMs = 0L
    private val autoRunnable = Runnable { autoTick() }
    private lateinit var analysisExecutor: ExecutorService
    private var camera: Camera? = null
    private var cameraStarted = false
    private var permissionAskedOnce = false

    @Volatile private var query: String = ""
    @Volatile private var debugOn = false
    private var lastLoggedW = 0
    private var lastLoggedH = 0
    private val smoother = MatchSmoother(holdMs = 800L)
    private var lastResultAt = 0L

    private val zoomSteps = floatArrayOf(1f, 2f, 3f, 5f)
    private var zoomStepIndex = 0

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) showCamera() else showPermissionDenied()
        }

    @SuppressLint("ClickableViewAccessibility")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        analysisExecutor = Executors.newSingleThreadExecutor()
        scanExecutor = Executors.newSingleThreadExecutor()

        previewView = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        queryField = findViewById(R.id.query)
        countView = findViewById(R.id.count)
        torchButton = findViewById(R.id.torch)
        zoomButton = findViewById(R.id.zoom)
        scanPhoto = findViewById(R.id.scanPhoto)
        bottomPanel = findViewById(R.id.bottomPanel)
        scanButton = findViewById(R.id.scanButton)
        autoToggle = findViewById(R.id.autoToggle)
        scanProgress = findViewById(R.id.scanProgress)
        permissionPanel = findViewById(R.id.permissionPanel)
        permissionText = findViewById(R.id.permissionText)
        permissionButton = findViewById(R.id.permissionButton)

        // Edge-to-edge: keep the controls out of the system bars.
        val topBar = findViewById<View>(R.id.topBar)
        val topPad = topBar.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(topBar.paddingLeft, topPad + bars.top, topBar.paddingRight, topBar.paddingBottom)
            bottomPanel.setPadding(bottomPanel.paddingLeft, bottomPanel.paddingTop, bottomPanel.paddingRight,
                (16 * resources.displayMetrics.density).toInt() + bars.bottom)
            insets
        }

        queryField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = DigitMatcher.normalizeQuery(s?.toString().orEmpty())
                smoother.reset()
                overlay.setQuads(emptyList())
                if (photoMode) showScanMatches() else updateCount(0)
            }
        })
        queryField.setOnEditorActionListener { v, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
                v.clearFocus()
                true
            } else false
        }

        torchButton.setOnCheckedChangeListener { _, on ->
            val cam = camera
            if (cam != null && cam.cameraInfo.hasFlashUnit()) cam.cameraControl.enableTorch(on)
            else if (on) {
                Toast.makeText(this, R.string.no_torch, Toast.LENGTH_SHORT).show()
                torchButton.isChecked = false
            }
        }

        zoomButton.setOnClickListener {
            zoomStepIndex = (zoomStepIndex + 1) % zoomSteps.size
            setZoom(zoomSteps[zoomStepIndex])
        }

        countView.setOnLongClickListener {
            debugOn = !debugOn
            if (!debugOn) overlay.setDebug(emptyList(), null)
            if (photoMode) showScanMatches()
            Toast.makeText(this, if (debugOn) R.string.debug_on else R.string.debug_off, Toast.LENGTH_SHORT).show()
            true
        }
        scanButton.setOnClickListener { if (photoMode) leavePhotoMode() else startScan(auto = false) }
        autoToggle.setOnCheckedChangeListener { _, on ->
            autoScan = on
            handler.removeCallbacks(autoRunnable)
            if (on) {
                if (query.isEmpty()) Toast.makeText(this, R.string.scan_type_first, Toast.LENGTH_SHORT).show()
                handler.postDelayed(autoRunnable, 1500)
            }
        }
        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (photoMode) leavePhotoMode() else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })
        setupTouch()
        updateCount(0)
        permissionButton.setOnClickListener { onPermissionButton() }
    }

    // ---- touch: tap to focus, pinch to zoom ----

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTouch() {
        val scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val cam = camera ?: return true
                val state = cam.cameraInfo.zoomState.value ?: return true
                setZoom(state.zoomRatio * d.scaleFactor)
                return true
            }
        })
        previewView.setOnTouchListener { v, ev ->
            scaleDetector.onTouchEvent(ev)
            if (ev.actionMasked == MotionEvent.ACTION_UP && !scaleDetector.isInProgress && ev.pointerCount == 1 &&
                ev.eventTime - ev.downTime < 400
            ) {
                focusAt(ev.x, ev.y)
                (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).hideSoftInputFromWindow(v.windowToken, 0)
                queryField.clearFocus()
                v.performClick()
            }
            true
        }
    }

    private fun setZoom(ratio: Float) {
        val cam = camera ?: return
        val state = cam.cameraInfo.zoomState.value ?: return
        val r = ratio.coerceIn(state.minZoomRatio, minOf(state.maxZoomRatio, 8f))
        cam.cameraControl.setZoomRatio(r)
        zoomButton.text = if (r >= 10f || r % 1f < 0.05f) "${r.toInt()}×" else String.format(java.util.Locale.ROOT, "%.1f×", r)
    }

    private fun focusAt(x: Float, y: Float) {
        val cam = camera ?: return
        val point = previewView.meteringPointFactory.createPoint(x, y)
        val action = FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
            .setAutoCancelDuration(3, TimeUnit.SECONDS)
            .build()
        cam.cameraControl.startFocusAndMetering(action)
    }

    // ---- permission ----

    override fun onStart() {
        super.onStart()
        if (autoScan) scheduleAuto()
        if (hasCameraPermission()) showCamera()
        else if (!permissionAskedOnce) {
            permissionAskedOnce = true
            showPermissionRationale()
            permissionLauncher.launch(Manifest.permission.CAMERA)
        } else showPermissionDenied()
    }

    private fun hasCameraPermission() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun showPermissionRationale() {
        permissionText.setText(R.string.permission_needed)
        permissionButton.setText(R.string.grant_permission)
        permissionPanel.visibility = View.VISIBLE
    }

    private fun showPermissionDenied() {
        permissionText.setText(R.string.permission_denied)
        // If the system will no longer show the dialog, the only way forward is the settings screen.
        val canAskAgain = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        permissionButton.setText(if (canAskAgain) R.string.grant_permission else R.string.open_settings)
        permissionButton.tag = if (canAskAgain) null else "settings"
        permissionPanel.visibility = View.VISIBLE
    }

    private fun onPermissionButton() {
        if (permissionButton.tag == "settings") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // ---- camera + OCR ----

    private fun showCamera() {
        permissionPanel.visibility = View.GONE
        if (cameraStarted) return
        cameraStarted = true
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                bindCamera(future.get())
            } catch (e: Exception) {
                cameraStarted = false
                Toast.makeText(this, R.string.camera_error, Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun bindCamera(provider: ProcessCameraProvider) {
        val rec = recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { recognizer = it }

        val preview = Preview.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .build()
            ).build()
        preview.setSurfaceProvider(previewView.surfaceProvider)

        // Small digits from a distance need pixels: ask for ~8 MP (3264x2448) at 4:3, same aspect as the preview so both
        // use-cases see the same field of view and the overlay maths stays a plain "scale to cover + centre".
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(3264, 2448), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    ).build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)   // drop frames while OCR is busy
            .build()
        analysis.setAnalyzer(analysisExecutor) { proxy -> analyze(rec, proxy) }

        // Full-resolution still for the high-detail scan (maximum size the sensor/ISP offers at 4:3).
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    .build()
            )
            .setJpegQuality(95)
            .build()

        provider.unbindAll()
        val cam = try {
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis, capture).also { imageCapture = capture }
        } catch (e: IllegalArgumentException) {
            // This device can't run preview + analysis + max-size still together: live mode still works, scan does not.
            Log.w("NumberFinder", "cannot bind ImageCapture together with analysis", e)
            imageCapture = null
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }
        camera = cam
        logSupportedSizes()
        cam.cameraControl.enableTorch(torchButton.isChecked && cam.cameraInfo.hasFlashUnit())
        setZoom(zoomSteps[zoomStepIndex])
        analysis.resolutionInfo?.let {
            Log.i("NumberFinder", "analysis resolution selected: ${it.resolution} rotation=${it.rotationDegrees}")
        }
        capture.resolutionInfo?.let {
            lastCaptureInfo = "still ${it.resolution.width}x${it.resolution.height}"
            Log.i("NumberFinder", "capture resolution selected: ${it.resolution}")
        }
    }

    /** Logs the biggest YUV (live) and JPEG (still) sizes the phone offers, to see how much headroom there is. */
    @SuppressLint("UnsafeOptInUsageError")
    private fun logSupportedSizes() {
        try {
            val c2 = androidx.camera.camera2.interop.Camera2CameraInfo.from(camera!!.cameraInfo)
            val map = c2.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val yuv = map?.getOutputSizes(android.graphics.ImageFormat.YUV_420_888)?.maxByOrNull { it.width.toLong() * it.height }
            val jpeg = map?.getOutputSizes(android.graphics.ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }
            Log.i("NumberFinder", "camera offers max YUV=$yuv max JPEG=$jpeg")
        } catch (e: Exception) {
            Log.i("NumberFinder", "could not read supported sizes: $e")
        }
    }

    private fun analyze(rec: TextRecognizer, proxy: ImageProxy) {
        val q = query
        val media = proxy.image
        if (scanBusy || photoMode || (q.isEmpty() && !debugOn) || media == null) {
            proxy.close()
            return
        }
        val rotation = proxy.imageInfo.rotationDegrees
        val bw = proxy.width
        val bh = proxy.height
        // CameraX's own buffer -> PreviewView transform (handles rotation, crop and scale). ML Kit reports its
        // boxes in the unrotated buffer space, which is exactly the source space of this transform.
        val source = try { ImageProxyTransformFactory().getOutputTransform(proxy) } catch (e: Exception) { null }
        val input = InputImage.fromMediaImage(media, rotation)
        val t0 = SystemClock.elapsedRealtime()
        rec.process(input)
            .addOnSuccessListener(ContextCompat.getMainExecutor(this)) { text ->
                lastOcrMs = SystemClock.elapsedRealtime() - t0
                if (!photoMode && !scanBusy) onResult(MlKitAdapter.toLines(text), q, bw, bh, rotation, source)
            }
            .addOnCompleteListener { proxy.close() }
    }

    /** Runs on the main thread. Line coordinates are in the unrotated [bw]x[bh] camera buffer. */
    private fun onResult(lines: List<OcrLine>, q: String, bw: Int, bh: Int, rotation: Int, source: OutputTransform?) {
        val vw = previewView.width.toFloat()
        val vh = previewView.height.toFloat()
        if (vw <= 0f || vh <= 0f) return

        val fallback = BufferToView(bw, bh, rotation, vw, vh)
        var coordinate: CoordinateTransform? = null
        val target = previewView.outputTransform
        if (source != null && target != null) {
            coordinate = try { CoordinateTransform(source, target) } catch (e: Exception) { null }
        }
        val mapper: (Quad) -> Quad = if (coordinate != null) { quad ->
            val pts = FloatArray(8)
            quad.points.forEachIndexed { i, p -> pts[i * 2] = p.x; pts[i * 2 + 1] = p.y }
            coordinate.mapPoints(pts)
            Quad(Pt(pts[0], pts[1]), Pt(pts[2], pts[3]), Pt(pts[4], pts[5]), Pt(pts[6], pts[7]))
        } else { quad -> fallback.map(quad) }

        if (bw != lastLoggedW || bh != lastLoggedH) {
            lastLoggedW = bw; lastLoggedH = bh
            Log.i("NumberFinder", "analysis buffer ${bw}x$bh rotation=$rotation view=${vw.toInt()}x${vh.toInt()} " +
                "mapper=${if (coordinate != null) "CameraX" else "fallback"}")
        }

        val found = if (q.isEmpty()) emptyList() else
            DigitMatcher.find(lines, q).map { Match(mapper(it.box), it.fuzzy) }
                .filter { ViewTransform.isVisible(it.box, vw, vh) }
        val shown = smoother.update(SystemClock.elapsedRealtime(), found)
        overlay.setQuads(shown.map { it.box })
        updateCount(shown.size)

        if (debugOn) {
            val dl = lines.mapNotNull { l -> l.quad?.let { OverlayView.DebugLine(mapper(it), l.text) } }
            val info = "OCR buffer ${bw}x$bh  rot=$rotation  view=${vw.toInt()}x${vh.toInt()}  ocr=${lastOcrMs}ms  $lastCaptureInfo\n" +
                "mapper=${if (coordinate != null) "CameraX" else "fallback"}  lines=${lines.size}  query=$q  matches=${found.size}"
            overlay.setDebug(dl, info)
        }
    }

    private fun updateCount(n: Int) {
        countView.text = when {
            query.isEmpty() -> getString(R.string.hint_type)
            photoMode && n == 0 -> getString(R.string.count_none_photo)
            photoMode -> getString(R.string.count_found_photo, n)
            n == 0 -> getString(R.string.count_none)
            else -> getString(R.string.count_found, n)
        }
    }

    // ---- high-detail photo scan ----

    private fun startScan(auto: Boolean) {
        if (scanBusy || photoMode) return
        val capture = imageCapture
        val cam = camera
        if (capture == null || cam == null) {
            if (!auto) Toast.makeText(this, R.string.scan_unavailable, Toast.LENGTH_LONG).show()
            return
        }
        if (query.isEmpty()) {
            if (!auto) {
                Toast.makeText(this, R.string.scan_type_first, Toast.LENGTH_SHORT).show()
                queryField.requestFocus()
            }
            if (auto) scheduleAuto()
            return
        }
        scanBusy = true
        scanCancelled = false
        scanButton.isEnabled = false
        showProgress(0, R.string.scanning_capture, indeterminate = true)

        // Focus/metering on the centre first (cheap), then take the still; never wait longer than ~1.2 s for it.
        var fired = false
        val shoot = Runnable {
            if (fired) return@Runnable
            fired = true
            takeStill(capture, auto)
        }
        try {
            val centre = previewView.meteringPointFactory.createPoint(previewView.width / 2f, previewView.height / 2f)
            val action = FocusMeteringAction.Builder(centre, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                .disableAutoCancel().build()
            val f = cam.cameraControl.startFocusAndMetering(action)
            f.addListener({ handler.post(shoot) }, ContextCompat.getMainExecutor(this))
            handler.postDelayed(shoot, 1200)
        } catch (e: Exception) {
            shoot.run()
        }
    }

    private fun takeStill(capture: ImageCapture, auto: Boolean) {
        capture.takePicture(scanExecutor, object : ImageCapture.OnImageCapturedCallback() {
            override fun onCaptureSuccess(image: ImageProxy) {
                val bytes: ByteArray
                val rotation: Int
                try {
                    val buf = image.planes[0].buffer
                    bytes = ByteArray(buf.remaining()).also { buf.get(it) }
                    rotation = image.imageInfo.rotationDegrees
                    Log.i("NumberFinder", "still captured ${image.width}x${image.height} format=${image.format} rotation=$rotation crop=${image.cropRect} bytes=${bytes.size}")
                    lastCaptureInfo = "still ${image.width}x${image.height}"
                } finally {
                    image.close()
                }
                runScan(bytes, rotation, auto)
            }

            override fun onError(exception: ImageCaptureException) {
                Log.w("NumberFinder", "capture failed", exception)
                handler.post { scanFinished(null, auto, failed = true) }
            }
        })
    }

    /** Runs on the scan executor thread. */
    private fun runScan(jpeg: ByteArray, rotation: Int, auto: Boolean) {
        val rec = scanRecognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { scanRecognizer = it }
        val data = try {
            ScanRunner.scan(jpeg, rotation, rec,
                onProgress = { done, total -> handler.post { showProgress(done * 100 / total, R.string.scanning_progress, false, done, total) } },
                cancelled = { scanCancelled })
        } catch (e: Throwable) {
            Log.e("NumberFinder", "scan failed", e)
            null
        }
        handler.post { scanFinished(data, auto, failed = data == null) }
    }

    private fun scanFinished(data: ScanData?, auto: Boolean, failed: Boolean) {
        scanBusy = false
        scanButton.isEnabled = true
        hideProgress()
        if (isDestroyed) return
        if (data == null || failed || data.results.isEmpty()) {
            if (!auto) Toast.makeText(this, R.string.scan_failed, Toast.LENGTH_LONG).show()
            if (auto) scheduleAuto()
            return
        }
        val merged = ScanMerger.merge(data.results, query, data.uprightW, data.uprightH)
        Log.i("NumberFinder", "scan done in ${data.tookMs} ms, tiles ok=${data.results.size} failed=${data.failedTiles}, matches=${merged.matches.size}")
        if (auto && merged.matches.isEmpty()) {
            data.display.recycle()
            scheduleAuto()
            return
        }
        scanData = data
        enterPhotoMode(data)
        if (auto) vibrate()
    }

    private fun enterPhotoMode(data: ScanData) {
        photoMode = true
        smoother.reset()
        overlay.setQuads(emptyList())
        overlay.setDebug(emptyList(), null)
        scanPhoto.setPhoto(data.display, data.uprightW)
        scanPhoto.visibility = View.VISIBLE
        zoomButton.visibility = View.GONE
        scanButton.setText(R.string.live)
        showScanMatches()
    }

    private fun showScanMatches() {
        val data = scanData ?: return
        val merged = ScanMerger.merge(data.results, query, data.uprightW, data.uprightH)
        scanPhoto.setMatches(if (query.isEmpty()) emptyList() else merged.matches.map { it.box })
        scanPhoto.setDebugLines(if (debugOn) merged.lines.mapNotNull { l -> l.quad?.let { it to l.text } } else emptyList())
        updateCount(merged.matches.size)
    }

    private fun leavePhotoMode() {
        photoMode = false
        scanPhoto.visibility = View.GONE
        scanPhoto.setPhoto(null, 0)
        scanData?.display?.recycle()
        scanData = null
        zoomButton.visibility = View.VISIBLE
        scanButton.setText(R.string.scan)
        updateCount(0)
        if (autoScan) scheduleAuto()
    }

    private fun showProgress(percent: Int, textRes: Int, indeterminate: Boolean, vararg args: Int) {
        scanProgress.visibility = View.VISIBLE
        scanProgress.isIndeterminate = indeterminate
        scanProgress.progress = percent
        countView.text = if (args.size == 2) getString(textRes, args[0], args[1]) else getString(textRes)
    }

    private fun hideProgress() {
        scanProgress.visibility = View.GONE
        updateCount(0)
    }

    private fun vibrate() {
        val v = ContextCompat.getSystemService(this, Vibrator::class.java) ?: return
        if (android.os.Build.VERSION.SDK_INT >= 26) v.vibrate(VibrationEffect.createOneShot(150, VibrationEffect.DEFAULT_AMPLITUDE))
        else @Suppress("DEPRECATION") v.vibrate(150)
    }

    // ---- auto scan: one background still every ~2 s, only when the previous one has finished ----

    private fun scheduleAuto() {
        handler.removeCallbacks(autoRunnable)
        if (autoScan) handler.postDelayed(autoRunnable, 2000)
    }

    private fun autoTick() {
        if (!autoScan || isFinishing) return
        if (photoMode || scanBusy || query.isEmpty() || !hasCameraPermission()) { scheduleAuto(); return }
        startScan(auto = true)
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(autoRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        scanCancelled = true
        handler.removeCallbacksAndMessages(null)
        recognizer?.close()
        recognizer = null
        scanRecognizer?.close()
        scanRecognizer = null
        analysisExecutor.shutdown()
        scanExecutor.shutdown()
    }
}
