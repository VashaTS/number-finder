package pl.vashats.numberfinder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import android.widget.ToggleButton
import androidx.activity.ComponentActivity
import androidx.activity.result.PickVisualMediaRequest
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
import androidx.camera.extensions.ExtensionMode
import androidx.camera.extensions.ExtensionsManager
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.camera.view.transform.CoordinateTransform
import androidx.camera.view.transform.ImageProxyTransformFactory
import androidx.camera.view.transform.OutputTransform
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.content.IntentCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import java.io.File
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@androidx.annotation.OptIn(androidx.camera.view.TransformExperimental::class, androidx.camera.core.ExperimentalGetImage::class)
class MainActivity : ComponentActivity() {

    private companion object { const val TAG = "NumberFinder" }

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var queryField: EditText
    private lateinit var countView: TextView
    private lateinit var torchButton: ToggleButton
    private lateinit var zoomButton: TextView
    private lateinit var scanPhoto: ScanPhotoView
    private lateinit var scanButton: Button
    private lateinit var cameraButton: Button
    private lateinit var galleryButton: Button
    private lateinit var deepButton: Button
    private lateinit var scanProgress: ProgressBar
    private lateinit var permissionPanel: View
    private lateinit var permissionText: TextView
    private lateinit var permissionButton: Button

    private var recognizer: TextRecognizer? = null
    private var scanRecognizer: TextRecognizer? = null
    private lateinit var analysisExecutor: ExecutorService
    private lateinit var scanExecutor: ExecutorService
    private val handler = Handler(Looper.getMainLooper())

    private var provider: ProcessCameraProvider? = null
    private var preview: Preview? = null
    private var analysis: ImageAnalysis? = null
    private var camera: Camera? = null
    private var cameraStarted = false
    private var permissionAskedOnce = false

    @Volatile private var query: String = ""
    @Volatile private var debugOn = false
    @Volatile private var scanBusy = false
    @Volatile private var scanCancelled = false
    @Volatile private var lastOcrMs = 0L
    private var lastLoggedW = 0
    private var lastLoggedH = 0
    private val smoother = MatchSmoother(holdMs = 800L)

    private var photoMode = false
    private var scanData: ScanData? = null
    private var stillInfo = ""

    private val zoomSteps = floatArrayOf(1f, 2f, 3f, 5f)
    private var zoomStepIndex = 0
    private var zoomRatio = 1f

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) showCamera() else showPermissionDenied()
        }

    /** The phone's own camera app writes the full-quality photo straight into our cache file. */
    private val cameraAppLauncher =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
            val f = cameraFile()
            if (ok && f.exists() && f.length() > 0) importFile("camera app") { Photo.open(this, f) }
        }

    private val pickLauncher =
        registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri != null) importFile("gallery") { Photo.fromUri(this, uri) }
        }

    private fun cameraFile() = File(Photo.dir(this), "camera.jpg")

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
        scanButton = findViewById(R.id.scanButton)
        cameraButton = findViewById(R.id.cameraButton)
        galleryButton = findViewById(R.id.galleryButton)
        deepButton = findViewById(R.id.deepButton)
        scanProgress = findViewById(R.id.scanProgress)
        permissionPanel = findViewById(R.id.permissionPanel)
        permissionText = findViewById(R.id.permissionText)
        permissionButton = findViewById(R.id.permissionButton)

        // Edge-to-edge: keep the controls out of the system bars.
        val topBar = findViewById<View>(R.id.topBar)
        val bottomPanel = findViewById<View>(R.id.bottomPanel)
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
            if (!debugOn) { overlay.setDebug(emptyList(), null); scanPhoto.setInfo(null) }
            Toast.makeText(this, if (debugOn) R.string.debug_on else R.string.debug_off, Toast.LENGTH_SHORT).show()
            if (photoMode) showScanMatches()
            true
        }

        scanButton.setOnClickListener {
            when {
                scanBusy -> scanCancelled = true
                photoMode -> leavePhotoMode()
                else -> startQuickScan()
            }
        }
        cameraButton.setOnClickListener { openCameraApp() }
        galleryButton.setOnClickListener { pickLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
        deepButton.setOnClickListener { searchDeeper() }

        onBackPressedDispatcher.addCallback(this, object : androidx.activity.OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (photoMode && !scanBusy) leavePhotoMode()
                else if (scanBusy) scanCancelled = true
                else { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
            }
        })

        setupTouch()
        updateCount(0)
        permissionButton.setOnClickListener { onPermissionButton() }

        if (savedInstanceState == null) handleShare(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShare(intent)
    }

    /** A photo shared into the app (gallery / camera app "Share" -> Number Finder). */
    private fun handleShare(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND || intent.type?.startsWith("image/") != true) return
        val uri = IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java) ?: return
        intent.action = null
        importFile("shared") { Photo.fromUri(this, uri) }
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
        zoomRatio = r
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
        permissionPanel.visibility = if (photoMode) View.GONE else View.VISIBLE
    }

    private fun showPermissionDenied() {
        permissionText.setText(R.string.permission_denied)
        val canAskAgain = shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)
        permissionButton.setText(if (canAskAgain) R.string.grant_permission else R.string.open_settings)
        permissionButton.tag = if (canAskAgain) null else "settings"
        permissionPanel.visibility = if (photoMode) View.GONE else View.VISIBLE
    }

    private fun onPermissionButton() {
        if (permissionButton.tag == "settings") {
            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // ---- camera: live mode (preview + analysis) ----

    private fun showCamera() {
        if (!photoMode) permissionPanel.visibility = View.GONE
        if (cameraStarted) return
        cameraStarted = true
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            try {
                provider = future.get()
                bindLive()
            } catch (e: Exception) {
                cameraStarted = false
                Toast.makeText(this, R.string.camera_error, Toast.LENGTH_LONG).show()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun ensureUseCases() {
        if (preview == null) {
            preview = Preview.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .build()
                ).build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
        }
        if (analysis == null) {
            val rec = recognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { recognizer = it }
            // ~8 MP at 4:3, the same aspect as the preview so both see the same field of view.
            analysis = ImageAnalysis.Builder()
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(
                            ResolutionStrategy(Size(3264, 2448), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                        ).build()
                )
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build().also { a -> a.setAnalyzer(analysisExecutor) { proxy -> analyze(rec, proxy) } }
        }
    }

    private fun bindLive() {
        val p = provider ?: return
        ensureUseCases()
        p.unbindAll()
        val cam = p.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview!!, analysis!!)
        camera = cam
        afterBind(cam)
        analysis?.resolutionInfo?.let { Log.i(TAG, "analysis resolution selected: ${it.resolution} rotation=${it.rotationDegrees}") }
        logSupportedSizes()
    }

    private fun afterBind(cam: Camera) {
        cam.cameraControl.enableTorch(torchButton.isChecked && cam.cameraInfo.hasFlashUnit())
        handler.post { setZoom(zoomRatio) }
    }

    @SuppressLint("UnsafeOptInUsageError")
    private fun logSupportedSizes() {
        try {
            val c2 = androidx.camera.camera2.interop.Camera2CameraInfo.from(camera!!.cameraInfo)
            val map = c2.getCameraCharacteristic(android.hardware.camera2.CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val yuv = map?.getOutputSizes(android.graphics.ImageFormat.YUV_420_888)?.maxByOrNull { it.width.toLong() * it.height }
            val jpeg = map?.getOutputSizes(android.graphics.ImageFormat.JPEG)?.maxByOrNull { it.width.toLong() * it.height }
            Log.i(TAG, "camera offers max YUV=$yuv max JPEG=$jpeg")
            stillInfo = "cam max JPEG=${jpeg?.width}x${jpeg?.height}"
        } catch (e: Exception) {
            Log.i(TAG, "could not read supported sizes: $e")
        }
    }

    // ---- live OCR ----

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
        // ML Kit reports boxes in the unrotated buffer space; CameraX's transform maps that onto the PreviewView.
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
            Log.i(TAG, "analysis buffer ${bw}x$bh rotation=$rotation view=${vw.toInt()}x${vh.toInt()} mapper=${if (coordinate != null) "CameraX" else "fallback"}")
        }

        val found = if (q.isEmpty()) emptyList() else
            DigitMatcher.find(lines, q).map { Match(mapper(it.box), it.fuzzy) }
                .filter { ViewTransform.isVisible(it.box, vw, vh) }
        val shown = smoother.update(SystemClock.elapsedRealtime(), found)
        overlay.setQuads(shown.map { it.box })
        updateCount(shown.size)

        if (debugOn) {
            val dl = lines.mapNotNull { l -> l.quad?.let { OverlayView.DebugLine(mapper(it), l.text) } }
            val info = "OCR buffer ${bw}x$bh  rot=$rotation  view=${vw.toInt()}x${vh.toInt()}  ocr=${lastOcrMs}ms  $stillInfo\n" +
                "mapper=${if (coordinate != null) "CameraX" else "fallback"}  lines=${lines.size}  query=$q  matches=${found.size}"
            overlay.setDebug(dl, info)
        }
    }

    private fun updateCount(n: Int) {
        countView.text = when {
            query.isEmpty() && !photoMode -> getString(R.string.hint_type)
            query.isEmpty() -> getString(R.string.hint_type)
            photoMode && n == 0 -> getString(R.string.count_none_photo)
            photoMode -> getString(R.string.count_found_photo, n)
            n == 0 -> getString(R.string.count_none)
            else -> getString(R.string.count_found, n)
        }
    }

    // ---- high-detail still: preview + max-size ImageCapture only (analysis unbound), OEM extension if available ----

    private fun startQuickScan() {
        val p = provider
        if (p == null || camera == null) { Toast.makeText(this, R.string.scan_unavailable, Toast.LENGTH_LONG).show(); return }
        if (query.isEmpty()) {
            Toast.makeText(this, R.string.scan_type_first, Toast.LENGTH_SHORT).show()
            queryField.requestFocus()
            return
        }
        beginBusy(R.string.scan_preparing)
        bindStill { capture, ext ->
            if (capture == null) {
                bindLive(); endBusy(); Toast.makeText(this, R.string.scan_unavailable, Toast.LENGTH_LONG).show()
                return@bindStill
            }
            // let the new session start and autofocus settle before the shot
            handler.postDelayed({
                countView.text = getString(R.string.scan_focusing)
                var fired = false
                val shoot = Runnable {
                    if (fired) return@Runnable
                    fired = true
                    handler.postDelayed({ takeStill(capture, ext) }, 250)
                }
                try {
                    val centre = previewView.meteringPointFactory.createPoint(previewView.width / 2f, previewView.height / 2f)
                    val action = FocusMeteringAction.Builder(centre, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                        .disableAutoCancel().build()
                    camera?.cameraControl?.startFocusAndMetering(action)?.addListener({ handler.post(shoot) }, ContextCompat.getMainExecutor(this))
                    handler.postDelayed(shoot, 2500)
                } catch (e: Exception) { shoot.run() }
            }, 700)
        }
    }

    /** Binds preview + a max-size ImageCapture only, trying CameraX extensions AUTO then HDR. [onReady] gets (capture or null, label). */
    private fun bindStill(onReady: (ImageCapture?, String) -> Unit) {
        val p = provider ?: return onReady(null, "")
        ensureUseCases()
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(ResolutionStrategy.HIGHEST_AVAILABLE_STRATEGY)
                    .build()
            )
            .setJpegQuality(100)
            .build()
        val base = CameraSelector.DEFAULT_BACK_CAMERA
        p.unbindAll()
        val fut = ExtensionsManager.getInstanceAsync(this, p)
        fut.addListener({
            val mgr = try { fut.get() } catch (e: Exception) { null }
            var label = ""
            var cam: Camera? = null
            if (mgr != null) {
                for ((mode, name) in listOf(ExtensionMode.AUTO to "AUTO", ExtensionMode.HDR to "HDR")) {
                    try {
                        if (mgr.isExtensionAvailable(base, mode)) {
                            cam = p.bindToLifecycle(this, mgr.getExtensionEnabledCameraSelector(base, mode), preview!!, capture)
                            label = name
                            break
                        }
                    } catch (e: Exception) {
                        Log.w(TAG, "extension $name failed to bind", e)
                        p.unbindAll()
                    }
                }
            }
            if (cam == null) {
                try {
                    cam = p.bindToLifecycle(this, base, preview!!, capture)
                    label = "none"
                } catch (e: Exception) {
                    Log.w(TAG, "still bind failed", e)
                    onReady(null, ""); return@addListener
                }
            }
            camera = cam
            afterBind(cam)
            capture.resolutionInfo?.let { Log.i(TAG, "still resolution selected: ${it.resolution} extension=$label") }
            onReady(capture, label)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun takeStill(capture: ImageCapture, ext: String) {
        countView.text = getString(R.string.scanning_capture)
        Photo.clearOld(this)
        val file = File(Photo.dir(this), "still-${System.currentTimeMillis()}.jpg")
        val t0 = SystemClock.elapsedRealtime()
        capture.takePicture(ImageCapture.OutputFileOptions.Builder(file).build(), scanExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    val captureMs = SystemClock.elapsedRealtime() - t0
                    handler.post { if (!isDestroyed) bindLive() }      // live preview + analysis come back at once
                    val photo = Photo.open(this@MainActivity, file)
                    Log.i(TAG, "still saved ${photo?.rawW}x${photo?.rawH} ext=$ext in $captureMs ms")
                    if (photo == null) { handler.post { finishFailed() }; return }
                    runPipeline(photo, "in-app still, ext=$ext, capture ${captureMs} ms")
                }

                override fun onError(exception: ImageCaptureException) {
                    Log.w(TAG, "capture failed", exception)
                    handler.post { if (!isDestroyed) bindLive(); finishFailed() }
                }
            })
    }

    // ---- other ways in: the phone's camera app, the gallery, Share ----

    private fun openCameraApp() {
        if (scanBusy) return
        val f = cameraFile()
        try {
            Photo.clearOld(this)
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
            cameraAppLauncher.launch(uri)
        } catch (e: Exception) {
            Log.w(TAG, "camera app launch failed", e)
            Toast.makeText(this, R.string.no_camera_app, Toast.LENGTH_LONG).show()
        }
    }

    private fun importFile(source: String, load: () -> PhotoFile?) {
        if (scanBusy) return
        if (photoMode) leavePhotoMode()
        beginBusy(R.string.scan_preparing)
        scanExecutor.execute {
            val photo = try { load() } catch (e: Exception) { Log.w(TAG, "import failed", e); null }
            if (photo == null) handler.post { Toast.makeText(this, R.string.import_failed, Toast.LENGTH_LONG).show(); finishFailed() }
            else runPipeline(photo, source)
        }
    }

    // ---- the tiled OCR pipeline (scan executor) ----

    private fun runPipeline(photo: PhotoFile, source: String) {
        try {
            val rec = scanRecognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { scanRecognizer = it }
            val q = query
            val data = ScanData(photo, ScanRunner.loadBase(photo), source)
            data.note = stillInfo
            val specs = StagePlan.fresh(photo.uprightW, photo.uprightH, q.isNotEmpty())
            ScanRunner.run(data, specs, rec, q, stopWhenFound = true,
                onProgress = { st, d, t -> handler.post { showStageProgress(st, d, t) } },
                cancelled = { scanCancelled })
            handler.post { scanFinished(data) }
        } catch (e: Throwable) {
            Log.e(TAG, "scan failed", e)
            handler.post { Toast.makeText(this, R.string.scan_failed, Toast.LENGTH_LONG).show(); finishFailed() }
        }
    }

    private fun searchDeeper() {
        val data = scanData ?: return
        if (scanBusy) return
        val specs = data.remaining()
        if (specs.isEmpty()) return
        beginBusy(R.string.scan_preparing)
        scanExecutor.execute {
            try {
                val rec = scanRecognizer ?: TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS).also { scanRecognizer = it }
                ScanRunner.run(data, specs, rec, query, stopWhenFound = false,
                    onProgress = { st, d, t -> handler.post { showStageProgress(st, d, t) } },
                    cancelled = { scanCancelled })
                handler.post { scanFinished(data) }
            } catch (e: Throwable) {
                Log.e(TAG, "deep scan failed", e)
                handler.post { Toast.makeText(this, R.string.scan_failed, Toast.LENGTH_LONG).show(); scanBusy = false; endBusy(); refreshPhotoButtons() }
            }
        }
    }

    private fun beginBusy(textRes: Int) {
        scanBusy = true
        scanCancelled = false
        scanButton.setText(R.string.cancel)
        cameraButton.isEnabled = false; galleryButton.isEnabled = false; deepButton.isEnabled = false
        scanProgress.visibility = View.VISIBLE
        scanProgress.isIndeterminate = true
        countView.text = getString(textRes)
    }

    private fun endBusy() {
        scanBusy = false
        scanProgress.visibility = View.GONE
        cameraButton.isEnabled = true; galleryButton.isEnabled = true; deepButton.isEnabled = true
        scanButton.setText(if (photoMode) R.string.live else R.string.scan)
        updateCount(0)
    }

    private fun finishFailed() {
        endBusy()
    }

    private fun showStageProgress(stage: Stage, done: Int, total: Int) {
        scanProgress.isIndeterminate = false
        scanProgress.progress = if (total == 0) 0 else done * 100 / total
        val res = when (stage) { Stage.COARSE -> R.string.scan_stage_coarse; Stage.FULL -> R.string.scan_stage_full; Stage.DEEP -> R.string.scan_stage_deep }
        countView.text = getString(res, done, total)
    }

    private fun scanFinished(data: ScanData) {
        if (isDestroyed) return
        val cancelled = scanCancelled
        val wasPhoto = photoMode
        if (data.results.isEmpty() && cancelled) {
            if (!wasPhoto) data.base.recycle()
            endBusy(); return
        }
        if (!wasPhoto) {
            scanData?.base?.recycle()
            scanData = data
            enterPhotoMode(data)
        }
        endBusy()
        refreshPhotoButtons()
        showScanMatches()
        Log.i(TAG, "scan finished: stages=${data.stageMs} failedTiles=${data.failedTiles} matches=${data.merged(query).matches.size}")
    }

    private fun enterPhotoMode(data: ScanData) {
        photoMode = true
        smoother.reset()
        overlay.setQuads(emptyList())
        overlay.setDebug(emptyList(), null)
        permissionPanel.visibility = View.GONE
        scanPhoto.setPhoto(data.photo, data.base)
        scanPhoto.visibility = View.VISIBLE
        zoomButton.visibility = View.GONE
        cameraButton.visibility = View.GONE
        galleryButton.visibility = View.GONE
        deepButton.visibility = View.VISIBLE
        scanButton.setText(R.string.live)
    }

    private fun refreshPhotoButtons() {
        val data = scanData
        deepButton.visibility = if (photoMode) View.VISIBLE else View.GONE
        deepButton.isEnabled = !scanBusy && data != null && data.remaining().isNotEmpty()
        deepButton.alpha = if (deepButton.isEnabled) 1f else 0.4f
    }

    private fun showScanMatches() {
        val data = scanData ?: return
        val merged = data.merged(query)
        scanPhoto.setMatches(if (query.isEmpty()) emptyList() else merged.matches.map { it.box })
        scanPhoto.setDebugLines(if (debugOn) merged.lines.mapNotNull { l -> l.quad?.let { it to l.text } } else emptyList())
        scanPhoto.setInfo(if (debugOn) photoInfo(data, merged.matches.size) else null)
        updateCount(merged.matches.size)
        refreshPhotoButtons()
    }

    private fun photoInfo(d: ScanData, matches: Int): String {
        val p = d.photo
        val times = d.stageMs.entries.joinToString("  ") { "${it.key.name.lowercase()}=${it.value} ms" }
        return "photo ${p.rawW}x${p.rawH} (${String.format(java.util.Locale.ROOT, "%.1f", p.megapixels)} MP)  exif rot=${p.rotation}\n" +
            "source: ${d.source}\n${d.note}\n" +
            "passes: $times  failed tiles=${d.failedTiles}\n" +
            "lines=${d.results.sumOf { it.lines.size }}  query=$query  matches=$matches"
    }

    private fun leavePhotoMode() {
        photoMode = false
        scanPhoto.visibility = View.GONE
        scanPhoto.setPhoto(null, null)
        scanPhoto.setInfo(null)
        scanData?.base?.recycle()
        scanData = null
        Photo.clearOld(this)
        zoomButton.visibility = View.VISIBLE
        cameraButton.visibility = View.VISIBLE
        galleryButton.visibility = View.VISIBLE
        deepButton.visibility = View.GONE
        scanButton.setText(R.string.scan)
        if (!hasCameraPermission()) { if (permissionAskedOnce) showPermissionDenied() else showPermissionRationale() }
        updateCount(0)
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
