package com.loomis.stream

import android.content.res.AssetManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.SurfaceTexture
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.opengl.GLES11Ext
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.opengl.Matrix
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Background: photo panoramas, looping 360° videos or the real world from the camera.
 * Used only on the GL thread (the video player's callbacks arrive on the main thread and only flip flags).
 */
class Environment(private val drawQuad: () -> Unit, private val assets: AssetManager? = null) {
    private val sky = Program(Shaders.SCREEN_V, Shaders.SKY_F)
    private var pano: Target? = null
    private var cameraTex = 0
    private var cameraSize = 0 to 0

    // Plain real-world camera on the GPU: the preview SurfaceTexture (external texture) is copied into [camTarget]
    // on the GL thread. No bitmap, no CPU colour conversion, no upload.
    private val camBlit = runCatching { Program(Shaders.SCREEN_V, Shaders.CAM_F) }
        .onFailure { Log.e("Loomis", "camera blit", it) }.getOrNull()
    private var camExtTex = 0
    private var camSurfaceTexture: SurfaceTexture? = null
    private var camSurface: Surface? = null
    private var camTarget: Target? = null
    private var camBufW = 0
    private var camBufH = 0
    private val camFrame = AtomicBoolean(false)
    private val camMatrix = FloatArray(16)
    private val camRot = FloatArray(4)
    private var camFrames = 0
    /** Counts camera frames for the mipmap refresh of the camera texture (blurred glass backdrop). */
    private var camMips = 0
    private var camSince = 0L
    private var camAgeSum = 0L
    private var camAgeN = 0
    private var camAgeOffset = 0L
    private var camAgeCal = false
    /** Head pose (head to world) of the moment the frame now in camTarget was captured. GL thread only. */
    private val camHead = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private var camHeadValid = false
    /** Current head pose turned back to the capture pose of the newest frame: uCamRel. Identity = plain head-locked. */
    private val camRel = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private val camRelT = FloatArray(16)
    /** Largest head turn since capture seen in this statistics window (radians). */
    private var camWarpMax = 0f
    /** Recent head poses, set by the host before drawing; null while the pose is not the physical head pose. */
    var cameraPoses: PoseHistory? = null

    private var shown = -1
    private var wanted = CAMERA
    var fade = 0f
        private set
    /** Environment ready in pano; -1: none or incomplete. */
    private var panoKind = -1
    /** Cinema: the surroundings dim (0..1). */
    var dim = 0f
    private var dimNow = 0f
    /** User-tunable environment brightness multiplier (0.25..1.4) and yaw rotation offset (radians). */
    var brightness = 1f
    var yawOffsetRad = 0f
    /** Optional Android context + SAF URI for user-picked custom 360° photo or video environments. */
    private var customContext: android.content.Context? = null
    @Volatile private var customUri: String = ""
    @Volatile private var customIsVideo: Boolean = false
    private val shade get() = fade * (1f - 0.8f * dimNow) * brightness.coerceIn(0.25f, 1.4f)

    fun setCustomMedia(context: android.content.Context, uri: String, isVideo: Boolean) {
        customContext = context.applicationContext
        val changed = uri != customUri || isVideo != customIsVideo
        customUri = uri
        customIsVideo = isVideo
        if (changed) {
            if (panoKind == CUSTOM_PHOTO) panoKind = -1
            if (videoKind == CUSTOM_VIDEO) releaseVideo()
            if (shown == CUSTOM_PHOTO || shown == CUSTOM_VIDEO) shown = -1
        }
    }

    /** null if the driver doesn't support it: continue without the room view. */
    private val roomPainter = runCatching { Program(Shaders.SCREEN_V, Shaders.ROOM_F) }
        .onFailure { android.util.Log.e("Loomis", "room painter", it) }.getOrNull()
    private val livePainter = runCatching { Program(Shaders.LIVE_V, Shaders.LIVE_F) }
        .onFailure { android.util.Log.e("Loomis", "live painter", it) }.getOrNull()
    private var liveTexture = 0
    private var roomPano: Target? = null
    private var roomFrames = 0
    private var paintTick = 0
    private val live = FloatArray(16)
    private val lens = FloatArray(4)

    // 360° video environments: MediaPlayer -> SurfaceTexture -> videoPano (equirectangular, same layout as photos).
    private val videoPainter = runCatching { Program(Shaders.SCREEN_V, Shaders.VIDEO_F) }
        .onFailure { Log.e("Loomis", "video painter", it) }.getOrNull()
    private var videoPano: Target? = null
    private var videoTexture = 0
    private var videoSurfaceTexture: SurfaceTexture? = null
    @Volatile private var videoSurface: Surface? = null
    @Volatile private var videoPlayer: MediaPlayer? = null
    /** Video kind the player belongs to, or -1. */
    private var videoKind = -1
    /** The player was prepared and start() was called for [videoKind]. */
    @Volatile private var videoPrepared = false
    /** The bundled file is missing or couldn't be played: show black instead of waiting forever. */
    @Volatile private var videoFailed = false
    /** At least one frame of [videoKind] is in videoPano. */
    private var videoReady = false
    /** VR is in the background: don't start or continue playing. */
    @Volatile private var videoPaused = false
    private val videoFrame = AtomicBoolean()
    private val videoMatrix = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
    private var videoBlits = 0

    /** The real world is shown (live camera or scanned room). */
    val realWorld get() = shown == CAMERA
    /** Without room scanning, the camera image is head-locked. */
    val isCamera get() = shown == CAMERA && roomPano == null
    val texture
        get() = when {
            shown == CAMERA -> roomPano?.tex ?: camTarget?.tex ?: cameraTex
            shown == CUSTOM_VIDEO || shown >= VIDEO_BASE -> videoPano?.tex ?: 0
            else -> pano?.tex ?: 0
        }

    fun select(kind: Int) {
        wanted = kind
    }

    fun thumbnail(kind: Int): Int {
        if (kind == CUSTOM_PHOTO || kind == CUSTOM_VIDEO) return customThumbnail()
        // Every environment with a card ships a small upright preview next to its full panorama.
        val preview = when {
            kind >= VIDEO_BASE -> VIDEO_FILES.getOrNull(kind - VIDEO_BASE)?.let { "env/video/${it}_thumb.jpg" }
            else -> PHOTO_FILES.getOrNull(kind - PHOTO_BASE)?.let { "env/${it}_thumb.jpg" }
        } ?: return 0
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        val bmp = runCatching { assets?.open(preview)?.use { BitmapFactory.decodeStream(it) } }
            .onFailure { Log.e("Loomis", "env thumb $preview", it) }.getOrNull() ?: return 0
        return Gl.texture(bmp).also { bmp.recycle() }
    }

    private fun customThumbnail(): Int {
        val ctx = customContext ?: return 0
        if (customUri.isEmpty()) return 0
        val uri = runCatching { android.net.Uri.parse(customUri) }.getOrNull() ?: return 0
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        val bmp = if (customIsVideo) {
            runCatching {
                val r = android.media.MediaMetadataRetriever()
                try {
                    r.setDataSource(ctx, uri)
                    r.getFrameAtTime(0L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } finally {
                    runCatching { r.release() }
                }
            }.getOrNull()
        } else {
            runCatching {
                val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
                ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
            }.getOrNull()
        } ?: return 0
        val scaled = Bitmap.createScaledBitmap(bmp, 384, 240, true).also { if (it !== bmp) bmp.recycle() }
        return Gl.texture(scaled).also { scaled.recycle() }
    }

    /** Once per frame: fades to the chosen environment and advances the cinema dim. */
    fun update(dt: Float) {
        if (shown != wanted) {
            fade = (fade - dt * 3f).coerceAtLeast(0f)
            if (fade > 0f) {
                // A video keeps playing while it fades out; the next environment starts once it is gone.
                if (isVideoKind(shown) && videoKind == shown) blitVideo()
                return
            }
            if (wanted == CAMERA) {
                if (roomPano == null && camTarget == null && cameraTex == 0) return // waiting for the first frame
                stopVideo(shown)
                shown = CAMERA
                return
            }
            if (generate(wanted)) {
                stopVideo(shown)
                shown = wanted
            }
        } else {
            fade = (fade + dt * 1.2f).coerceAtMost(1f)
            if (isVideoKind(shown) && videoKind == shown) blitVideo()
        }
        dimNow += (dim - dimNow) * (1f - kotlin.math.exp(-dt * 3f))
    }

    /** Puts the chosen environment into its texture; true once it is ready to show. */
    private fun generate(kind: Int): Boolean {
        if (kind == CUSTOM_VIDEO) return prepareVideo(kind)
        if (kind == CUSTOM_PHOTO) {
            if (panoKind == kind) return true
            loadCustomPhoto()
            return true
        }
        if (kind >= VIDEO_BASE) return prepareVideo(kind)
        if (panoKind == kind) return true
        val photo = PHOTO_FILES.getOrNull(kind - PHOTO_BASE) ?: return false
        loadPhoto(kind, photo)
        return true
    }

    private fun loadCustomPhoto() {
        panoKind = -1
        val target = pano ?: Target(PANO_W, PANO_H, mipmaps = true, repeat = true).also { pano = it }
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        val ctx = customContext
        val uri = customUri.takeIf { it.isNotEmpty() }?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
        val bmp = if (ctx != null && uri != null) {
            runCatching { ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) } }
                .onFailure { Log.e("Loomis", "custom env photo", it) }.getOrNull()
        } else null
        if (bmp == null) {
            target.bind()
            glDisable(GL_SCISSOR_TEST)
            glDisable(GL_BLEND)
            glClearColor(0f, 0f, 0f, 1f)
            glClear(GL_COLOR_BUFFER_BIT)
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            glEnable(GL_BLEND)
        } else {
            // Flip vertically to match OpenGL's bottom-up equirectangular convention (bundled assets are pre-flipped).
            val m = android.graphics.Matrix().apply { postScale(1f, -1f) }
            val flipped = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, false)
            if (flipped !== bmp) bmp.recycle()
            val full = if (flipped.width == PANO_W && flipped.height == PANO_H) flipped
            else Bitmap.createScaledBitmap(flipped, PANO_W, PANO_H, true).also { if (it !== flipped) flipped.recycle() }
            Gl.bind(0, target.tex)
            GLUtils.texSubImage2D(GL_TEXTURE_2D, 0, 0, 0, full)
            full.recycle()
        }
        Gl.bind(0, target.tex)
        glGenerateMipmap(GL_TEXTURE_2D)
        panoKind = CUSTOM_PHOTO
    }

    /**
     * Uploads a bundled photo panorama (assets/env/<name>.jpg, 4096x2048 equirectangular) into the
     * panorama texture. Other sizes are scaled to 4096x2048 first.
     *
     * The full panoramas are stored vertically flipped (sky at the file's bottom row): Android Bitmap row 0
     * is the top of the picture, but OpenGL texture v=0 is the bottom and the panorama shader expects the
     * ground there. Flipping the asset once avoids a runtime flip or an extra bitmap. The _thumb.jpg files
     * are ordinary upright images shown through [Gl.texture].
     */
    private fun loadPhoto(kind: Int, name: String) {
        panoKind = -1
        val target = pano ?: Target(PANO_W, PANO_H, mipmaps = true, repeat = true).also { pano = it }
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        val bmp = runCatching { assets?.open("env/$name.jpg")?.use { BitmapFactory.decodeStream(it) } }
            .onFailure { Log.e("Loomis", "env photo $name", it) }.getOrNull()
        if (bmp == null) {
            // Missing or unreadable file: show black instead of whatever the texture held before.
            Log.e("Loomis", "env photo $name could not be loaded")
            target.bind()
            glDisable(GL_SCISSOR_TEST)
            glDisable(GL_BLEND)
            glClearColor(0f, 0f, 0f, 1f)
            glClear(GL_COLOR_BUFFER_BIT)
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            glEnable(GL_BLEND)
        } else {
            val full = if (bmp.width == PANO_W && bmp.height == PANO_H) bmp
            else Bitmap.createScaledBitmap(bmp, PANO_W, PANO_H, true).also { if (it !== bmp) bmp.recycle() }
            Gl.bind(0, target.tex)
            GLUtils.texSubImage2D(GL_TEXTURE_2D, 0, 0, 0, full)
            full.recycle()
        }
        Gl.bind(0, target.tex)
        glGenerateMipmap(GL_TEXTURE_2D)
        panoKind = kind
    }

    // ---------------------------------------------------------------- video environments

    /** Starts the bundled video for [kind] once; true when its first frame is in [videoPano]. */
    private fun prepareVideo(kind: Int): Boolean {
        if (videoKind != kind) {
            openVideo(kind)
            return false
        }
        if (videoFailed) return true // black instead of waiting forever
        if (videoReady) return true
        blitVideo()
        return videoReady
    }

    private fun openVideo(kind: Int) {
        releaseVideo()
        videoKind = kind
        videoFailed = false
        videoPrepared = false
        videoBlits = 0
        // A recreated GL context (new Environment) takes over from the old one, so two videos never play at once.
        // The old context is gone, so its texture ids must not be deleted in the new one.
        lastOwner?.takeIf { it !== this }?.let { old ->
            old.freeVideo(deleteTexture = false)
            old.videoKind = -1
        }
        lastOwner = this
        val painter = videoPainter
        if (painter == null) {
            videoFailed = true
            return
        }
        if (kind == CUSTOM_VIDEO) {
            val ctx = customContext
            val uri = customUri.takeIf { it.isNotEmpty() }?.let { runCatching { android.net.Uri.parse(it) }.getOrNull() }
            if (ctx == null || uri == null) {
                videoFailed = true
                return
            }
            try {
                val tex = Gl.externalTexture()
                videoTexture = tex
                val st = SurfaceTexture(tex)
                videoFrame.set(false)
                st.setOnFrameAvailableListener { videoFrame.set(true) }
                videoSurfaceTexture = st
                val surface = Surface(st)
                videoSurface = surface
                val mp = MediaPlayer()
                videoPlayer = mp
                mp.setDataSource(ctx, uri)
                mp.setSurface(surface)
                mp.isLooping = true
                mp.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build())
                mp.setOnPreparedListener { player ->
                    if (videoPlayer !== player) return@setOnPreparedListener
                    videoPrepared = true
                    if (videoPaused) return@setOnPreparedListener
                    runCatching { player.start() }.onFailure {
                        Log.e("Loomis", "custom env video start", it)
                        videoFailed = true
                    }
                }
                mp.setOnErrorListener { player, what, extra ->
                    Log.e("Loomis", "custom env video error $what/$extra")
                    if (videoPlayer === player) videoFailed = true
                    true
                }
                mp.prepareAsync()
            } catch (e: Exception) {
                Log.e("Loomis", "custom env video", e)
                videoFailed = true
                freeVideo(deleteTexture = true)
            }
            return
        }
        val name = VIDEO_FILES.getOrNull(kind - VIDEO_BASE)
        val a = assets
        if (name == null || a == null) {
            Log.e("Loomis", "env video $kind is not available")
            videoFailed = true
            return
        }
        try {
            // The mp4 is stored uncompressed in the APK, so the player reads it straight from the asset.
            a.openFd("env/video/$name.mp4").use { fd ->
                val tex = Gl.externalTexture()
                videoTexture = tex
                val st = SurfaceTexture(tex)
                videoFrame.set(false)
                st.setOnFrameAvailableListener { videoFrame.set(true) }
                videoSurfaceTexture = st
                val surface = Surface(st)
                videoSurface = surface
                val mp = MediaPlayer()
                videoPlayer = mp
                mp.setDataSource(fd.fileDescriptor, fd.startOffset, fd.length)
                mp.setSurface(surface)
                mp.isLooping = true
                mp.setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
                    .build())
                mp.setOnPreparedListener { player ->
                    if (videoPlayer !== player) return@setOnPreparedListener
                    videoPrepared = true
                    if (videoPaused) return@setOnPreparedListener // started by [resumeVideo] instead
                    runCatching { player.start() }.onFailure {
                        Log.e("Loomis", "env video $name start", it)
                        videoFailed = true
                    }
                }
                mp.setOnErrorListener { player, what, extra ->
                    Log.e("Loomis", "env video $name error $what/$extra")
                    if (videoPlayer === player) videoFailed = true
                    true
                }
                mp.prepareAsync()
            }
        } catch (e: Exception) {
            Log.e("Loomis", "env video $name", e)
            videoFailed = true
            freeVideo(deleteTexture = true)
        }
    }

    /** Copies the newest video frame into [videoPano]; true if a new frame was drawn. */
    private fun blitVideo(): Boolean {
        val painter = videoPainter ?: return false
        val st = videoSurfaceTexture ?: return false
        val tex = videoTexture
        if (!videoFrame.getAndSet(false)) return false
        return try {
            // The external texture must be bound while the SurfaceTexture updates it.
            Gl.bind(0, tex, GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
            st.updateTexImage()
            st.getTransformMatrix(videoMatrix)
            val target = videoPano ?: Target(VIDEO_W, VIDEO_H, mipmaps = true, repeat = true).also { videoPano = it }
            target.bind()
            glDisable(GL_BLEND)
            glDisable(GL_SCISSOR_TEST)
            painter.use()
            glUniform1i(painter["uTex"], 0)
            glUniformMatrix4fv(painter["uTexM"], 1, false, videoMatrix, 0)
            drawQuad()
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            glEnable(GL_BLEND)
            // Mipmaps are only read by the frosted-glass blur behind the menus: every few frames is plenty.
            if (videoBlits++ % 8 == 0) {
                Gl.bind(0, target.tex)
                glGenerateMipmap(GL_TEXTURE_2D)
            }
            videoReady = true
            true
        } catch (e: RuntimeException) {
            // The surface went away under us (player error): skip this frame.
            Log.w("Loomis", "env video frame", e)
            false
        }
    }

    /** Stops the player when leaving the video environment [kind]. */
    private fun stopVideo(kind: Int) {
        if (isVideoKind(kind) && videoKind == kind) releaseVideo()
    }

    /** VR went to the background: freeze the video so its picture and sound don't keep running unseen. */
    fun pauseVideo() {
        videoPaused = true
        val mp = videoPlayer ?: return
        runCatching { if (mp.isPlaying) mp.pause() }
    }

    /** VR is visible again: continue the selected video where it stopped. */
    fun resumeVideo() {
        videoPaused = false
        val mp = videoPlayer ?: return
        // Still preparing: the prepared callback starts it because videoPaused is false again.
        if (videoPrepared && !videoFailed) runCatching { if (!mp.isPlaying) mp.start() }
    }

    /** Releases the player and its textures; [videoKind] and [videoFailed] stay so callers can tell what happened. */
    private fun freeVideo(deleteTexture: Boolean) {
        val mp = videoPlayer
        videoPlayer = null
        if (mp != null) {
            runCatching { mp.setOnPreparedListener(null) }
            runCatching { mp.setOnErrorListener(null) }
            runCatching { if (mp.isPlaying) mp.stop() }
            runCatching { mp.setSurface(null) }
            runCatching { mp.reset() }
            runCatching { mp.release() }
        }
        val surface = videoSurface
        videoSurface = null
        runCatching { surface?.release() }
        val st = videoSurfaceTexture
        videoSurfaceTexture = null
        runCatching { st?.setOnFrameAvailableListener(null) }
        runCatching { st?.release() }
        if (deleteTexture && videoTexture != 0) Gl.delete(videoTexture)
        videoTexture = 0
        videoPrepared = false
        videoReady = false
        videoFrame.set(false)
    }

    /** Stops the current video and forgets it. */
    private fun releaseVideo() {
        freeVideo(deleteTexture = true)
        videoKind = -1
        videoFailed = false
        if (lastOwner === this) lastOwner = null
    }

    /** Room scanning was disabled; the camera image is head-locked again. */
    fun dropRoom() {
        roomPano = null
    }

    /** Paints what the camera sees into the surroundings; every place looked at stays in place at full resolution. */
    fun paintRoom(room: Room, motion: Float) {
        // The room view isn't visible in a virtual environment; don't waste heat.
        if (shown != CAMERA && wanted != CAMERA) return
        val roomPainter = checkNotNull(roomPainter) { "no room painter" }
        val target = roomPano ?: Target(PANO_W, PANO_H, mipmaps = true, repeat = true).also {
            roomPano = it
            it.bind()
            glClearColor(0f, 0f, 0f, 0f) // alpha 0: not seen yet
            glClear(GL_COLOR_BUFFER_BIT)
        }
        room.cameraRotation.copyInto(live)
        room.lens.copyInto(lens)
        liveTexture = room.texture
        // Frames in motion are blurry and leave gray streaks: only paint while the head moves slowly.
        // The surroundings update every other frame: invisible to the eye, halves the GPU load.
        if (motion > 0.25f || paintTick++ % 2 != 0) {
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            return
        }
        target.bind()
        roomPainter.use()
        Gl.bind(0, room.texture, android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        glUniform1i(roomPainter["uTex"], 0)
        glUniformMatrix4fv(roomPainter["uLive"], 1, false, live, 0)
        glUniform4fv(roomPainter["uLens"], 1, lens, 0)
        glEnable(GL_BLEND)
        glBlendFunc(GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        glEnable(GL_SCISSOR_TEST)
        // Only the slice the camera sees is painted.
        val pitch = asin((-live[9]).coerceIn(-1f, 1f))
        val yaw = atan2(-live[8], live[10])
        val half = 0.80f
        val y0 = (((pitch - half) / PI + 0.5) * PANO_H).toInt().coerceIn(0, PANO_H)
        val y1 = (((pitch + half) / PI + 0.5) * PANO_H).toInt().coerceIn(0, PANO_H)
        if (abs(pitch) > 0.6f) {
            glScissor(0, y0, PANO_W, y1 - y0)
            drawQuad()
        } else {
            val w = (half / cos(pitch + if (pitch > 0) 0.5f else -0.5f) / PI * PANO_W).toInt().coerceAtMost(PANO_W)
            val x0 = ((yaw / (2 * PI) + 0.5) * PANO_W).toInt() - w / 2
            for (shift in intArrayOf(-PANO_W, 0, PANO_W)) {
                val a = (x0 + shift).coerceIn(0, PANO_W)
                val c = (x0 + shift + w).coerceIn(0, PANO_W)
                if (c <= a) continue
                glScissor(a, y0, c - a, y1 - y0)
                drawQuad()
            }
        }
        glDisable(GL_SCISSOR_TEST)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        if (shown == CAMERA && roomFrames++ % 120 == 0) { // for glass blur and filling gaps
            Gl.bind(0, target.tex)
            glGenerateMipmap(GL_TEXTURE_2D)
        }
    }

    private val handPainter = runCatching { Program(Shaders.SCREEN_V, Shaders.HAND_F) }.getOrNull()
    private var handTarget: Target? = null

    private val pbo = IntArray(2)
    private val fences = LongArray(2)
    private var pboNext = 0
    private var pboSize = 0

    /**
     * Downscales the camera frame to [w]x[h] and starts an asynchronous readback. A synchronous read waits for the GPU
     * and stalls rendering every time, so the result is collected on a later frame with [takeHands].
     */
    fun startHands(room: Room, w: Int, h: Int, flip: Boolean) {
        val painter = handPainter ?: return
        if (fences[pboNext] != 0L) return // previous readback not collected yet
        val target = handTarget?.takeIf { it.width == w && it.height == h } ?: Target(w, h).also { handTarget?.release(); handTarget = it }
        if (pbo[0] == 0 || pboSize != w * h * 4) {
            if (pbo[0] != 0) glDeleteBuffers(2, pbo, 0)
            glGenBuffers(2, pbo, 0)
            pboSize = w * h * 4
            for (id in pbo) {
                glBindBuffer(GL_PIXEL_PACK_BUFFER, id)
                glBufferData(GL_PIXEL_PACK_BUFFER, pboSize, null, GL_STREAM_READ)
            }
        }
        target.bind()
        glDisable(GL_BLEND)
        painter.use()
        Gl.bind(0, room.texture, android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        glUniform1i(painter["uTex"], 0)
        glUniform1i(painter["uFlip"], if (flip) 1 else 0)
        drawQuad()
        glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo[pboNext])
        glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, 0)
        glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
        fences[pboNext] = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0)
        pboNext = 1 - pboNext
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glEnable(GL_BLEND)
    }

    /** Fills [out] if a readback has finished. Never waits. */
    fun takeHands(out: () -> java.nio.ByteBuffer?): Boolean {
        for (k in 0..1) {
            val i = (pboNext + k) % 2 // oldest first
            val f = fences[i]
            if (f == 0L) continue
            val state = glClientWaitSync(f, 0, 0)
            if (state != GL_ALREADY_SIGNALED && state != GL_CONDITION_SATISFIED) continue
            glDeleteSync(f)
            fences[i] = 0L
            val buffer = out() ?: return false
            glBindBuffer(GL_PIXEL_PACK_BUFFER, pbo[i])
            val mapped = glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, pboSize, GL_MAP_READ_BIT) as? java.nio.ByteBuffer
            val ok = mapped != null
            if (mapped != null) {
                buffer.clear()
                buffer.put(mapped)
                buffer.flip()
            }
            glUnmapBuffer(GL_PIXEL_PACK_BUFFER)
            glBindBuffer(GL_PIXEL_PACK_BUFFER, 0)
            return ok
        }
        return false
    }

    /** Bitmap upload (fallback when the GPU preview isn't available). */
    fun uploadCamera(bitmap: Bitmap) {
        // Only one camera texture is used at a time: drop the GPU one if the fallback takes over.
        camTarget?.release()
        camTarget = null
        // A bitmap frame is drawn as it arrives: no capture pose to correct for, the picture is head-locked as before.
        camHeadValid = false
        Matrix.setIdentityM(camRel, 0)
        val size = bitmap.width to bitmap.height
        if (cameraTex == 0 || size != cameraSize) {
            if (cameraTex != 0) Gl.delete(cameraTex)
            cameraTex = Gl.texture(bitmap)
            cameraSize = size
        } else {
            Gl.bind(0, cameraTex)
            GLUtils.texSubImage2D(GL_TEXTURE_2D, 0, 0, 0, bitmap)
            glGenerateMipmap(GL_TEXTURE_2D)
        }
    }

    // ---------------------------------------------------------------- plain real-world camera on the GPU

    /** True when the camera preview can be drawn straight on the GPU (no CPU copy). */
    val cameraPreviewSupported: Boolean get() = camBlit != null

    /**
     * GL thread. Gives the camera a surface that writes into a SurfaceTexture on an external texture, so preview
     * frames arrive on the GPU with no CPU work. [blitCamera] draws them into the camera texture. Null if the GPU
     * preview isn't available here (the caller then keeps the bitmap path).
     */
    fun openCameraSurface(width: Int, height: Int): Surface? {
        if (camBlit == null || width <= 0 || height <= 0) return null
        closeCameraSurface(null)
        return try {
            camExtTex = Gl.externalTexture()
            val st = SurfaceTexture(camExtTex)
            st.setDefaultBufferSize(width, height)
            camFrame.set(false)
            st.setOnFrameAvailableListener { camFrame.set(true) }
            camSurfaceTexture = st
            camBufW = width
            camBufH = height
            Surface(st).also { camSurface = it }
        } catch (e: Exception) {
            Log.e("Loomis", "camera preview surface", e)
            closeCameraSurface(null)
            null
        }
    }

    /** GL thread. The camera no longer uses [surface] (or any surface when null): release it. The camera texture stays. */
    fun closeCameraSurface(surface: Surface?) {
        val open = camSurface ?: return
        if (surface != null && surface !== open) return
        camSurface = null
        runCatching { open.release() }
        val st = camSurfaceTexture
        camSurfaceTexture = null
        runCatching { st?.setOnFrameAvailableListener(null) }
        runCatching { st?.release() }
        if (camExtTex != 0) Gl.delete(camExtTex)
        camExtTex = 0
        camFrame.set(false)
        camBufW = 0
        camBufH = 0
        camAgeCal = false
        camAgeOffset = 0L
        camHeadValid = false
        camWarpMax = 0f
        Matrix.setIdentityM(camRel, 0)
    }

    /**
     * GL thread, once per frame: if the camera delivered a new preview frame, draws it into the camera texture.
     * [rotation] is the current display rotation (Surface.ROTATION_*). True if a new picture was drawn.
     */
    fun blitCamera(rotation: Int): Boolean {
        val st = camSurfaceTexture ?: return false
        val blit = camBlit ?: return false
        if (!camFrame.getAndSet(false)) return false
        return try {
            // The external texture must be bound while the SurfaceTexture updates it.
            Gl.bind(0, camExtTex, android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
            st.updateTexImage()
            st.getTransformMatrix(camMatrix)
            val nowNs = android.os.SystemClock.elapsedRealtimeNanos()
            if (!camAgeCal) {
                camAgeCal = true
                // Camera timestamps may use another clock base (with or without deep sleep): measure the offset once.
                val raw = nowNs - st.timestamp
                camAgeOffset = if (raw in 0..2_000_000_000L) 0L else raw
            }
            val age = nowNs - st.timestamp - camAgeOffset
            if (age in 0..500_000_000L) {
                camAgeSum += age
                camAgeN++
            }
            // Head pose of the moment this frame was taken: the sky shader draws the picture from it (timewarp).
            val poses = cameraPoses
            camHeadValid = poses != null && poses.at(st.timestamp + camAgeOffset, camHead)
            // The matrix turns the sensor buffer to the device's natural orientation; the display rotation is added
            // here, the same combination CameraX's own preview uses.
            val display = when (rotation) {
                Surface.ROTATION_90 -> 90
                Surface.ROTATION_180 -> 180
                Surface.ROTATION_270 -> 270
                else -> 0
            }
            val net = (matrixRotation(camMatrix) - display + 360) % 360
            val side = net == 90 || net == 270
            val tw = if (side) camBufH else camBufW
            val th = if (side) camBufW else camBufH
            // One camera texture, reused while the preview size stays the same, with mipmaps for the blurred
            // glass backdrop (the dock and cards show a blurred copy of the camera behind them). They are
            // rebuilt only every 16th frame: a blurred copy does not need to be current, so this costs almost
            // nothing per frame.
            val target = camTarget?.takeIf { it.width == tw && it.height == th } ?: run {
                camTarget?.release()
                Target(tw, th, mipmaps = true).also { camTarget = it }
            }
            val rad = Math.toRadians(display.toDouble())
            val c = cos(rad).toFloat()
            val s = sin(rad).toFloat()
            // Sample the natural-orientation frame rotated by -display (clockwise-positive visual rotation).
            camRot[0] = c; camRot[1] = -s; camRot[2] = s; camRot[3] = c
            target.bind()
            glDisable(GL_BLEND)
            glDisable(GL_SCISSOR_TEST)
            blit.use()
            glUniform1i(blit["uTex"], 0)
            glUniformMatrix4fv(blit["uTexM"], 1, false, camMatrix, 0)
            glUniformMatrix2fv(blit["uRot"], 1, false, camRot, 0)
            drawQuad()
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            glEnable(GL_BLEND)
            if (camMips++ % 16 == 0) {
                Gl.bind(0, target.tex)
                glGenerateMipmap(GL_TEXTURE_2D)
            }
            // Only one camera texture is used at a time: drop a leftover bitmap texture.
            if (cameraTex != 0) {
                Gl.delete(cameraTex)
                cameraTex = 0
                cameraSize = 0 to 0
            }
            camFrames++
            val now = android.os.SystemClock.uptimeMillis()
            if (camSince == 0L) camSince = now
            if (now - camSince >= 2000) {
                val fps = camFrames * 1000 / (now - camSince)
                val ageText = if (camAgeN > 0) (camAgeSum / camAgeN / 1_000_000).toString() + "ms" else "?"
                val warpText = (camWarpMax * 180f / PI.toFloat()).roundToInt().toString() + "deg"
                Log.i("Loomis", "camera gpu: " + fps + "/s age=" + ageText + " warp=" + warpText)
                camFrames = 0
                camAgeSum = 0
                camAgeN = 0
                camWarpMax = 0f
                camSince = now
            }
            true
        } catch (e: RuntimeException) {
            // The surface went away under us: skip this frame; the next camera start makes a new SurfaceTexture.
            Log.w("Loomis", "camera frame", e)
            false
        }
    }

    /**
     * GL thread, once per rendered frame before drawing: where the real-world camera picture is drawn for this
     * frame's head pose [head] (head to world). It is always the newest camera frame at its own capture pose, so
     * the room stays where it was seen while the camera catches up. There is deliberately no second frame and no
     * gliding window: any extra moving part here made the whole picture creep or slide by itself.
     */
    fun cameraWarp(head: FloatArray) {
        if (!camHeadValid) {
            Matrix.setIdentityM(camRel, 0)
            return
        }
        Matrix.transposeM(camRelT, 0, camHead, 0)
        Matrix.multiplyMM(camRel, 0, camRelT, 0, head, 0)
        val turn = rotationAngle(camRel)
        if (turn > MAX_WARP) {
            // The capture is too far in the past (camera stalled in dim light, or a sudden fast turn): show the
            // picture head-locked for a moment instead of pinning it at a clamped angle and then letting it jump.
            Matrix.setIdentityM(camRel, 0)
        } else if (turn > camWarpMax) camWarpMax = turn
    }

    /** Rotation angle (radians) of the rotation part of [m]. */
    private fun rotationAngle(m: FloatArray): Float {
        val tr = m[0] + m[5] + m[10]
        return acos(((tr - 1f) * 0.5f).coerceIn(-1f, 1f))
    }

    /** Which 90 degree step the SurfaceTexture matrix applies to the buffer (where its "up" direction (0, 1) lands). */
    private fun matrixRotation(m: FloatArray): Int {
        val x = m[4]
        val y = m[5]
        return if (abs(y) >= abs(x)) {
            if (y >= 0f) 0 else 180
        } else {
            if (x >= 0f) 90 else 270
        }
    }

    /** [tan]: tangents of the left, bottom, right and top view angles. */
    fun draw(head: FloatArray, tan: FloatArray, viewProj: FloatArray, eye: FloatArray) {
        glDisable(GL_BLEND)
        sky.use()
        Gl.bind(0, texture)
        glUniform1i(sky["uEnv"], 0)
        glUniformMatrix4fv(sky["uHead"], 1, false, head, 0)
        glUniform4fv(sky["uTan"], 1, tan, 0)
        glUniform1f(sky["uFade"], shade)
        glUniform1f(sky["uBrightness"], 1f)
        glUniform1f(sky["uYawOffset"], yawOffsetRad)
        glUniform1i(sky["uCamera"], if (isCamera) 1 else if (realWorld) 2 else 0)
        glUniform2f(sky["uCamTan"], CAM_TAN_X, CAM_TAN_Y)
        // Timewarp matrix (worked out once per frame in cameraWarp): the newest frame at its capture pose.
        glUniformMatrix4fv(sky["uCamRel"], 1, false, if (camHeadValid) camRel else IDENTITY, 0)
        drawQuad()
        glEnable(GL_BLEND)
        if (shown != CAMERA) return
        if (roomPano != null && livePainter != null) drawLive(viewProj, eye)
    }

    private fun drawLive(viewProj: FloatArray, eye: FloatArray) {
        val livePainter = livePainter ?: return
        glBlendFuncSeparate(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA, GL_ONE, GL_ONE_MINUS_SRC_ALPHA)
        livePainter.use()
        Gl.bind(0, liveTexture, android.opengl.GLES11Ext.GL_TEXTURE_EXTERNAL_OES)
        glUniform1i(livePainter["uTex"], 0)
        glUniformMatrix4fv(livePainter["uViewProj"], 1, false, viewProj, 0)
        glUniform3fv(livePainter["uEye"], 1, eye, 0)
        glUniformMatrix4fv(livePainter["uLive"], 1, false, live, 0)
        glUniform4fv(livePainter["uLens"], 1, lens, 0)
        glUniform1f(livePainter["uFade"], shade)
        drawQuad()
    }

    companion object {
        /** 3 is the real world camera (kept for saved settings); the others are listed in [PHOTO_FILES] and [VIDEO_FILES]. */
        const val CAMERA = 3
        /** Photo environments start here, one per entry of [PHOTO_FILES]. */
        const val PHOTO_BASE = 4
        /**
         * File names under assets/env/: <name>.jpg is the full 4096x2048 panorama, stored vertically flipped
         * (see [loadPhoto]); <name>_thumb.jpg is the upright 384x240 card preview.
         */
        val PHOTO_FILES = arrayOf("forest", "meadow", "rocks", "night_bridge", "pure_sky")
        /** Labels shown in the Environments tab, same order as [PHOTO_FILES]. */
        val PHOTO_NAMES = arrayOf("Forest", "Meadow", "Rocks", "Winter night", "Open sky")
        /**
         * Video environments start here, one per entry of [VIDEO_FILES]: assets/env/video/<name>.mp4 is a looping
         * 2:1 equirectangular video with sound, <name>_thumb.jpg its upright 384x240 card preview.
         */
        val VIDEO_BASE = PHOTO_BASE + PHOTO_FILES.size
        /** The 1080p, 30 fps Lupin field clip is scaled into the [VIDEO_W]x[VIDEO_H] panorama texture. */
        val VIDEO_FILES = arrayOf("lupin")
        val VIDEO_NAMES = arrayOf("Lupin field")
        /** Highest environment kind; stored in the preferences. */
        val MAX_KIND = VIDEO_BASE + VIDEO_FILES.size - 1
        /** User-picked 360° photo / video slots (loaded from SAF URI, never requires storage permission). */
        const val CUSTOM_PHOTO = 90
        const val CUSTOM_VIDEO = 91
        /** Opened on a fresh install and whenever the saved kind no longer exists. */
        val DEFAULT = VIDEO_BASE
        /** True for a video environment kind (bundled or custom). */
        fun isVideoKind(kind: Int): Boolean = kind == CUSTOM_VIDEO || kind in VIDEO_BASE..MAX_KIND
        /** True for a kind that has a panorama, video, or custom slot behind it. */
        fun isValid(kind: Int): Boolean = kind == CAMERA || kind in PHOTO_BASE..MAX_KIND || kind == CUSTOM_PHOTO || kind == CUSTOM_VIDEO
        /** Poco F5 main camera: 6.49 x 4.87 mm sensor, 4.68 mm focal length. */
        const val CAM_TAN_X = 0.694f
        const val CAM_TAN_Y = 0.521f
        /** Largest turn since capture (radians, about 29 degrees) the camera picture is still warped by. */
        private const val MAX_WARP = 0.5f
        private val IDENTITY = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        private const val PANO_W = 4096
        private const val PANO_H = 2048
        /** Bundled videos are 2:1 equirectangular and drawn into a 2048x1024 panorama texture (same layout as photos). */
        const val VIDEO_W = 2048
        const val VIDEO_H = 1024
        /** The Environment that opened the active video; a recreated GL context takes it over. */
        private var lastOwner: Environment? = null
    }
}
