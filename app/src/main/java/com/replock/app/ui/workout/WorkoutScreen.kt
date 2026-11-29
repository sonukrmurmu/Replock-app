package com.replock.app.ui.workout

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import android.os.SystemClock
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.mediapipe.framework.image.BitmapImageBuilder
import com.google.mediapipe.tasks.components.containers.Landmark
import com.google.mediapipe.tasks.components.containers.NormalizedLandmark
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.poselandmarker.PoseLandmarker
import com.replock.app.RepLockApplication
import com.replock.app.domain.ExerciseCounter
import kotlinx.coroutines.launch
import java.util.concurrent.Executors

enum class ExerciseType(val displayName: String, val rateLabel: String) {
    PUSHUP("Push-up", "1 rep = 1 min"),
    PLANK("Plank", "1 min = 1 min"),
    SQUAT("Squat", "1 rep = 1 min"),
    PULLUP("Pull-up", "1 rep = 1 min")
}

/** One pose-detector result: 2D image landmarks, 3D world landmarks and frame aspect (w / h). */
private class PoseFrame(
    val landmarks: List<NormalizedLandmark>,
    val worldLandmarks: List<Landmark>?,
    val imageAspect: Float
)

private val POSE_CONNECTIONS = listOf(
    11 to 12, 11 to 13, 13 to 15, 12 to 14, 14 to 16,
    11 to 23, 12 to 24, 23 to 24,
    23 to 25, 25 to 27, 24 to 26, 26 to 28
)

@Composable
fun WorkoutScreen(
    onNavigateBack: () -> Unit
) {
    val context = LocalContext.current
    val repository = remember { (context.applicationContext as RepLockApplication).timeBankRepository }
    val coroutineScope = rememberCoroutineScope()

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

    var selectedExercise by remember { mutableStateOf(ExerciseType.PUSHUP) }
    var lensFacing by remember { mutableIntStateOf(CameraSelector.LENS_FACING_FRONT) }
    var landmarks by remember { mutableStateOf<List<NormalizedLandmark>>(emptyList()) }
    var repsCount by remember { mutableIntStateOf(0) }
    var plankSeconds by remember { mutableIntStateOf(0) }
    var sessionEarnedSeconds by remember { mutableLongStateOf(0L) }
    var statusText by remember { mutableStateOf("Loading AI Pose Model...") }
    var formFeedback by remember { mutableStateOf("") }
    var debugStatus by remember { mutableStateOf("") }

    val exerciseCounter = remember { ExerciseCounter(ExerciseType.PUSHUP) }

    LaunchedEffect(selectedExercise) {
        exerciseCounter.reset(selectedExercise)
        repsCount = 0
        plankSeconds = 0
        statusText = "Ready for ${selectedExercise.displayName}"
        debugStatus = exerciseCounter.debugStatus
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
                    lensFacing = lensFacing,
                    onLandmarksDetected = { frame ->
                        landmarks = frame.landmarks
                        val feedback = exerciseCounter.processLandmarks(
                            frame.landmarks,
                            frame.worldLandmarks,
                            frame.imageAspect
                        )
                        debugStatus = exerciseCounter.debugStatus
                        repsCount = feedback.reps
                        plankSeconds = feedback.plankSeconds
                        statusText = feedback.statusText
                        formFeedback = feedback.formFeedback
                        if (feedback.earnedSecondsDelta > 0L) {
                            sessionEarnedSeconds += feedback.earnedSecondsDelta
                            coroutineScope.launch {
                                repository.addEarnedSeconds(feedback.earnedSecondsDelta)
                            }
                        }
                    },
                    onModelReady = { statusText = "Step back so your full body is visible" },
                    onError = { msg -> statusText = msg },
                    modifier = Modifier.fillMaxSize()
                )

                // Live Skeleton Overlay
                PoseSkeletonOverlay(
                    landmarks = landmarks,
                    isFrontCamera = lensFacing == CameraSelector.LENS_FACING_FRONT,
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
                        IconButton(
                            onClick = {
                                lensFacing = if (lensFacing == CameraSelector.LENS_FACING_FRONT) {
                                    CameraSelector.LENS_FACING_BACK
                                } else {
                                    CameraSelector.LENS_FACING_FRONT
                                }
                            }
                        ) {
                            Icon(Icons.Default.Cameraswitch, contentDescription = "Switch Camera", tint = Color.White)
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
                            color = if (debugStatus.endsWith("| OK")) Color(0xFF4ADE80) else Color(0xFFFFD700),
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 14.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(Color.Black.copy(alpha = 0.6f), RoundedCornerShape(50))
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
                        val primaryStat = if (selectedExercise == ExerciseType.PLANK) {
                            "Plank: ${plankSeconds}s"
                        } else {
                            "Reps: $repsCount"
                        }
                        Text(
                            text = "$primaryStat   •   Earned: +${sessionEarnedSeconds / 60}m${sessionEarnedSeconds % 60}s",
                            style = MaterialTheme.typography.titleMedium,
                            color = Color(0xFF4ADE80)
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

@Composable
private fun PoseSkeletonOverlay(
    landmarks: List<NormalizedLandmark>,
    isFrontCamera: Boolean,
    modifier: Modifier = Modifier
) {
    Canvas(modifier = modifier) {
        if (landmarks.size < 29) return@Canvas

        fun point(index: Int): Offset {
            val lm = landmarks[index]
            val x = if (isFrontCamera) (1f - lm.x()) * size.width else lm.x() * size.width
            val y = lm.y() * size.height
            return Offset(x, y)
        }

        for ((startIdx, endIdx) in POSE_CONNECTIONS) {
            val sVis = landmarks[startIdx].visibility().orElse(0f)
            val eVis = landmarks[endIdx].visibility().orElse(0f)
            if (sVis > 0.4f && eVis > 0.4f) {
                drawLine(
                    color = Color(0xFF4ADE80),
                    start = point(startIdx),
                    end = point(endIdx),
                    strokeWidth = 6f
                )
            }
        }

        for (i in 11..28) {
            if (landmarks[i].visibility().orElse(0f) > 0.4f) {
                drawCircle(
                    color = Color.White,
                    radius = 8f,
                    center = point(i)
                )
            }
        }
    }
}

@Composable
private fun PoseCameraPreview(
    lensFacing: Int,
    onLandmarksDetected: (PoseFrame) -> Unit,
    onModelReady: () -> Unit,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainExecutor = remember { ContextCompat.getMainExecutor(context) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    val previewView = remember {
        PreviewView(context).apply {
            keepScreenOn = true
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }

    val poseLandmarker = remember {
        createPoseLandmarker(
            context = context,
            onResult = { frame -> mainExecutor.execute { onLandmarksDetected(frame) } },
            onError = { err -> mainExecutor.execute { onError(err) } }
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

    DisposableEffect(lifecycleOwner, lensFacing, poseLandmarker) {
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

            val selector = CameraSelector.Builder()
                .requireLensFacing(lensFacing)
                .build()

            try {
                provider.unbindAll()
                provider.bindToLifecycle(lifecycleOwner, selector, preview, imageAnalysis)
            } catch (e: Exception) {
                onError("Camera bind failed: ${e.message}")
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
    context: android.content.Context,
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
                val firstWorld = result.worldLandmarks().firstOrNull()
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
