package com.replock.app.domain

import android.os.SystemClock
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.replock.app.ui.workout.ExerciseType
import kotlin.math.abs
import kotlin.math.atan2

data class ExerciseFeedback(
    val reps: Int = 0,
    val plankSeconds: Int = 0,
    val statusText: String = "Step back so your full body is visible",
    val formFeedback: String = "",
    val earnedSecondsDelta: Long = 0L
)

class ExerciseCounter(private var exerciseType: ExerciseType) {

    companion object {
        /** Minimum inFrameLikelihood for all required landmarks */
        private const val CONFIDENCE_GATE = 0.75f

        /** Outer 5% frame edge — reject landmarks in this zone */
        private const val EDGE_MARGIN = 0.05f

        /** EMA smoothing factor for joint angles */
        private const val EMA_ALPHA = 0.35f

        /** Minimum hold duration in ms for rep debounce */
        private const val HOLD_MS = 250L
    }

    // ---- State ----
    private var reps = 0
    private var plankSeconds = 0
    private var lastPlankTickMs: Long? = null

    // Rep state machine: IDLE -> DOWN_HELD -> counted
    // Push-up / Squat: UP -> DOWN (held 250ms) -> UP = +1
    // Pull-up: DOWN -> UP (held 250ms) -> DOWN = +1
    private enum class RepPhase { IDLE, UP, DOWN, HOLD_DOWN, HOLD_UP }
    private var repPhase = RepPhase.IDLE
    private var holdStartMs: Long = 0L

    // EMA-smoothed angles (keyed by joint name for multi-angle tracking)
    private val smoothedAngles = mutableMapOf<String, Double>()

    fun reset(newType: ExerciseType) {
        exerciseType = newType
        reps = 0
        plankSeconds = 0
        lastPlankTickMs = null
        repPhase = RepPhase.IDLE
        holdStartMs = 0L
        smoothedAngles.clear()
    }

    fun processLandmarks(landmarks: List<NormalizedLandmark>): ExerciseFeedback {
        if (landmarks.size < 33) {
            lastPlankTickMs = null
            return ExerciseFeedback(reps, plankSeconds, "Full body not detected",
                "Step back — full body not visible", 0L)
        }

        return when (exerciseType) {
            ExerciseType.PUSHUP -> processPushup(landmarks)
            ExerciseType.PLANK -> processPlank(landmarks)
            ExerciseType.SQUAT -> processSquat(landmarks)
            ExerciseType.PULLUP -> processPullup(landmarks)
        }
    }

    // ==================== PUSH-UP ====================
    private fun processPushup(lm: List<NormalizedLandmark>): ExerciseFeedback {
        // Required landmarks: shoulders (11,12), elbows (13,14), wrists (15,16), hips (23,24), knees (25,26) or ankles (27,28)
        val side = bestSide(lm)
        val shoulder = lm[if (side) 11 else 12]
        val elbow = lm[if (side) 13 else 14]
        val wrist = lm[if (side) 15 else 16]
        val hip = lm[if (side) 23 else 24]
        val knee = lm[if (side) 25 else 26]
        val ankle = lm[if (side) 27 else 28]

        // Confidence gate
        val required = listOf(shoulder, elbow, wrist, hip)
        if (!passConfidenceGate(required)) {
            return feedback("Move closer — key joints not visible")
        }
        // Edge guard on shoulder, hip, wrist
        if (isInEdgeZone(shoulder) || isInEdgeZone(hip) || isInEdgeZone(wrist)) {
            return feedback("Step back — full body not visible")
        }

        // Posture guard: torso must be within ±35° of horizontal
        val midShoulderY = (lm[11].y() + lm[12].y()) / 2f
        val midHipY = (lm[23].y() + lm[24].y()) / 2f
        val midShoulderX = (lm[11].x() + lm[12].x()) / 2f
        val midHipX = (lm[23].x() + lm[24].x()) / 2f
        val torsoAngle = Math.toDegrees(
            atan2((midHipY - midShoulderY).toDouble(), (midHipX - midShoulderX).toDouble())
        )
        if (abs(torsoAngle) > 35.0 && abs(torsoAngle - 180.0) > 35.0 && abs(torsoAngle + 180.0) > 35.0) {
            repPhase = RepPhase.IDLE
            return feedback("Get horizontal for push-ups")
        }

        // Body line: shoulder-hip-ankle (or knee if ankle not visible) >= 140°
        val bodyLineAngle = if (passConfidenceGate(listOf(ankle)) && !isInEdgeZone(ankle)) {
            ema("bodyLine", angleDeg(shoulder, hip, ankle))
        } else {
            ema("bodyLine", angleDeg(shoulder, hip, knee))
        }
        if (bodyLineAngle < 140.0) {
            repPhase = RepPhase.IDLE
            return feedback("Straighten your body — hips too high/low (${bodyLineAngle.toInt()}°)")
        }

        // Wrists must be below shoulders (y increases downward)
        if (wrist.y() <= shoulder.y()) {
            repPhase = RepPhase.IDLE
            return feedback("Hands must be on the ground")
        }

        // Elbow angle with EMA smoothing
        val elbowAngle = ema("elbow", angleDeg(shoulder, elbow, wrist))
        val nowMs = SystemClock.elapsedRealtime()
        var delta = 0L

        when (repPhase) {
            RepPhase.IDLE, RepPhase.UP -> {
                if (elbowAngle >= 155.0) {
                    repPhase = RepPhase.UP
                }
                if (elbowAngle <= 95.0 && repPhase == RepPhase.UP) {
                    repPhase = RepPhase.HOLD_DOWN
                    holdStartMs = nowMs
                }
            }
            RepPhase.HOLD_DOWN -> {
                if (elbowAngle > 95.0) {
                    // Broke out of down before hold completed
                    if (elbowAngle >= 155.0) {
                        repPhase = RepPhase.UP
                    } else {
                        repPhase = RepPhase.UP
                    }
                } else if (nowMs - holdStartMs >= HOLD_MS) {
                    repPhase = RepPhase.DOWN
                }
            }
            RepPhase.DOWN -> {
                if (elbowAngle >= 155.0) {
                    reps++
                    delta = 60L
                    repPhase = RepPhase.UP
                }
            }
            else -> repPhase = RepPhase.IDLE
        }

        val status = when (repPhase) {
            RepPhase.UP -> "Go down (${elbowAngle.toInt()}°)"
            RepPhase.HOLD_DOWN -> "Hold down... (${elbowAngle.toInt()}°)"
            RepPhase.DOWN -> "Push up! (${elbowAngle.toInt()}°)"
            else -> "Get in position (${elbowAngle.toInt()}°)"
        }
        return ExerciseFeedback(reps, plankSeconds, status, "Good form", delta)
    }

    // ==================== PLANK ====================
    private fun processPlank(lm: List<NormalizedLandmark>): ExerciseFeedback {
        val side = bestSide(lm)
        val shoulder = lm[if (side) 11 else 12]
        val elbow = lm[if (side) 13 else 14]
        val wrist = lm[if (side) 15 else 16]
        val hip = lm[if (side) 23 else 24]
        val ankle = lm[if (side) 27 else 28]

        val required = listOf(shoulder, hip, ankle)
        if (!passConfidenceGate(required)) {
            lastPlankTickMs = null
            return feedback("Move closer — shoulders, hips & ankles must be visible")
        }
        if (isInEdgeZone(shoulder) || isInEdgeZone(hip) || isInEdgeZone(ankle)) {
            lastPlankTickMs = null
            return feedback("Step back — full body not visible")
        }

        // Torso within ±25° of horizontal
        val midShoulderY = (lm[11].y() + lm[12].y()) / 2f
        val midHipY = (lm[23].y() + lm[24].y()) / 2f
        val midShoulderX = (lm[11].x() + lm[12].x()) / 2f
        val midHipX = (lm[23].x() + lm[24].x()) / 2f
        val torsoAngle = Math.toDegrees(
            atan2((midHipY - midShoulderY).toDouble(), (midHipX - midShoulderX).toDouble())
        )
        val isHorizontalTorso = abs(torsoAngle) <= 25.0 || abs(torsoAngle - 180.0) <= 25.0 || abs(torsoAngle + 180.0) <= 25.0

        if (!isHorizontalTorso) {
            lastPlankTickMs = null
            return feedback("Get horizontal — torso angle too steep")
        }

        // Body line shoulder-hip-ankle between 150° and 195°
        val bodyAngle = ema("plankBody", angleDeg(shoulder, hip, ankle))
        if (bodyAngle < 150.0 || bodyAngle > 195.0) {
            lastPlankTickMs = null
            return feedback("Straighten your body (${bodyAngle.toInt()}°)")
        }

        // Elbows or wrists below shoulders
        val elbowBelowShoulder = elbow.y() > shoulder.y()
        val wristBelowShoulder = wrist.y() > shoulder.y()
        if (!elbowBelowShoulder && !wristBelowShoulder) {
            lastPlankTickMs = null
            return feedback("Arms must support your body")
        }

        // All posture checks passed — accumulate time
        val nowMs = SystemClock.elapsedRealtime()
        val last = lastPlankTickMs
        if (last == null) {
            lastPlankTickMs = nowMs
            return ExerciseFeedback(reps, plankSeconds, "Good form — hold steady!", "Good form", 0L)
        }
        val elapsedSec = (nowMs - last) / 1000L
        if (elapsedSec >= 1L) {
            lastPlankTickMs = last + elapsedSec * 1000L
            plankSeconds += elapsedSec.toInt()
            return ExerciseFeedback(reps, plankSeconds, "Holding plank (${plankSeconds}s)", "Good form", elapsedSec)
        }
        return ExerciseFeedback(reps, plankSeconds, "Holding plank (${plankSeconds}s)", "Good form", 0L)
    }

    // ==================== SQUAT ====================
    private fun processSquat(lm: List<NormalizedLandmark>): ExerciseFeedback {
        val side = bestSide(lm)
        val shoulder = lm[if (side) 11 else 12]
        val hip = lm[if (side) 23 else 24]
        val knee = lm[if (side) 25 else 26]
        val ankle = lm[if (side) 27 else 28]

        val required = listOf(shoulder, hip, knee, ankle)
        if (!passConfidenceGate(required)) {
            return feedback("Move closer — full body must be visible")
        }
        if (isInEdgeZone(shoulder) || isInEdgeZone(hip) || isInEdgeZone(knee) || isInEdgeZone(ankle)) {
            return feedback("Step back — full body not visible")
        }

        // Posture guard: upright torso (shoulder.y < hip.y, within ±45° of vertical)
        if (shoulder.y() >= hip.y()) {
            repPhase = RepPhase.IDLE
            return feedback("Stand upright for squats")
        }
        // Vertical ordering: ankle.y > knee.y > hip.y (y increases downward)
        if (!(ankle.y() > knee.y() && knee.y() > hip.y())) {
            repPhase = RepPhase.IDLE
            return feedback("Stand upright — feet on ground")
        }

        val midShoulderY = (lm[11].y() + lm[12].y()) / 2f
        val midHipY = (lm[23].y() + lm[24].y()) / 2f
        val midShoulderX = (lm[11].x() + lm[12].x()) / 2f
        val midHipX = (lm[23].x() + lm[24].x()) / 2f
        val torsoAngle = Math.toDegrees(
            atan2((midHipY - midShoulderY).toDouble(), (midHipX - midShoulderX).toDouble())
        )
        // Torso should be close to vertical (90° ± 45° in screen coords where down = positive Y)
        val isUpright = abs(torsoAngle - 90.0) <= 45.0 || abs(torsoAngle + 90.0) <= 45.0
        if (!isUpright) {
            repPhase = RepPhase.IDLE
            return feedback("Keep torso upright")
        }

        // Knee angle with EMA
        val kneeAngle = ema("knee", angleDeg(hip, knee, ankle))
        val nowMs = SystemClock.elapsedRealtime()
        var delta = 0L

        when (repPhase) {
            RepPhase.IDLE, RepPhase.UP -> {
                if (kneeAngle >= 160.0) {
                    repPhase = RepPhase.UP
                }
                if (kneeAngle <= 100.0 && repPhase == RepPhase.UP) {
                    // Check hip Y close to knee Y (deep squat)
                    val hipCloseToKnee = abs(hip.y() - knee.y()) < 0.15f
                    if (hipCloseToKnee) {
                        repPhase = RepPhase.HOLD_DOWN
                        holdStartMs = nowMs
                    }
                }
            }
            RepPhase.HOLD_DOWN -> {
                if (kneeAngle > 100.0) {
                    repPhase = RepPhase.UP
                } else if (nowMs - holdStartMs >= HOLD_MS) {
                    repPhase = RepPhase.DOWN
                }
            }
            RepPhase.DOWN -> {
                if (kneeAngle >= 160.0) {
                    reps++
                    delta = 60L
                    repPhase = RepPhase.UP
                }
            }
            else -> repPhase = RepPhase.IDLE
        }

        val status = when (repPhase) {
            RepPhase.UP -> "Go down (${kneeAngle.toInt()}°)"
            RepPhase.HOLD_DOWN -> "Hold deep... (${kneeAngle.toInt()}°)"
            RepPhase.DOWN -> "Stand up! (${kneeAngle.toInt()}°)"
            else -> "Stand tall to begin (${kneeAngle.toInt()}°)"
        }
        return ExerciseFeedback(reps, plankSeconds, status, "Good form", delta)
    }

    // ==================== PULL-UP ====================
    private fun processPullup(lm: List<NormalizedLandmark>): ExerciseFeedback {
        val side = bestSide(lm)
        val shoulder = lm[if (side) 11 else 12]
        val elbow = lm[if (side) 13 else 14]
        val wrist = lm[if (side) 15 else 16]
        val hip = lm[if (side) 23 else 24]
        val nose = lm[0]

        val required = listOf(shoulder, elbow, wrist, hip, nose)
        if (!passConfidenceGate(required)) {
            return feedback("Move closer — upper body must be visible")
        }
        if (isInEdgeZone(shoulder) || isInEdgeZone(wrist)) {
            return feedback("Step back — shoulders and wrists must be visible")
        }

        // Posture guard: vertical torso (shoulder.y < hip.y, within ±30°)
        if (shoulder.y() >= hip.y()) {
            repPhase = RepPhase.IDLE
            return feedback("Hang vertically for pull-ups")
        }
        // Wrists above shoulders (wrist.y < shoulder.y)
        if (wrist.y() >= shoulder.y()) {
            repPhase = RepPhase.IDLE
            return feedback("Grab the bar — wrists must be above shoulders")
        }

        val midShoulderY = (lm[11].y() + lm[12].y()) / 2f
        val midHipY = (lm[23].y() + lm[24].y()) / 2f
        val midShoulderX = (lm[11].x() + lm[12].x()) / 2f
        val midHipX = (lm[23].x() + lm[24].x()) / 2f
        val torsoAngle = Math.toDegrees(
            atan2((midHipY - midShoulderY).toDouble(), (midHipX - midShoulderX).toDouble())
        )
        val isVertical = abs(torsoAngle - 90.0) <= 30.0 || abs(torsoAngle + 90.0) <= 30.0
        if (!isVertical) {
            repPhase = RepPhase.IDLE
            return feedback("Keep body vertical")
        }

        val elbowAngle = ema("pullElbow", angleDeg(shoulder, elbow, wrist))
        val noseAboveWrist = nose.y() <= wrist.y()
        val nowMs = SystemClock.elapsedRealtime()
        var delta = 0L

        // Pull-up: DOWN (dead hang, elbow>=150) -> UP (elbow<=80, nose above wrists, held 250ms) -> DOWN = +1
        when (repPhase) {
            RepPhase.IDLE, RepPhase.DOWN -> {
                if (elbowAngle >= 150.0) {
                    repPhase = RepPhase.DOWN
                    // Also check nose below wrists for dead hang
                }
                if (elbowAngle <= 80.0 && noseAboveWrist && repPhase == RepPhase.DOWN) {
                    repPhase = RepPhase.HOLD_UP
                    holdStartMs = nowMs
                }
            }
            RepPhase.HOLD_UP -> {
                if (elbowAngle > 80.0 || !noseAboveWrist) {
                    repPhase = RepPhase.DOWN
                } else if (nowMs - holdStartMs >= HOLD_MS) {
                    repPhase = RepPhase.UP
                }
            }
            RepPhase.UP -> {
                if (elbowAngle >= 150.0) {
                    reps++
                    delta = 60L
                    repPhase = RepPhase.DOWN
                }
            }
            else -> repPhase = RepPhase.IDLE
        }

        val status = when (repPhase) {
            RepPhase.DOWN -> "Pull chin above bar! (${elbowAngle.toInt()}°)"
            RepPhase.HOLD_UP -> "Hold at top... (${elbowAngle.toInt()}°)"
            RepPhase.UP -> "Lower all the way down (${elbowAngle.toInt()}°)"
            else -> "Dead hang to begin (${elbowAngle.toInt()}°)"
        }
        return ExerciseFeedback(reps, plankSeconds, status, "Good form", delta)
    }

    // ==================== UTILITIES ====================

    /** Returns true for left side, false for right side — picks higher total visibility */
    private fun bestSide(lm: List<NormalizedLandmark>): Boolean {
        val leftVis = lm[11].visibility().orElse(0f) + lm[13].visibility().orElse(0f) +
            lm[15].visibility().orElse(0f) + lm[23].visibility().orElse(0f) +
            lm[25].visibility().orElse(0f) + lm[27].visibility().orElse(0f)
        val rightVis = lm[12].visibility().orElse(0f) + lm[14].visibility().orElse(0f) +
            lm[16].visibility().orElse(0f) + lm[24].visibility().orElse(0f) +
            lm[26].visibility().orElse(0f) + lm[28].visibility().orElse(0f)
        return leftVis >= rightVis
    }

    /** Confidence gate: all landmarks must have inFrameLikelihood >= CONFIDENCE_GATE */
    private fun passConfidenceGate(landmarks: List<NormalizedLandmark>): Boolean {
        return landmarks.all { it.visibility().orElse(0f) >= CONFIDENCE_GATE }
    }

    /** Edge hallucination guard: reject if normalized X or Y is in the outer 5% */
    private fun isInEdgeZone(lm: NormalizedLandmark): Boolean {
        val x = lm.x()
        val y = lm.y()
        return x < EDGE_MARGIN || x > (1f - EDGE_MARGIN) ||
            y < EDGE_MARGIN || y > (1f - EDGE_MARGIN)
    }

    /** EMA smoothing for angles — reduces jitter and ghost reps */
    private fun ema(key: String, rawValue: Double): Double {
        val prev = smoothedAngles[key]
        val smoothed = if (prev == null) {
            rawValue
        } else {
            EMA_ALPHA * rawValue + (1.0 - EMA_ALPHA) * prev
        }
        smoothedAngles[key] = smoothed
        return smoothed
    }

    /** Three-point angle in degrees (angle at vertex b) */
    private fun angleDeg(
        a: NormalizedLandmark,
        b: NormalizedLandmark,
        c: NormalizedLandmark
    ): Double {
        val radians = atan2((c.y() - b.y()).toDouble(), (c.x() - b.x()).toDouble()) -
            atan2((a.y() - b.y()).toDouble(), (a.x() - b.x()).toDouble())
        var angle = abs(Math.toDegrees(radians))
        if (angle > 180.0) angle = 360.0 - angle
        return angle
    }

    /** Quick helper to build feedback with current reps/plank state */
    private fun feedback(form: String): ExerciseFeedback {
        return ExerciseFeedback(reps, plankSeconds, form, form, 0L)
    }
}
