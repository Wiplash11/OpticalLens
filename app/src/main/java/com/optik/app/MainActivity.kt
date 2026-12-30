package com.optik.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Matrix
import android.net.Uri
import android.os.Bundle
import android.util.Size
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.Surface
import android.view.ScaleGestureDetector
import android.view.View
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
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
import androidx.concurrent.futures.await
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.lifecycleScope
import com.optik.app.agents.CameraLens
import com.optik.app.agents.ExposureAgent
import com.optik.app.agents.FocusAgent
import com.optik.app.agents.FrameAnalyzer
import com.optik.app.agents.FrameStats
import com.optik.app.agents.InpaintAgent
import com.optik.app.agents.ObjectRemovalAgent
import com.optik.app.agents.SegmentAgent
import com.optik.app.agents.VoiceAgent
import com.optik.app.removal.ObjectGroup
import com.optik.app.removal.RemovalTarget
import com.optik.app.removal.VoiceCommand
import com.optik.app.agents.SharpenAgent
import com.optik.app.databinding.ActivityMainBinding
import com.optik.app.ui.LiveSharpness
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var analysisExecutor: ExecutorService

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var focusAgent: FocusAgent? = null
    private var exposureAgent: ExposureAgent? = null
    private val aiQueue by lazy { AiQueue(this) }

    private val analyzer = FrameAnalyzer { stats -> runOnUiThread { onFrame(stats) } }
    private var lastStats: FrameStats? = null
    private var lastZoom = 1f
    private var capturing = false
    private var lastPhoto: Uri? = null
    private val presetViews = mutableListOf<Pair<Float, TextView>>()

    // --- Hoch- und Querformat: Fotos immer richtig herum, Bedienelemente drehen mit ---
    private var deviceRotation = Surface.ROTATION_0
    private lateinit var orientationListener: OrientationEventListener
    private var controlAngle = 0f

    // --- KI object removal ("Entfernen") ---
    private val removalTargets = linkedSetOf<RemovalTarget>()
    private var liveSegmenter: SegmentAgent? = null
    private var captureSegmenter: SegmentAgent? = null
    private var inpainter: InpaintAgent? = null
    private lateinit var voice: VoiceAgent
    private var lastLiveSeg = 0L
    private val toggles = mutableMapOf<ObjectGroup, TextView>()
    private var lastChoice: Set<RemovalTarget> = RemovalTarget.entries.toSet()

    // --- KI-Zoom: goes on where the camera's own zoom ends ---
    private var minZoom = 1f
    private var cameraMaxZoom = 1f
    private var totalZoom = 1f
    /** Extra enlargement by the AI on top of the camera (1 = none). */
    private val aiZoom get() = (totalZoom / cameraMaxZoom).coerceAtLeast(1f)
    private val maxZoom get() = cameraMaxZoom * AI_ZOOM
    private var aiJobs = 0

    private val micPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startVoice()
            else Toast.makeText(this, R.string.mic_needed, Toast.LENGTH_LONG).show()
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (granted) startCamera()
            else Toast.makeText(this, R.string.permission_needed, Toast.LENGTH_LONG).show()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        b = ActivityMainBinding.inflate(layoutInflater)
        setContentView(b.root)
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            b.agentBar.translationY = bars.top.toFloat() - 24f * resources.displayMetrics.density
            b.statusText.translationY = b.agentBar.translationY
            v.updatePadding(bottom = bars.bottom)
            insets
        }
        analysisExecutor = Executors.newSingleThreadExecutor()

        setupControls()
        // TextureView mode: the live picture can be enlarged beyond the camera zoom.
        b.previewView.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        LiveSharpness.apply(b.previewView, totalZoom)
        setupRemoval()
        setupOrientation()
        // Photos the AI could not finish last time. Only on a fresh start: while the process lives,
        // its own jobs are still running.
        if (!resumedQueue) {
            resumedQueue = true
            aiQueue.waiting().forEach { enhanceInBackground(it) }
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        if (orientationListener.canDetectOrientation()) orientationListener.enable()
    }

    override fun onPause() {
        super.onPause()
        orientationListener.disable()
    }

    override fun onDestroy() {
        super.onDestroy()
        analyzer.frameHook = null
        voice.stop()
        analysisExecutor.execute {
            liveSegmenter?.close()
        }
        analysisExecutor.shutdown()
        captureSegmenter?.close()
        inpainter?.close()
    }

    // ---------------------------------------------------------------- camera

    private fun startCamera() = lifecycleScope.launch {
        val provider = ProcessCameraProvider.getInstance(this@MainActivity).await()

        val ratio = ResolutionSelector.Builder()
            .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
            .build()
        val preview = Preview.Builder().setResolutionSelector(ratio).build().also {
            it.setSurfaceProvider(b.previewView.surfaceProvider)
        }
        val capture = ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
            .setResolutionSelector(ratio)
            .setJpegQuality(100)
            .build()
        val analysis = ImageAnalysis.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER)
                    ).build()
            )
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .build()
            .also { it.setAnalyzer(analysisExecutor, analyzer) }

        try {
            provider.unbindAll()
            val cam = provider.bindToLifecycle(
                this@MainActivity, CameraSelector.DEFAULT_BACK_CAMERA, preview, capture, analysis,
            )
            camera = cam
            imageCapture = capture
            capture.targetRotation = deviceRotation
            focusAgent = FocusAgent(CameraLens(cam) { nx, ny ->
                b.previewView.meteringPointFactory.createPoint(nx * b.previewView.width, ny * b.previewView.height)
            })
            exposureAgent = ExposureAgent(cam)
            observeZoom(cam)
            refreshChips()
            refreshModes()
        } catch (e: Exception) {
            b.statusText.text = "Kamera-Fehler: ${e.message}"
        }
    }

    // ---------------------------------------------------------------- orientation

    /**
     * The screen stays in portrait (no flicker of the camera preview), but the agents work in
     * both orientations: the sensor's rotation is handed to the capture so every photo is saved
     * upright, landscape or portrait, and the buttons turn with the phone.
     */
    private fun setupOrientation() {
        orientationListener = object : OrientationEventListener(this) {
            override fun onOrientationChanged(degrees: Int) {
                if (degrees == ORIENTATION_UNKNOWN) return
                // Hysteresis around 45° so the rotation doesn't flip back and forth.
                val next = when (degrees) {
                    in 60..120 -> Surface.ROTATION_270
                    in 150..210 -> Surface.ROTATION_180
                    in 240..300 -> Surface.ROTATION_90
                    in 0..30, in 330..359 -> Surface.ROTATION_0
                    else -> return
                }
                if (next != deviceRotation) {
                    deviceRotation = next
                    imageCapture?.targetRotation = next
                    rotateControls(next)
                }
            }
        }
    }

    private fun rotateControls(rotation: Int) {
        val angle = when (rotation) {
            Surface.ROTATION_90 -> 90f
            Surface.ROTATION_180 -> 180f
            Surface.ROTATION_270 -> -90f
            else -> 0f
        }
        val views = listOf<View>(b.btnLight, b.btnObjects, b.gridButton, b.thumbnail, b.zoomLabel) +
            presetViews.map { it.second }
        controlAngle = angle
        views.forEach { it.animate().rotation(angle).setDuration(250).start() }
    }

    private val isLandscape get() = deviceRotation == Surface.ROTATION_90 || deviceRotation == Surface.ROTATION_270

    // ---------------------------------------------------------------- zoom

    private fun observeZoom(cam: Camera) {
        cam.cameraInfo.zoomState.observe(this) { z ->
            if (presetViews.isEmpty()) {
                minZoom = z.minZoomRatio
                cameraMaxZoom = z.maxZoomRatio
                totalZoom = z.zoomRatio
                buildZoomPresets()
                showZoom()
            }
        }
    }

    /** One zoom for the user: the camera zooms as far as it can, the AI does the rest. */
    private fun setZoom(ratio: Float) {
        val cam = camera ?: return
        totalZoom = ratio.coerceIn(minZoom, maxZoom)
        cam.cameraControl.setZoomRatio(totalZoom.coerceAtMost(cameraMaxZoom))
        b.previewView.scaleX = aiZoom
        b.previewView.scaleY = aiZoom
        analyzer.visible = 1f / aiZoom
        LiveSharpness.apply(b.previewView, totalZoom)
        if (abs(totalZoom - lastZoom) > 0.01f * lastZoom) {
            lastZoom = totalZoom
            focusAgent?.onZoomChanged()
            exposureAgent?.onZoomChanged()
        }
        showZoom()
    }

    private fun showZoom() {
        b.zoomLabel.text = if (aiZoom > 1.01f) "KI-Zoom ${formatZoom(totalZoom)}" else formatZoom(totalZoom)
        if (!b.zoomSlider.isPressed) b.zoomSlider.value = zoomToSlider(totalZoom)
        val nearest = presetViews.minByOrNull { abs(it.first - totalZoom) }
        presetViews.forEach { (r, v) -> v.isSelected = v == nearest?.second && abs(r - totalZoom) < 0.05f * r }
    }

    // Every slider step feels the same: from 1x to 2x is as far as from 10x to 20x.
    private fun zoomToSlider(z: Float) = (ln(z / minZoom) / ln(maxZoom / minZoom)).coerceIn(0f, 1f)
    private fun sliderToZoom(v: Float) = minZoom * (maxZoom / minZoom).pow(v)

    private fun buildZoomPresets() {
        val candidates = mutableListOf<Float>()
        if (minZoom < 0.95f) candidates += minZoom
        candidates += listOf(1f, 2f, 5f, 10f, 30f, 100f).filter { it <= cameraMaxZoom * 1.001f }
        val chosen = candidates.take(5) + maxZoom
        b.zoomPresets.removeAllViews()
        presetViews.clear()
        for (r in chosen) {
            val tv = layoutInflater.inflate(R.layout.zoom_preset, b.zoomPresets, false) as TextView
            tv.text = if (r == maxZoom) "KI\n${formatPreset(r)}" else formatPreset(r)
            if (r == maxZoom) tv.textSize = 11f
            tv.setOnClickListener { setZoom(r) }
            tv.rotation = controlAngle
            b.zoomPresets.addView(tv)
            presetViews += r to tv
        }
    }

    private fun formatPreset(r: Float) =
        if (r < 1f) String.format(Locale.US, "%.1f", r) else "${r.roundToInt()}×"

    private fun formatZoom(r: Float) =
        if (r < 10f) String.format(Locale.US, "%.1f×", r) else String.format(Locale.US, "%.0f×", r)

    // ---------------------------------------------------------------- controls

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        b.zoomSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) setZoom(sliderToZoom(value))
        }

        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                setZoom(totalZoom * d.scaleFactor)
                return true
            }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                if (b.removalPanel.visibility == View.VISIBLE) {
                    b.removalPanel.visibility = View.GONE
                    return true
                }
                val u = e.x / b.overlay.width
                val v = e.y / b.overlay.height
                // The enlarged live picture shows only the centre of what the camera sees.
                val nx = 0.5f + (u - 0.5f) / aiZoom
                val ny = 0.5f + (v - 0.5f) / aiZoom
                focusAgent?.tapFocus(nx, ny)
                analyzer.regionCenterX = nx
                analyzer.regionCenterY = ny
                b.overlay.showFocusRing(u, v, getColor(R.color.agent_busy), 2000)
                return true
            }
        })
        b.overlay.setOnTouchListener { _, ev ->
            scale.onTouchEvent(ev)
            if (!scale.isInProgress) taps.onTouchEvent(ev)
            true
        }

        b.shutter.setOnClickListener { takePhoto() }
        b.gridButton.setOnClickListener { b.overlay.showGrid = !b.overlay.showGrid }
        b.thumbnail.setOnClickListener {
            lastPhoto?.let { uri ->
                startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, "image/jpeg")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }
        }

        b.chipFocus.setOnClickListener {
            // Focus is always on; a tap makes the agent focus again at once.
            focusAgent?.onZoomChanged(); refreshChips()
        }
        b.chipLight.setOnClickListener { toggleAutoLight() }
        b.chipSharp.setOnClickListener { showAi("KI-Schärfe ist immer an") }
    }

    // ---------------------------------------------------------------- agents loop

    private fun onFrame(s: FrameStats) {
        lastStats = s
        focusAgent?.onFrame(s)
        exposureAgent?.onFrame(s)
        focusAgent?.let { fa ->
            if (analyzer.regionCenterX != fa.focusX || analyzer.regionCenterY != fa.focusY) {
                analyzer.regionCenterX = fa.focusX
                analyzer.regionCenterY = fa.focusY
            }
            b.overlay.setRingColor(
                if (fa.state == FocusAgent.State.SHARP) getColor(R.color.agent_on) else getColor(R.color.agent_busy)
            )
        }
        if (!capturing && System.currentTimeMillis() > aiTextUntil && aiJobs == 0) b.statusText.text = liveStatus(s)
        refreshChips()
    }

    private fun liveStatus(s: FrameStats): String = when {
        removalTargets.isNotEmpty() && s.motion > 0.03f -> "Entfernen: Handy ruhig halten"
        removalTargets.isNotEmpty() -> "Wird entfernt: " + removalNames()
        s.motion > 0.03f && lastZoom >= 3f -> "Ruhig halten: starker Zoom"
        s.motion > 0.03f -> "Bewegung erkannt"
        exposureAgent?.enabled == true && s.brightness < 0.2f -> "Zu dunkel: Licht-Agent hellt auf"
        exposureAgent?.enabled == true && s.highlightClip > 0.08f -> "Zu hell: Licht-Agent dunkelt ab"
        else -> "Bereit: Agenten aktiv"
    }

    private fun refreshChips() {
        val fa = focusAgent
        val ea = exposureAgent
        setChip(b.chipFocus, fa?.label() ?: "Fokus", when {
            fa == null -> R.color.agent_off
            fa.state == FocusAgent.State.SHARP -> R.color.agent_on
            else -> R.color.agent_busy
        })
        setChip(b.chipLight, ea?.label() ?: "Licht", when {
            ea == null || !ea.enabled -> R.color.agent_off
            abs(ea.currentEv) > 0.05f -> R.color.agent_busy
            else -> R.color.agent_on
        })
        val pct = ((fa?.sharpnessRatio ?: 0f) * 100).toInt()
        setChip(b.chipSharp, "KI-Schärfe $pct%", R.color.agent_on)
    }

    private fun setChip(v: TextView, text: String, colorRes: Int) {
        if (v.text != text) v.text = text
        TextViewCompat.setCompoundDrawableTintList(v, ColorStateList.valueOf(getColor(colorRes)))
    }

    // ---------------------------------------------------------------- capture pipeline

    private fun takePhoto() {
        val capture = imageCapture ?: return
        if (capturing) return
        if (removalTargets.isNotEmpty()) { takeEmptyStreetPhoto(capture); return }
        capturing = true
        b.shutter.isEnabled = false

        lifecycleScope.launch {
            val shots = mutableListOf<File>()
            try {
                // 1. Focus agent: lock focus on the subject right before the shot.
                b.statusText.text = "Stellt scharf …"
                focusAgent?.focusForCapture()

                // 2. Wait (max 0.8 s) for a steady moment: no hand shake, focus close to the best seen.
                b.statusText.text = "Wartet auf ruhigen Moment …"
                val waitUntil = System.currentTimeMillis() + 800
                while (System.currentTimeMillis() < waitUntil) {
                    val s = lastStats
                    val ratio = focusAgent?.sharpnessRatio ?: 1f
                    if (s != null && s.motion < 0.015f && ratio > 0.8f) break
                    delay(40)
                }

                // 3. Burst when the risk of blur is high (strong zoom, low light, movement).
                val s = lastStats
                val risky = lastZoom >= 3f || (s != null && (s.brightness < 0.25f || s.motion > 0.015f))
                // Sharpness is the core: with the agent on, there is always a short series and the
                // sharpest frame wins (more frames when blur is likely).
                val count = when {
                    lastZoom >= 10f || aiZoom > 1.01f -> 7
                    risky -> 5
                    else -> 3
                }
                b.statusText.text = "Serie: $count Bilder …"
                repeat(count) { shots += shoot(capture) }

                // 4. Keep the sharpest frame. The photo is in the gallery at once; the AI then
                //    sharpens it in the background and replaces it, so the next shot can be taken.
                val zoom = aiZoom
                val (uri, work) = withContext(Dispatchers.Default) {
                    val best = if (shots.size > 1) shots.maxBy { SharpenAgent.score(it, zoom) } else shots.first()
                    val saved = if (zoom > 1.01f) saveSection(best, zoom) else PhotoSaver.publish(this@MainActivity, best)
                    shots.remove(best) // now belongs to the AI job
                    saved to best
                }
                lastPhoto = uri
                showThumbnail(uri)
                enhanceInBackground(aiQueue.add(work, uri, zoom, upright = false, light = exposureAgent?.enabled ?: true))
            } catch (e: Exception) {
                b.statusText.text = "Fehler: ${e.message}"
            } finally {
                shots.forEach { it.delete() }
                capturing = false
                b.shutter.isEnabled = true
            }
        }
    }

    /** Saves the enlarged section as it is, until the AI version replaces it. */
    private fun saveSection(file: File, zoom: Float): Uri {
        val bmp = PhotoSaver.decodeCentre(file, zoom)
        return try { PhotoSaver.saveProcessed(this, bmp, file, cacheDir) } finally { bmp.recycle() }
    }

    /**
     * AI sharpening and AI zoom of a photo that is already in the gallery. Photos queue up one after
     * the other; if anything goes wrong the photo in the gallery simply stays as it was taken.
     */
    private fun enhanceInBackground(waiting: AiQueue.Job, doneText: String? = null) {
        val app = applicationContext
        val queue = aiQueue
        val uri = waiting.uri
        aiJobs++
        aiScope.launch {
            var ok = false
            try {
                aiLock.withLock {
                    val job = queue.started(waiting)
                    val label = if (job.zoom > 1.01f) "KI-Zoom" else "KI schärft"
                    showAi("$label …")
                    try {
                        ok = PhotoSaver.enhance(app, job.file, uri, job.zoom, job.upright, job.light) { showAi("$label … $it %") }
                    } finally { queue.done(job) }
                }
            } catch (_: Throwable) {
            } finally {
                runOnUiThread { aiJobs-- }
                if (ok) showAi(doneText ?: "Fertig: Foto geschärft, Licht angepasst") else showAi("KI-Schärfen nicht möglich, Foto ist gespeichert")
                withContext(Dispatchers.Main) { if (ok && !isDestroyed && lastPhoto == uri) showThumbnail(uri) }
            }
        }
    }

    private fun showAi(text: String) = runOnUiThread {
        if (!capturing && !isDestroyed) {
            b.statusText.text = text
            aiTextUntil = System.currentTimeMillis() + 2500
        }
    }

    private var aiTextUntil = 0L

    private suspend fun shoot(capture: ImageCapture): File = suspendCancellableCoroutine { cont ->
        val file = File(cacheDir, "shot_${System.nanoTime()}.jpg")
        val opts = ImageCapture.OutputFileOptions.Builder(file).build()
        capture.takePicture(opts, ContextCompat.getMainExecutor(this),
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(output: ImageCapture.OutputFileResults) {
                    cont.resume(file)
                }
                override fun onError(exc: ImageCaptureException) {
                    file.delete()
                    cont.resumeWithException(exc)
                }
            })
        flashScreen()
    }

    private fun flashScreen() {
        b.previewView.animate().alpha(0.3f).setDuration(60).withEndAction {
            b.previewView.animate().alpha(1f).setDuration(120).start()
        }.start()
    }

    private suspend fun showThumbnail(uri: Uri) {
        val bmp = withContext(Dispatchers.IO) {
            try { contentResolver.loadThumbnail(uri, Size(240, 240), null) } catch (_: Exception) { null }
        }
        if (bmp != null) {
            b.thumbnail.setImageBitmap(bmp)
            b.thumbnail.visibility = View.VISIBLE
        }
    }

    // ---------------------------------------------------------------- KI object removal

    private fun setupRemoval() {
        voice = VoiceAgent(this)
        toggles[ObjectGroup.MENSCHEN] = b.tPersons
        toggles[ObjectGroup.TIERE] = b.tAnimals
        toggles[ObjectGroup.AUTOS] = b.tCars
        toggles.forEach { (g, v) ->
            v.setOnClickListener {
                setTargets(if (g.isIn(removalTargets)) removalTargets - g.targets else removalTargets + g.targets)
            }
        }
        b.btnKeep.setOnClickListener { setTargets(emptySet()) }
        b.btnRemove.setOnClickListener { setTargets(lastChoice) }

        // Modus oben "Licht": the light agent brightens/darkens on its own, or is switched off.
        b.btnLight.setOnClickListener { toggleAutoLight() }

        // Modus unten "Objekte": opens the choice "keep or remove" for people, animals and cars.
        b.btnObjects.setOnClickListener {
            b.removalPanel.visibility = if (b.removalPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            refreshRemovalUi()
        }
        b.micButton.setOnClickListener {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                startVoice()
            } else micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }

        // Segmentation model is small (2.8 MB): load it in the background right away.
        analysisExecutor.execute {
            liveSegmenter = SegmentAgent.create(this)
            runOnUiThread { refreshRemovalUi() }
        }
        analyzer.frameHook = { image -> liveDetect(image) }
        refreshRemovalUi()
    }

    private fun removalNames() = ObjectGroup.entries.filter { it.isIn(removalTargets) }.joinToString(", ") { it.label }

    private fun setTargets(choice: Set<RemovalTarget>) {
        val next = choice.toSet()
        removalTargets.clear()
        removalTargets.addAll(next)
        if (next.isNotEmpty()) lastChoice = next
        if (next.isEmpty()) {
            b.overlay.setRemovalMask(null)
            b.detectText.text = ""
        }
        lastLiveSeg = 0L
        refreshRemovalUi()
    }

    private fun refreshRemovalUi() {
        toggles.forEach { (g, v) ->
            val gone = g.isIn(removalTargets)
            v.isSelected = gone
            v.text = "${g.label}: ${if (gone) "weg" else "bleiben"}"
        }
        b.btnKeep.isSelected = removalTargets.isEmpty()
        b.btnRemove.isSelected = removalTargets.isNotEmpty()
        b.btnObjects.isSelected = removalTargets.isNotEmpty()
        b.btnObjects.setText(if (removalTargets.isEmpty()) R.string.side_objects_show else R.string.side_objects_hide)
        if (!capturing && removalTargets.isNotEmpty()) {
            b.statusText.text = "Wird entfernt: " + removalNames()
        }
        if (liveSegmenter == null && removalTargets.isNotEmpty() && !SegmentAgent.isAvailable(this)) {
            b.detectText.text = "KI-Modell fehlt in dieser App-Version"
        }
    }

    private fun toggleAutoLight() {
        exposureAgent?.let { it.enabled = !it.enabled }
        refreshChips()
        refreshModes()
    }

    private fun refreshModes() {
        val on = exposureAgent?.enabled ?: true
        b.btnLight.isSelected = on
        b.btnLight.setText(if (on) R.string.side_light_on else R.string.side_light_off)
    }

    private fun startVoice() {
        if (!voice.isAvailable()) {
            b.voiceText.text = "Auf diesem Handy gibt es keine Spracherkennung."
            return
        }
        b.micButton.isActivated = true
        b.micButton.setText(R.string.mic_listening)
        voice.start(object : VoiceAgent.Listener {
            override fun onListening() { b.voiceText.text = if (voice.isOnDevice) "Offline-Erkennung aktiv …" else "Sprich jetzt …" }
            override fun onPartial(text: String) { b.voiceText.text = "„$text“" }
            override fun onResult(text: String) {
                stopMicUi()
                val cmd = VoiceCommand.parse(text)
                if (!cmd.understood) {
                    b.voiceText.text = "„$text“: nicht verstanden. Sag z. B. „Autos weg“."
                    return
                }
                val next = when {
                    cmd.clear -> emptySet()
                    else -> (removalTargets + cmd.add) - cmd.remove
                }
                setTargets(next)
                b.voiceText.text = "„$text“ → " + if (next.isEmpty()) "nichts wird entfernt" else removalNames() + " weg"
                if (cmd.takePhoto) takePhoto()
            }
            override fun onError(message: String) { stopMicUi(); b.voiceText.text = message }
        })
    }

    private fun stopMicUi() {
        b.micButton.isActivated = false
        b.micButton.setText(R.string.mic_idle)
    }

    /** Runs on the analysis thread ~2× per second while removal is on: tints what will disappear. */
    private fun liveDetect(image: ImageProxy) {
        val seg = liveSegmenter ?: return
        val targets = removalTargets.toSet()
        if (targets.isEmpty() || capturing) return
        val now = System.currentTimeMillis()
        if (now - lastLiveSeg < 450) return
        lastLiveSeg = now

        val raw = image.toBitmap()
        // With AI zoom only the centre is visible: detect in that section.
        val zoom = aiZoom
        val cw = (raw.width / zoom).toInt()
        val ch = (raw.height / zoom).toInt()
        val sc = 320f / maxOf(cw, ch)
        val m = Matrix().apply { postScale(sc, sc); postRotate(image.imageInfo.rotationDegrees.toFloat()) }
        val upright = Bitmap.createBitmap(raw, (raw.width - cw) / 2, (raw.height - ch) / 2, cw, ch, m, true)
        if (upright !== raw) raw.recycle()
        val labels = seg.labels(upright, 320)
        upright.recycle()

        val lut = RemovalTarget.lookup(targets)
        val px = IntArray(labels.labels.size)
        for (i in px.indices) {
            val c = labels.labels[i].toInt() and 0xFF
            if (!lut[c]) continue
            px[i] = when (RemovalTarget.forClass(c)) {
                RemovalTarget.PERSONEN -> 0x80FF4D6D.toInt()
                RemovalTarget.TIERE -> 0x8060A5FA.toInt()
                else -> 0x80FFB020.toInt()
            }
        }
        val tint = Bitmap.createBitmap(px, labels.width, labels.height, Bitmap.Config.ARGB_8888)
        val counts = labels.count().filterKeys { it in targets }
        val text = if (counts.isEmpty()) "Nichts zum Entfernen im Bild"
            else "Erkannt: " + counts.entries.joinToString(", ") { "${it.value}× ${it.key.label}" }
        runOnUiThread {
            if (removalTargets.isEmpty()) { tint.recycle(); return@runOnUiThread }
            b.overlay.setRemovalMask(tint)
            b.detectText.text = text
        }
    }

    /**
     * Shutter while "Entfernen" is on: a series over ~3 seconds, then the removal agent
     * (segmentation + background from other frames + LaMa inpainting), then the sharpening agent.
     */
    private fun takeEmptyStreetPhoto(capture: ImageCapture) {
        capturing = true
        b.shutter.isEnabled = false
        b.overlay.setRemovalMask(null)
        val targets = removalTargets.toSet()
        lifecycleScope.launch {
            val shots = mutableListOf<File>()
            try {
                b.statusText.text = "Stellt scharf …"
                focusAgent?.focusForCapture()
                val count = REMOVAL_FRAMES
                for (i in 0 until count) {
                    b.statusText.text = "Entfernen: ruhig halten … ${i + 1}/$count"
                    val t0 = System.currentTimeMillis()
                    shots += shoot(capture)
                    val wait = REMOVAL_INTERVAL_MS - (System.currentTimeMillis() - t0)
                    if (wait > 0 && i < count - 1) delay(wait)
                }
                b.statusText.text = "KI arbeitet …"
                val zoom = aiZoom
                val result = withContext(Dispatchers.Default) { aiLock.withLock {
                    val seg = captureSegmenter ?: SegmentAgent.create(this@MainActivity)?.also { captureSegmenter = it }
                        ?: throw IllegalStateException("KI-Modell für Objekterkennung fehlt")
                    val inp = inpainter ?: run {
                        withContext(Dispatchers.Main) { b.statusText.text = "KI-Modell wird geladen (beim ersten Mal ca. 10 s) …" }
                        InpaintAgent.create(this@MainActivity).also { inpainter = it }
                    }
                    val agent = ObjectRemovalAgent(seg, inp)
                    val r = agent.process(shots, targets, zoom = zoom) { msg ->
                        runOnUiThread { b.statusText.text = msg }
                    }
                    val done = File(cacheDir, "removed_${System.nanoTime()}.jpg")
                    PhotoSaver.writeJpeg(r.bitmap, shots.first(), done, upright = true, software = "OPTIKKI (KI-Entfernen)")
                    r.bitmap.recycle()
                    val uri = PhotoSaver.publish(this@MainActivity, done)
                    Triple(uri, r, done)
                } }
                lastPhoto = result.first
                showThumbnail(result.first)
                val r = result.second
                val pctFrames = (r.fromFramesShare * 100).toInt()
                val pctPaint = (r.inpaintedShare * 100).toInt()
                b.statusText.text = when {
                    r.removedShare < 0.002f -> "Gespeichert: nichts zum Entfernen gefunden"
                    pctPaint == 0 -> "Entfernt: $pctFrames % echter Hintergrund"
                    r.inpaintedShare > 0.15f -> "Entfernt, aber $pctPaint % von KI gemalt: großes Objekt stand still"
                    else -> "Entfernt: $pctFrames % echt, $pctPaint % von KI gemalt"
                }
                aiTextUntil = System.currentTimeMillis() + 5000
                // The section was already cut out, the AI only has to redraw it in full size.
                val job = aiQueue.add(result.third, result.first, 1f, upright = true, light = exposureAgent?.enabled ?: true)
                enhanceInBackground(job, doneText = b.statusText.text.toString())
            } catch (oom: OutOfMemoryError) {
                b.statusText.text = "Zu wenig Speicher zum Entfernen"
            } catch (e: Exception) {
                b.statusText.text = "Fehler: ${e.message}"
            } finally {
                shots.forEach { it.delete() }
                capturing = false
                b.shutter.isEnabled = true
                lastLiveSeg = 0L
            }
        }
    }

    companion object {
        /** Frames for "Entfernen" and their spacing: ~3 s, enough for people to walk out of a spot. */
        private const val REMOVAL_FRAMES = 7
        private const val REMOVAL_INTERVAL_MS = 450L

        /** How far the AI goes beyond the camera's own maximum zoom (the network enlarges 4x). */
        private const val AI_ZOOM = 4f

        /** AI work goes on when the screen is left; one photo at a time because of memory. */
        private val aiScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        private val aiLock = Mutex()
        private var resumedQueue = false
    }
}
