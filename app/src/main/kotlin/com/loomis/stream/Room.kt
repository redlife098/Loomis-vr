package com.loomis.stream

import android.content.Context
import android.opengl.Matrix
import android.util.Log
import com.google.ar.core.ArCoreApk
import com.google.ar.core.CameraConfig
import com.google.ar.core.CameraConfigFilter
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import java.io.File
import java.nio.FloatBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Room scanning with ARCore: head position, wall/floor surfaces and the camera image.
 * Scene space is HeadTracker's space (y up); the ARCore world is tied to it by a fixed rotation and translation.
 */
class Room(private val context: Context) {
    /** [matrix]: from surface space (x-z plane, y normal) to the scene. */
    class Wall(
        val matrix: FloatArray,
        val polygon: FloatArray,
        val vertical: Boolean,
        val kind: Int = if (vertical) RoomPlane.KIND_WALL else RoomPlane.KIND_SURFACE,
    ) {
        val inverse = FloatArray(16).also { Matrix.invertM(it, 0, matrix, 0) }
        val buffer: FloatBuffer = Gl.floats(polygon)
    }

    class WallHit(val distance: Float, val normal: FloatArray, val vertical: Boolean)

    private var session: Session? = null
    @Volatile private var running = false
    val active get() = running

    var tracked = false
        private set
    /** Eye position in the scene (meters): ARCore's position of the newest frame, smoothed (see [predictPosition]). */
    val position = FloatArray(3)
    var walls: List<Wall> = emptyList()
        private set
    /**
     * Sparse 3D reconstruction: ARCore's point cloud (measured by motion tracking), downsampled onto a 5 cm grid
     * in scene coordinates. Collected only while scanning, so it is the geometry the camera really saw.
     */
    private val cloud = HashMap<Long, FloatArray>()
    /** Live 3D points collected while locating (raw ARCore world), matched against [savedIndex]. */
    private val liveCloud = HashMap<Long, RoomPoint>()
    /** Reusable buffer for reading ARCore's point cloud (see [collectPoints]). */
    private var cloudBuf = FloatArray(0)
    private var cloudRenderBuf: FloatBuffer? = null
    private var cloudRenderCount = -1
    private var savedIndex: RoomAlign.PointIndex? = null
    private var lastLocateLog = ""
    /** The saved-room search runs on this single background thread, never on the render thread. */
    private val solver = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "loomis-locate").apply { isDaemon = true }
    }
    /** Generation of the current search (render thread only); a background result from an older one is ignored. */
    private var solveGen = 0
    private var solveBusy = false
    /** Uptime of the last search started; attempts are spaced out by [SOLVE_GAP_MS]. */
    private var lastSolveAt = 0L
    private var lastLivePlanes = 0
    private var lastLivePts = 0
    @Volatile private var solveDoneGen = -1
    @Volatile private var solveFound: RoomAlign.Result? = null
    val pointCount get() = cloud.size
    val liveCloudSize get() = liveCloud.size

    /** Cached GL buffer of sparse 3D points (x,y,z triplets) in scene space for the wireframe visualizer. */
    fun pointCloudBuffer(): Pair<FloatBuffer, Int>? {
        val n = cloud.size
        if (n == 0) return null
        if (cloudRenderBuf == null || cloudRenderCount != n) {
            val arr = FloatArray(n * 3)
            var i = 0
            for (p in cloud.values) {
                arr[i++] = p[0]
                arr[i++] = p[1]
                arr[i++] = p[2]
            }
            cloudRenderBuf = Gl.floats(arr)
            cloudRenderCount = n
        }
        return cloudRenderBuf?.let { it to cloudRenderCount }
    }
    /** 36 bits: 12 heading sectors x 3 elevation bands (down, level, up) looked at while tracking was good. */
    private var lookMask = 0L
    /** 12 heading sectors in which a wall surface was found. */
    private var wallSectors = 0
    private var floorFound = false
    private var ceilingFound = false
    private var raisedFound = false
    private var area = 0f
    private var sectors = 0
    private var heading = 0
    val hasFloor get() = floorFound
    val hasCeiling get() = ceilingFound
    val hasRaised get() = raisedFound
    /** How many of the 12 wall directions around the room have a wall found so far (kept for the whole scan). */
    val wallAreas get() = Integer.bitCount(wallSectors)

    /** Where the saved room sits in the live ARCore world once locked; null for a fresh scan (identity). */
    private var locked: RoomAlign.Result? = null
    /** A fresh map was saved in this session: windows placed now can be stored in that room's frame. */
    private var savedThisSession = false
    private val mapTmp = FloatArray(3)

    /** True when window positions in the scene can be stored in a room frame and found there again later. */
    val worldLocked get() = mapLocked || savedThisSession

    /**
     * 0..1: how much of the room has been covered. 35% looking around in every direction (up, level and down at
     * all 12 headings), 30% walls in every direction, 15% floor found, 12% ceiling found, 8% a raised surface
     * (table, desk, furniture top) found. Comes from live ARCore planes and the head's real look directions.
     */
    /** True when the scan has the essentials of a room that can be found again: a floor and at least two wall areas. */
    val scanSolid: Boolean get() = floorFound && Integer.bitCount(wallSectors) >= 2

    val progress: Float
        get() {
            val look = java.lang.Long.bitCount(lookMask) / 36f
            val walls = Integer.bitCount(wallSectors) / 12f
            return (0.35f * look + 0.30f * walls + 0.15f * (if (floorFound) 1f else 0.0f) +
                0.12f * (if (ceilingFound) 1f else 0.0f) + 0.08f * (if (raisedFound) 1f else 0.0f)).toFloat()
        }

    /** What is still missing from the reconstruction, in plain words. Empty when nothing obvious is. */
    fun missing(): String {
        val parts = ArrayList<String>()
        if (java.lang.Long.bitCount(lookMask and DOWN_MASK) < 6) parts += "down"
        if (!floorFound) parts += "floor"
        if (java.lang.Long.bitCount(lookMask and UP_MASK) < 8) parts += "up"
        if (!ceilingFound) parts += "ceiling"
        val wallGaps = 12 - Integer.bitCount(wallSectors)
        if (wallGaps > 0) parts += if (wallGaps == 1) "1 wall area" else "$wallGaps wall areas"
        return parts.joinToString(" · ")
    }

    /** The one thing to do next while scanning. */
    fun hint(): String {
        if (!tracked) return "Move the phone slowly side to side"
        if (java.lang.Long.bitCount(lookMask and DOWN_MASK) < 6 || !floorFound) return "Tilt down and sweep slowly across the floor"
        if (java.lang.Long.bitCount(lookMask and UP_MASK) < 8) return "Tilt up and sweep slowly across the ceiling"
        if (Integer.bitCount(wallSectors) < 12) {
            // Nearest heading with no wall yet, relative to where the head points (positive = left).
            var bestD = 99
            for (s in 0 until 12) {
                if ((wallSectors shr s) and 1 == 1) continue
                var d = (s - heading + 12) % 12
                if (d > 6) d -= 12
                if (abs(d) < abs(bestD)) bestD = d
            }
            return when {
                abs(bestD) <= 1 -> "Scan the wall straight ahead: step back a little"
                bestD > 0 -> "Turn left and scan the wall there"
                else -> "Turn right and scan the wall there"
            }
        }
        if (!ceilingFound) return "Look up at the ceiling corners (optional)"
        if (!raisedFound) return "Point at a table or desk top (optional)"
        return "All areas scanned"
    }

    /** Geometry-only surface types for live surfaces: floor well below the head, ceiling above it, the rest raised. */
    private fun classify(list: List<Wall>) {
        var wallMask = 0
        var floor = false
        var ceil = false
        var raised = false
        val hy = position[1]
        for (w in list) {
            val cx = w.matrix[12]; val cy = w.matrix[13]; val cz = w.matrix[14]
            val a = Geometry.area(w.polygon)
            if (w.vertical) {
                if (a < 0.2f) continue
                wallMask = wallMask or (1 shl sectorOf(cx - position[0], cz - position[2]))
            } else {
                if (a < 0.3f) continue
                when {
                    cy < hy - 1.0f -> floor = true
                    cy > hy + 0.45f -> ceil = true
                    cy < hy - 0.2f && a >= 0.08f -> raised = true
                }
            }
        }
        // Wall sectors only grow while scanning: a wall seen once stays scanned.
        wallSectors = wallSectors or wallMask
        floorFound = floorFound || floor
        ceilingFound = ceilingFound || ceil
        raisedFound = raisedFound || raised
    }

    private fun resetScan() {
        area = 0f
        sectors = 0
        lookMask = 0L
        wallSectors = 0
        floorFound = false
        ceilingFound = false
        raisedFound = false
        cloud.clear()
        liveCloud.clear()
        savedIndex = null
        locked = null
        savedThisSession = false
        learned.clear()
        learnPts.clear()
        learnedDirty = false
    }

    // Latest camera frame
    var texture = 0
        private set
    val cameraRotation = FloatArray(16)
    /** fx, fy, cx, cy: divided by the texture size. */
    val lens = FloatArray(4)
    private var frame: Frame? = null

    // Display geometry last given to ARCore (plain ints: no object is allocated every frame).
    private var geomRotation = -1
    private var geomWidth = 0
    private var geomHeight = 0
    private var stamp = 0L
    private var lagChecks = 0
    private var clockMatches = 0
    /** ARCore frame timestamps use the same clock as the head pose history (checked at startup, see [update]). */
    private var frameTimeOk = false
    /** Latency of the latest frame (ms). */
    var lag = 0L
        private set
    /** Frame is fresh and tracking healthy: can be painted into the room and used for yaw correction. */
    var fresh = false
        private set
    /** When the last new camera frame arrived (uptime ms). */
    private var lastFrameAt = 0L
    /** When the last tracked frame arrived; 0 if never tracked. */
    private var lastTrackedAt = 0L
    /** A new camera frame arrived in this update (even without tracking): hand tracking uses this. */
    var newFrame = false
        private set

    /**
     * Stall duration (ms). Two cases: ARCore delivers no new frames, or it delivers frames but has lost tracking
     * for more than 3 seconds (when the CPU can't keep up, ARCore's internal state overflows and doesn't recover on its own).
     */
    val stalledFor: Long
        get() {
            if (!running) return 0L
            val now = android.os.SystemClock.uptimeMillis()
            val noFrames = now - lastFrameAt
            val lost = if (lastTrackedAt == 0L) 0L else now - lastTrackedAt - 1500L
            return maxOf(noFrames, lost)
        }
    private var frames = 0
    private var aligned = false
    private var yawDiff = 0f
    private val sceneFromAr = FloatArray(16)
    /** Camera position in the raw ARCore world of this session (used to check the phone is inside the saved room). */
    private val cameraAr = FloatArray(3)
    private val pose = FloatArray(16)
    private val scenePose = FloatArray(16)
    /** ARCore's display orientation of the newest frame (rotation part of [scenePose]), the anchor for [lockedHead]. */
    private val arcHead = FloatArray(16)
    private val gyroAtFrame = FloatArray(16)
    private var arcHeadTime = 0L
    /** Time of the anchor last taken into [view]; 0 before the first one. */
    private var anchoredAt = 0L
    /** Eased ARCore anchor of the view orientation (see [lockedHead]). */
    private val view = ViewLock()
    /** Smoothed eye position of the newest camera frame (see [predictPosition]). */
    private val eyeSmooth = EyeSmooth()
    // Tracking stats (2 s window): raw ARCore frame-to-frame pose steps and the eased anchor's own step.
    private var statAt = 0L
    private var statN = 0
    private var statPosSum = 0f
    private var statPosMax = 0f
    private var statOriSum = 0f
    private var statOriMax = 0f
    private var statAnchorSum = 0f
    // Smoothed eye-position step per camera frame (what the viewer actually sees the windows move by).
    private var statEyeSum = 0f
    private var statEyeMax = 0f
    private var statEyeN = 0
    private var statEyePrev = false
    private val statEye = FloatArray(3)
    private val statPrev = FloatArray(16)
    private var statHasPrev = false

    /** Called in the background; false if unsupported. */
    fun open(): Boolean = try {
        loadSaved()
        if (ArCoreApk.getInstance().checkAvailability(context) != ArCoreApk.Availability.SUPPORTED_INSTALLED) {
            Log.w(TAG, "ARCore unavailable: ${ArCoreApk.getInstance().checkAvailability(context)}")
            false
        } else {
            val s = Session(context)
            val configs = s.getSupportedCameraConfigs(CameraConfigFilter(s).setFacingDirection(CameraConfig.FacingDirection.BACK))
            // Small CPU image for hand tracking, the widest and sharpest texture for the real world.
            Log.i(TAG, "configs: " + configs.joinToString { "${it.textureSize}/${it.imageSize}/${it.fpsRange}" })
            configs.minWithOrNull(
                compareBy<CameraConfig>({ abs(it.textureSize.width * 3 - it.textureSize.height * 4) > 8 }, { it.textureSize.height < 1000 }, { abs(it.imageSize.height - 480) })
                    .thenByDescending { it.textureSize.width },
            )?.let {
                s.cameraConfig = it
                Log.i(TAG, "camera: texture=${it.textureSize} image=${it.imageSize}")
            }
            s.configure(
                Config(s).apply {
                    updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
                    planeFindingMode = Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL
                    lightEstimationMode = Config.LightEstimationMode.DISABLED
                    focusMode = Config.FocusMode.AUTO
                },
            )
            session = s
            true
        }
    } catch (e: Throwable) {
        Log.e(TAG, "could not open ARCore", e)
        false
    }

    fun resume(): Boolean {
        val s = session ?: return false
        if (running) return true
        return try {
            s.resume()
            running = true
            lastFrameAt = android.os.SystemClock.uptimeMillis()
            // After a restart, allow some time to regain tracking.
            if (lastTrackedAt != 0L) lastTrackedAt = lastFrameAt + 2000L
            true
        } catch (e: Exception) {
            Log.e(TAG, "could not start ARCore", e)
            false
        }
    }

    /** Called after rendering has stopped. */
    fun pause() {
        if (!running) return
        running = false
        tracked = false
        frame = null
        // No anchoring or prediction across a pause: the next frame starts again from what ARCore reports.
        view.reset()
        anchoredAt = 0L
        arcHeadTime = 0L
        frameTimeOk = false
        eyeSmooth.reset()
        statHasPrev = false
        statEyePrev = false
        statEyeSum = 0f; statEyeMax = 0f; statEyeN = 0
        session?.pause()
    }

    fun close() {
        pause()
        cancelSolve()
        solver.shutdownNow()
        session?.close()
        session = null
    }

    /** Drops any search in flight: its result no longer applies (cancelled, timed out, or already locked). */
    private fun cancelSolve() {
        solveGen++
        solveBusy = false
        solveFound = null
        solveDoneGen = -1
    }

    fun rescan() {
        resetScan()
    }

    // ---------------------------------------------------------------- saved room (scan once, save for later)

    /** Surfaces saved from an earlier scan, in the ARCore world of that session; null if there are none. */
    var saved: RoomMap? = null
        private set
    val hasSavedMap get() = saved != null
    /** Looking for the saved room in the live ARCore world, silently in the background; ends with [mapLocked]. */
    var locating = false
        private set
    /** The saved room was placed onto the live world: [walls] are the saved surfaces at their live position. */
    var mapLocked = false
        private set
    /** A fresh guided scan is running: its surfaces and the scene-coordinate points [cloud] are being collected. */
    private var scanning = false
    /**
     * Room model learned silently in this session's ARCore world: surfaces and 3D points, kept and grown while
     * locating, scanning, and after the room is locked or saved. The Scene writes it out from time to time.
     */
    private val learned = ArrayList<RoomPlane>()
    private val learnPts = HashMap<Long, RoomPoint>()
    /** New surfaces or points were added since the room map was last saved or adopted. */
    var learnedDirty = false
        private set
    /** The saved room has at least one wall surface that plane matching can use. */
    var savedMatchable = false
        private set
    /** The saved room had no usable wall: the room learned in this session replaced it (one-shot flag for Scene). */
    var adopted = false
        private set
    /** True while the room model is being learned: locating, scanning, or after the room was locked or saved here. */
    val learning get() = locating || scanning || mapLocked || savedThisSession
    /** Surfaces and points in the learned room model (for the log). */
    val learnedPlanes get() = learned.size
    val learnedPoints get() = learnPts.size

    private fun loadSaved() {
        saved = runCatching {
            val file = File(context.filesDir, MAP_FILE)
            if (file.isFile) RoomMap.parse(file.readText()) else null
        }.onFailure { Log.w(TAG, "saved room", it) }.getOrNull()
        savedMatchable = saved?.canMatch() == true
        Log.i(TAG, "saved room: ${saved?.walls?.size ?: 0} surfaces, ${saved?.points?.size ?: 0} points, walls=$savedMatchable")
    }

    /** Switches the in-memory saved room map to [text] (e.g., when picking another named room). */
    fun switchToSavedMap(text: String?) {
        cancelSolve()
        locating = false
        mapLocked = false
        scanning = false
        locked = null
        savedThisSession = false
        adopted = false
        walls = emptyList()
        cloud.clear()
        cloudRenderCount = -1
        liveCloud.clear()
        learned.clear()
        learnPts.clear()
        learnedDirty = false
        saved = text?.let { RoomMap.parse(it) }
        savedMatchable = saved?.canMatch() == true
        savedIndex = saved?.points?.takeIf { it.isNotEmpty() }?.let { RoomAlign.PointIndex(it) }
        Log.i(TAG, "switched saved room: ${saved?.walls?.size ?: 0} surfaces, ${saved?.points?.size ?: 0} points")
    }

    /** Looks for the [saved] room silently, in the background. Does nothing if no room was saved yet. */
    fun beginLocate() {
        val map = saved ?: return
        walls = emptyList()
        mapLocked = false
        scanning = false
        locked = null
        savedThisSession = false
        adopted = false
        liveCloud.clear()
        cancelSolve()
        learned.clear()
        learnPts.clear()
        learnedDirty = false
        savedIndex = if (map.points.isNotEmpty()) RoomAlign.PointIndex(map.points) else null
        lastLocateLog = ""
        lastSolveAt = 0L
        locating = true
        findPlanes(true)
        Log.i(TAG, "locating saved room silently (${map.walls.size} surfaces, ${map.points.size} points, walls=$savedMatchable)")
    }

    /** Stops looking for the saved room without starting a scan (Back pressed, heat pause, or skipped). */
    fun stopLocate() {
        if (!locating) return
        locating = false
        cancelSolve()
        liveCloud.clear()
        savedIndex = null
        if (!mapLocked && !savedThisSession) {
            // A half-learned model from the search is not kept: it was never locked or saved.
            learned.clear()
            learnPts.clear()
            learnedDirty = false
        }
    }

    /** Called once the learned map text was handed to the host for saving. */
    fun learnedSaved() {
        learnedDirty = false
    }

    /** Scene picked up the adoption; clears the one-shot flag. */
    fun clearAdopted() {
        adopted = false
    }

    /** Starts a fresh scan: forget the walls found so far and reset the progress. */
    fun beginScan() {
        locating = false
        mapLocked = false
        scanning = true
        adopted = false
        cancelSolve()
        walls = emptyList()
        resetScan()
        findPlanes(true)
    }

    private var findingPlanes = true

    /**
     * Plane finding is ARCore's most CPU-hungry task. It is turned off after scanning: found walls remain,
     * tracking continues, the phone runs cooler and ARCore is less likely to fall behind and stall.
     */
    fun findPlanes(on: Boolean) {
        val s = session ?: return
        if (on == findingPlanes) return
        try {
            s.configure(s.config.apply {
                planeFindingMode = if (on) Config.PlaneFindingMode.HORIZONTAL_AND_VERTICAL else Config.PlaneFindingMode.DISABLED
            })
            findingPlanes = on
            Log.i(TAG, "plane finding ${if (on) "on" else "off"}")
        } catch (e: Exception) {
            Log.w(TAG, "plane finding config", e)
        }
    }

    /**
     * Eye position for rendering ([EyeSmooth]): ARCore's camera position of the newest frame, smoothed. It is not
     * moved ahead: the camera picture is drawn at the pose of the frame it came from, so keeping the windows at
     * that same position keeps them on the room picture; smoothing removes ARCore's frame-to-frame position
     * noise so the windows do not shake.
     */
    private fun predictPosition() {
        eyeSmooth.at(position)
    }

    /**
     * Head orientation for rendering, anchored to ARCore ([ViewLock]): the gyro pose now ([gyro]), turned by the
     * eased world-frame correction that matches ARCore's own display orientation of the newest camera frame
     * against the gyro pose at that frame's capture time ([history] holds the gyro poses with the times they
     * describe). The camera picture, the painted room and every window are then seen in one frame, so windows
     * stay on the room and cannot drift against it, while the eased correction keeps ARCore's frame-to-frame
     * pose noise out of the view (no shake). False when there is no tracked ARCore orientation to anchor to: the
     * caller keeps [gyro] as it is.
     */
    fun lockedHead(gyro: FloatArray, history: PoseHistory, out: FloatArray): Boolean {
        if (!tracked || !frameTimeOk || arcHeadTime == 0L) return false
        if (!history.at(arcHeadTime, gyroAtFrame, 500_000_000L)) return false
        if (arcHeadTime != anchoredAt) {
            val dt = if (anchoredAt == 0L) 0.033f else (arcHeadTime - anchoredAt) * 1e-9f
            view.anchor(arcHead, gyroAtFrame, dt)
            anchoredAt = arcHeadTime
            statAnchorSum += view.lastStep
        }
        return view.apply(gyro, out)
    }

    /** GL thread. true if a new camera frame arrived. */
    fun update(headM: FloatArray, rotation: Int, width: Int, height: Int): Boolean {
        newFrame = false
        val s = session
        if (!running || s == null) return false
        predictPosition()
        val f = try {
            if (texture == 0) texture = Gl.externalTexture()
            s.setCameraTextureName(texture)
            if (rotation != geomRotation || width != geomWidth || height != geomHeight) {
                s.setDisplayGeometry(rotation, width, height)
                geomRotation = rotation
                geomWidth = width
                geomHeight = height
            }
            s.update()
        } catch (e: Exception) {
            Log.w(TAG, "frame", e)
            return false
        }
        if (f.timestamp == 0L || f.timestamp == stamp) return false
        stamp = f.timestamp
        newFrame = true
        // How old is the frame? On a hot phone ARCore falls behind; an old frame gets painted in the wrong place (double image).
        val lagMs = (android.os.SystemClock.elapsedRealtimeNanos() - f.timestamp) / 1_000_000
        if (lagChecks < 30) {
            lagChecks++
            if (lagMs in 0..300) clockMatches++
        }
        val clockOk = clockMatches >= 20 // the measurement is only meaningful if the camera clock matches the system clock
        frameTimeOk = clockOk
        lag = if (clockOk) lagMs else 0
        fresh = !clockOk || lagMs < 150
        if (!clockOk || lagMs < 600) lastFrameAt = android.os.SystemClock.uptimeMillis()
        frame = f
        val camera = f.camera
        tracked = camera.trackingState == TrackingState.TRACKING
        fresh = fresh && camera.trackingFailureReason == com.google.ar.core.TrackingFailureReason.NONE
        // Looking for the saved room never times out: it stays silently in the background until the room is found,
        // a fresh scan is started, or the user stops it. There is no panel to dismiss and nothing to wait for.
        if (!tracked) {
            // No tracking: stay where the phone was last seen.
            eyeSmooth.hold()
            return false
        }
        if (!clockOk || lagMs < 600) lastTrackedAt = android.os.SystemClock.uptimeMillis()

        camera.displayOrientedPose.toMatrix(pose, 0)
        cameraAr[0] = pose[12]; cameraAr[1] = pose[13]; cameraAr[2] = pose[14]
        val arYaw = yaw(pose)
        val headYaw = yaw(headM)
        if (!aligned) {
            yawDiff = headYaw - arYaw
            Matrix.setRotateM(sceneFromAr, 0, (yawDiff * 180.0 / PI).toFloat(), 0f, 1f, 0f)
            Matrix.translateM(sceneFromAr, 0, -pose[12], -pose[13], -pose[14])
            aligned = true
        }
        Matrix.multiplyMM(scenePose, 0, sceneFromAr, 0, pose, 0)
        // Tracking stats: ARCore's own frame-to-frame step (noise plus real movement), for the "lock:" log line.
        if (statHasPrev) {
            val dx = scenePose[12] - statPrev[12]; val dy = scenePose[13] - statPrev[13]; val dz = scenePose[14] - statPrev[14]
            val step = sqrt(dx * dx + dy * dy + dz * dz)
            val turn = rotAngle(scenePose, statPrev) * 180f / PI.toFloat()
            statPosSum += step; if (step > statPosMax) statPosMax = step
            statOriSum += turn; if (turn > statOriMax) statOriMax = turn
            statN++
        }
        scenePose.copyInto(statPrev); statHasPrev = true
        val statNow = android.os.SystemClock.uptimeMillis()
        if (statAt == 0L) statAt = statNow
        if (statNow - statAt >= 2000L) {
            if (statN > 0) Log.i(TAG, "lock: arcore pos=" + fmt(statPosSum / statN * 1000f) + "/" + fmt(statPosMax * 1000f) + "mm ori=" +
                fmt(statOriSum / statN) + "/" + fmt(statOriMax) + "deg per frame; anchor step=" + fmt(statAnchorSum / statN) + "deg per frame" +
                if (statEyeN > 0) "; eye=" + fmt(statEyeSum / statEyeN * 1000f) + "/" + fmt(statEyeMax * 1000f) + "mm per frame" else "")
            statAt = statNow; statN = 0; statPosSum = 0f; statPosMax = 0f; statOriSum = 0f; statOriMax = 0f; statAnchorSum = 0f
            statEyeSum = 0f; statEyeMax = 0f; statEyeN = 0
        }
        // Where the phone is: ARCore's position of this frame, smoothed (see [predictPosition]).
        eyeSmooth.add(scenePose, 12, f.timestamp)
        // Eye-step stats: how far the smoothed eye position moved since the previous frame.
        if (statEyePrev) {
            val ex = position[0] - statEye[0]; val ey = position[1] - statEye[1]; val ez = position[2] - statEye[2]
            val es = sqrt(ex * ex + ey * ey + ez * ez)
            statEyeSum += es; if (es > statEyeMax) statEyeMax = es
            statEyeN++
        }
        position.copyInto(statEye); statEyePrev = true
        // ARCore's own orientation of this frame anchors the view orientation (see [lockedHead]).
        scenePose.copyInto(arcHead)
        arcHead[12] = 0f; arcHead[13] = 0f; arcHead[14] = 0f; arcHead[15] = 1f
        arcHeadTime = f.timestamp
        heading = (((headYaw / (2 * PI) + 1.0) % 1.0) * 12).toInt().coerceIn(0, 11)
        if (!locating) {
            sectors = sectors or (1 shl heading)
            if (fresh && findingPlanes) {
                // The direction the head really points: down below -20 deg, up above +15 deg, else level.
                val pitch = asin((-headM[9]).coerceIn(-1f, 1f))
                val band = if (pitch < -0.35f) 0 else if (pitch > 0.26f) 2 else 1
                lookMask = lookMask or (1L shl (band * 12 + heading))
            }
        }

        camera.pose.toMatrix(pose, 0)
        Matrix.multiplyMM(cameraRotation, 0, sceneFromAr, 0, pose, 0)
        for (i in 12..14) cameraRotation[i] = 0f
        val intrinsics = camera.textureIntrinsics
        val size = intrinsics.imageDimensions
        lens[0] = intrinsics.focalLength[0] / size[0]
        lens[1] = intrinsics.focalLength[1] / size[1]
        lens[2] = intrinsics.principalPoint[0] / size[0]
        lens[3] = intrinsics.principalPoint[1] / size[1]

        // While plane finding is off, the last found walls stay as they are.
        if (frames++ % 15 == 0 && findingPlanes) collect(s)
        // 3D points: always while locating (the matcher needs them) and once the room is locked or saved (they
        // grow the learned room model), even if the frame is not perfectly fresh. During a fresh scan only fresh,
        // tracked frames are used, so the points stored with the new room are clean geometry.
        val known = locating || mapLocked || savedThisSession
        val collectPts = known || (findingPlanes && fresh)
        if (frames % 5 == 0 && collectPts) collectPoints(f, known)
        return true
    }

    /**
     * ARCore's point cloud: 3D points measured by motion tracking, downsampled onto a 5 cm grid.
     * During scanning points are stored in scene coordinates (saved with the map); during locating they
     * are kept in raw ARCore world coordinates so [RoomAlign] can compare them directly to the saved map.
     */
    private fun collectPoints(f: Frame, rawAr: Boolean) {
        // After the room is locked or saved, raw points go straight into the room model ([learnPts]); while
        // locating they fill [liveCloud] for the matcher; during a fresh scan they are stored in scene
        // coordinates ([cloud]) and turned into the room model by saveMap().
        val direct = rawAr && (mapLocked || savedThisSession)
        if (rawAr && !direct && liveCloud.size >= MAX_LIVE_CLOUD) return
        if (direct && learnPts.size >= MAX_LEARN_POINTS) return
        val pc = try { f.acquirePointCloud() } catch (e: Exception) { return }
        try {
            val buf = pc.points
            val n = buf.remaining() / 4
            if (n <= 0) return
            // Reused read buffer: the cloud is read every few frames and must not make garbage each time.
            val need = n * 4
            val a = if (cloudBuf.size >= need) cloudBuf else FloatArray(need).also { cloudBuf = it }
            buf.get(a, 0, need)   // x, y, z, confidence per point, in the ARCore world
            val cx = cameraAr[0]; val cy = cameraAr[1]; val cz = cameraAr[2]
            val s = sceneFromAr
            // During locating, use lower confidence threshold and larger radius to get more points
            val confThresh = if (rawAr) 0.15f else 0.25f
            val maxDist2 = if (rawAr) 64f else 36f  // 8m vs 6m during locating
            for (i in 0 until n) {
                val o = i * 4
                if (a[o + 3] < confThresh) continue
                val ax = a[o]; val ay = a[o + 1]; val az = a[o + 2]
                val dx = ax - cx; val dy = ay - cy; val dz = az - cz
                if (dx * dx + dy * dy + dz * dz > maxDist2) continue
                if (rawAr) {
                    val key = voxelKey(ax, ay, az)
                    if (direct) {
                        if (learnPts.size >= MAX_LEARN_POINTS) break
                        if (!learnPts.containsKey(key)) {
                            learnPts[key] = RoomPoint(ax, ay, az)
                            learnedDirty = true
                        }
                    } else {
                        if (liveCloud.size >= MAX_LIVE_CLOUD) break
                        if (!liveCloud.containsKey(key)) liveCloud[key] = RoomPoint(ax, ay, az)
                    }
                } else {
                    val sx = s[0] * ax + s[4] * ay + s[8] * az + s[12]
                    val sy = s[1] * ax + s[5] * ay + s[9] * az + s[13]
                    val sz = s[2] * ax + s[6] * ay + s[10] * az + s[14]
                    val key = voxelKey(sx, sy, sz)
                    if (!cloud.containsKey(key)) cloud[key] = floatArrayOf(sx, sy, sz)
                }
            }
        } catch (e: Exception) {
            // A failed read is harmless; the next one comes a few frames later.
        } finally {
            runCatching { pc.release() }
        }
    }

    private fun voxelKey(x: Float, y: Float, z: Float): Long {
        val ix = Math.floor(x / VOXEL.toDouble()).toLong() and 0x1FFFFF
        val iy = Math.floor(y / VOXEL.toDouble()).toLong() and 0x1FFFFF
        val iz = Math.floor(z / VOXEL.toDouble()).toLong() and 0x1FFFFF
        return (ix shl 42) or (iy shl 21) or iz
    }

    /** Heading sector (0..11) of the direction (dx, dz) from the head; matches the look sectors (increasing = left). */
    private fun sectorOf(dx: Float, dz: Float): Int {
        val yaw = atan2(-dx, -dz)
        return (((yaw / (2 * PI) + 1.0) % 1.0) * 12).toInt().coerceIn(0, 11)
    }

    private fun collect(s: Session) {
        val map = saved
        var sum = 0f
        val list = ArrayList<Wall>()
        // Live planes in the raw ARCore world as well: the matcher compares them with the saved ones, and the
        // learned room model keeps them.
        val raw = ArrayList<RoomPlane>()
        for (plane in s.getAllTrackables(Plane::class.java)) {
            if (plane.trackingState != TrackingState.TRACKING || plane.subsumedBy != null) continue
            val points = plane.polygon.let { b -> FloatArray(b.remaining()).also(b::get) }
            if (points.size < 6) continue
            val m = FloatArray(16)
            val local = FloatArray(16)
            plane.centerPose.toMatrix(local, 0)
            Matrix.multiplyMM(m, 0, sceneFromAr, 0, local, 0)
            sum += Geometry.area(points)
            val isVert = plane.type == Plane.Type.VERTICAL
            val pKind = if (isVert) RoomPlane.KIND_WALL else RoomPlane.KIND_SURFACE
            list += Wall(m, points, isVert, pKind)
            if (map != null || learning) raw += rawPlane(local, points, isVert)
        }
        if (locating && map != null && tryLock(map, raw)) return
        classify(list)
        // A saved room without a usable wall can never be locked by planes: as soon as the room seen now is solid
        // (a floor and at least two wall directions), the room learned here replaces the unusable map. Scene saves it.
        if (locating && !savedMatchable && scanSolid) {
            adoptLearned()
            return
        }
        // Learning: keep and grow the surfaces silently. Before the room is locked or saved, the live planes are
        // also the provisional walls for grabbing. Afterwards [walls] stays the room's own model (saved surfaces
        // or the finished scan) and live planes only feed the learned model; otherwise every collect would replace
        // the room by whatever ARCore sees in this moment.
        val keepWalls = mapLocked || savedThisSession
        if (locating || scanning || keepWalls) learnPlanes(raw)
        if (!keepWalls) walls = list
        area = maxOf(area, sum)
        if (frames % 150 == 1) Log.i(TAG, "room: planes=${list.size} area=${"%.1f".format(sum)} sectors=${Integer.bitCount(sectors)} lag=${lag}ms progress=${(progress * 100).toInt()}% points=${cloud.size} learned=${learned.size}/${learnPts.size}")
    }

    /** A live ARCore plane as an independent [RoomPlane] in the raw ARCore world. */
    private fun rawPlane(local: FloatArray, points: FloatArray, vertical: Boolean): RoomPlane {
        val n = points.size / 2
        val c = FloatArray(n * 3)
        for (k in 0 until n) {
            val u = points[k * 2]
            val v = points[k * 2 + 1]
            c[k * 3] = local[0] * u + local[8] * v + local[12]
            c[k * 3 + 1] = local[1] * u + local[9] * v + local[13]
            c[k * 3 + 2] = local[2] * u + local[10] * v + local[14]
        }
        return RoomPlane(c, vertical)
    }

    /**
     * Matches the live ARCore planes against the saved room; on success the saved walls are placed in the scene.
     * The search itself runs on the background [solver]: this only takes a snapshot of the live planes and points
     * and a later call picks up the finished result, so looking around while the room is found stays smooth.
     */
    private fun tryLock(map: RoomMap, live: List<RoomPlane>): Boolean {
        // 1. A background attempt started earlier has finished: use its result, or log why it was not accepted.
        if (solveBusy && solveDoneGen == solveGen) {
            solveBusy = false
            val done = solveFound
            if (done != null) {
                Log.i(TAG, "locate matched: ${RoomAlign.lastReason} | ${RoomAlign.lastDiagnostic}")
                lock(done, map)
                return true
            }
            val reason = RoomAlign.lastReason
            val diagnostic = RoomAlign.lastDiagnostic
            if (frames % 150 == 1 || reason != lastLocateLog) {
                lastLocateLog = reason
                Log.i(TAG, "locate pending: $reason | $diagnostic (live=$lastLivePlanes, livePts=$lastLivePts, saved=${map.walls.size}, savedPts=${map.points.size})")
            }
            return false
        }
        // 2. Still searching, or the last attempt finished only a moment ago: don't start another one every
        //    collect (half a second). The point-only fallback is heavier, so attempts are spaced out a little.
        if (solveBusy) return false
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastSolveAt < SOLVE_GAP_MS) return false
        lastSolveAt = now
        val livePts = if (liveCloud.isEmpty()) emptyList() else ArrayList(liveCloud.values)
        // 3. Hand the read-only snapshot to the solver thread. cameraAr is copied because it changes every frame.
        val gen = ++solveGen
        solveBusy = true
        solveDoneGen = -1
        lastLivePlanes = live.size
        lastLivePts = livePts.size
        val camera = cameraAr.copyOf()
        val index = savedIndex
        val walls = map.walls
        val points = map.points
        try {
            solver.execute {
                val r = try {
                    RoomAlign.solve(live, walls, camera, livePts, points, index)
                } catch (e: Exception) {
                    Log.w(TAG, "locate", e)
                    null
                }
                solveFound = r
                solveDoneGen = gen
            }
        } catch (e: Exception) {
            // Executor shut down (activity closing): nothing left to search for.
            solveBusy = false
        }
        return false
    }

    private fun lock(r: RoomAlign.Result, map: RoomMap) {
        cancelSolve()
        val tmp = FloatArray(3)
        val list = ArrayList<Wall>(map.walls.size)
        for (p in map.walls) {
            val n = p.count
            val c = FloatArray(n * 3)
            for (k in 0 until n) {
                r.toLive(p.corners[k * 3], p.corners[k * 3 + 1], p.corners[k * 3 + 2], tmp)
                for (j in 0..2) {
                    c[k * 3 + j] = sceneFromAr[j] * tmp[0] + sceneFromAr[4 + j] * tmp[1] + sceneFromAr[8 + j] * tmp[2] + sceneFromAr[12 + j]
                }
            }
            val mapped = RoomPlane(c, p.vertical, p.kind)
            list += Wall(surfaceMatrix(mapped), mapped.uv.copyOf(), mapped.vertical, mapped.kind)
        }
        walls = list
        mapLocked = true
        locating = false
        scanning = false
        locked = r
        liveCloud.clear()
        savedIndex = null
        savedThisSession = true
        // The learned room model starts from the saved map placed in this session's ARCore world and keeps growing
        // from what ARCore sees now; it is written back in the same room frame, so window placements stay valid.
        seedLearnedFromSaved(map, r)
        // Keep the saved 3D points in the scene too (mapped into the live world), so they stay available.
        cloud.clear()
        for (pt in map.points) {
            r.toLive(pt.x, pt.y, pt.z, tmp)
            val sx = sceneFromAr[0] * tmp[0] + sceneFromAr[4] * tmp[1] + sceneFromAr[8] * tmp[2] + sceneFromAr[12]
            val sy = sceneFromAr[1] * tmp[0] + sceneFromAr[5] * tmp[1] + sceneFromAr[9] * tmp[2] + sceneFromAr[13]
            val sz = sceneFromAr[2] * tmp[0] + sceneFromAr[6] * tmp[1] + sceneFromAr[10] * tmp[2] + sceneFromAr[14]
            cloud[voxelKey(sx, sy, sz)] = floatArrayOf(sx, sy, sz)
        }
        findPlanes(false)
        Log.i(TAG, "saved room locked: yaw=${"%.3f".format(r.yaw)} overlap=${"%.1f".format(r.overlap)} surfaces=${list.size} learned=${learned.size}/${learnPts.size}")
    }

    /** Same convention as ARCore's centerPose: surface space (x-z plane, y normal) to the scene. */
    private fun surfaceMatrix(p: RoomPlane): FloatArray = FloatArray(16).also {
        Matrix.setIdentityM(it, 0)
        it[0] = p.e1[0]; it[1] = p.e1[1]; it[2] = p.e1[2]
        it[4] = p.normal[0]; it[5] = p.normal[1]; it[6] = p.normal[2]
        it[8] = p.e2[0]; it[9] = p.e2[1]; it[10] = p.e2[2]
        it[12] = p.centroid[0]; it[13] = p.centroid[1]; it[14] = p.centroid[2]
    }

    /**
     * The walls of a finished scan as room map text, in the ARCore world frame. null if nothing was found.
     * Walls already placed from a saved room are written back as they are (in the current ARCore world).
     */
    fun saveMap(): String? {
        scanning = false
        if (walls.isEmpty()) return null
        val inv = FloatArray(16).also { Matrix.invertM(it, 0, sceneFromAr, 0) }
        // Horizontal surfaces get a geometry-only type from their heights: lowest = floor, highest in a tall
        // enough space = ceiling, all others = raised surfaces such as table tops.
        var floorY = Float.MAX_VALUE
        var topY = -Float.MAX_VALUE
        for (w in walls) if (!w.vertical) {
            floorY = min(floorY, w.matrix[13])
            topY = maxOf(topY, w.matrix[13])
        }
        val tall = topY - floorY >= 1.9f
        val list = ArrayList<RoomPlane>(walls.size)
        for (w in walls) {
            val n = w.polygon.size / 2
            val c = FloatArray(n * 3)
            for (k in 0 until n) {
                val u = w.polygon[k * 2]
                val v = w.polygon[k * 2 + 1]
                // Surface space -> scene -> ARCore world.
                val sx = w.matrix[0] * u + w.matrix[8] * v + w.matrix[12]
                val sy = w.matrix[1] * u + w.matrix[9] * v + w.matrix[13]
                val sz = w.matrix[2] * u + w.matrix[10] * v + w.matrix[14]
                for (j in 0..2) c[k * 3 + j] = inv[j] * sx + inv[4 + j] * sy + inv[8 + j] * sz + inv[12 + j]
            }
            val kind = if (w.vertical) RoomPlane.KIND_WALL else when {
                w.matrix[13] <= floorY + 0.2f -> RoomPlane.KIND_FLOOR
                tall && w.matrix[13] >= topY - 0.25f -> RoomPlane.KIND_CEILING
                else -> RoomPlane.KIND_SURFACE
            }
            list += RoomPlane(c, w.vertical, kind)
        }
        val pts = ArrayList<RoomPoint>(cloud.size)
        for (p in cloud.values) {
            // Scene -> ARCore world.
            pts += RoomPoint(
                inv[0] * p[0] + inv[4] * p[1] + inv[8] * p[2] + inv[12],
                inv[1] * p[0] + inv[5] * p[1] + inv[9] * p[2] + inv[13],
                inv[2] * p[0] + inv[6] * p[1] + inv[10] * p[2] + inv[14],
            )
        }
        savedThisSession = true
        // The learned room model starts from exactly what is saved now and keeps growing afterwards.
        learned.clear()
        learned += list
        learnPts.clear()
        for (p in pts) learnPts[voxelKey(p.x, p.y, p.z)] = p
        learnedDirty = false
        Log.i(TAG, "room saved: ${list.size} surfaces, ${pts.size} points (learned model continues growing)")
        return RoomMap(list, pts).format()
    }

    /** Text of the learned room model (raw ARCore world of this session), or null while nothing was learned. */
    fun learnMapText(): String? {
        if (learned.isEmpty() && learnPts.isEmpty()) return null
        val pts = ArrayList<RoomPoint>(learnPts.size)
        pts.addAll(learnPts.values)
        return RoomMap(ArrayList(learned), pts).format()
    }

    /**
     * Keeps the live surfaces in the learned room model. A detection of a surface that is already learned (same
     * uprightness, nearly the same direction and plane, nearby centre) replaces it only when it is clearly bigger,
     * so ARCore's frame-to-frame jitter neither duplicates surfaces nor keeps marking the model as changed.
     */
    private fun learnPlanes(live: List<RoomPlane>) {
        for (p in live) {
            if (p.area < LEARN_MIN_AREA) continue
            var best = -1
            for (i in learned.indices) {
                val q = learned[i]
                if (q.vertical != p.vertical) continue
                val dx = p.centroid[0] - q.centroid[0]
                val dz = p.centroid[2] - q.centroid[2]
                val reach = 0.35f * sqrt(maxOf(p.area, q.area)) + 0.2f
                val same = if (p.vertical) {
                    val dot = q.normal[0] * p.normal[0] + q.normal[2] * p.normal[2]
                    abs(dot) >= 0.978f && abs(q.normal[0] * dx + q.normal[2] * dz) < LEARN_OFFSET &&
                        sqrt(dx * dx + dz * dz) < reach && abs(p.centroid[1] - q.centroid[1]) < 0.5f
                } else {
                    abs(p.centroid[1] - q.centroid[1]) < LEARN_OFFSET && sqrt(dx * dx + dz * dz) < reach
                }
                if (same && (best < 0 || q.area < learned[best].area)) best = i
            }
            if (best >= 0) {
                if (p.area > learned[best].area * 1.15f) {
                    learned[best] = p
                    learnedDirty = true
                }
            } else if (learned.size < MAX_LEARN_PLANES) {
                learned += p
                learnedDirty = true
            } else {
                // Full: only a clearly bigger new surface replaces the smallest learned one.
                var small = 0
                for (i in 1 until learned.size) if (learned[i].area < learned[small].area) small = i
                if (p.area > learned[small].area * 1.25f) {
                    learned[small] = p
                    learnedDirty = true
                }
            }
        }
    }

    /** Starts the learned model from the saved map, mapped into this session's ARCore world by [r]. */
    private fun seedLearnedFromSaved(map: RoomMap, r: RoomAlign.Result) {
        learned.clear()
        learnPts.clear()
        learnedDirty = false
        val tmp = FloatArray(3)
        for (p in map.walls) {
            val n = p.count
            val c = FloatArray(n * 3)
            for (k in 0 until n) {
                r.toLive(p.corners[k * 3], p.corners[k * 3 + 1], p.corners[k * 3 + 2], tmp)
                c[k * 3] = tmp[0]
                c[k * 3 + 1] = tmp[1]
                c[k * 3 + 2] = tmp[2]
            }
            learned += RoomPlane(c, p.vertical, p.kind)
        }
        for (pt in map.points) {
            r.toLive(pt.x, pt.y, pt.z, tmp)
            learnPts[voxelKey(tmp[0], tmp[1], tmp[2])] = RoomPoint(tmp[0], tmp[1], tmp[2])
        }
    }

    /**
     * An unusable saved room (no wall to match) is replaced by the room learned here: the learned surfaces become
     * the room's surfaces for grabbing and snapping, the room frame is this session's ARCore world, and Scene
     * saves the learned map and drops the old window layout.
     */
    private fun adoptLearned() {
        cancelSolve()
        locating = false
        scanning = false
        savedIndex = null
        liveCloud.clear()
        mapLocked = false
        locked = null
        savedThisSession = true
        adopted = true
        learnedDirty = true
        rebuildWallsFromLearned()
        Log.i(TAG, "room learned and adopted: ${learned.size} surfaces, ${learnPts.size} points (the saved room had no usable walls)")
    }

    /** Turns the learned surfaces into the walls used for grabbing, pushing and snapping. */
    private fun rebuildWallsFromLearned() {
        val list = ArrayList<Wall>(learned.size)
        for (p in learned) list += Wall(surfaceMatrix(p), p.uv.copyOf(), p.vertical, p.kind)
        walls = list
    }

    /**
     * Scene position -> room frame of the saved map (the frame window placements are stored in). Only meaningful
     * when [worldLocked]: for a locked saved room it is that room's own frame; right after a fresh scan it is the
     * current ARCore world, which is the frame that scan is saved in.
     */
    fun sceneToRoom(x: Float, y: Float, z: Float, out: FloatArray) {
        val inv = FloatArray(16).also { Matrix.invertM(it, 0, sceneFromAr, 0) }
        val ax = inv[0] * x + inv[4] * y + inv[8] * z + inv[12]
        val ay = inv[1] * x + inv[5] * y + inv[9] * z + inv[13]
        val az = inv[2] * x + inv[6] * y + inv[10] * z + inv[14]
        val r = locked
        if (r != null) r.toSaved(ax, ay, az, out) else { out[0] = ax; out[1] = ay; out[2] = az }
    }

    /** Room frame -> scene position in the live session (the inverse of [sceneToRoom]). */
    fun roomToScene(x: Float, y: Float, z: Float, out: FloatArray) {
        val r = locked
        val lx: Float
        val ly: Float
        val lz: Float
        if (r != null) {
            r.toLive(x, y, z, mapTmp)
            lx = mapTmp[0]; ly = mapTmp[1]; lz = mapTmp[2]
        } else {
            lx = x; ly = y; lz = z
        }
        out[0] = sceneFromAr[0] * lx + sceneFromAr[4] * ly + sceneFromAr[8] * lz + sceneFromAr[12]
        out[1] = sceneFromAr[1] * lx + sceneFromAr[5] * ly + sceneFromAr[9] * lz + sceneFromAr[13]
        out[2] = sceneFromAr[2] * lx + sceneFromAr[6] * ly + sceneFromAr[10] * lz + sceneFromAr[14]
    }

    /**
     * Converts a panel yaw (degrees, about +y) from the live scene into the saved room's frame, so windows
     * placed flat against a wall keep facing the right way after the app reopens in a new ARCore session.
     */
    fun sceneYawToRoom(yawDeg: Float): Float = wrapDeg(yawDeg - ((yawDiff - (locked?.yaw ?: 0f)) * 180.0 / PI).toFloat())

    /** Saved room yaw (degrees, about +y) -> live scene yaw (the inverse of [sceneYawToRoom]). */
    fun roomYawToScene(yawDeg: Float): Float = wrapDeg(yawDeg + ((yawDiff - (locked?.yaw ?: 0f)) * 180.0 / PI).toFloat())

    /** Nearest scanned surface hit by the ray. */
    fun hit(origin: FloatArray, dir: FloatArray): WallHit? {
        var best: WallHit? = null
        for (w in walls) {
            val m = w.inverse
            val oy = m[1] * origin[0] + m[5] * origin[1] + m[9] * origin[2] + m[13]
            val dy = m[1] * dir[0] + m[5] * dir[1] + m[9] * dir[2]
            if (abs(dy) < 1e-4f) continue
            val t = -oy / dy
            if (t < 0.4f || t >= (best?.distance ?: MAX_DISTANCE)) continue
            val x = m[0] * (origin[0] + dir[0] * t) + m[4] * (origin[1] + dir[1] * t) + m[8] * (origin[2] + dir[2] * t) + m[12]
            val z = m[2] * (origin[0] + dir[0] * t) + m[6] * (origin[1] + dir[1] * t) + m[10] * (origin[2] + dir[2] * t) + m[14]
            if (!Geometry.inside(w.polygon, x, z)) continue
            val side = if (dy > 0) -1f else 1f // normal faces the viewer
            best = WallHit(t, floatArrayOf(w.matrix[4] * side, w.matrix[5] * side, w.matrix[6] * side), w.vertical)
        }
        return best
    }

    /**
     * Height of the highest up-facing surface (floor, table, desk top) that covers (x, z) and lies below
     * [belowY]; NaN when there is none. Only geometry: planes whose normal points up.
     */
    fun topUnder(x: Float, z: Float, belowY: Float): Float {
        var best = Float.NaN
        for (w in walls) {
            if (w.vertical) continue
            val m = w.matrix
            if (m[5] < 0.7f) continue
            val cx = m[12]; val cy = m[13]; val cz = m[14]
            // Scene -> surface plane coordinates (surface x runs along column 0, z along column 2).
            val sx = (x - cx) * m[0] + (z - cz) * m[2]
            val sz = (x - cx) * m[8] + (z - cz) * m[10]
            if (!Geometry.inside(w.polygon, sx, sz)) continue
            val y = cy - (m[4] * (x - cx) + m[6] * (z - cz)) / m[5]
            if (y >= belowY) continue
            if (best.isNaN() || y > best) best = y
        }
        return best
    }

    /**
     * Finds the vertical wall whose plane passes within [tol] of (x, y, z) and whose polygon covers the
     * projection, with the wall facing roughly the same way as (faceX, faceZ). Writes the nearest point on
     * the wall plane into [out] (x, y, z) and returns true when found.
     */
    fun wallBehind(x: Float, y: Float, z: Float, faceX: Float, faceZ: Float, tol: Float, out: FloatArray): Boolean {
        var found = false
        var best = tol
        for (w in walls) {
            if (!w.vertical) continue
            val m = w.matrix
            val nx = m[4]; val ny = m[5]; val nz = m[6]
            val dx = x - m[12]; val dy = y - m[13]; val dz = z - m[14]
            val d = dx * nx + dy * ny + dz * nz
            val ad = abs(d)
            if (ad > best) continue
            // The window has to sit on the side of the wall it faces.
            val side = if (d >= 0f) 1f else -1f
            if ((nx * faceX + nz * faceZ) * side < 0.85f) continue
            val px = x - nx * d; val py = y - ny * d; val pz = z - nz * d
            val qx = px - m[12]; val qy = py - m[13]; val qz = pz - m[14]
            val sx = qx * m[0] + qy * m[1] + qz * m[2]
            val sz = qx * m[8] + qy * m[9] + qz * m[10]
            if (!Geometry.inside(w.polygon, sx, sz)) continue
            best = ad
            out[0] = px; out[1] = py; out[2] = pz
            found = true
        }
        return found
    }

    companion object {
        private const val TAG = "Loomis"
        const val MAX_DISTANCE = 12f
        /** File in the app's private storage holding the room saved by Scan-Once & Save. */
        const val MAP_FILE = "room.txt"
        /** Edge length (m) of a point-cloud voxel: the stored 3D reconstruction keeps one point per voxel. */
        private const val VOXEL = 0.05f
        /** Upper bound on live points accumulated during locating (enough to break room symmetry). */
        private const val MAX_LIVE_CLOUD = 5000
        /** Upper bound on the 3D points kept in the learned room model (about 6000 voxels of 5 cm). */
        private const val MAX_LEARN_POINTS = 6000
        /** Upper bound on the surfaces kept in the learned room model. */
        private const val MAX_LEARN_PLANES = 64
        /** Smallest live surface (m2) worth remembering in the learned room model. */
        private const val LEARN_MIN_AREA = 0.05f
        /** Two detections of the same surface: offset tolerance (m) along the normal. */
        private const val LEARN_OFFSET = 0.15f
        /** Minimum spacing between search attempts (ms): the point-only fallback is the heaviest step. */
        private const val SOLVE_GAP_MS = 1200L
        /** Look-mask rows: bits 0..11 = looking down, 12..23 = level, 24..35 = looking up. */
        private const val DOWN_MASK = 0xFFFL
        private const val UP_MASK = 0xFFF000000L
        private fun yaw(m: FloatArray) = atan2(m[8], m[10])
        /** Rotation angle (radians) between the rotation parts of [a] and [b]. */
        private fun rotAngle(a: FloatArray, b: FloatArray): Float {
            var tr = 0f
            for (c in 0..2) for (r in 0..2) tr += a[c * 4 + r] * b[c * 4 + r]
            return kotlin.math.acos(((tr - 1f) * 0.5f).coerceIn(-1f, 1f))
        }
        /** Two-decimal number without allocating a format object. */
        private fun fmt(v: Float): String = String.format(java.util.Locale.US, "%.2f", v)
        private fun wrapDeg(d: Float): Float = ((d + 540f) % 360f + 360f) % 360f - 180f
    }
}

/** Polygon math; points are x0,z0,x1,z1… */
object Geometry {
    fun area(p: FloatArray): Float {
        var s = 0f
        var j = p.size - 2
        for (i in p.indices step 2) {
            s += p[j] * p[i + 1] - p[i] * p[j + 1]
            j = i
        }
        return abs(s) / 2f
    }

    fun inside(p: FloatArray, x: Float, y: Float): Boolean {
        var inside = false
        var j = p.size - 2
        for (i in p.indices step 2) {
            if ((p[i + 1] > y) != (p[j + 1] > y) && x < (p[j] - p[i]) * (y - p[i + 1]) / (p[j + 1] - p[i + 1]) + p[i]) inside = !inside
            j = i
        }
        return inside
    }
}
