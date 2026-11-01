package com.example.drishya.ui.people

import android.os.Handler
import android.os.Looper
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Face
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.drishya.ui.design.DrishyaPalette
import com.example.drishya.ui.design.EmptyState
import com.example.drishya.ui.design.HairlineDivider
import com.example.drishya.ui.design.Panel
import com.example.drishya.ui.design.StatusChip
import com.example.drishya.ui.design.StatusTone
import com.example.drishya.core.DrishyaState
import com.example.drishya.vision.VisionManager

/**
 * "People" management card (Profile tab): enroll faces Drishya should recognize and
 * announce, list them, remove them. Faceprints stay on this phone only.
 *
 * Enrollment runs on the ACTIVITY's camera pipeline (this screen owns a live preview);
 * the navigation service's pipeline picks the new person up automatically within
 * seconds via the gallery file's timestamp.
 */
@Composable
fun PeopleSection(
    visionManager: VisionManager,
    onSpeak: (String) -> Unit,
    isLightMode: Boolean,
    textPrimary: Color,
    textSecondary: Color,
    accentColor: Color,
    cardBackground: Color,
    cardBorderColor: Color
) {
    var enrolledNames by remember { mutableStateOf(visionManager.faceRecognizer.enrolledNames()) }
    var showEnrollDialog by remember { mutableStateOf(false) }
    var armedDelete by remember { mutableStateOf<String?>(null) }

    val palette = DrishyaPalette(
        isLight = isLightMode,
        textPrimary = textPrimary,
        textSecondary = textSecondary,
        accent = accentColor,
        accentSecondary = accentColor,
        cardBackground = cardBackground,
        cardBorder = cardBorderColor
    )

    Panel(
        palette = palette,
        modifier = Modifier.fillMaxWidth(),
        icon = Icons.Filled.Face,
        title = "Recognized people",
        subtitle = "Enrolled faces are announced by name on approach. Faceprints never " +
            "leave this phone.",
        trailing = {
            StatusChip(
                text = if (enrolledNames.isEmpty()) "NONE" else "${enrolledNames.size} ENROLLED",
                tone = if (enrolledNames.isEmpty()) StatusTone.NEUTRAL else StatusTone.POSITIVE,
                palette = palette
            )
        }
    ) {
        if (enrolledNames.isEmpty()) {
            EmptyState(
                text = "No one is enrolled yet. Drishya will say \"someone I don't recognize\" " +
                    "until you add a person.",
                palette = palette
            )
        } else {
            enrolledNames.forEachIndexed { index, name ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // Initial-avatar: gives each row a fixed anchor so a list of names reads
                    // as a roster rather than as stacked sentences.
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape)
                            .background(accentColor.copy(alpha = 0.12f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = name.take(1).uppercase(),
                            color = accentColor,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Spacer(modifier = Modifier.width(11.dp))
                    Text(
                        text = name,
                        fontSize = 14.sp,
                        color = textPrimary,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f)
                    )
                    // Two-tap delete: first tap arms, second tap confirms (same pattern
                    // as the map library, so the interaction is consistent app-wide).
                    val armed = armedDelete == name
                    val dangerRed = palette.toneColor(StatusTone.DANGER)
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(7.dp))
                            .background(if (armed) dangerRed else Color.Transparent)
                            .border(
                                1.dp,
                                if (armed) dangerRed else cardBorderColor,
                                RoundedCornerShape(7.dp)
                            )
                            .clickable {
                                if (armed) {
                                    visionManager.faceRecognizer.removePerson(name)
                                    enrolledNames = visionManager.faceRecognizer.enrolledNames()
                                    armedDelete = null
                                    onSpeak("$name removed.")
                                } else {
                                    armedDelete = name
                                }
                            }
                            .padding(horizontal = 11.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = if (armed) "CONFIRM" else "REMOVE",
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.5.sp,
                            color = if (armed) Color.White else textSecondary
                        )
                    }
                }
                if (index < enrolledNames.lastIndex) HairlineDivider(palette)
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
        Button(
            onClick = { showEnrollDialog = true },
            modifier = Modifier
                .fillMaxWidth()
                .height(46.dp),
            colors = ButtonDefaults.buttonColors(containerColor = accentColor),
            shape = RoundedCornerShape(10.dp)
        ) {
            Icon(
                imageVector = Icons.Filled.Add,
                contentDescription = null,
                tint = palette.onAccent,
                modifier = Modifier.size(17.dp)
            )
            Spacer(modifier = Modifier.width(8.dp))
            Text(
                text = "ENROLL A PERSON",
                fontWeight = FontWeight.Bold,
                fontSize = 12.sp,
                letterSpacing = 0.6.sp,
                color = palette.onAccent
            )
        }
    }

    if (showEnrollDialog) {
        EnrollPersonDialog(
            visionManager = visionManager,
            onSpeak = onSpeak,
            onDone = { savedName ->
                showEnrollDialog = false
                if (savedName != null) {
                    enrolledNames = visionManager.faceRecognizer.enrolledNames()
                }
            }
        )
    }
}

/**
 * Full-screen enrollment flow: live preview → capture 3 face shots → name → save.
 * Spoken feedback at every step so a blind user can run it solo if they want to
 * enroll someone standing in front of them.
 */
@Composable
private fun EnrollPersonDialog(
    visionManager: VisionManager,
    onSpeak: (String) -> Unit,
    onDone: (String?) -> Unit
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val captured = remember { mutableStateListOf<FloatArray>() }
    var status by remember { mutableStateOf("Point the camera at the person's face, about half a meter away.") }
    var capturing by remember { mutableStateOf(false) }
    var personName by remember { mutableStateOf("") }

    // Cancelled or finished: never leave a dangling capture request behind.
    DisposableEffect(Unit) {
        onDispose { visionManager.faceRecognizer.enrollmentCapture = null }
    }

    Dialog(
        onDismissRequest = { onDone(null) },
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(Color(0xF20A0F0E))
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(
                text = "Enroll a person",
                fontSize = 18.sp,
                color = Color.White,
                fontWeight = FontWeight.Bold
            )
            Spacer(modifier = Modifier.height(12.dp))

            // Live camera preview (rebinds the activity camera to this dialog).
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .weight(1f)
                    .clip(RoundedCornerShape(16.dp))
                    .border(2.dp, Color(0xFF00FFCC).copy(alpha = 0.4f), RoundedCornerShape(16.dp))
            ) {
                AndroidView(
                    factory = { ctx ->
                        PreviewView(ctx).apply {
                            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                            scaleType = PreviewView.ScaleType.FILL_CENTER
                        }.also { visionManager.startCamera(lifecycleOwner, it) }
                    },
                    onRelease = {
                        // Binding this preview claimed the camera for the UI. Without giving
                        // the claim back, the flag stayed set after the dialog closed with no
                        // preview left alive, and the service's headless bind kept deferring
                        // to a viewfinder that no longer existed — so obstacle, face and OCR
                        // detection stayed dead for the rest of the session. The HUD's
                        // viewfinder already does exactly this; enrollment was the one
                        // camera owner that never let go.
                        visionManager.releasePreviewClaim()
                        DrishyaState.onUiCameraReleased?.invoke()
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }

            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = status,
                fontSize = 13.sp,
                color = Color(0xFFB6E5DC),
                lineHeight = 18.sp
            )
            Spacer(modifier = Modifier.height(8.dp))

            // Each capture stores the face AND its mirror, so progress counts shots, not
            // raw faceprints.
            val shotsTaken = captured.size / EMBEDDINGS_PER_SHOT

            // Capture progress dots
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(SHOTS_NEEDED) { i ->
                    Box(
                        modifier = Modifier
                            .size(12.dp)
                            .clip(CircleShape)
                            .background(if (i < shotsTaken) Color(0xFF00FFCC) else Color(0x33FFFFFF))
                    )
                }
            }
            Spacer(modifier = Modifier.height(12.dp))

            if (shotsTaken < SHOTS_NEEDED) {
                Button(
                    onClick = {
                        if (capturing) return@Button
                        capturing = true
                        status = "Hold still…"
                        visionManager.faceRecognizer.enrollmentCapture = { embeddings ->
                            mainHandler.post {
                                capturing = false
                                if (embeddings.isNotEmpty()) {
                                    captured.addAll(embeddings)
                                    val done = captured.size / EMBEDDINGS_PER_SHOT
                                    if (done >= SHOTS_NEEDED) {
                                        status = "All shots captured. Now type the person's name and save."
                                        onSpeak("Got all $SHOTS_NEEDED shots. Now enter the name.")
                                    } else {
                                        status = "Shot $done of $SHOTS_NEEDED captured. " +
                                                "Ask them to turn their head slightly, then capture again."
                                        onSpeak("Shot $done captured.")
                                    }
                                } else {
                                    status = "I need one clear face, looking at the camera, about an " +
                                            "arm's length away and well lit. Try again."
                                    onSpeak("No clear face. Come closer and look at the camera.")
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00FFCC)),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(
                        text = if (capturing) "CAPTURING…" else "CAPTURE SHOT ${shotsTaken + 1} OF $SHOTS_NEEDED",
                        color = Color(0xFF04211C),
                        fontWeight = FontWeight.Bold
                    )
                }
            } else {
                OutlinedTextField(
                    value = personName,
                    onValueChange = { personName = it },
                    label = { Text("Person's name", color = Color(0xFF9BB5B0)) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true
                )
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        val name = personName.trim()
                        if (name.isNotEmpty()) {
                            visionManager.faceRecognizer.addPerson(name, captured.toList())
                            onSpeak("$name enrolled. I will announce them when I see them.")
                            onDone(name)
                        }
                    },
                    enabled = personName.trim().isNotEmpty(),
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF00FFCC)),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Text(text = "SAVE PERSON", color = Color(0xFF04211C), fontWeight = FontWeight.Bold)
                }
            }

            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "Cancel",
                fontSize = 13.sp,
                color = Color(0xFF9BB5B0),
                modifier = Modifier
                    .clickable { onDone(null) }
                    .padding(8.dp)
            )
        }
    }
}

private const val SHOTS_NEEDED = 3

/** Each capture yields the face plus its mirror image (see FaceRecognizer.enrollmentCapture). */
private const val EMBEDDINGS_PER_SHOT = 2
