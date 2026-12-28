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
import androidx.concurrent.futures.await
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.lifecycleScope
import com.optik.app.agents.ExposureAgent
import com.optik.app.agents.FocusAgent
import com.optik.app.agents.FrameAnalyzer
import com.optik.app.agents.FrameStats
import com.optik.app.agents.InpaintAgent
import com.optik.app.agents.ObjectRemovalAgent
import com.optik.app.agents.SegmentAgent
import com.optik.app.agents.VoiceAgent
import com.optik.app.removal.RemovalTarget
import com.optik.app.removal.VoiceCommand
import com.optik.app.agents.SharpenAgent
import com.optik.app.databinding.ActivityMainBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class MainActivity : AppCompatActivity() {

    private lateinit var b: ActivityMainBinding
    private lateinit var analysisExecutor: ExecutorService

    private var camera: Camera? = null
    private var imageCapture: ImageCapture? = null
    private var focusAgent: FocusAgent? = null
    private var exposureAgent: ExposureAgent? = null
    private var sharpenEnabled = true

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

    // --- KI object removal ("Leerfegen") ---
    private val removalTargets = linkedSetOf<RemovalTarget>()
    private var liveSegmenter: SegmentAgent? = null
    private var captureSegmenter: SegmentAgent? = null
    private var inpainter: InpaintAgent? = null
    private lateinit var voice: VoiceAgent
    private var lastLiveSeg = 0L
    private val toggles = mutableMapOf<RemovalTarget, TextView>()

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
        setupRemoval()
        setupOrientation()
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
            focusAgent = FocusAgent(cam) { nx, ny ->
                b.previewView.meteringPointFactory.createPoint(nx * b.previewView.width, ny * b.previewView.height)
            }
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
            if (presetViews.isEmpty()) buildZoomPresets(z.minZoomRatio, z.maxZoomRatio)
            b.zoomLabel.text = formatZoom(z.zoomRatio)
            if (!b.zoomSlider.isPressed) b.zoomSlider.value = z.linearZoom.coerceIn(0f, 1f)
            val nearest = presetViews.minByOrNull { kotlin.math.abs(it.first - z.zoomRatio) }
            presetViews.forEach { (r, v) -> v.isSelected = v == nearest?.second && kotlin.math.abs(r - z.zoomRatio) < 0.05f * r }
            if (kotlin.math.abs(z.zoomRatio - lastZoom) > 0.15f * lastZoom) {
                lastZoom = z.zoomRatio
                focusAgent?.onZoomChanged()
            }
        }
    }

    private fun buildZoomPresets(min: Float, max: Float) {
        val candidates = mutableListOf<Float>()
        if (min < 0.95f) candidates += min
        candidates += listOf(1f, 2f, 5f, 10f, 30f, 100f).filter { it <= max * 1.001f }
        if (max > candidates.last() * 1.25f) candidates += max
        val chosen = if (candidates.size > 6) candidates.take(5) + max else candidates
        b.zoomPresets.removeAllViews()
        presetViews.clear()
        for (r in chosen) {
            val tv = layoutInflater.inflate(R.layout.zoom_preset, b.zoomPresets, false) as TextView
            tv.text = if (r == max && r > 10f) "MAX" else formatPreset(r)
            tv.setOnClickListener { camera?.cameraControl?.setZoomRatio(r) }
            tv.rotation = controlAngle
            b.zoomPresets.addView(tv)
            presetViews += r to tv
        }
    }

    private fun formatPreset(r: Float) =
        if (r < 1f) String.format(Locale.US, "%.1f", r) else "${r.toInt()}×"

    private fun formatZoom(r: Float) =
        if (r < 10f) String.format(Locale.US, "%.1f×", r) else String.format(Locale.US, "%.0f×", r)

    // ---------------------------------------------------------------- controls

    @SuppressLint("ClickableViewAccessibility")
    private fun setupControls() {
        b.zoomSlider.addOnChangeListener { _, value, fromUser ->
            if (fromUser) camera?.cameraControl?.setLinearZoom(value)
        }

        val scale = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(d: ScaleGestureDetector): Boolean {
                val cam = camera ?: return false
                val z = cam.cameraInfo.zoomState.value ?: return false
                val next = (z.zoomRatio * d.scaleFactor).coerceIn(z.minZoomRatio, z.maxZoomRatio)
                cam.cameraControl.setZoomRatio(next)
                return true
            }
        })
        val taps = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapUp(e: MotionEvent): Boolean {
                val nx = e.x / b.previewView.width
                val ny = e.y / b.previewView.height
                focusAgent?.tapFocus(nx, ny)
                analyzer.regionCenterX = nx
                analyzer.regionCenterY = ny
                b.overlay.showFocusRing(nx, ny, getColor(R.color.agent_busy), 2000)
                return true
            }
        })
        b.previewView.setOnTouchListener { _, ev ->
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
            focusAgent?.let { it.enabled = !it.enabled }; refreshChips()
        }
        b.chipLight.setOnClickListener { toggleAutoLight() }
        b.chipSharp.setOnClickListener {
            sharpenEnabled = !sharpenEnabled; refreshChips()
        }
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
        if (!capturing) b.statusText.text = liveStatus(s)
        refreshChips()
    }

    private fun liveStatus(s: FrameStats): String = when {
        removalTargets.isNotEmpty() && s.motion > 0.03f -> "Leerfegen: Handy ruhig halten"
        removalTargets.isNotEmpty() -> "Leerfegen: " + removalTargets.joinToString(", ") { it.label }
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
            fa == null || !fa.enabled -> R.color.agent_off
            fa.state == FocusAgent.State.SHARP -> R.color.agent_on
            else -> R.color.agent_busy
        })
        setChip(b.chipLight, ea?.label() ?: "Licht", when {
            ea == null || !ea.enabled -> R.color.agent_off
            kotlin.math.abs(ea.currentEv) > 0.05f -> R.color.agent_busy
            else -> R.color.agent_on
        })
        val pct = ((fa?.sharpnessRatio ?: 0f) * 100).toInt()
        setChip(b.chipSharp, if (sharpenEnabled) "Schärfe $pct%" else "Schärfe aus",
            if (sharpenEnabled) R.color.agent_on else R.color.agent_off)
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
                if (focusAgent?.enabled == true) {
                    b.statusText.text = "Stellt scharf …"
                    focusAgent?.focusForCapture()
                }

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
                    !sharpenEnabled -> 1
                    risky -> 5
                    else -> 3
                }
                b.statusText.text = if (count > 1) "Serie: $count Bilder …" else "Aufnahme …"
                repeat(count) { shots += shoot(capture) }

                // 4. Sharpening agent: pick the sharpest frame, then sharpen it offline.
                val uri = withContext(Dispatchers.Default) {
                    val best = if (shots.size > 1) shots.maxBy { SharpenAgent.score(it) } else shots.first()
                    if (!sharpenEnabled) {
                        PhotoSaver.publish(this@MainActivity, best)
                    } else {
                        withContext(Dispatchers.Main) { b.statusText.text = "Schärfe-Agent arbeitet …" }
                        try {
                            val r = SharpenAgent.process(best)
                            val u = PhotoSaver.saveProcessed(this@MainActivity, r.bitmap, best, cacheDir)
                            r.bitmap.recycle()
                            u
                        } catch (oom: OutOfMemoryError) {
                            // Very large sensor: keep the best original rather than losing the photo.
                            PhotoSaver.publish(this@MainActivity, best)
                        }
                    }
                }
                lastPhoto = uri
                showThumbnail(uri)
                val format = if (isLandscape) "Querformat" else "Hochformat"
                b.statusText.text = if (count > 1) "Gespeichert ($format): schärfstes von $count Bildern" else "Gespeichert ($format)"
            } catch (e: Exception) {
                b.statusText.text = "Fehler: ${e.message}"
            } finally {
                shots.forEach { it.delete() }
                capturing = false
                b.shutter.isEnabled = true
            }
        }
    }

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
        toggles[RemovalTarget.PERSONEN] = b.tPersons
        toggles[RemovalTarget.AUTOS] = b.tCars
        toggles[RemovalTarget.BUSSE] = b.tBuses
        toggles[RemovalTarget.MOTORRAEDER] = b.tMotorbikes
        toggles[RemovalTarget.FAHRRAEDER] = b.tBikes
        toggles[RemovalTarget.TIERE] = b.tAnimals
        toggles.forEach { (t, v) -> v.setOnClickListener { setTargets(toggled(t)) } }

        // Modus oben "Licht": the light agent brightens/darkens on its own, or is switched off.
        b.btnLight.setOnClickListener { toggleAutoLight() }

        // Modus unten "Objekte": tap switches between showing people + cars (they stay in the
        // photo) and hiding them (they are removed from the photo). Long press opens the
        // detailed choice (also buses, bikes, animals) and the voice commands.
        b.btnObjects.setOnClickListener {
            setTargets(if (removalTargets.isEmpty()) RemovalTarget.STANDARD_AUSBLENDEN else emptySet())
        }
        b.btnObjects.setOnLongClickListener {
            val open = b.removalPanel.visibility != View.VISIBLE
            b.removalPanel.visibility = if (open) View.VISIBLE else View.GONE
            refreshRemovalUi()
            true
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

    private fun toggled(t: RemovalTarget) = if (t in removalTargets) removalTargets - t else removalTargets + t

    private fun setTargets(next: Set<RemovalTarget>) {
        removalTargets.clear()
        removalTargets.addAll(next)
        if (next.isEmpty()) {
            b.overlay.setRemovalMask(null)
            b.detectText.text = ""
        }
        lastLiveSeg = 0L
        refreshRemovalUi()
    }

    private fun refreshRemovalUi() {
        toggles.forEach { (t, v) -> v.isSelected = t in removalTargets }
        b.btnObjects.isSelected = removalTargets.isNotEmpty()
        b.btnObjects.setText(if (removalTargets.isEmpty()) R.string.side_objects_show else R.string.side_objects_hide)
        if (!capturing && removalTargets.isNotEmpty()) {
            b.statusText.text = "Leerfegen: " + removalTargets.joinToString(", ") { it.label }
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
                b.voiceText.text = "„$text“ → " + if (next.isEmpty()) "nichts wird entfernt" else next.joinToString(", ") { it.label } + " weg"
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
        val sc = 320f / maxOf(raw.width, raw.height)
        val m = Matrix().apply { postScale(sc, sc); postRotate(image.imageInfo.rotationDegrees.toFloat()) }
        val upright = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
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
     * Shutter while "Leerfegen" is on: a series over ~3 seconds, then the removal agent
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
                if (focusAgent?.enabled == true) {
                    b.statusText.text = "Stellt scharf …"
                    focusAgent?.focusForCapture()
                }
                val count = REMOVAL_FRAMES
                for (i in 0 until count) {
                    b.statusText.text = "Leerfegen: ruhig halten … ${i + 1}/$count"
                    val t0 = System.currentTimeMillis()
                    shots += shoot(capture)
                    val wait = REMOVAL_INTERVAL_MS - (System.currentTimeMillis() - t0)
                    if (wait > 0 && i < count - 1) delay(wait)
                }
                b.statusText.text = "KI arbeitet …"
                val result = withContext(Dispatchers.Default) {
                    val seg = captureSegmenter ?: SegmentAgent.create(this@MainActivity)?.also { captureSegmenter = it }
                        ?: throw IllegalStateException("KI-Modell für Objekterkennung fehlt")
                    val inp = inpainter ?: run {
                        withContext(Dispatchers.Main) { b.statusText.text = "KI-Modell wird geladen (beim ersten Mal ca. 10 s) …" }
                        InpaintAgent.create(this@MainActivity).also { inpainter = it }
                    }
                    val agent = ObjectRemovalAgent(seg, inp)
                    val r = agent.process(shots, targets) { msg ->
                        runOnUiThread { b.statusText.text = msg }
                    }
                    if (sharpenEnabled) {
                        runOnUiThread { b.statusText.text = "Schärfe-Agent arbeitet …" }
                        SharpenAgent.process(r.bitmap)
                    }
                    val uri = PhotoSaver.saveProcessed(
                        this@MainActivity, r.bitmap, shots.first(), cacheDir,
                        upright = true, software = "Optik (Leerfegen-Agent)",
                    )
                    r.bitmap.recycle()
                    uri to r
                }
                lastPhoto = result.first
                showThumbnail(result.first)
                val r = result.second
                val pctFrames = (r.fromFramesShare * 100).toInt()
                val pctPaint = (r.inpaintedShare * 100).toInt()
                b.statusText.text = when {
                    r.removedShare < 0.002f -> "Gespeichert: nichts zum Entfernen gefunden"
                    pctPaint == 0 -> "Leergefegt: $pctFrames % echter Hintergrund"
                    r.inpaintedShare > 0.15f -> "Leergefegt, aber $pctPaint % von KI gemalt: großes Objekt stand still"
                    else -> "Leergefegt: $pctFrames % echt, $pctPaint % von KI gemalt"
                }
            } catch (oom: OutOfMemoryError) {
                b.statusText.text = "Zu wenig Speicher für Leerfegen"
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
        /** Frames for "Leerfegen" and their spacing: ~3 s, enough for people to walk out of a spot. */
        private const val REMOVAL_FRAMES = 7
        private const val REMOVAL_INTERVAL_MS = 450L
    }
}
