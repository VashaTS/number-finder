package pl.vashats.numberfinder

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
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
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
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

class MainActivity : ComponentActivity() {

    private lateinit var previewView: PreviewView
    private lateinit var overlay: OverlayView
    private lateinit var queryField: EditText
    private lateinit var countView: TextView
    private lateinit var torchButton: ToggleButton
    private lateinit var zoomButton: TextView
    private lateinit var permissionPanel: View
    private lateinit var permissionText: TextView
    private lateinit var permissionButton: Button

    private var recognizer: TextRecognizer? = null
    private lateinit var analysisExecutor: ExecutorService
    private var camera: Camera? = null
    private var cameraStarted = false
    private var permissionAskedOnce = false

    @Volatile private var query: String = ""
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

        previewView = findViewById(R.id.preview)
        overlay = findViewById(R.id.overlay)
        queryField = findViewById(R.id.query)
        countView = findViewById(R.id.count)
        torchButton = findViewById(R.id.torch)
        zoomButton = findViewById(R.id.zoom)
        permissionPanel = findViewById(R.id.permissionPanel)
        permissionText = findViewById(R.id.permissionText)
        permissionButton = findViewById(R.id.permissionButton)

        // Edge-to-edge: keep the controls out of the system bars.
        val topBar = findViewById<View>(R.id.topBar)
        val topPad = topBar.paddingTop
        ViewCompat.setOnApplyWindowInsetsListener(findViewById(android.R.id.content)) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(topBar.paddingLeft, topPad + bars.top, topBar.paddingRight, topBar.paddingBottom)
            (countView.layoutParams as android.widget.FrameLayout.LayoutParams).bottomMargin =
                (24 * resources.displayMetrics.density).toInt() + bars.bottom
            (zoomButton.layoutParams as android.widget.FrameLayout.LayoutParams).bottomMargin =
                (16 * resources.displayMetrics.density).toInt() + bars.bottom
            insets
        }

        queryField.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                query = DigitMatcher.normalizeQuery(s?.toString().orEmpty())
                smoother.reset()
                overlay.setQuads(emptyList())
                updateCount(0)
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

        // Small digits from a distance need pixels: ask for ~5 MP (2560x1920) at 4:3, same aspect as the preview so both
        // use-cases see the same field of view and the overlay maths stays a plain "scale to cover + centre".
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(2560, 1920), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    ).build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)   // drop frames while OCR is busy
            .build()
        analysis.setAnalyzer(analysisExecutor) { proxy -> analyze(rec, proxy) }

        provider.unbindAll()
        val cam = provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        camera = cam
        cam.cameraControl.enableTorch(torchButton.isChecked && cam.cameraInfo.hasFlashUnit())
        setZoom(zoomSteps[zoomStepIndex])
    }

    @androidx.annotation.OptIn(androidx.camera.core.ExperimentalGetImage::class)
    private fun analyze(rec: TextRecognizer, proxy: ImageProxy) {
        val q = query
        val media = proxy.image
        if (q.isEmpty() || media == null) {
            proxy.close()
            // Nothing to search for: show nothing (the field's listener already cleared the overlay).
            return
        }
        val rotation = proxy.imageInfo.rotationDegrees
        val (w, h) = ViewTransform.uprightSize(proxy.width, proxy.height, rotation)
        val input = InputImage.fromMediaImage(media, rotation)
        rec.process(input)
            .addOnSuccessListener(ContextCompat.getMainExecutor(this)) { text ->
                if (q == query) onResult(MlKitAdapter.toLines(text), q, w, h)
            }
            .addOnCompleteListener { proxy.close() }
    }

    /** Runs on the main thread. [w]/[h] is the size of the upright image the OCR coordinates refer to. */
    private fun onResult(lines: List<OcrLine>, q: String, w: Int, h: Int) {
        val vw = previewView.width.toFloat()
        val vh = previewView.height.toFloat()
        if (vw <= 0f || vh <= 0f) return
        val t = ViewTransform(w, h, vw, vh)
        val found = DigitMatcher.find(lines, q).map { Match(t.map(it.box), it.fuzzy) }
            .filter { ViewTransform.isVisible(it.box, vw, vh) }
        val shown = smoother.update(SystemClock.elapsedRealtime(), found)
        overlay.setQuads(shown.map { it.box })
        updateCount(found.size)
        lastResultAt = SystemClock.elapsedRealtime()
    }

    private fun updateCount(n: Int) {
        countView.text = when {
            query.isEmpty() -> getString(R.string.hint_type)
            n == 0 -> getString(R.string.count_none)
            else -> getString(R.string.count_found, n)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        recognizer?.close()
        recognizer = null
        analysisExecutor.shutdown()
    }
}
