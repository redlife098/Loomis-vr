package com.loomis.stream

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import androidx.activity.ComponentActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.core.SurfaceRequest
import androidx.camera.core.UseCase
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarker
import com.google.mediapipe.tasks.vision.handlandmarker.HandLandmarkerResult
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Rear camera: real-world passthrough and/or hand tracking. Frames are processed in memory only;
 * they are never stored, and the app has no internet permission.
 */
class CameraFeed(
    private val activity: ComponentActivity,
    private val pinch: PinchDetector,
    private val onFrame: () -> Unit,
    private val onError: (String) -> Unit,
    private val pinch2: PinchDetector? = null,
) {
    /** Desired max hand count (2 enables two-hand pinch resize/rotate). */
    @Volatile private var wantTwoHands = false
    @Volatile private var currentNumHands = 1

    fun setGestureParams(params: GestureParams) {
        pinch.setThresholds(params.pinchClose, params.pinchOpen)
        pinch2?.setThresholds(params.pinchClose, params.pinchOpen)
        val want = params.twoHandEnabled && pinch2 != null
        if (want != wantTwoHands) {
            wantTwoHands = want
            worker.execute {
                val targetHands = if (wantTwoHands) 2 else 1
                if (targetHands != currentNumHands) {
                    landmarker?.close()
                    landmarker = null
                    currentNumHands = targetHands
                    if (!wantTwoHands) pinch2?.reset()
                }
            }
        }
    }
    /** While room scanning owns the camera, frames come from outside. */
    private val busy = AtomicBoolean()
    /** Set every frame by the renderer: true while look-to-type is on (gaze on the keyboard), so the hand model is skipped. */
    @Volatile var handsPaused = false
    private val worker = Executors.newSingleThreadExecutor()
    private var provider: ProcessCameraProvider? = null
    private var passthrough = false
    private var hands = false
    private var analysis: ImageAnalysis? = null
    private var preview: Preview? = null

    /** GL side of the GPU camera preview (plain Real world). Set by the host before the camera starts. */
    @Volatile
    var previewHost: PreviewHost? = null

    /** True while the camera writes straight into the GPU texture: the bitmap [frame] is then not shown. */
    @Volatile
    var previewActive = false
        private set

    /** Implemented by VrActivity. The surface is made on the GL thread; callbacks arrive on the main thread. */
    interface PreviewHost {
        /** True when the GL side can show an external-texture preview. */
        val previewSupported: Boolean
        /** Creates a new surface for the camera preview; [ready] gets null if that failed. */
        fun openCameraSurface(width: Int, height: Int, ready: (Surface?) -> Unit)
        /** The camera stopped using [surface]: it is released on the GL thread. */
        fun closeCameraSurface(surface: Surface)
    }

    /** Surface currently handed to the camera, and the preview it belongs to (main thread only). */
    private var activeSurface: Surface? = null
    private var activePreview: Preview? = null

    /** Bumped whenever the camera is unbound: work handed to the worker thread by an older binding is dropped. */
    @Volatile
    private var generation = 0

    /** Runs on the main thread. */
    private val main = Handler(Looper.getMainLooper())

    /** The GPU preview ended and CameraX didn't ask for a new surface in time: switch to the bitmap pipeline. */
    private val fallbackCheck = Runnable {
        if (preview != null && !previewActive) {
            Log.w("Loomis", "camera gpu preview did not come back, using bitmap path")
            fallback()
        }
    }

    val lock = Any()
    /** Read under [lock]. */
    var frame: Bitmap? = null
        private set

    // Worker thread only.
    private var landmarker: HandLandmarker? = null
    private var small: Bitmap? = null
    private var lastDetect = 0L
    @Volatile private var lastHand = 0L
    private var external: Bitmap? = null
    private var handBitmap: Bitmap? = null
    private var handsFailed = false
    private var statFrames = 0
    private var statHands = 0
    private var statSince = 0L
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    fun configure(passthrough: Boolean, hands: Boolean) {
        if (passthrough == this.passthrough && hands == this.hands) return
        this.passthrough = passthrough
        this.hands = hands
        if (!passthrough && !hands) {
            unbind()
            worker.execute { pinch.reset() }
            return
        }
        val future = ProcessCameraProvider.getInstance(activity)
        future.addListener({
            try {
                provider = future.get()
                bind()
            } catch (e: Exception) {
                Log.e("Loomis", "camera", e)
                onError("Couldn't open the camera")
            }
        }, activity.mainExecutor)
    }

    /** Keep the image upright if the display rotates to landscape later. */
    fun onRotation(rotation: Int) {
        analysis?.targetRotation = rotation
        preview?.targetRotation = rotation
    }

    fun close() {
        unbind()
        worker.execute {
            landmarker?.close()
            landmarker = null
        }
        worker.shutdown()
    }

    /** Main thread: stop the camera and forget the preview state. */
    private fun unbind() {
        // Forget the preview first: the surface result callback that unbinding causes must not look like a failure
        // and restart the camera through the fallback.
        val oldPreview = preview
        preview = null
        analysis = null
        activeSurface = null
        activePreview = null
        previewActive = false
        generation++
        main.removeCallbacks(fallbackCheck)
        // A picture from the bitmap pipeline must not show up later as the GPU camera's picture.
        synchronized(lock) { frame = null }
        oldPreview?.setSurfaceProvider(null)
        provider?.unbindAll()
    }

    private fun bind() {
        val p = provider ?: return
        val passthrough = passthrough
        val hands = hands
        unbind()
        if (!passthrough && !hands) return
        val host = previewHost
        if (passthrough && host != null && host.previewSupported) {
            bindGpu(p, host, hands)
        } else {
            bindBitmap(p, passthrough, hands)
        }
    }

    /**
     * Plain real-world camera straight on the GPU: a Preview use case feeds a SurfaceTexture (external texture) that
     * the renderer copies into its camera texture. Hand tracking, when wanted, runs on its own small stream.
     */
    private fun bindGpu(p: ProcessCameraProvider, host: PreviewHost, hands: Boolean) {
        val rotation = activity.display.rotation
        val preview = Preview.Builder()
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(Size(1280, 960), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                    ).build(),
            )
            .setTargetRotation(rotation)
            .build()
        this.preview = preview
        preview.setSurfaceProvider(activity.mainExecutor) { request -> onPreviewRequest(preview, request) }
        val useCases = ArrayList<UseCase>()
        useCases.add(preview)
        if (hands) {
            val handAnalysis = ImageAnalysis.Builder()
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setResolutionSelector(
                    ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(
                            ResolutionStrategy(Size(640, 480), ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                        ).build(),
                )
                .setTargetRotation(rotation)
                .build()
            val gen = generation
            handAnalysis.setAnalyzer(worker) { image ->
                image.use {
                    if (gen != generation || handsPaused || !due()) return@use
                    val f = upright(it) ?: return@use
                    detect(f) { x, y, out, i ->
                        out[i] = (x * 2 - 1) * Environment.CAM_TAN_X
                        out[i + 1] = (1 - y * 2) * Environment.CAM_TAN_Y
                    }
                }
            }
            this.analysis = handAnalysis
            useCases.add(handAnalysis)
        }
        try {
            p.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, *useCases.toTypedArray())
        } catch (e: Exception) {
            // Motorola and some other phones refuse certain stream combinations: use the simple pipeline instead.
            Log.w("Loomis", "camera gpu preview unavailable, using bitmap path", e)
            unbind()
            bindBitmap(p, true, hands)
        }
    }

    /** Main thread: the GPU preview couldn't be shown, switch to the bitmap pipeline for the same mode. */
    private fun fallback() {
        val p = provider ?: return
        main.removeCallbacks(fallbackCheck)
        val passthrough = passthrough
        val hands = hands
        unbind()
        if (!passthrough && !hands) return
        try {
            bindBitmap(p, passthrough, hands)
        } catch (e: Exception) {
            Log.e("Loomis", "camera fallback", e)
            onError("Couldn't open the camera")
        }
    }

    /** Main thread: CameraX asks for a surface to draw the preview on. */
    private fun onPreviewRequest(p: Preview, request: SurfaceRequest) {
        main.removeCallbacks(fallbackCheck)
        val host = previewHost
        if (host == null || !host.previewSupported || p !== preview) {
            request.willNotProvideSurface()
            return
        }
        host.openCameraSurface(request.resolution.width, request.resolution.height) { surface ->
            // Main thread.
            if (p !== preview) {
                surface?.let(host::closeCameraSurface)
                request.willNotProvideSurface()
            } else if (surface == null) {
                request.willNotProvideSurface()
                fallback()
            } else {
                main.removeCallbacks(fallbackCheck)
                activeSurface = surface
                activePreview = p
                previewActive = true
                request.provideSurface(surface, activity.mainExecutor) { result ->
                    if (activeSurface === surface) {
                        activeSurface = null
                        activePreview = null
                        previewActive = false
                    }
                    host.closeCameraSurface(surface)
                    if (p === preview && result.resultCode != SurfaceRequest.Result.RESULT_SURFACE_USED_SUCCESSFULLY) {
                        // CameraX may only be rebuilding the session (for example after the phone was turned the other
                        // way round) and will ask for a new surface. Fall back to the bitmap pipeline only if it doesn't.
                        Log.w("Loomis", "camera preview ended with result " + result.resultCode)
                        main.removeCallbacks(fallbackCheck)
                        main.postDelayed(fallbackCheck, 1500L)
                    }
                }
            }
        }
    }

    /** Hand image turned upright according to the sensor rotation; the source bitmap is copied into a reused one. */
    private fun upright(image: ImageProxy): Bitmap? {
        val source = try {
            image.toBitmap()
        } catch (e: Exception) {
            Log.w("Loomis", "hand image", e)
            return null
        }
        val rotation = image.imageInfo.rotationDegrees
        val sideways = rotation % 180 != 0
        val w = if (sideways) source.height else source.width
        val h = if (sideways) source.width else source.height
        val target = handBitmap?.takeIf { it.width == w && it.height == h }
            ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { handBitmap = it }
        val m = Matrix().apply {
            postTranslate(-source.width / 2f, -source.height / 2f)
            postRotate(rotation.toFloat())
            postTranslate(w / 2f, h / 2f)
        }
        Canvas(target).drawBitmap(source, m, null)
        source.recycle()
        return target
    }

    /** The original pipeline: every camera frame is turned into a bitmap and uploaded; also used as fallback. */
    private fun bindBitmap(p: ProcessCameraProvider, passthrough: Boolean, hands: Boolean) {
        val size = if (passthrough) Size(1280, 960) else Size(640, 480)
        val analysis = ImageAnalysis.Builder()
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setResolutionSelector(
                ResolutionSelector.Builder()
                    .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                    .setResolutionStrategy(
                        ResolutionStrategy(size, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                    ).build(),
            )
            .setTargetRotation(activity.display.rotation)
            .build()
        this.analysis = analysis
        val gen = generation
        analysis.setAnalyzer(worker) { image ->
            image.use {
                if (gen != generation) return@use
                store(it)
                if (passthrough) onFrame()
                if (hands && due()) frame?.let { f ->
                    detect(f) { x, y, out, i ->
                        out[i] = (x * 2 - 1) * Environment.CAM_TAN_X
                        out[i + 1] = (1 - y * 2) * Environment.CAM_TAN_Y
                    }
                }
            }
        }
        p.bindToLifecycle(activity, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
    }

    private fun store(image: ImageProxy) {
        val source = image.toBitmap()
        val rotation = image.imageInfo.rotationDegrees
        val sideways = rotation % 180 != 0
        val w = if (sideways) source.height else source.width
        val h = if (sideways) source.width else source.height
        synchronized(lock) {
            val target = frame?.takeIf { it.width == w && it.height == h }
                ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { frame = it }
            val m = Matrix().apply {
                postTranslate(-source.width / 2f, -source.height / 2f)
                postRotate(rotation.toFloat())
                postTranslate(w / 2f, h / 2f)
            }
            Canvas(target).drawBitmap(source, m, null)
        }
        source.recycle()
    }

    /** Check often while a hand is visible and rarely once it has been gone a while: no wasted heat with the hand down. */
    private fun due(): Boolean {
        val now = SystemClock.uptimeMillis()
        val idle = now - lastHand
        return now - lastDetect >= if (idle < 1500) 30 else if (idle < 4000) 60 else 140
    }

    private var handPixels: java.nio.ByteBuffer? = null

    /** Whether a new hand image should be requested (rate limit and idle worker). */
    fun wantsHands(): Boolean = due() && !busy.get()

    /** GL thread: buffer to fill if hands should be detected, otherwise null. */
    fun handBuffer(w: Int, h: Int): java.nio.ByteBuffer? {
        if (!due() || !busy.compareAndSet(false, true)) return null
        return handPixels?.takeIf { it.capacity() == w * h * 4 }
            ?: java.nio.ByteBuffer.allocateDirect(w * h * 4).also { handPixels = it }
    }

    /** [lens]: fx, fy, cx, cy relative to the texture (0..1). [flip]: the image was read rotated 180 degrees. */
    fun submitBuffer(w: Int, h: Int, lens: FloatArray, flip: Boolean, filled: Boolean) {
        if (!filled) return busy.set(false)
        val l = lens.copyOf()
        val ok = runCatching {
            worker.execute {
                try {
                    if (handsPaused) {
                        pinch.lost()
                        return@execute
                    }
                    val bitmap = external?.takeIf { it.width == w && it.height == h }
                        ?: Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { external = it }
                    handPixels!!.rewind()
                    bitmap.copyPixelsFromBuffer(handPixels!!)
                    detect(bitmap) { x, y, out, i ->
                        val u = if (flip) 1 - x else x
                        val v = if (flip) 1 - y else y
                        val s = if (flip) -1f else 1f
                        out[i] = s * (u - l[2]) / l[0]
                        out[i + 1] = s * (l[3] - v) / l[1]
                    }
                } catch (e: Exception) {
                    Log.w("Loomis", "hand image", e)
                } finally {
                    busy.set(false)
                }
            }
        }.isSuccess
        if (!ok) busy.set(false)
    }

    fun handsStopped() {
        runCatching {
            worker.execute {
                pinch.reset()
                pinch2?.reset()
            }
        }
    }

    private fun detect(source: Bitmap, project: (Float, Float, FloatArray, Int) -> Unit) {
        val now = SystemClock.uptimeMillis()
        lastDetect = now
        if (handsFailed) return
        // An already small image is passed as is, keeping its aspect ratio.
        val target = if (source.width <= DETECT_W) source else
            (small ?: Bitmap.createBitmap(DETECT_W, DETECT_H, Bitmap.Config.ARGB_8888).also { small = it }).also {
                Canvas(it).drawBitmap(source, null, Rect(0, 0, DETECT_W, DETECT_H), paint)
            }
        try {
            val detector = landmarker ?: create().also { landmarker = it }
            handle(detector.detectForVideo(BitmapImageBuilder(target).build(), now), project)
        } catch (e: Exception) {
            Log.e("Loomis", "hand tracking", e)
            handsFailed = true
            onError("Couldn't start hand tracking")
        }
    }

    private var lastPalm = 0f

    private fun handle(result: HandLandmarkerResult, project: (Float, Float, FloatArray, Int) -> Unit) {
        statFrames++
        val count = result.landmarks().size.coerceAtMost(result.worldLandmarks().size)
        if (count == 0) {
            stats(null)
            pinch.lost()
            pinch2?.lost()
            return
        }
        fun processHand(index: Int, target: PinchDetector): Float {
            val hand = result.landmarks()[index]
            val world = result.worldLandmarks()[index]
            fun distance(a: Int, b: Int) = sqrt(
                (world[a].x() - world[b].x()).let { it * it } + (world[a].y() - world[b].y()).let { it * it } +
                    (world[a].z() - world[b].z()).let { it * it },
            )
            val gap = distance(4, 8) / distance(0, 9).coerceAtLeast(0.01f)
            val tips = FloatArray(10)
            for ((i, joint) in TIPS.withIndex()) project(hand[joint].x(), hand[joint].y(), tips, i * 2)
            var real = 0f
            var seen = 0f
            val a = FloatArray(2)
            val b = FloatArray(2)
            for ((p, q) in PALM) {
                real += hypot(world[p].x() - world[q].x(), world[p].y() - world[q].y())
                project(hand[p].x(), hand[p].y(), a, 0)
                project(hand[q].x(), hand[q].y(), b, 0)
                seen += hypot(a[0] - b[0], a[1] - b[1])
            }
            val w0 = FloatArray(2); project(hand[0].x(), hand[0].y(), w0, 0)
            project(hand[5].x(), hand[5].y(), a, 0)
            project(hand[17].x(), hand[17].y(), b, 0)
            val ax = a[0] - w0[0]; val ay = a[1] - w0[1]; val bx = b[0] - w0[0]; val by = b[1] - w0[1]
            val turn = (ax * by - ay * bx) / (hypot(ax, ay) * hypot(bx, by)).coerceAtLeast(1e-5f)
            val label = result.handedness().getOrNull(index)?.firstOrNull()?.categoryName()
            val palm = when (label) { "Left" -> turn; "Right" -> -turn; else -> 0f }
            if (index == 0) lastPalm = palm
            target.update(tips, gap, real / seen.coerceAtLeast(0.01f), palm)
            return gap
        }
        lastHand = SystemClock.uptimeMillis()
        statHands++
        val primaryGap = processHand(0, pinch)
        if (count >= 2 && pinch2 != null && wantTwoHands) {
            processHand(1, pinch2)
        } else {
            pinch2?.lost()
        }
        stats(primaryGap)
    }

    /** Only numbers are logged, for tuning; images are never stored. */
    private fun stats(gap: Float?) {
        val now = SystemClock.uptimeMillis()
        if (now - statSince < 1000) return
        Log.i("Loomis", "hand: frames=$statFrames seen=$statHands gap=${gap?.let { "%.2f".format(it) } ?: "-"} palm=${"%.2f".format(lastPalm)}")
        statSince = now
        statFrames = 0
        statHands = 0
    }

    private fun create(): HandLandmarker {
        val handsCount = if (wantTwoHands) 2 else 1
        currentNumHands = handsCount
        fun build(delegate: Delegate) = HandLandmarker.createFromOptions(
            activity.applicationContext,
            HandLandmarker.HandLandmarkerOptions.builder()
                .setBaseOptions(BaseOptions.builder().setModelAssetPath("hand_landmarker.task").setDelegate(delegate).build())
                .setRunningMode(RunningMode.VIDEO)
                .setNumHands(handsCount)
                .setMinHandDetectionConfidence(0.4f)
                // Confidence drops when fingers touch; don't drop the hand right away.
                .setMinHandPresenceConfidence(0.35f)
                .setMinTrackingConfidence(0.35f)
                .build(),
        )
        return try {
            build(Delegate.GPU)
        } catch (e: Exception) {
            Log.w("Loomis", "no GPU, falling back to CPU", e)
            build(Delegate.CPU)
        }
    }

    private companion object {
        const val DETECT_W = 640
        const val DETECT_H = 480
        val TIPS = intArrayOf(4, 8, 12, 16, 20)
        val PALM = listOf(0 to 5, 0 to 17, 5 to 17, 0 to 9)
    }
}
