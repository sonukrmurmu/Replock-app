package com.replock.app.domain

import android.os.SystemClock
import com.google.mediapipe.tasks.components.containers.Landmark
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.replock.app.ui.workout.ExerciseType
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.sqrt

data class ExerciseFeedback(
    val reps: Int = 0,
    val plankSeconds: Int = 0,
    val statusText: String = "Step back so your full body is visible",
    val formFeedback: String = "",
    val earnedSecondsDelta: Long = 0L,
    val debugStatus: String = "",
    /** Pose passes every check (amber skeleton when false: occluded, bad form or shallow). */
    val isFormValid: Boolean = false,
    /** Spoken-cue category for the current frame, if any. */
    val cue: CoachCue? = null,
    /** True only on the frame where the 1.5 s ready lock-in completes. */
    val lockedInNow: Boolean = false,
    val isLockedIn: Boolean = false
)

/** One smoothed 2D landmark in normalized [0..1] image coordinates for the skeleton overlay. */
data class SkeletonPoint(val x: Float, val y: Float, val visible: Boolean)

/** Short spoken coaching cues. */
enum class CoachCue { STEP_BACK, GO_LOWER, HOLD_STEADY }

/** Camera orientation relative to the body, classified every frame. */
enum class ViewAngle { FRONT, SIDE_OR_45 }

/**
 * Multi-angle rep counter (Front, 45° and Side camera placement).
 *
 * Pipeline per frame:
 *  1. Visibility gate (>= 0.50) + best-side chain selection (both sides averaged when
 *     both chains are >= 0.70, i.e. a front view).
 *  2. Per-landmark EMA smoothing (alpha 0.45), reset after > 400 ms without tracking.
 *  3. View classification: shoulderWidth / torsoLength >= 0.65 → FRONT, else SIDE_OR_45.
 *  4. Joint angles from 3D world landmarks when available (2D aspect-corrected fallback),
 *     plus torso-normalised vertical displacement for front views where depth flattens.
 *  5. Anti-cheat lock-in: the start pose must be held for 1.5 s before anything counts
 *     (again after every tracking loss), so a mid-rep video can't trigger reps.
 *  6. READY ⇄ TARGET state machine with 80 ms debounce; a rep counts on TARGET → READY.
 */
class ExerciseCounter(private var exerciseType: ExerciseType) {

    companion object {
        private const val VIS_GATE = 0.50f
        private const val FRONT_CHAIN_VIS = 0.70f
        private const val EMA_ALPHA = 0.45f
        private const val TRACK_LOST_RESET_MS = 400L
        private const val DEBOUNCE_MS = 80L
        private const val LOCK_IN_MS = 1500L
        /** Dipping this far below the ready angle and coming back without a rep = shallow. */
        private const val SHALLOW_DIP_DEG = 20.0
        private const val PLANK_GRACE_MS = 250L
        private const val PLANK_MAX_FRAME_GAP_MS = 500L
        private const val FRONT_VIEW_RATIO = 0.65f
        /** Front view: hips may sit at most this many shoulder-widths below the shoulders
         *  (an upright standing person is ~1.3–1.6), so standing can't fake push-ups/planks. */
        private const val FRONT_PRONE_MAX_HIP_DROP = 1.0f
        /** Front view: how close to the baseline counts as "back at the start". */
        private const val FRONT_RETURN_DROP = 0.10f
        private const val REP_REWARD_SECONDS = 60L

        // Landmark indices (left, right)
        private val SHOULDER = 11 to 12
        private val ELBOW = 13 to 14
        private val WRIST = 15 to 16
        private val HIP = 23 to 24
        private val KNEE = 25 to 26
        private val ANKLE = 27 to 28
    }

    private enum class Side { LEFT, RIGHT, BOTH }
    private enum class Phase { IDLE, READY, TARGET }
    private enum class RefPoint { SHOULDER, HIP }

    /** Rep thresholds. targetBelow = angle must DROP to targetAngle (push-up, squat, pull-up all do). */
    private data class RepSpec(
        val vertex: Pair<Int, Int>,
        val proximal: Pair<Int, Int>,
        val distal: Pair<Int, Int>,
        val readyAngle: Double,
        val targetAngle: Double,
        val frontDrop: Float,
        /** +1: target is lower on screen (push-up/squat); -1: higher (pull-up). */
        val dropSign: Int,
        val ref: RefPoint
    )

    private class Pt(var x: Float, var y: Float, var z: Float)

    // ---- Public telemetry ----
    /** "<VIEW> | <STATE> | Ang:<angle>° | Drop:<normDrop> | Conf:<conf> | <OK or reject reason>" */
    var debugStatus: String = "— | IDLE | Ang:—° | Drop:— | Conf:— | Waiting for pose"
        private set

    /** Smoothed normalized 2D landmarks of the last frame (empty when no pose). */
    var skeleton: List<SkeletonPoint> = emptyList()
        private set

    /** Last frame passed every check (green skeleton) — false when occluded, bad form or shallow. */
    var isFormValid: Boolean = false
        private set

    /** Width / height of the last analysed frame, for mapping [skeleton] onto the preview. */
    var frameAspect: Float = 1f
        private set

    // ---- Anti-cheat lock-in ----
    private var lockedIn = false
    private var lockStartMs: Long? = null
    private var lockedInNow = false

    // ---- Shallow-rep detection ----
    private var minAngleSinceReady = Double.MAX_VALUE
    private var shallow = false

    // ---- Counters ----
    private var reps = 0
    private var plankSeconds = 0
    private var plankActiveMs = 0L
    private var plankLastFrameMs: Long? = null
    private var plankLastGoodMs: Long? = null

    // ---- Rep state machine ----
    private var phase = Phase.IDLE
    private var pendingPhase: Phase? = null
    private var pendingSinceMs = 0L
    private var startY: Float? = null

    // ---- Smoothing ----
    private var smooth2d: Array<Pt>? = null
    private var smooth3d: Array<Pt>? = null
    private var lastValidMs: Long = -1L

    fun reset(newType: ExerciseType) {
        exerciseType = newType
        reps = 0
        plankSeconds = 0
        plankActiveMs = 0L
        plankLastFrameMs = null
        plankLastGoodMs = null
        phase = Phase.IDLE
        pendingPhase = null
        startY = null
        smooth2d = null
        smooth3d = null
        lastValidMs = -1L
        lockedIn = false
        lockStartMs = null
        lockedInNow = false
        minAngleSinceReady = Double.MAX_VALUE
        shallow = false
        skeleton = emptyList()
        isFormValid = false
        debugStatus = "— | IDLE | Ang:—° | Drop:— | Conf:— | Waiting for pose"
    }

    /**
     * @param landmarks 2D normalized image landmarks (required).
     * @param worldLandmarks 3D metric landmarks from PoseLandmarkerResult.worldLandmarks(), if available.
     * @param imageAspect frame width / height, used to undo the x/y scaling of normalized coords.
     */
    fun processLandmarks(
        landmarks: List<NormalizedLandmark>,
        worldLandmarks: List<Landmark>? = null,
        imageAspect: Float = 1f,
        timestampMs: Long = SystemClock.elapsedRealtime()
    ): ExerciseFeedback {
        lockedInNow = false
        if (landmarks.size < 33) {
            skeleton = emptyList()
            return reject(timestampMs, null, 0.0, 0f, 0f, "No pose detected",
                "Step back — full body not visible")
        }

        // ---- Smoothing (reset after tracking loss) ----
        if (lastValidMs >= 0 && timestampMs - lastValidMs > TRACK_LOST_RESET_MS) {
            smooth2d = null
            smooth3d = null
            pendingPhase = null
            // Tracking was lost: the start pose must be locked in again
            lockedIn = false
            lockStartMs = null
            phase = Phase.IDLE
            minAngleSinceReady = Double.MAX_VALUE
            shallow = false
        }
        lastValidMs = timestampMs

        val aspect = if (imageAspect > 0f) imageAspect else 1f
        frameAspect = aspect
        val p2 = smooth(smooth2d, 33) { i ->
            val lm = landmarks[i]
            Pt(lm.x() * aspect, lm.y(), 0f)
        }.also { smooth2d = it }
        val p3: Array<Pt>? = if (worldLandmarks != null && worldLandmarks.size >= 33) {
            smooth(smooth3d, 33) { i ->
                val lm = worldLandmarks[i]
                Pt(lm.x(), lm.y(), lm.z())
            }.also { smooth3d = it }
        } else {
            smooth3d = null
            null
        }
        val vis = FloatArray(33) { i -> landmarks[i].visibility().orElse(1.0f) }
        skeleton = List(33) { i -> SkeletonPoint(p2[i].x / aspect, p2[i].y, vis[i] >= VIS_GATE) }

        // ---- View classification ----
        val midShoulder = mid(p2[SHOULDER.first], p2[SHOULDER.second])
        val midHip = mid(p2[HIP.first], p2[HIP.second])
        val torsoLength = dist2(midShoulder, midHip)
        if (torsoLength < 1e-3f) {
            return reject(timestampMs, null, 0.0, 0f, 0f, "Torso not measurable",
                "Step back — full body not visible")
        }
        val shoulderWidth = dist2(p2[SHOULDER.first], p2[SHOULDER.second])
        val viewRatio = shoulderWidth / torsoLength
        val view = if (viewRatio >= FRONT_VIEW_RATIO) ViewAngle.FRONT else ViewAngle.SIDE_OR_45

        // ---- Best-side chain selection ----
        val chain = chainFor(exerciseType)
        val leftConf = chain.map { vis[it.first] }.average().toFloat()
        val rightConf = chain.map { vis[it.second] }.average().toFloat()
        val leftOk = chain.all { vis[it.first] >= VIS_GATE }
        val rightOk = chain.all { vis[it.second] >= VIS_GATE }
        val side = when {
            leftConf >= FRONT_CHAIN_VIS && rightConf >= FRONT_CHAIN_VIS && leftOk && rightOk -> Side.BOTH
            leftOk && (leftConf >= rightConf || !rightOk) -> Side.LEFT
            rightOk -> Side.RIGHT
            else -> null
        }
        val conf = when (side) {
            Side.BOTH -> (leftConf + rightConf) / 2f
            Side.LEFT -> leftConf
            Side.RIGHT -> rightConf
            null -> maxOf(leftConf, rightConf)
        }
        if (side == null) {
            return reject(timestampMs, view, 0.0, 0f, conf,
                "Low visibility L%.2f R%.2f".format(leftConf, rightConf),
                "Move so your ${chainLabel(exerciseType)} are clearly visible")
        }

        val ctx = Frame(p2, p3, vis, side, view, midShoulder, midHip, torsoLength, shoulderWidth, conf, timestampMs)
        return when (exerciseType) {
            ExerciseType.PUSHUP -> processPushup(ctx)
            ExerciseType.SQUAT -> processSquat(ctx)
            ExerciseType.PULLUP -> processPullup(ctx)
            ExerciseType.PLANK -> processPlank(ctx)
        }
    }

    private class Frame(
        val p2: Array<Pt>,
        val p3: Array<Pt>?,
        val vis: FloatArray,
        val side: Side,
        val view: ViewAngle,
        val midShoulder: Pt,
        val midHip: Pt,
        val torsoLength: Float,
        val shoulderWidth: Float,
        val conf: Float,
        val now: Long
    )

    // ==================== REP EXERCISES ====================

    private val pushupSpec = RepSpec(ELBOW, SHOULDER, WRIST, 145.0, 105.0, 0.28f, +1, RefPoint.SHOULDER)
    private val squatSpec = RepSpec(KNEE, HIP, ANKLE, 155.0, 105.0, 0.32f, +1, RefPoint.HIP)
    private val pullupSpec = RepSpec(ELBOW, SHOULDER, WRIST, 145.0, 95.0, 0.28f, -1, RefPoint.SHOULDER)

    private fun processPushup(f: Frame): ExerciseFeedback {
        val wristY = sideY(f, WRIST)
        val shoulderY = sideY(f, SHOULDER)
        val guard = when {
            wristY <= shoulderY -> "Hands must be on the ground"
            f.view == ViewAngle.SIDE_OR_45 && !torsoNearHorizontal(f, 45.0) -> "Get horizontal for push-ups"
            f.view == ViewAngle.SIDE_OR_45 && bodyLineAngle(f) < 140.0 ->
                "Straighten your body (${bodyLineAngle(f).toInt()}°)"
            f.view == ViewAngle.FRONT && hipDropInShoulderWidths(f) > FRONT_PRONE_MAX_HIP_DROP ->
                "Get into push-up position"
            else -> null
        }
        return runRepMachine(f, pushupSpec, guard, "Go down", "Push up!")
    }

    private fun processSquat(f: Frame): ExerciseFeedback {
        val guard = if (f.midShoulder.y >= f.midHip.y) "Stand upright for squats" else null
        return runRepMachine(f, squatSpec, guard, "Go down", "Stand up!")
    }

    private fun processPullup(f: Frame): ExerciseFeedback {
        val guard = if (sideY(f, WRIST) >= sideY(f, SHOULDER)) {
            "Grab the bar — wrists must be above shoulders"
        } else null
        return runRepMachine(f, pullupSpec, guard, "Pull chin above bar!", "Lower all the way down")
    }

    private fun runRepMachine(
        f: Frame,
        spec: RepSpec,
        guard: String?,
        readyPrompt: String,
        targetPrompt: String
    ): ExerciseFeedback {
        val angle = jointAngle(f, spec.proximal, spec.vertex, spec.distal)
        val refY = if (spec.ref == RefPoint.SHOULDER) f.midShoulder.y else f.midHip.y
        val base = startY
        val normDrop = if (base != null) (refY - base) / f.torsoLength else 0f
        val signedDrop = normDrop * spec.dropSign

        if (guard != null) {
            pendingPhase = null
            if (!lockedIn) lockStartMs = null
            return emit(f, angle, normDrop, guard, guard, 0L, cue = null)
        }

        val atReady = angle >= spec.readyAngle

        // ---- Anti-cheat lock-in: hold the start pose for 1.5 s ----
        if (!lockedIn) {
            if (!atReady) {
                lockStartMs = null
                return emit(f, angle, normDrop, "Not in start position",
                    "Get into start position (${angle.toInt()}°)", 0L, cue = null)
            }
            val since = lockStartMs ?: f.now.also { lockStartMs = it }
            startY = refY
            if (f.now - since < LOCK_IN_MS) {
                return emit(f, angle, normDrop, "Locking in...",
                    "Locking in... hold still", 0L, cue = null, formOk = true)
            }
            lockedIn = true
            lockedInNow = true
            phase = Phase.READY
            pendingPhase = null
            minAngleSinceReady = angle
        }

        val atTarget = angle <= spec.targetAngle ||
            (f.view == ViewAngle.FRONT && base != null && signedDrop >= spec.frontDrop)
        val backToStart = atReady ||
            (f.view == ViewAngle.FRONT && base != null && phase == Phase.TARGET && abs(normDrop) <= FRONT_RETURN_DROP)

        // Baseline is captured while holding the ready/top (or dead-hang) position
        if (atReady && phase != Phase.TARGET) startY = refY

        // Shallow rep: dipped well below the ready angle, came back up without reaching target
        if (phase == Phase.READY) {
            if (angle < minAngleSinceReady) minAngleSinceReady = angle
            if (atReady && minAngleSinceReady < spec.readyAngle - SHALLOW_DIP_DEG) {
                shallow = true
                minAngleSinceReady = angle
            }
        }

        val candidate = when (phase) {
            Phase.IDLE -> if (atReady) Phase.READY else null
            Phase.READY -> if (atTarget) Phase.TARGET else null
            Phase.TARGET -> if (backToStart) Phase.READY else null
        }

        var delta = 0L
        val previous = phase
        if (debounce(candidate, f.now)) {
            if (phase == Phase.TARGET) {
                shallow = false
            } else if (previous == Phase.TARGET && phase == Phase.READY) {
                reps++
                delta = REP_REWARD_SECONDS
                startY = refY
                minAngleSinceReady = angle
            }
        }

        val status = when {
            lockedInNow -> "Locked in — begin!"
            phase == Phase.TARGET -> "$targetPrompt (${angle.toInt()}°)"
            shallow -> "Go lower! (${angle.toInt()}°)"
            phase == Phase.READY -> "$readyPrompt (${angle.toInt()}°)"
            else -> "Get into start position (${angle.toInt()}°)"
        }
        val reason = if (shallow) "Shallow — go lower" else null
        return emit(f, angle, normDrop, reason, status, delta,
            cue = if (shallow) CoachCue.GO_LOWER else null)
    }

    /** Commits [candidate] once it has persisted for DEBOUNCE_MS. Returns true on a transition. */
    private fun debounce(candidate: Phase?, now: Long): Boolean {
        if (candidate == null || candidate == phase) {
            pendingPhase = null
            return false
        }
        if (pendingPhase != candidate) {
            pendingPhase = candidate
            pendingSinceMs = now
            return false
        }
        if (now - pendingSinceMs >= DEBOUNCE_MS) {
            phase = candidate
            pendingPhase = null
            return true
        }
        return false
    }

    // ==================== PLANK ====================

    private fun processPlank(f: Frame): ExerciseFeedback {
        val bodyLine = bodyLineAngle(f)
        val reason: String? = when (f.view) {
            ViewAngle.SIDE_OR_45 -> when {
                !torsoNearHorizontal(f, 35.0) -> "Get horizontal — torso too steep"
                bodyLine < 145.0 -> "Straighten your body (${bodyLine.toInt()}°)"
                sideY(f, ELBOW) <= sideY(f, SHOULDER) && sideY(f, WRIST) <= sideY(f, SHOULDER) ->
                    "Arms must support your body"
                else -> null
            }
            ViewAngle.FRONT -> when {
                hipDropInShoulderWidths(f) > FRONT_PRONE_MAX_HIP_DROP -> "Get into plank — torso upright"
                lineTiltDeg(f.p2[SHOULDER.first], f.p2[SHOULDER.second]) > 15.0 -> "Level your shoulders"
                lineTiltDeg(f.p2[HIP.first], f.p2[HIP.second]) > 15.0 -> "Level your hips"
                else -> null
            }
        }
        // ---- Anti-cheat lock-in: hold a valid plank for 1.5 s before the timer runs ----
        if (!lockedIn) {
            plankLastFrameMs = f.now
            if (reason != null) {
                lockStartMs = null
                return emit(f, bodyLine, 0f, reason, reason, 0L, cue = CoachCue.HOLD_STEADY)
            }
            val since = lockStartMs ?: f.now.also { lockStartMs = it }
            if (f.now - since < LOCK_IN_MS) {
                return emit(f, bodyLine, 0f, "Locking in...", "Locking in... hold still", 0L,
                    cue = null, formOk = true)
            }
            lockedIn = true
            lockedInNow = true
            plankLastGoodMs = f.now
        }

        val delta = plankTick(f.now, good = reason == null)
        val status = when {
            lockedInNow -> "Locked in — hold!"
            reason == null -> "Holding plank (${plankSeconds}s)"
            isInPlankGrace(f.now) -> "Holding plank (${plankSeconds}s)"
            else -> reason
        }
        return emit(f, bodyLine, 0f, reason, status, delta,
            cue = if (reason != null) CoachCue.HOLD_STEADY else null)
    }

    /** Accumulates active plank time; brief bad frames (< 250 ms) still count. */
    private fun plankTick(now: Long, good: Boolean): Long {
        if (good) plankLastGoodMs = now
        val last = plankLastFrameMs
        plankLastFrameMs = now
        if (last != null && (good || isInPlankGrace(now))) {
            plankActiveMs += (now - last).coerceIn(0L, PLANK_MAX_FRAME_GAP_MS)
        }
        val newSeconds = (plankActiveMs / 1000L).toInt()
        val delta = (newSeconds - plankSeconds).toLong().coerceAtLeast(0L)
        plankSeconds = newSeconds
        return delta
    }

    private fun isInPlankGrace(now: Long): Boolean {
        val lastGood = plankLastGoodMs ?: return false
        return now - lastGood <= PLANK_GRACE_MS
    }

    // ==================== GEOMETRY ====================

    /** Joint angle at [vertex]; 3D world coordinates when available, else 2D. Averaged for BOTH. */
    private fun jointAngle(f: Frame, a: Pair<Int, Int>, vertex: Pair<Int, Int>, c: Pair<Int, Int>): Double {
        fun one(left: Boolean): Double {
            val ia = if (left) a.first else a.second
            val ib = if (left) vertex.first else vertex.second
            val ic = if (left) c.first else c.second
            val pts = f.p3
            return if (pts != null) angle3(pts[ia], pts[ib], pts[ic]) else angle2(f.p2[ia], f.p2[ib], f.p2[ic])
        }
        return when (f.side) {
            Side.LEFT -> one(true)
            Side.RIGHT -> one(false)
            Side.BOTH -> (one(true) + one(false)) / 2.0
        }
    }

    /** Shoulder–hip–ankle (knee if the ankle isn't visible). */
    private fun bodyLineAngle(f: Frame): Double {
        val useLeft = f.side != Side.RIGHT
        val ankle = if (useLeft) ANKLE.first else ANKLE.second
        val end = if (f.vis[ankle] >= VIS_GATE) ANKLE else KNEE
        return jointAngle(f, SHOULDER, HIP, end)
    }

    private fun sideY(f: Frame, joint: Pair<Int, Int>): Float = when (f.side) {
        Side.LEFT -> f.p2[joint.first].y
        Side.RIGHT -> f.p2[joint.second].y
        Side.BOTH -> (f.p2[joint.first].y + f.p2[joint.second].y) / 2f
    }

    private fun torsoNearHorizontal(f: Frame, toleranceDeg: Double): Boolean {
        val deg = Math.toDegrees(
            atan2((f.midHip.y - f.midShoulder.y).toDouble(), (f.midHip.x - f.midShoulder.x).toDouble())
        )
        return abs(deg) <= toleranceDeg || abs(abs(deg) - 180.0) <= toleranceDeg
    }

    private fun hipDropInShoulderWidths(f: Frame): Float =
        if (f.shoulderWidth < 1e-3f) Float.MAX_VALUE else (f.midHip.y - f.midShoulder.y) / f.shoulderWidth

    private fun lineTiltDeg(a: Pt, b: Pt): Double {
        val deg = abs(Math.toDegrees(atan2((b.y - a.y).toDouble(), (b.x - a.x).toDouble())))
        return minOf(deg, 180.0 - deg)
    }

    private fun angle2(a: Pt, b: Pt, c: Pt): Double {
        val r = atan2((c.y - b.y).toDouble(), (c.x - b.x).toDouble()) -
            atan2((a.y - b.y).toDouble(), (a.x - b.x).toDouble())
        var deg = abs(Math.toDegrees(r))
        if (deg > 180.0) deg = 360.0 - deg
        return deg
    }

    private fun angle3(a: Pt, b: Pt, c: Pt): Double {
        val ux = (a.x - b.x).toDouble(); val uy = (a.y - b.y).toDouble(); val uz = (a.z - b.z).toDouble()
        val vx = (c.x - b.x).toDouble(); val vy = (c.y - b.y).toDouble(); val vz = (c.z - b.z).toDouble()
        val nu = sqrt(ux * ux + uy * uy + uz * uz)
        val nv = sqrt(vx * vx + vy * vy + vz * vz)
        if (nu < 1e-6 || nv < 1e-6) return 0.0
        val cos = ((ux * vx + uy * vy + uz * vz) / (nu * nv)).coerceIn(-1.0, 1.0)
        return Math.toDegrees(acos(cos))
    }

    private fun mid(a: Pt, b: Pt) = Pt((a.x + b.x) / 2f, (a.y + b.y) / 2f, (a.z + b.z) / 2f)

    private fun dist2(a: Pt, b: Pt): Float {
        val dx = a.x - b.x
        val dy = a.y - b.y
        return sqrt(dx * dx + dy * dy)
    }

    private inline fun smooth(prev: Array<Pt>?, n: Int, raw: (Int) -> Pt): Array<Pt> {
        if (prev == null || prev.size != n) return Array(n) { raw(it) }
        for (i in 0 until n) {
            val r = raw(i)
            val p = prev[i]
            p.x += EMA_ALPHA * (r.x - p.x)
            p.y += EMA_ALPHA * (r.y - p.y)
            p.z += EMA_ALPHA * (r.z - p.z)
        }
        return prev
    }

    private fun chainFor(type: ExerciseType): List<Pair<Int, Int>> = when (type) {
        ExerciseType.PUSHUP -> listOf(SHOULDER, ELBOW, WRIST, HIP)
        ExerciseType.SQUAT -> listOf(SHOULDER, HIP, KNEE, ANKLE)
        ExerciseType.PULLUP -> listOf(SHOULDER, ELBOW, WRIST, HIP)
        ExerciseType.PLANK -> listOf(SHOULDER, ELBOW, HIP, KNEE)
    }

    private fun chainLabel(type: ExerciseType): String = when (type) {
        ExerciseType.PUSHUP, ExerciseType.PULLUP -> "shoulders, elbows, wrists & hips"
        ExerciseType.SQUAT -> "shoulders, hips, knees & ankles"
        ExerciseType.PLANK -> "shoulders, elbows, hips & knees"
    }

    // ==================== OUTPUT ====================

    private fun emit(
        f: Frame,
        angle: Double,
        normDrop: Float,
        reject: String?,
        status: String,
        delta: Long,
        cue: CoachCue?,
        formOk: Boolean = reject == null
    ): ExerciseFeedback {
        isFormValid = formOk && !shallow
        debugStatus = formatDebug(f.view, angle, normDrop, f.conf, reject)
        return ExerciseFeedback(
            reps = reps,
            plankSeconds = plankSeconds,
            statusText = status,
            formFeedback = reject ?: "Good form",
            earnedSecondsDelta = delta,
            debugStatus = debugStatus,
            isFormValid = isFormValid,
            cue = cue,
            lockedInNow = lockedInNow,
            isLockedIn = lockedIn
        )
    }

    /** Frame rejected before geometry: no transitions, plank grace still applies. */
    private fun reject(
        now: Long,
        view: ViewAngle?,
        angle: Double,
        normDrop: Float,
        conf: Float,
        reason: String,
        userText: String
    ): ExerciseFeedback {
        pendingPhase = null
        if (!lockedIn) lockStartMs = null
        val delta = if (exerciseType == ExerciseType.PLANK && lockedIn) plankTick(now, good = false) else 0L
        isFormValid = false
        debugStatus = formatDebug(view, angle, normDrop, conf, reason)
        return ExerciseFeedback(
            reps, plankSeconds, userText, userText, delta, debugStatus,
            isFormValid = false, cue = CoachCue.STEP_BACK, lockedInNow = false, isLockedIn = lockedIn
        )
    }

    private fun stateLabel(): String = when {
        !lockedIn && lockStartMs != null -> "LOCKING"
        !lockedIn -> "IDLE"
        exerciseType == ExerciseType.PLANK -> "HOLD"
        else -> phase.name
    }

    private fun formatDebug(view: ViewAngle?, angle: Double, normDrop: Float, conf: Float, reason: String?): String {
        val v = view?.name ?: "—"
        return "%s | %s | Ang:%d° | Drop:%.2f | Conf:%.2f | %s".format(
            v, stateLabel(), angle.toInt(), normDrop, conf, reason ?: "OK"
        )
    }
}
