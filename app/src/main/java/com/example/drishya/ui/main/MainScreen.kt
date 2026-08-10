package com.example.drishya.ui.main

import android.content.Context
import android.Manifest
import android.content.pm.PackageManager
import android.location.Location
import android.widget.Toast
import androidx.camera.view.PreviewView
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountBox
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ExitToApp
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.navigation3.runtime.NavKey
import com.example.drishya.core.DrishyaState
import com.example.drishya.data.firebase.FirebaseManager
import com.example.drishya.ui.design.DataRow
import com.example.drishya.ui.design.DrishyaPalette
import com.example.drishya.ui.design.HairlineDivider
import com.example.drishya.ui.design.MetricTile
import com.example.drishya.ui.design.Panel
import com.example.drishya.ui.design.PanelSpacing
import com.example.drishya.ui.design.StatusChip
import com.example.drishya.ui.design.StatusTone
import com.example.drishya.vision.DetectionResult
import com.example.drishya.vision.VisionManager
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

enum class MainTab {
    HUD, OUTDOOR, PROFILE, LOGS, SIMULATOR, MAP
}

@Composable
fun MainScreen(
    visionManager: VisionManager,
    firebaseManager: FirebaseManager,
    onSimulateLocation: (Double, Double) -> Unit,
    onToggleSimulationMode: (Boolean) -> Unit,
    onItemClick: (NavKey) -> Unit,
    onSignOut: () -> Unit,
    onSpeak: (String) -> Unit = {},
    onMapInstalled: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    // Navigation Tab state
    var selectedTab by remember { mutableStateOf(MainTab.HUD) }

    // Dynamic Camera Permission Tracking
    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
        )
    }

    // The live viewfinder surface, held so the camera can be RE-ACQUIRED on resume. While
    // the app is backgrounded the service takes the camera back, which unbinds this
    // preview; without re-acquiring, returning to the app showed a permanently black HUD.
    var previewView by remember { mutableStateOf<PreviewView?>(null) }

    // False until CameraX delivers the first frame. Until then the preview surface is pure
    // black, so we cover it rather than let the app look broken on launch.
    var previewStreaming by remember { mutableStateOf(false) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                hasCameraPermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.CAMERA
                ) == PackageManager.PERMISSION_GRANTED
                previewView?.let { visionManager.startCamera(lifecycleOwner, it) }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    // Telemetry and Vision states
    var activeGoal by remember { mutableStateOf("NONE") }
    var isNavigating by remember { mutableStateOf(false) }
    var currentLatitude by remember { mutableStateOf(0.0) }
    var currentLongitude by remember { mutableStateOf(0.0) }
    var currentAccuracy by remember { mutableStateOf(0f) }
    var currentSpeed by remember { mutableStateOf(0f) }
    var destinationLatitude by remember { mutableStateOf(0.0) }
    var destinationLongitude by remember { mutableStateOf(0.0) }

    var latestOcrText by remember { mutableStateOf("") }
    var latestObstacle by remember { mutableStateOf<DetectionResult?>(null) }
    var latestFaces by remember { mutableStateOf<List<com.example.drishya.vision.FaceSighting>>(emptyList()) }
    var isSimulationActive by remember { mutableStateOf(DrishyaState.isSimulationMode) }
    var totalSteps by remember { mutableStateOf(0) }
    var totalDistanceWalked by remember { mutableStateOf(0f) }
    var currentDirection by remember { mutableStateOf("Facing Forward") }
    var currentInstruction by remember { mutableStateOf("") }
    var indoorX by remember { mutableStateOf(0f) }
    var indoorY by remember { mutableStateOf(0f) }

    val isCloseObstacle = latestObstacle != null && latestObstacle!!.relativeDistance <= 1.5f

    // Session Logs State
    val sessionLogs by firebaseManager.logs.collectAsState()

    // Pulse animation for Active Status Dot
    val infiniteTransition = rememberInfiniteTransition(label = "pulse")
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = 0.3f,
        targetValue = 1.0f,
        animationSpec = infiniteRepeatable(
            animation = tween(1000, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "alpha"
    )

    // Global State polling loop
    LaunchedEffect(Unit) {
        while (true) {
            activeGoal = DrishyaState.activeGoal
            isNavigating = DrishyaState.isNavigating
            currentLatitude = DrishyaState.currentLatitude
            currentLongitude = DrishyaState.currentLongitude
            currentAccuracy = DrishyaState.currentAccuracy
            currentSpeed = DrishyaState.currentSpeed
            destinationLatitude = DrishyaState.destinationLatitude
            destinationLongitude = DrishyaState.destinationLongitude
            totalSteps = DrishyaState.totalSteps
            totalDistanceWalked = DrishyaState.totalDistanceMeters
            currentDirection = DrishyaState.currentDirection
            currentInstruction = DrishyaState.currentInstruction
            indoorX = DrishyaState.indoorX
            indoorY = DrishyaState.indoorY

            latestOcrText = visionManager.getLatestOcrText()
            latestObstacle = visionManager.getLatestObstacle()
            latestFaces = visionManager.getLatestFaces()
            isSimulationActive = DrishyaState.isSimulationMode
            delay(250)
        }
    }

    // GPS Simulation Stepper
    LaunchedEffect(isSimulationActive, isNavigating, destinationLatitude, destinationLongitude) {
        if (!isSimulationActive) return@LaunchedEffect

        while (true) {
            if (isNavigating && destinationLatitude != 0.0 && destinationLongitude != 0.0) {
                val currLat = DrishyaState.currentLatitude
                val currLng = DrishyaState.currentLongitude

                val startLat = if (currLat == 0.0) 37.7749 else currLat
                val startLng = if (currLng == 0.0) -122.4194 else currLng

                val destLat = destinationLatitude
                val destLng = destinationLongitude

                val results = FloatArray(1)
                Location.distanceBetween(startLat, startLng, destLat, destLng, results)
                val distance = results[0]

                if (distance > 5.0f) {
                    val stepFraction = (3.0f / distance).coerceAtMost(1.0f)
                    val newLat = startLat + (destLat - startLat) * stepFraction
                    val newLng = startLng + (destLng - startLng) * stepFraction

                    DrishyaState.updateLocation(newLat, newLng, 2.5f, 1.1f)
                    onSimulateLocation(newLat, newLng)
                } else {
                    onSimulateLocation(startLat, startLng)
                }
            }
            delay(3000)
        }
    }

    // Periodic obstacle/text simulation logic (triggers logs as well)
    LaunchedEffect(isSimulationActive) {
        if (!isSimulationActive) {
            visionManager.setMockObstacle(null)
            visionManager.setMockOcrText("")
            return@LaunchedEffect
        }

        val simulatedTexts = listOf(
            "RESTROOM",
            "EMERGENCY EXIT ONLY",
            "DANGER - WET FLOOR",
            "STAIRS UP TO FLOOR 2",
            "ROOM 101"
        )

        val obstacles = listOf(
            DetectionResult("chair", 0.90f, 1.2f),
            DetectionResult("door", 0.85f, 1.4f),
            DetectionResult("person", 0.95f, 0.8f),
            DetectionResult("stairs", 0.88f, 1.3f)
        )

        while (true) {
            if (Math.random() < 0.60) {
                val baseObs = obstacles.random()
                val randomDistance = (0.5f + Math.random().toFloat() * 1.5f)
                val finalObs = DetectionResult(
                    label = baseObs.label,
                    confidence = baseObs.confidence,
                    relativeDistance = (randomDistance * 10).roundToInt() / 10f
                )
                visionManager.setMockObstacle(finalObs)
                
                // Add obstacle logs dynamically
                if (finalObs.relativeDistance <= 1.5f) {
                    firebaseManager.addLog(
                        "OBSTACLE_ALERT",
                        "Simulator generated: ${finalObs.label} detected at ${finalObs.relativeDistance}m"
                    )
                }
            } else {
                visionManager.setMockObstacle(null)
            }

            if (Math.random() < 0.40) {
                val mockText = "SIMULATED: ${simulatedTexts.random()}"
                visionManager.setMockOcrText(mockText)
                firebaseManager.addLog("TEXT_READING", "Simulator read text: \"$mockText\"")
            }

            delay(5000)
        }
    }

    val isLightMode = selectedTab != MainTab.HUD

    val themeBackground = if (isLightMode) Color(0xFFF8FAFC) else Color.Transparent
    val cardBackground = if (isLightMode) Color.White else Color(0x331E1E38)
    val cardBorderColor = if (isLightMode) Color(0xFFE2E8F0) else Color.White.copy(alpha = 0.15f)
    val textPrimary = if (isLightMode) Color(0xFF0F172A) else Color.White
    val textSecondary = if (isLightMode) Color(0xFF64748B) else Color.LightGray
    val accentColor = if (isLightMode) Color(0xFF4F46E5) else Color(0xFF00FFCC)
    val accentSecondary = if (isLightMode) Color(0xFF6366F1) else Color(0xFF00C2FF)

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(if (selectedTab == MainTab.HUD) Color.Black else Color(0xFFF8FAFC))
    ) {
        // Render Camera viewfinder only when on HUD tab to optimize system resources
        if (selectedTab == MainTab.HUD && hasCameraPermission) {
            AndroidView(
                factory = { ctx ->
                    PreviewView(ctx).apply {
                        // PERFORMANCE (SurfaceView) reaches its first frame noticeably sooner
                        // than COMPATIBLE (TextureView), which drops the extra GPU copy on
                        // every frame too. That saved time is time the user is NOT looking at
                        // a black screen. Compose overlays still draw on top of it.
                        implementationMode = PreviewView.ImplementationMode.PERFORMANCE
                        scaleType = PreviewView.ScaleType.FILL_CENTER
                    }.also { view ->
                        previewStreaming = false
                        view.previewStreamState.observe(lifecycleOwner) { state ->
                            previewStreaming = state == PreviewView.StreamState.STREAMING
                        }
                        previewView = view
                        visionManager.startCamera(lifecycleOwner, view)
                    }
                },
                onRelease = {
                    // Leaving the HUD: drop our claim so the service knows it may take the
                    // camera back for background detection.
                    previewView = null
                    previewStreaming = false
                    visionManager.releasePreviewClaim()
                    DrishyaState.onUiCameraReleased?.invoke()
                },
                modifier = Modifier.fillMaxSize()
            )
        } else {
            // Elegant background for settings/profile/logs tabs
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color(0xFFF8FAFC))
            ) {
                Box(
                    modifier = Modifier
                        .size(300.dp)
                        .align(Alignment.BottomEnd)
                        .offset(x = 100.dp, y = 100.dp)
                        .blur(80.dp)
                        .clip(CircleShape)
                        .background(Color(0xFF4F46E5).copy(alpha = 0.05f))
                )
            }
        }

        // NOTE: the old full-screen tap-to-talk interceptor is gone by user request — it
        // fired on every accidental touch. Voice triggers: "Hey Drishya", headset button,
        // or the dedicated mic button below (volume-down long-press as hidden backup).

        // Top Gradient Shader (Only on HUD tab for text contrast over camera preview)
        if (selectedTab == MainTab.HUD) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(180.dp)
                    .align(Alignment.TopCenter)
                    .background(Brush.verticalGradient(listOf(Color(0xEE000000), Color.Transparent)))
            )
        }

        // Main Layout Container
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(16.dp)
                .safeDrawingPadding(),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            // 1. HEADER SECTION (Always Visible)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassmorphicCard(
                    modifier = Modifier.fillMaxWidth(),
                    borderColor = cardBorderColor,
                    backgroundColor = cardBackground
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(accentColor.copy(alpha = pulseAlpha))
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = "Drishya",
                                    fontSize = 16.sp,
                                    color = textPrimary,
                                    fontWeight = FontWeight.Bold
                                )
                            }
                            Text(
                                text = when (selectedTab) {
                                    MainTab.HUD -> if (isSimulationActive) "Simulator mode" else "Vision active"
                                    MainTab.PROFILE -> "Profile & account"
                                    MainTab.LOGS -> "Session history"
                                    MainTab.SIMULATOR -> "Developer simulator"
                                    MainTab.OUTDOOR -> "Outdoor walking"
                                    MainTab.MAP -> "AI floor-plan maps"
                                },
                                fontSize = 11.sp,
                                color = if (isSimulationActive && selectedTab == MainTab.HUD) Color(0xFFFFD60A) else accentColor,
                                fontWeight = FontWeight.SemiBold
                            )
                        }

                        // Target Goal status badge
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .background(
                                    if (isNavigating) {
                                        if (isLightMode) Color(0xFFEEF2F6) else Color(0xFF005577)
                                    } else {
                                        if (isLightMode) Color(0xFFF1F5F9) else Color(0x22FFFFFF)
                                    }
                                )
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Text(
                                text = if (isNavigating) "→ ${activeGoal.replace('_', ' ').lowercase()}" else "Idle",
                                fontSize = 11.sp,
                                color = if (isNavigating) accentSecondary else textSecondary,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                // Flash Alert Banner for Close Hazards
                AnimatedVisibility(
                    visible = isCloseObstacle && selectedTab == MainTab.HUD,
                    enter = fadeIn() + slideInVertically(),
                    exit = fadeOut() + slideOutVertically()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0xCCFF3B30))
                            .border(1.dp, Color(0xFFFF3B30), RoundedCornerShape(12.dp))
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Default.Warning,
                            contentDescription = "Warning",
                            tint = Color.White,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Text(
                            text = "${latestObstacle?.label?.replaceFirstChar { it.uppercase() }} ahead — ${latestObstacle?.relativeDistance} m",
                            color = Color.White,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp
                        )
                    }
                }
            }

            // 2. MIDDLE VIEWPORT (Dynamic Tab Content)
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 12.dp)
            ) {
                when (selectedTab) {
                    MainTab.HUD -> RenderHudTab(
                        currentLatitude = currentLatitude,
                        currentLongitude = currentLongitude,
                        currentAccuracy = currentAccuracy,
                        currentSpeed = currentSpeed,
                        totalSteps = totalSteps,
                        totalDistanceWalked = totalDistanceWalked,
                        currentDirection = currentDirection,
                        latestObstacle = latestObstacle,
                        latestFaces = latestFaces,
                        latestOcrText = latestOcrText,
                        isCloseObstacle = isCloseObstacle,
                        isNavigating = isNavigating,
                        activeGoal = activeGoal,
                        currentInstruction = currentInstruction,
                        indoorX = indoorX,
                        indoorY = indoorY
                    )
                    MainTab.PROFILE -> RenderProfileTab(
                        firebaseManager = firebaseManager,
                        visionManager = visionManager,
                        onSpeak = onSpeak,
                        onSignOut = onSignOut,
                        context = context,
                        scope = scope,
                        isLightMode = isLightMode,
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                        accentColor = accentColor,
                        accentSecondary = accentSecondary,
                        cardBackground = cardBackground,
                        cardBorderColor = cardBorderColor
                    )
                    MainTab.LOGS -> RenderLogsTab(
                        sessionLogs = sessionLogs,
                        isLightMode = isLightMode,
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                        accentColor = accentColor,
                        cardBackground = cardBackground,
                        cardBorderColor = cardBorderColor
                    )
                    MainTab.SIMULATOR -> RenderSimulatorTab(
                        isSimulationActive = isSimulationActive,
                        destinationLatitude = destinationLatitude,
                        destinationLongitude = destinationLongitude,
                        onSimulateLocation = onSimulateLocation,
                        visionManager = visionManager,
                        firebaseManager = firebaseManager,
                        onToggleSimulationMode = onToggleSimulationMode,
                        isLightMode = isLightMode,
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                        accentColor = accentColor,
                        accentSecondary = accentSecondary,
                        cardBackground = cardBackground,
                        cardBorderColor = cardBorderColor
                    )
                    MainTab.OUTDOOR -> com.example.drishya.ui.outdoor.OutdoorNavScreen(
                        onSpeak = onSpeak,
                        modifier = Modifier.fillMaxSize()
                    )
                    MainTab.MAP -> com.example.drishya.ui.map.RenderMapTab(
                        onSpeak = onSpeak,
                        onMapInstalled = onMapInstalled,
                        isLightMode = isLightMode,
                        textPrimary = textPrimary,
                        textSecondary = textSecondary,
                        accentColor = accentColor,
                        cardBackground = cardBackground,
                        cardBorderColor = cardBorderColor
                    )
                }
            }

            // 3. BOTTOM UTILITY & FLOATING BOTTOM BAR
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                // Voice trigger (HUD tab only). Exactly three ways to talk to Drishya:
                // the wake word, a headset button, and THIS mic button — full-screen
                // tap-to-talk stays removed (it fired on accidental touches).
                if (selectedTab == MainTab.HUD) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 4.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(72.dp)
                                .clip(CircleShape)
                                .background(
                                    Brush.radialGradient(
                                        listOf(Color(0xFF0E2B26), Color(0xF2081714))
                                    )
                                )
                                .border(2.dp, Color(0xFF00FFCC).copy(alpha = pulseAlpha), CircleShape)
                                .clickable {
                                    // Voice lives in the foreground service; this just
                                    // forwards the trigger (same path as the headset button).
                                    val serviceCapture = DrishyaState.onVoiceCaptureRequested
                                    if (serviceCapture != null) {
                                        serviceCapture.invoke()
                                    } else {
                                        Toast.makeText(
                                            context,
                                            "Voice service is starting — try again in a moment.",
                                            Toast.LENGTH_SHORT
                                        ).show()
                                    }
                                },
                            contentAlignment = Alignment.Center
                        ) {
                            Text(text = "🎤", fontSize = 28.sp)
                        }
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "Tap mic  ·  say \"Hey Drishya\"  ·  headset button",
                            color = Color(0xFF9BB5B0),
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }

                // Custom Futuristic Bottom Navigation Bar
                GlassmorphicCard(
                    modifier = Modifier.fillMaxWidth(),
                    borderColor = if (isLightMode) Color(0xFFE2E8F0) else Color(0x33FFFFFF),
                    backgroundColor = if (isLightMode) Color.White else Color(0xCC0A0A16)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        TabButton(
                            label = "VISION",
                            iconSymbol = "👁️",
                            isActive = selectedTab == MainTab.HUD,
                            isLightMode = isLightMode,
                            modifier = Modifier.weight(1f),
                            onClick = { selectedTab = MainTab.HUD }
                        )
                        TabButton(
                            label = "WALK",
                            iconSymbol = "🧭",
                            isActive = selectedTab == MainTab.OUTDOOR,
                            isLightMode = isLightMode,
                            modifier = Modifier.weight(1f),
                            onClick = { selectedTab = MainTab.OUTDOOR }
                        )
                        TabButton(
                            label = "LOGS",
                            iconSymbol = "📜",
                            isActive = selectedTab == MainTab.LOGS,
                            isLightMode = isLightMode,
                            modifier = Modifier.weight(1f),
                            onClick = { selectedTab = MainTab.LOGS }
                        )
                        TabButton(
                            label = "PROFILE",
                            iconSymbol = "👤",
                            isActive = selectedTab == MainTab.PROFILE,
                            isLightMode = isLightMode,
                            modifier = Modifier.weight(1f),
                            onClick = { selectedTab = MainTab.PROFILE }
                        )
                        TabButton(
                            label = "SIM",
                            iconSymbol = "⚙️",
                            isActive = selectedTab == MainTab.SIMULATOR,
                            isLightMode = isLightMode,
                            modifier = Modifier.weight(1f),
                            onClick = { selectedTab = MainTab.SIMULATOR }
                        )
                        TabButton(
                            label = "MAP",
                            iconSymbol = "🗺️",
                            isActive = selectedTab == MainTab.MAP,
                            isLightMode = isLightMode,
                            modifier = Modifier.weight(1f),
                            onClick = { selectedTab = MainTab.MAP }
                        )
                    }
                }
            }
        }

        // Camera warm-up curtain. Drawn LAST so it covers the HUD's own overlays — white
        // telemetry text over a light backdrop would be unreadable. Opening the camera
        // takes a moment on any phone; the honest fix is to say so, not to show the user
        // an unexplained black screen and hope they wait.
        if (selectedTab == MainTab.HUD && hasCameraPermission && !previewStreaming) {
            CameraWarmUp()
        }
    }
}

/**
 * Continues the launch splash (same off-white) until the viewfinder has a real frame, so
 * the app never flashes black between the splash and the camera.
 */
@Composable
private fun CameraWarmUp() {
    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFFF8FAFC)),
        contentAlignment = Alignment.Center
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(
                color = Color(0xFF4F46E5),
                strokeWidth = 3.dp,
                modifier = Modifier.size(36.dp)
            )
            Spacer(modifier = Modifier.height(16.dp))
            Text(
                text = "Starting camera",
                color = Color(0xFF0F172A),
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Voice commands already work — say \"Hey Drishya\"",
                color = Color(0xFF64748B),
                fontSize = 12.sp
            )
        }
    }
}

// ---------------- HUD TAB VIEW ----------------
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RenderHudTab(
    currentLatitude: Double,
    currentLongitude: Double,
    currentAccuracy: Float,
    currentSpeed: Float,
    totalSteps: Int,
    totalDistanceWalked: Float,
    currentDirection: String,
    latestObstacle: DetectionResult?,
    latestFaces: List<com.example.drishya.vision.FaceSighting>,
    latestOcrText: String,
    isCloseObstacle: Boolean,
    isNavigating: Boolean,
    activeGoal: String,
    currentInstruction: String,
    indoorX: Float,
    indoorY: Float
) {
    // Modern minimal HUD: the camera view IS the page. Only two floating layers —
    // the spoken instruction at the top (only while relevant) and a slim environment
    // strip at the bottom. The old paired TELEMETRY/SCANNER cards buried the camera
    // under developer data; that detail now lives in the Simulator tab.
    Column(modifier = Modifier.fillMaxSize()) {
        if (isNavigating) {
            GlassmorphicCard(
                modifier = Modifier.fillMaxWidth(),
                backgroundColor = Color(0xD9081F1C),
                borderColor = Color(0xFF00FFCC).copy(alpha = 0.35f)
            ) {
                Text(
                    text = "Navigating to ${activeGoal.replace('_', ' ').lowercase()}",
                    fontSize = 12.sp,
                    color = Color(0xFF6EE7D8),
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = currentInstruction.ifBlank { "Planning route…" },
                    fontSize = 20.sp,
                    color = Color.White,
                    fontWeight = FontWeight.Bold,
                    lineHeight = 26.sp
                )
                Spacer(modifier = Modifier.height(10.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    HudStatChip(label = "steps", value = totalSteps.toString())
                    HudStatChip(label = "walked", value = "%.0f m".format(totalDistanceWalked))
                    HudStatChip(label = "position", value = "%.1f, %.1f".format(indoorX, indoorY))
                }
            }
        } else if (currentInstruction.startsWith("Arrived")) {
            GlassmorphicCard(
                modifier = Modifier.fillMaxWidth(),
                backgroundColor = Color(0xD9081F1C),
                borderColor = Color(0xFF00FFCC).copy(alpha = 0.35f)
            ) {
                Text(
                    text = currentInstruction,
                    fontSize = 18.sp,
                    color = Color.White,
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        Spacer(modifier = Modifier.weight(1f))

        // Environment strip: rows appear only when there is something to report.
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val namedFaces = latestFaces.filter { it.name != null }
            if (namedFaces.isNotEmpty()) {
                EnvironmentPill(
                    text = namedFaces.joinToString("  ·  ") {
                        "${it.name}  ~%.0f m".format(it.distanceM)
                    },
                    tint = Color(0xFF34D399)
                )
            }
            if (latestObstacle != null) {
                EnvironmentPill(
                    text = "${latestObstacle.label.replaceFirstChar { it.uppercase() }}  ·  %.1f m ahead  ·  %d%%"
                        .format(latestObstacle.relativeDistance, (latestObstacle.confidence * 100).roundToInt()),
                    tint = if (isCloseObstacle) Color(0xFFFF453A) else Color(0xFFFFD60A)
                )
            }
            if (latestOcrText.isNotBlank()) {
                EnvironmentPill(text = latestOcrText, tint = Color(0xFF00C2FF))
            }

            // Telemetry panel: the full sensor picture in one calm two-column card
            // (GPS fix, motion and dead-reckoning), instead of the old pair of bulky
            // scrollable cards that hid the camera.
            GlassmorphicCard(
                modifier = Modifier.fillMaxWidth(),
                backgroundColor = Color(0xC70A1210),
                borderColor = Color.White.copy(alpha = 0.12f)
            ) {
                Text(
                    text = "Telemetry",
                    fontSize = 11.sp,
                    color = Color(0xFF6EE7D8),
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 0.5.sp
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TelemetryCell(
                        label = "Latitude",
                        value = "%.6f".format(currentLatitude),
                        modifier = Modifier.weight(1f)
                    )
                    TelemetryCell(
                        label = "Longitude",
                        value = "%.6f".format(currentLongitude),
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TelemetryCell(
                        label = "GPS accuracy",
                        value = "±%.1f m".format(currentAccuracy),
                        modifier = Modifier.weight(1f)
                    )
                    TelemetryCell(
                        label = "Speed",
                        value = "%.1f m/s".format(currentSpeed),
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TelemetryCell(
                        label = "Steps",
                        value = totalSteps.toString(),
                        valueColor = Color(0xFF00FFCC),
                        modifier = Modifier.weight(1f)
                    )
                    TelemetryCell(
                        label = "Distance walked",
                        value = "%.1f m".format(totalDistanceWalked),
                        valueColor = Color(0xFF00FFCC),
                        modifier = Modifier.weight(1f)
                    )
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    TelemetryCell(
                        label = "Heading",
                        value = currentDirection.removePrefix("Facing "),
                        modifier = Modifier.weight(1f)
                    )
                    TelemetryCell(
                        label = "Indoor position",
                        value = "%.1f, %.1f".format(indoorX, indoorY),
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}

/** One labeled value in the telemetry grid — quiet label above, clear value below. */
@Composable
fun TelemetryCell(
    label: String,
    value: String,
    valueColor: Color = Color.White,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(text = label, fontSize = 9.sp, color = Color(0xFF8FA8A3))
        Text(
            text = value,
            fontSize = 13.sp,
            color = valueColor,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

/** Slim translucent status row floating over the camera (obstacle, recognized text). */
@Composable
fun EnvironmentPill(text: String, tint: Color) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(Color(0xB3000000))
            .border(1.dp, tint.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(8.dp)
                .clip(CircleShape)
                .background(tint)
        )
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = text,
            fontSize = 13.sp,
            color = Color.White,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}


@Composable
fun HudStatChip(label: String, value: String) {
    Row(
        modifier = Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(Color(0x33FFFFFF))
            .padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(text = value, fontSize = 11.sp, color = Color.White, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.width(4.dp))
        Text(text = label, fontSize = 10.sp, color = Color(0xFF9BB5B0))
    }
}

@Composable
fun RenderProfileTab(
    firebaseManager: FirebaseManager,
    visionManager: VisionManager,
    onSpeak: (String) -> Unit,
    onSignOut: () -> Unit,
    context: Context,
    scope: kotlinx.coroutines.CoroutineScope,
    isLightMode: Boolean,
    textPrimary: Color,
    textSecondary: Color,
    accentColor: Color,
    accentSecondary: Color,
    cardBackground: Color,
    cardBorderColor: Color
) {
    var isSyncing by remember { mutableStateOf(false) }

    val palette = DrishyaPalette(
        isLight = isLightMode,
        textPrimary = textPrimary,
        textSecondary = textSecondary,
        accent = accentColor,
        accentSecondary = accentSecondary,
        cardBackground = cardBackground,
        cardBorder = cardBorderColor
    )

    LaunchedEffect(Unit) {
        firebaseManager.fetchUserProfile()
    }

    val allLogs = firebaseManager.logs.collectAsState().value
    val unsyncedCount = allLogs.count { !it.isSynced }
    val syncedCount = allLogs.size - unsyncedCount

    val isGuest = firebaseManager.isGuestUser
    val displayName = when {
        isGuest -> "Guest session"
        !firebaseManager.currentUserName.isNullOrBlank() -> firebaseManager.currentUserName!!
        else -> "Drishya user"
    }
    val identitySubtitle = when {
        isGuest -> "Signed in without an account"
        !firebaseManager.currentUserEmail.isNullOrBlank() -> firebaseManager.currentUserEmail!!
        !firebaseManager.currentUserPhone.isNullOrBlank() -> firebaseManager.currentUserPhone!!
        else -> "No contact on file"
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(PanelSpacing)
    ) {
        // ── Identity ──
        // Who is signed in, and the two facts that change what the app will do: whether
        // this is a real account, and whether the email is verified.
        Panel(palette = palette, modifier = Modifier.fillMaxWidth()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(CircleShape)
                        .background(accentColor.copy(alpha = 0.12f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = Icons.Filled.Person,
                        contentDescription = null,
                        tint = accentColor,
                        modifier = Modifier.size(26.dp)
                    )
                }
                Spacer(modifier = Modifier.width(14.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = displayName,
                        color = textPrimary,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.Bold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(modifier = Modifier.height(3.dp))
                    Text(
                        text = identitySubtitle,
                        color = textSecondary,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                StatusChip(
                    text = if (isGuest) "GUEST" else "REGISTERED",
                    tone = if (isGuest) StatusTone.NEUTRAL else StatusTone.ACCENT,
                    palette = palette,
                    icon = if (isGuest) null else Icons.Filled.CheckCircle
                )
                if (!isGuest) {
                    StatusChip(
                        text = if (firebaseManager.isEmailVerified) "EMAIL VERIFIED" else "EMAIL UNVERIFIED",
                        tone = if (firebaseManager.isEmailVerified) StatusTone.POSITIVE else StatusTone.WARNING,
                        palette = palette,
                        icon = if (firebaseManager.isEmailVerified) Icons.Filled.CheckCircle else Icons.Filled.Warning
                    )
                }
            }
        }

        // ── Account details ──
        Panel(
            palette = palette,
            modifier = Modifier.fillMaxWidth(),
            icon = Icons.Filled.AccountBox,
            title = "Account details",
            subtitle = "Identity this device is signed in with"
        ) {
            if (isGuest) {
                DataRow(palette, "Session type", "Guest session")
                DataRow(palette, "Access level", "Standard map navigation", divider = false)
            } else {
                DataRow(palette, "Full name", firebaseManager.currentUserName ?: "—")
                DataRow(palette, "Phone number", firebaseManager.currentUserPhone ?: "—")
                DataRow(palette, "Email address", firebaseManager.currentUserEmail ?: "—")
                // Machine identifier: monospaced so it can be read out or compared character
                // by character against a Firestore console entry.
                DataRow(
                    palette = palette,
                    label = "Account UID",
                    value = firebaseManager.currentUserUid ?: "—",
                    mono = true,
                    divider = false
                )
            }
        }

        // FACE RECOGNITION — people Drishya announces by name
        com.example.drishya.ui.people.PeopleSection(
            visionManager = visionManager,
            onSpeak = onSpeak,
            isLightMode = isLightMode,
            textPrimary = textPrimary,
            textSecondary = textSecondary,
            accentColor = accentColor,
            cardBackground = cardBackground,
            cardBorderColor = cardBorderColor
        )

        // ── Cloud synchronization ──
        Panel(
            palette = palette,
            modifier = Modifier.fillMaxWidth(),
            icon = Icons.Filled.Share,
            title = "Cloud synchronization",
            subtitle = "Session events are buffered on this device, then pushed to history.",
            trailing = {
                StatusChip(
                    text = if (firebaseManager.isFirebaseLive) "LIVE" else "OFFLINE",
                    tone = if (firebaseManager.isFirebaseLive) StatusTone.POSITIVE else StatusTone.WARNING,
                    palette = palette
                )
            }
        ) {
            // The two numbers that decide whether the sync button is worth pressing.
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                MetricTile(
                    value = unsyncedCount.toString(),
                    label = "PENDING",
                    palette = palette,
                    tone = if (unsyncedCount > 0) StatusTone.WARNING else StatusTone.NEUTRAL,
                    modifier = Modifier.weight(1f)
                )
                MetricTile(
                    value = syncedCount.toString(),
                    label = "SYNCED",
                    palette = palette,
                    modifier = Modifier.weight(1f)
                )
            }
            Spacer(modifier = Modifier.height(14.dp))
            HairlineDivider(palette)
            DataRow(
                palette = palette,
                label = "Backend",
                value = if (firebaseManager.isFirebaseLive) "Google Cloud Firestore" else "Offline mock store",
                divider = false
            )
            Spacer(modifier = Modifier.height(12.dp))
            Button(
                onClick = {
                    isSyncing = true
                    scope.launch {
                        delay(1200) // Visual syncing buffer delay
                        firebaseManager.syncLogsToCloud { success, message ->
                            isSyncing = false
                            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
                        }
                    }
                },
                enabled = unsyncedCount > 0 && !isSyncing,
                colors = ButtonDefaults.buttonColors(
                    containerColor = accentColor,
                    disabledContainerColor = if (isLightMode) Color(0xFFE2E8F0) else Color(0x3300FFCC)
                ),
                shape = RoundedCornerShape(10.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp)
            ) {
                if (isSyncing) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(16.dp),
                        color = palette.onAccent,
                        strokeWidth = 2.dp
                    )
                } else {
                    // A disabled button with a fixed label hid WHY it was disabled.
                    Text(
                        text = if (unsyncedCount > 0) "SYNC $unsyncedCount TO CLOUD" else "NOTHING TO SYNC",
                        color = if (unsyncedCount > 0) palette.onAccent else textSecondary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 12.sp,
                        letterSpacing = 0.6.sp
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        // ── Session exit ──
        // Destructive-adjacent, so it reads as an outlined danger action rather than
        // competing with the accent-filled primary actions above it.
        val signOutRed = if (isLightMode) Color(0xFFB91C1C) else Color(0xFFFF453A)
        Button(
            onClick = onSignOut,
            colors = ButtonDefaults.buttonColors(containerColor = Color.Transparent),
            border = BorderStroke(1.dp, signOutRed.copy(alpha = 0.45f)),
            shape = RoundedCornerShape(10.dp),
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.ExitToApp,
                contentDescription = null,
                tint = signOutRed,
                modifier = Modifier.size(16.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "SIGN OUT",
                color = signOutRed,
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                letterSpacing = 0.6.sp
            )
        }

        Spacer(modifier = Modifier.height(8.dp))
    }
}

// ---------------- HISTORY LOGS TAB VIEW ----------------
@Composable
fun RenderLogsTab(
    sessionLogs: List<com.example.drishya.data.firebase.SessionLog>,
    isLightMode: Boolean,
    textPrimary: Color,
    textSecondary: Color,
    accentColor: Color,
    cardBackground: Color,
    cardBorderColor: Color
) {
    GlassmorphicCard(
        modifier = Modifier.fillMaxSize(),
        borderColor = cardBorderColor,
        backgroundColor = cardBackground
    ) {
        Text(
            text = "📜 SESSION TELEMETRY HISTORY",
            fontSize = 13.sp,
            color = accentColor,
            fontWeight = FontWeight.Bold,
            modifier = Modifier.padding(bottom = 12.dp)
        )

        if (sessionLogs.isEmpty()) {
            Box(
                modifier = Modifier.fillMaxSize(),
                contentAlignment = Alignment.Center
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(
                        text = "No Session Logs Found",
                        color = textPrimary,
                        fontWeight = FontWeight.Bold,
                        fontSize = 14.sp
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "Trigger simulator hazards or navigate in HUD to collect telemetry data.",
                        color = textSecondary,
                        fontSize = 11.sp,
                        textAlign = TextAlign.Center,
                        modifier = Modifier.padding(horizontal = 24.dp)
                    )
                }
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(sessionLogs, key = { it.id }) { logItem ->
                    LogItemRow(
                        logItem = logItem,
                        isLightMode = isLightMode,
                        textPrimary = textPrimary,
                        textSecondary = textSecondary
                    )
                }
            }
        }
    }
}

// ---------------- SIMULATOR TAB VIEW ----------------
@Composable
fun RenderSimulatorTab(
    isSimulationActive: Boolean,
    destinationLatitude: Double,
    destinationLongitude: Double,
    onSimulateLocation: (Double, Double) -> Unit,
    visionManager: VisionManager,
    firebaseManager: FirebaseManager,
    onToggleSimulationMode: (Boolean) -> Unit,
    isLightMode: Boolean,
    textPrimary: Color,
    textSecondary: Color,
    accentColor: Color,
    accentSecondary: Color,
    cardBackground: Color,
    cardBorderColor: Color
) {
    val context = LocalContext.current

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // SIMULATOR POWER CARD
        GlassmorphicCard(
            modifier = Modifier.fillMaxWidth(),
            borderColor = cardBorderColor,
            backgroundColor = cardBackground
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text(
                        text = "Developer Simulator Engine",
                        fontWeight = FontWeight.Bold,
                        color = textPrimary,
                        fontSize = 14.sp
                    )
                    Text(
                        text = "Generate dummy GPS path & camera logs",
                        color = textSecondary,
                        fontSize = 11.sp
                    )
                }

                Switch(
                    checked = isSimulationActive,
                    onCheckedChange = { checked ->
                        DrishyaState.setSimulationMode(checked)
                        visionManager.setSimulationMode(checked)
                        onToggleSimulationMode(checked)
                        if (!checked) {
                            visionManager.setMockObstacle(null)
                            visionManager.setMockOcrText("")
                        }
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = accentColor,
                        checkedTrackColor = accentColor.copy(alpha = 0.5f)
                    )
                )
            }
        }

        if (isSimulationActive) {
            // STEP CONTROLS
            GlassmorphicCard(
                modifier = Modifier.fillMaxWidth(),
                borderColor = cardBorderColor,
                backgroundColor = cardBackground
            ) {
                Text(
                    text = "🗺️ GPS TRACK SIMULATOR",
                    fontSize = 12.sp,
                    color = accentSecondary,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(12.dp))
                
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            simulateStep(destinationLatitude, destinationLongitude, onSimulateLocation)
                            firebaseManager.addLog("GPS_SIMULATION", "Manual step taken: +3m towards target.")
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = accentSecondary),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = "Step",
                            tint = Color.White,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Step 3m",
                            fontSize = 11.sp,
                            color = Color.White,
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Button(
                        onClick = {
                            DrishyaState.updateLocation(37.7749, -122.4194, 2.0f, 0.0f)
                            onSimulateLocation(37.7749, -122.4194)
                            firebaseManager.addLog("GPS_SIMULATION", "Coordinates reset to default reference (San Francisco).")
                            Toast.makeText(context, "Location Reset", Toast.LENGTH_SHORT).show()
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isLightMode) Color(0xFFF1F5F9) else Color(0x33FFFFFF)
                        ),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text("Reset Location", fontSize = 11.sp, color = textPrimary)
                    }
                }
            }

            // HAZARD INJECTOR CARD
            GlassmorphicCard(
                modifier = Modifier.fillMaxWidth(),
                borderColor = cardBorderColor,
                backgroundColor = cardBackground
            ) {
                Text(
                    text = "⚠️ TELEMETRY INJECTOR",
                    fontSize = 12.sp,
                    color = accentColor,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.height(12.dp))
                
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Button(
                        onClick = {
                            val obsList = listOf("chair", "stairs", "door", "person", "vehicle")
                            val obs = DetectionResult(obsList.random(), 0.92f, 1.1f)
                            visionManager.setMockObstacle(obs)
                            firebaseManager.addLog("OBSTACLE_ALERT", "Mock obstacle injected: ${obs.label} at ${obs.relativeDistance}m")
                            Toast.makeText(context, "Injected Obstacle: ${obs.label}", Toast.LENGTH_SHORT).show()
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isLightMode) Color(0xFFFEE2E2) else Color(0x11AF52DE)
                        ),
                        border = BorderStroke(1.dp, if (isLightMode) Color(0xFFEF4444) else Color(0xFFAF52DE)),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "Inject Obstacle",
                            fontSize = 11.sp,
                            color = if (isLightMode) Color(0xFFB91C1C) else Color(0xFFAF52DE),
                            fontWeight = FontWeight.Bold
                        )
                    }

                    Button(
                        onClick = {
                            val list = listOf("RESTROOM", "CAUTION: STAIRS AHEAD", "EMERGENCY EXIT", "CAUTION: WET FLOOR")
                            val txt = "MOCK: ${list.random()}"
                            visionManager.setMockOcrText(txt)
                            firebaseManager.addLog("TEXT_READING", "Mock OCR injected: \"$txt\"")
                            Toast.makeText(context, "Injected OCR: $txt", Toast.LENGTH_SHORT).show()
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = if (isLightMode) Color(0xFFEDE9FE) else Color(0x1100FFCC)
                        ),
                        border = BorderStroke(1.dp, if (isLightMode) Color(0xFF8B5CF6) else Color(0xFF00FFCC)),
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Text(
                            text = "Inject OCR",
                            fontSize = 11.sp,
                            color = if (isLightMode) Color(0xFF6D28D9) else Color(0xFF00FFCC),
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Enable Simulator Switch to customize testing paths and inject obstacle alerts.",
                    color = textSecondary,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center
                )
            }
        }
    }
}

// ---------------- LOG ITEM TIMELINE ROW ----------------
@Composable
fun LogItemRow(
    logItem: com.example.drishya.data.firebase.SessionLog,
    isLightMode: Boolean,
    textPrimary: Color,
    textSecondary: Color
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(if (isLightMode) Color(0xFFF1F5F9) else Color(0x22FFFFFF))
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = logItem.timestamp,
                    fontSize = 10.sp,
                    color = textSecondary,
                    fontWeight = FontWeight.Bold
                )
                Spacer(modifier = Modifier.width(8.dp))
                
                val (tagColor, bgColor) = when (logItem.type) {
                    "OBSTACLE_ALERT" -> Pair(Color(0xFFEF4444), if (isLightMode) Color(0xFFFEE2E2) else Color(0x33FF453A))
                    "VOICE_COMMAND" -> Pair(Color(0xFF3B82F6), if (isLightMode) Color(0xFFDBEAFE) else Color(0x3300C2FF))
                    "TEXT_READING" -> Pair(Color(0xFF8B5CF6), if (isLightMode) Color(0xFFEDE9FE) else Color(0x33AF52DE))
                    "GPS_SIMULATION" -> Pair(Color(0xFFD97706), if (isLightMode) Color(0xFFFEF3C7) else Color(0x33FFD60A))
                    else -> Pair(Color(0xFF10B981), if (isLightMode) Color(0xFFD1FAE5) else Color(0x3300FFCC))
                }

                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(4.dp))
                        .background(bgColor)
                        .padding(horizontal = 6.dp, vertical = 2.dp)
                ) {
                    Text(
                        text = logItem.type,
                        color = tagColor,
                        fontSize = 8.sp,
                        fontWeight = FontWeight.ExtraBold
                    )
                }
            }
            
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = logItem.description,
                color = textPrimary,
                fontSize = 11.sp,
                fontWeight = FontWeight.Medium
            )
        }

        // Synced status badge
        val badgeBg = if (logItem.isSynced) {
            if (isLightMode) Color(0xFFD1FAE5) else Color(0x2200FFCC)
        } else {
            if (isLightMode) Color(0xFFFEF3C7) else Color(0x22FFD60A)
        }
        val badgeText = if (logItem.isSynced) {
            if (isLightMode) Color(0xFF059669) else Color(0xFF00FFCC)
        } else {
            if (isLightMode) Color(0xFFD97706) else Color(0xFFFFD60A)
        }

        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(4.dp))
                .background(badgeBg)
                .padding(horizontal = 6.dp, vertical = 2.dp)
        ) {
            Text(
                text = if (logItem.isSynced) "Synced" else "Pending",
                color = badgeText,
                fontSize = 8.sp,
                fontWeight = FontWeight.Bold
            )
        }
    }
}

// ---------------- UTILITY REUSABLE WIDGETS ----------------
@Composable
fun TelemetryLabel(
    title: String,
    value: String,
    highlightColor: Color = Color.White
) {
    Column {
        Text(text = title, fontSize = 9.sp, color = Color.Gray)
        Text(
            text = value,
            fontSize = 13.sp,
            color = highlightColor,
            fontWeight = FontWeight.Bold
        )
    }
}

@Composable
fun TabButton(
    label: String,
    iconSymbol: String,
    isActive: Boolean,
    isLightMode: Boolean = false,
    modifier: Modifier = Modifier,
    onClick: () -> Unit
) {
    val activeAccent = if (isLightMode) Color(0xFF4F46E5) else Color(0xFF00FFCC)
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        // The caller gives each tab an equal share of the row. Sizing from the label
        // instead — which is what happened before — meant the widest word decided the
        // layout, and once a sixth tab arrived the row no longer fit the screen.
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .background(if (isActive) activeAccent.copy(alpha = 0.14f) else Color.Transparent)
            .clickable { onClick() }
            .padding(horizontal = 2.dp, vertical = 7.dp)
    ) {
        Text(text = iconSymbol, fontSize = 17.sp)
        Spacer(modifier = Modifier.height(3.dp))
        Text(
            text = label,
            fontSize = 9.sp,
            color = if (isActive) activeAccent else Color.Gray,
            fontWeight = if (isActive) FontWeight.Bold else FontWeight.Normal,
            // A label must never wrap to a second line: that pushes the row taller than
            // its neighbours and the whole bar goes ragged.
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center
        )
    }
}

@Composable
fun GlassmorphicCard(
    modifier: Modifier = Modifier,
    borderColor: Color = Color.White.copy(alpha = 0.15f),
    backgroundColor: Color = Color(0x331E1E38),
    scrollable: Boolean = false,
    content: @Composable ColumnScope.() -> Unit
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = backgroundColor),
        border = BorderStroke(1.dp, borderColor)
    ) {
        val colModifier = if (scrollable) {
            Modifier.padding(16.dp).verticalScroll(rememberScrollState())
        } else {
            Modifier.padding(16.dp)
        }
        Column(
            modifier = colModifier
        ) {
            content()
        }
    }
}

private fun simulateStep(
    destLat: Double,
    destLng: Double,
    onLocationUpdated: (Double, Double) -> Unit
) {
    var currLat = DrishyaState.currentLatitude
    var currLng = DrishyaState.currentLongitude

    if (currLat == 0.0 && currLng == 0.0) {
        currLat = 37.7749
        currLng = -122.4194
    }

    if (destLat == 0.0 && destLng == 0.0) {
        val newLat = currLat + 0.00003
        val newLng = currLng + 0.00003
        DrishyaState.updateLocation(newLat, newLng, 2.5f, 1.1f)
        onLocationUpdated(newLat, newLng)
        return
    }

    val dLat = destLat - currLat
    val dLng = destLng - currLng
    val distance = Math.hypot(dLat, dLng)

    if (distance > 1e-6) {
        val stepRatio = 0.000027 / distance
        val newLat = currLat + dLat * Math.min(1.0, stepRatio)
        val newLng = currLng + dLng * Math.min(1.0, stepRatio)
        DrishyaState.updateLocation(newLat, newLng, 2.5f, 1.1f)
        onLocationUpdated(newLat, newLng)
    } else {
        DrishyaState.updateLocation(destLat, destLng, 1.0f, 0.0f)
        onLocationUpdated(destLat, destLng)
    }
}

