package com.replock.app.ui.workout

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.SystemClock
import android.speech.tts.TextToSpeech
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.components.containers.Landmark
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.replock.app.RepLockApplication
import com.replock.app.data.DailyReset
import com.replock.app.data.DailyFitnessStats
import com.replock.app.domain.CoachCue
import com.replock.app.domain.ExerciseCounter
import com.replock.app.domain.SkeletonPoint
import com.replock.app.domain.UnlockCost
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import kotlin.math.max

enum class ExerciseType(val displayName: String, val rateLabel: String) {
    PUSHUP("Push-up", "goal = +10 min"),
    PLANK("Plank", "goal = +10 min"),
    SQUAT("Squat", "goal = +10 min"),
    PULLUP("Pull-up", "goal = +10 min")
}

/** One pose-detector result: 2D image landmarks, 3D world landmarks and frame aspect (w / h). */
private class PoseFrame(
    val landmarks: List<NormalizedLandmark>,
    val worldLandmarks: List<Landmark>?,
    val imageAspect: Float
)

/** Torso, arms and legs. */
private val POSE_CONNECTIONS = listOf(
    11 to 12, 11 to 23, 12 to 24, 23 to 24,          // torso
    11 to 13, 13 to 15, 12 to 14, 14 to 16,          // arms
    23 to 25, 25 to 27, 24 to 26, 26 to 28           // legs
)

private val SKELETON_GOOD = Color(0xFF00E676)
private val SKELETON_WARN = Color(0xFFFFB300)

private const val TTS_COOLDOWN_MS = 3500L
private const val CUE_PERSIST_MS = 2000L
private const val PLANK_TICK_EVERY_S = 5

/** Spoken-cue timing state (plain holder: it must not trigger recomposition). */
private class CueTracker {
    var cue: CoachCue? = null
    var sinceMs = 0L
    var lastSpokenMs = -TTS_COOLDOWN_MS
}

private fun Context.findActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

private fun CoachCue.phrase(): String = when (this) {
    CoachCue.STEP_BACK -> "Step back, full body in frame"
    CoachCue.GO_LOWER -> "Go lower"
    CoachCue.HOLD_STEADY -> "Hold steady"
}

@Composable
fun WorkoutScreen(
    onNavigateBack: () -> Unit
) {
    val context = LocalContext.current
    val repository = remember { (context.applicationContext as RepLockApplication).timeBankRepository }
    val coroutineScope = rememberCoroutineScope()

    // New day? Reset the progressive level before this workout's target is shown.
    LaunchedEffect(Unit) { DailyReset.ensureDailyResetIfNeeded(context) }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    // ── Keep the screen awake while working out ─────────────────────────
    DisposableEffect(Unit) {
        val window = context.findActivity()?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { window?.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }

    // ── Audio: beeps + spoken cues ──────────────────────────────────────
    val toneGenerator = remember {
        runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 85) }.getOrNull()
    }
    val ttsReady = remember { mutableStateOf(false) }
    val tts = remember {
        TextToSpeech(context.applicationContext) { status ->
            ttsReady.value = status == TextToSpeech.SUCCESS
        }
    }
    val cueTracker = remember { CueTracker() }
    DisposableEffect(Unit) {
        onDispose {
            toneGenerator?.release()
            tts.stop()
            tts.shutdown()
        }
    }

    fun speak(text: String) {
        val now = SystemClock.elapsedRealtime()
        if (!ttsReady.value || now - cueTracker.lastSpokenMs < TTS_COOLDOWN_MS) return
        cueTracker.lastSpokenMs = now
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "replock-cue")
    }

    // ── Goals: escalating daily unlock cost ─────────────────────────────
    val stats by repository.fitnessStats.collectAsStateWithLifecycle(initialValue = DailyFitnessStats())

    var selectedExercise by remember { mutableStateOf(ExerciseType.PUSHUP) }
    var useFrontCamera by remember { mutableStateOf(true) }
    var skeleton by remember { mutableStateOf<List<SkeletonPoint>>(emptyList()) }
    var isFormValid by remember { mutableStateOf(false) }
    var frameAspect by remember { mutableFloatStateOf(1f) }
    var repsCount by remember { mutableIntStateOf(0) }
    var plankSeconds by remember { mutableIntStateOf(0) }
    var sessionEarnedSeconds by remember { mutableLongStateOf(0L) }
    var statusText by remember { mutableStateOf("Loading AI Pose Model...") }
    var formFeedback by remember { mutableStateOf("") }
    var debugStatus by remember { mutableStateOf("") }
    /** Reps (or plank seconds) already spent on earlier unlocks this session. */
    var progressBase by remember { mutableIntStateOf(0) }
    var unlockInFlight by remember { mutableStateOf(false) }

    val target = UnlockCost.effectiveTarget(selectedExercise, stats.unlocksToday)
    val isPlank = selectedExercise == ExerciseType.PLANK
    val progress = ((if (isPlank) plankSeconds else repsCount) - progressBase).coerceAtLeast(0)

    val exerciseCounter = remember { ExerciseCounter(ExerciseType.PUSHUP) }

    LaunchedEffect(selectedExercise) {
        exerciseCounter.reset(selectedExercise)
        repsCount = 0
        plankSeconds = 0
        progressBase = 0
        skeleton = emptyList()
        statusText = "Ready for ${selectedExercise.displayName}"
        debugStatus = exerciseCounter.debugStatus
    }

    val onFrame: (PoseFrame) -> Unit = { frame ->
        val feedback = exerciseCounter.processLandmarks(
            frame.landmarks,
            frame.worldLandmarks,
            frame.imageAspect
        )
        skeleton = exerciseCounter.skeleton
        isFormValid = exerciseCounter.isFormValid
        frameAspect = exerciseCounter.frameAspect
        debugStatus = exerciseCounter.debugStatus
        statusText = feedback.statusText
        formFeedback = feedback.formFeedback

        // Rep beeps + daily log
        val newReps = feedback.reps - repsCount
        if (newReps > 0) {
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 150)
            coroutineScope.launch { repository.recordReps(newReps) }
        }
        val newPlank = feedback.plankSeconds - plankSeconds
        if (newPlank > 0) {
            if (feedback.plankSeconds / PLANK_TICK_EVERY_S > plankSeconds / PLANK_TICK_EVERY_S) {
                toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 40) // soft tick
            }
            coroutineScope.launch { repository.recordPlankSeconds(newPlank) }
        }
        repsCount = feedback.reps
        plankSeconds = feedback.plankSeconds

        // Goal reached → one fixed-reward unlock; the next goal is 5 reps / 10 s harder
        val done = if (selectedExercise == ExerciseType.PLANK) feedback.plankSeconds else feedback.reps
        if (!unlockInFlight && done - progressBase >= target) {
            unlockInFlight = true
            progressBase = done
            sessionEarnedSeconds += UnlockCost.UNLOCK_REWARD_SECONDS
            toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP2, 400)
            coroutineScope.launch {
                repository.completeUnlock(UnlockCost.UNLOCK_REWARD_SECONDS)
                unlockInFlight = false
            }
        }

        // Spoken cues: lock-in right away, corrections only once they persist for 2 s
        val now = SystemClock.elapsedRealtime()
        if (feedback.lockedInNow) speak("Locked in, begin")
        if (feedback.cue != cueTracker.cue) {
            cueTracker.cue = feedback.cue
            cueTracker.sinceMs = now
        } else {
            val cue = feedback.cue
            if (cue != null && now - cueTracker.sinceMs >= CUE_PERSIST_MS) speak(cue.phrase())
        }
    }

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = Color.Black
    ) {
        if (!hasCameraPermission) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Camera Permission Required", style = MaterialTheme.typography.titleLarge, color = Color.White)
                Spacer(modifier = Modifier.height(12.dp))
                Text(
                    "RepLock uses your camera locally on-device to verify exercises. No video is ever recorded or uploaded.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color.LightGray
                )
                Spacer(modifier = Modifier.height(20.dp))
                Button(onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) }) {
                    Text("Grant Camera Permission")
                }
                Spacer(modifier = Modifier.height(12.dp))
                Button(onClick = onNavigateBack) {
                    Text("Back to Dashboard")
                }
            }
        } else {
            Box(modifier = Modifier.fillMaxSize()) {
                PoseCameraPreview(
                    useFrontCamera = useFrontCamera,
                    onLandmarksDetected = onFrame,
                    onModelReady = { statusText = "Step back so your full body is visible" },
                    onError = { msg -> statusText = msg },
                    modifier = Modifier.fillMaxSize()
                )

                // Live Skeleton Overlay
                PoseSkeletonOverlay(
                    points = skeleton,
                    isFormValid = isFormValid,
                    frameAspect = frameAspect,
                    mirrorX = useFrontCamera,
                    modifier = Modifier.fillMaxSize()
                )

                // Top Bar
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .statusBarsPadding()
                        .background(Color.Black.copy(alpha = 0.55f))
                        .padding(horizontal = 12.dp, vertical = 8.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        IconButton(onClick = onNavigateBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back", tint = Color.White)
                        }
                        Text(
                            text = "${selectedExercise.displayName} (${selectedExercise.rateLabel})",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color.White
                        )
                        IconButton(onClick = { useFrontCamera = !useFrontCamera }) {
                            Icon(
                                Icons.Default.Cameraswitch,
                                contentDescription = if (useFrontCamera) "Switch to rear camera" else "Switch to front camera",
                                tint = Color.White
                            )
                        }
                    }

                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        items(ExerciseType.entries) { exercise ->
                            FilterChip(
                                selected = selectedExercise == exercise,
                                onClick = { selectedExercise = exercise },
                                label = { Text(exercise.displayName) }
                            )
                        }
                    }

                    // Live detection telemetry (view | state | angle | drop | confidence | reason)
                    if (debugStatus.isNotBlank()) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = debugStatus,
                            color = if (debugStatus.endsWith("| OK")) SKELETON_GOOD else SKELETON_WARN,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color(0xE6000000), RoundedCornerShape(50))
                                .padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                    }
                }

                // Bottom Live Workout HUD
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(20.dp)
                        .fillMaxWidth()
                        .background(Color.Black.copy(alpha = 0.72f), RoundedCornerShape(16.dp))
                        .padding(horizontal = 20.dp, vertical = 14.dp)
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        val unit = if (isPlank) "s" else " reps"
                        Text(
                            text = "Goal: $progress / $target$unit  →  +${UnlockCost.UNLOCK_REWARD_SECONDS / 60} min",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color(0xFF4ADE80)
                        )
                        Text(
                            text = "Earned this session: +${sessionEarnedSeconds / 60} min   •   Unlocks today: ${stats.unlocksToday}",
                            style = MaterialTheme.typography.bodySmall,
                            color = Color.LightGray
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = statusText,
                            style = MaterialTheme.typography.bodyMedium,
                            color = Color.White
                        )
                        if (formFeedback.isNotBlank() && formFeedback != statusText) {
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = formFeedback,
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFFFD700)
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Draws the smoothed skeleton over the preview. The preview uses FILL_CENTER, so the
 * analysed frame is scaled to cover the view and cropped; points are mapped the same way.
 */
@Composable
private fun PoseSkeletonOverlay(
    points: List<SkeletonPoint>,
    isFormValid: Boolean,
    frameAspect: Float,
    mirrorX: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        if (points.size < 29) return@Canvas

        val aspect = if (frameAspect > 0f) frameAspect else 1f
        val scale = max(size.width / aspect, size.height)
        val drawnW = aspect * scale
        val drawnH = scale
        val offsetX = (size.width - drawnW) / 2f
        val offsetY = (size.height - drawnH) / 2f

        fun point(index: Int): Offset {
            val p = points[index]
            val x = if (mirrorX) 1f - p.x else p.x
            return Offset(offsetX + x * drawnW, offsetY + p.y * drawnH)
        }

        val lineColor = if (isFormValid) SKELETON_GOOD else SKELETON_WARN
        for ((startIdx, endIdx) in POSE_CONNECTIONS) {
            if (points[startIdx].visible && points[endIdx].visible) {
                drawLine(
                    color = lineColor,
                    start = point(startIdx),
                    end = point(endIdx),
                    strokeWidth = 7f,
                    cap = StrokeCap.Round
                )
            }
        }

        for (i in 11..28) {
            if (points[i].visible) {
                drawCircle(color = Color.White, radius = 8f, center = point(i))
            }
        }
    }
}

@Composable
private fun PoseCameraPreview(
    useFrontCamera: Boolean,
    onLandmarksDetected: (PoseFrame) -> Unit,
    onModelReady: () -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainExecutor = remember { ContextCompat.getMainExecutor(context) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    // The landmarker is created once; always forward to the latest callbacks
    val currentOnLandmarks by rememberUpdatedState(onLandmarksDetected)
    val currentOnError by rememberUpdatedState(onError)

    val previewView = remember {
        PreviewView(context).apply {
            keepScreenOn = true
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    val poseLandmarker = remember {
        createPoseLandmarker(
            context = context,
            onResult = { frame -> mainExecutor.execute { currentOnLandmarks(frame) } },
            onError = { err -> mainExecutor.execute { currentOnError(err) } }
        )
    }

    LaunchedEffect(poseLandmarker) {
        if (poseLandmarker != null) onModelReady()
    }

    DisposableEffect(Unit) {
        onDispose {
            poseLandmarker?.close()
            analysisExecutor.shutdown()
        }
    }

    DisposableEffect(lifecycleOwner, useFrontCamera, poseLandmarker) {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        var cameraProvider: ProcessCameraProvider? = null

        cameraProviderFuture.addListener({
            val provider = cameraProviderFuture.get()
            cameraProvider = provider

            val preview = Preview.Builder().build().also {
                it.surfaceProvider = previewView.surfaceProvider
            }

            val imageAnalysis = ImageAnalysis.Builder()
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .build()

            imageAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
                detectPoseFrame(imageProxy, poseLandmarker)
            }

            val selector = if (useFrontCamera) {
                CameraSelector.DEFAULT_FRONT_CAMERA
            } else {
                CameraSelector.DEFAULT_BACK_CAMERA
            }

            try {
                provider.unbindAll()
                val camera = provider.bindToLifecycle(lifecycleOwner, selector, preview, imageAnalysis)

                // Low-light boost: +2 EV steps, clamped to what the camera supports
                val exposure = camera.cameraInfo.exposureState
                if (exposure.isExposureCompensationSupported) {
                    val range = exposure.exposureCompensationRange
                    val clampedIndex = 2.coerceIn(range.lower, range.upper)
                    camera.cameraControl.setExposureCompensationIndex(clampedIndex)
                }
            } catch (e: Exception) {
                currentOnError("Camera bind failed: ${e.message}")
            }
        }, mainExecutor)

        onDispose {
            cameraProvider?.unbindAll()
        }
    }

    AndroidView(
        factory = { previewView },
        modifier = modifier
    )
}

private fun createPoseLandmarker(
    context: Context,
    onResult: (PoseFrame) -> Unit,
    onError: (String) -> Unit
): PoseLandmarker? {
    fun buildWithDelegate(delegate: Delegate): PoseLandmarker {
        val baseOptions = BaseOptions.builder()
            .setModelAssetPath("pose_landmarker_heavy.task")
            .setDelegate(delegate)
            .build()
        val options = PoseLandmarker.PoseLandmarkerOptions.builder()
            .setBaseOptions(baseOptions)
            .setRunningMode(RunningMode.LIVE_STREAM)
            .setNumPoses(1)
            .setMinPoseDetectionConfidence(0.5f)
            .setMinPosePresenceConfidence(0.5f)
            .setMinTrackingConfidence(0.5f)
            .setResultListener { result, input ->
                val firstPose = result.landmarks().firstOrNull() ?: emptyList()
                // Empty world landmarks → ExerciseCounter falls back to 2D angles
                val firstWorld = result.worldLandmarks().firstOrNull()?.takeIf { it.isNotEmpty() }
                val aspect = if (input != null && input.height > 0) {
                    input.width.toFloat() / input.height.toFloat()
                } else 1f
                onResult(PoseFrame(firstPose, firstWorld, aspect))
            }
            .setErrorListener { e ->
                onError("Pose error: ${e.message}")
            }
            .build()
        return PoseLandmarker.createFromOptions(context, options)
    }

    return try {
        buildWithDelegate(Delegate.GPU)
    } catch (_: Exception) {
        try {
            buildWithDelegate(Delegate.CPU)
        } catch (e: Exception) {
            onError("Failed to load pose model: ${e.message}")
            null
        }
    }
}

private fun detectPoseFrame(imageProxy: ImageProxy, landmarker: PoseLandmarker?) {
    try {
        if (landmarker == null) return
        val rawBitmap = imageProxy.toBitmap()
        val rotation = imageProxy.imageInfo.rotationDegrees
        val bitmap: Bitmap = if (rotation != 0) {
            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
            Bitmap.createBitmap(rawBitmap, 0, 0, rawBitmap.width, rawBitmap.height, matrix, true)
        } else {
            rawBitmap
        }
        val mpImage = BitmapImageBuilder(bitmap).build()
        landmarker.detectAsync(mpImage, SystemClock.uptimeMillis())
    } catch (_: Exception) {
    } finally {
        imageProxy.close()
    }
}
