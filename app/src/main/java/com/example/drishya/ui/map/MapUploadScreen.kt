package com.example.drishya.ui.map

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Place
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.Canvas
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import com.example.drishya.BuildConfig
import com.example.drishya.core.DrishyaState
import kotlin.math.roundToInt
import kotlinx.coroutines.delay
import com.example.drishya.mapping.MapIngestionClient
import com.example.drishya.mapping.MapSchemaTranslator
import com.example.drishya.mapping.MapStore
import com.example.drishya.ui.design.DrishyaPalette
import com.example.drishya.ui.design.EmptyState
import com.example.drishya.ui.design.Panel
import com.example.drishya.ui.design.PanelSpacing
import com.example.drishya.ui.design.SectionLabel
import com.example.drishya.ui.design.StatusChip
import com.example.drishya.ui.design.StatusTone
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** UI states of the ingestion flow. */
private sealed class IngestState {
    object Idle : IngestState()
    object Loading : IngestState()
    data class Done(val summary: String, val isError: Boolean) : IngestState()
}

/**
 * "AI Floor Plan Studio": a sighted assistant photographs a floor plan, Gemini turns it
 * into a navigation graph, and — after strict validation — it joins the map library and
 * becomes the active map. The API key ships in BuildConfig (from local.properties), so
 * the user is never asked for it; a manual field appears only if no key was baked in.
 * Every outcome is spoken via [onSpeak]; [onMapInstalled] restarts navigation so the
 * router reloads the active map.
 */
@Composable
fun RenderMapTab(
    onSpeak: (String) -> Unit,
    onMapInstalled: () -> Unit,
    isLightMode: Boolean,
    textPrimary: Color,
    textSecondary: Color,
    accentColor: Color,
    cardBackground: Color,
    cardBorderColor: Color
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { context.getSharedPreferences("drishya_prefs", Context.MODE_PRIVATE) }

    // Key resolution: user override in prefs (rare) → baked BuildConfig key (normal).
    var manualKey by remember { mutableStateOf(prefs.getString(PREF_GEMINI_KEY, "") ?: "") }
    val resolvedKey = manualKey.ifBlank { BuildConfig.GEMINI_API_KEY }
    val keyReady = resolvedKey.isNotBlank()

    var selectedUri by remember { mutableStateOf<Uri?>(null) }
    var previewBitmap by remember { mutableStateOf<Bitmap?>(null) }
    var state by remember { mutableStateOf<IngestState>(IngestState.Idle) }
    var savedMaps by remember { mutableStateOf(MapStore.listLibrary(context)) }
    var activeMapId by remember { mutableStateOf(MapStore.activeMapId(context)) }
    var confirmingDeleteId by remember { mutableStateOf<String?>(null) }

    // Live recorder status, mirrored from the service (which owns the recorder).
    var mappingActive by remember { mutableStateOf(DrishyaState.isMappingActive) }
    var mappedPlaces by remember { mutableStateOf(DrishyaState.mappedPlaces) }
    var lastMappingMessage by remember { mutableStateOf(DrishyaState.lastMappingMessage) }
    var mappingPath by remember { mutableStateOf(DrishyaState.mappingPath) }
    var mappingMarks by remember { mutableStateOf(DrishyaState.mappingMarks) }
    var mappingPosition by remember { mutableStateOf(DrishyaState.mappingPosition) }
    var mappingDistance by remember { mutableStateOf(DrishyaState.mappingTotalDistanceM) }
    var mappingSinceMark by remember { mutableStateOf(DrishyaState.mappingSinceMarkM) }
    var previewMapId by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(Unit) {
        var wasActive = DrishyaState.isMappingActive
        while (true) {
            mappingActive = DrishyaState.isMappingActive
            mappedPlaces = DrishyaState.mappedPlaces
            lastMappingMessage = DrishyaState.lastMappingMessage
            mappingPath = DrishyaState.mappingPath
            mappingMarks = DrishyaState.mappingMarks
            mappingPosition = DrishyaState.mappingPosition
            mappingDistance = DrishyaState.mappingTotalDistanceM
            mappingSinceMark = DrishyaState.mappingSinceMarkM
            // A finished recording lands in the library — refresh so it appears without
            // the user having to leave the tab and come back.
            if (wasActive && !mappingActive) {
                savedMaps = MapStore.listLibrary(context)
                activeMapId = MapStore.activeMapId(context)
            }
            wasActive = mappingActive
            delay(if (mappingActive) 250 else 800)
        }
    }

    // What navigation is actually using right now. Surfaced in the header so the effect of
    // Use / Delete is visible without scrolling back down to the library.
    val activeMapName = savedMaps.firstOrNull { it.id == activeMapId }?.name ?: BUNDLED_MAP_NAME

    val palette = DrishyaPalette(
        isLight = isLightMode,
        textPrimary = textPrimary,
        textSecondary = textSecondary,
        accent = accentColor,
        accentSecondary = accentColor,
        cardBackground = cardBackground,
        cardBorder = cardBorderColor
    )
    val successGreen = palette.toneColor(StatusTone.POSITIVE)
    val dangerRed = palette.toneColor(StatusTone.DANGER)

    val pickImage = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        selectedUri = uri
        state = IngestState.Idle
        previewBitmap = uri?.let { decodePreview(context, it) }
    }

    fun processMap() {
        val uri = selectedUri ?: return
        if (!keyReady) {
            state = IngestState.Done("No AI key configured. Enter one below.", isError = true)
            return
        }
        state = IngestState.Loading
        scope.launch {
            val imageBytes = withContext(Dispatchers.IO) { loadUploadableJpeg(context, uri) }
            if (imageBytes == null) {
                state = IngestState.Done("Could not read that image file.", isError = true)
                onSpeak("Could not read the selected photo.")
                return@launch
            }
            MapIngestionClient().ingestFloorPlan(resolvedKey, imageBytes) { result ->
                scope.launch {
                    when (result) {
                        is MapIngestionClient.Result.Failure -> {
                            val message = when (result.kind) {
                                MapIngestionClient.FailureKind.NETWORK ->
                                    "No connection to the AI service. Check the internet and try again."
                                MapIngestionClient.FailureKind.QUOTA ->
                                    "The free AI quota is busy. Wait a minute and try again."
                                MapIngestionClient.FailureKind.HTTP ->
                                    "The AI service rejected the request (${result.detail})."
                                MapIngestionClient.FailureKind.EMPTY_RESPONSE ->
                                    "The AI could not read this floor plan. Try a clearer photo."
                            }
                            state = IngestState.Done(message, isError = true)
                            onSpeak("Map setup failed. $message")
                        }
                        is MapIngestionClient.Result.Success -> {
                            val outcome = withContext(Dispatchers.Default) {
                                runCatching {
                                    // No user-supplied scale: coordinates keep the AI's
                                    // proportions, and the success card says distances are
                                    // estimates so the route gets verified on foot.
                                    val translation = MapSchemaTranslator.translate(result.rawModelJson)
                                    val mapName = "${translation.anchorName} · " +
                                        "${translation.locationNames.size} places · " +
                                        java.text.SimpleDateFormat("MMM d, HH:mm", java.util.Locale.US)
                                            .format(java.util.Date())
                                    val saved = MapStore.saveToLibrary(
                                        context, translation.mapJson, mapName,
                                        sourceImage = imageBytes
                                    )
                                    if (!MapStore.activateFromLibrary(context, saved.id)) {
                                        throw IllegalStateException("could not save the map file")
                                    }
                                    translation
                                }
                            }
                            outcome.fold(
                                onSuccess = { t ->
                                    savedMaps = MapStore.listLibrary(context)
                                    activeMapId = MapStore.activeMapId(context)
                                    val places = t.locationNames.joinToString(", ")
                                    val prunedNote = if (t.prunedNames.isEmpty()) ""
                                    else "\nSkipped (not connected on the plan): ${t.prunedNames.joinToString(", ")}"
                                    val forward = t.forwardHint?.let { " facing the corridor toward $it" } ?: ""
                                    val scaleNote = if (t.scaleApplied) ""
                                    else "\nDistances are AI estimates — walk the main route once to verify."
                                    state = IngestState.Done(
                                        "Map installed with ${t.locationNames.size} locations:\n$places$prunedNote" +
                                            "\n\nStart navigation standing at the ${t.anchorName}$forward.$scaleNote",
                                        isError = false
                                    )
                                    onSpeak(
                                        "New map installed. It contains: $places. " +
                                            "To navigate, start at the ${t.anchorName}$forward." +
                                            if (t.scaleApplied) "" else " Distances are estimates."
                                    )
                                    onMapInstalled()
                                },
                                onFailure = { e ->
                                    val reason = e.message ?: "invalid map"
                                    state = IngestState.Done(
                                        "Rejected: $reason. The previous map is untouched.", isError = true
                                    )
                                    onSpeak("Map setup failed. $reason. Your old map is unchanged.")
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(PanelSpacing)
    ) {
        // ── Studio header ──
        Panel(
            palette = palette,
            modifier = Modifier.fillMaxWidth(),
            icon = Icons.Filled.Place,
            title = "AI Floor Plan Studio",
            subtitle = "Photograph a floor plan and the AI builds the walking map. " +
                "Navigation itself stays fully offline.",
            trailing = {
                StatusChip(
                    text = if (keyReady) "AI READY" else "NO KEY",
                    tone = if (keyReady) StatusTone.POSITIVE else StatusTone.DANGER,
                    palette = palette,
                    icon = if (keyReady) Icons.Filled.CheckCircle else Icons.Filled.Warning
                )
            }
        ) {
            // Current-map strip: the one piece of state that decides where voice commands
            // can actually take the user.
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.surfaceSubtle)
                    .padding(horizontal = 13.dp, vertical = 11.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.LocationOn,
                    contentDescription = null,
                    tint = accentColor,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(10.dp))
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "NAVIGATING WITH",
                        color = textSecondary,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold,
                        letterSpacing = 1.sp
                    )
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = activeMapName,
                        color = textPrimary,
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 2
                    )
                }
            }
        }

        // Manual key entry: only when nothing is baked into the build.
        if (!keyReady) {
            OutlinedTextField(
                value = manualKey,
                onValueChange = {
                    manualKey = it
                    prefs.edit().putString(PREF_GEMINI_KEY, it.trim()).apply()
                },
                label = { Text("Gemini API key (aistudio.google.com)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )
        }

        // ── Record by walking ──
        // The other route to a map, and the only one that works in a building with no
        // floor plan: walk it once and the strides ARE the measurements.
        Panel(
            palette = palette,
            modifier = Modifier.fillMaxWidth(),
            icon = Icons.Filled.Place,
            title = "Record by walking",
            subtitle = "Walk your building once and name each place out loud. Distances are " +
                "measured from your own steps, so they're exact — and it works with no floor plan."
        ) {
            // Live state while a walk is in progress. A spoken confirmation is heard once
            // and gone; this is what tells the user — at any moment, without asking — that
            // the recording really is running and what has landed in it so far.
            if (mappingActive) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(10.dp))
                        .background(palette.toneColor(StatusTone.DANGER).copy(alpha = 0.10f))
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusChip(
                            text = "● RECORDING",
                            tone = StatusTone.DANGER,
                            palette = palette
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = "${mappedPlaces.size} places",
                            color = textPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Spacer(modifier = Modifier.width(10.dp))
                        // Distance walked, live. The user usually knows roughly how long a
                        // corridor is, so this is the fastest way to catch a stride estimate
                        // that is off — while the walk can still be redone.
                        Text(
                            text = "${mappingDistance.toInt()} m walked",
                            color = textPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Bold
                        )
                    }
                    Text(
                        text = "${mappingSinceMark.toInt()} m since last mark",
                        color = textSecondary,
                        fontSize = 11.sp
                    )
                    // The live map. Drawn from the same dead-reckoned coordinates that will
                    // be saved, so what the sighted helper sees IS the map being built —
                    // a wrong turn or a drifting corridor is visible while it can still be
                    // re-walked, instead of after the file is written.
                    LiveMapCanvas(
                        path = mappingPath,
                        marks = mappingMarks,
                        position = mappingPosition,
                        palette = palette,
                        accent = accentColor,
                        textPrimary = textPrimary,
                        textSecondary = textSecondary
                    )

                    if (mappedPlaces.isNotEmpty()) {
                        Text(
                            text = mappedPlaces.joinToString("  →  "),
                            color = textPrimary,
                            fontSize = 12.sp,
                            lineHeight = 17.sp
                        )
                    }
                    if (lastMappingMessage.isNotBlank()) {
                        Text(
                            text = lastMappingMessage,
                            color = textSecondary,
                            fontSize = 11.sp,
                            lineHeight = 16.sp
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { DrishyaState.onMappingCommand?.invoke("FINISH_MAPPING") },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.toneColor(StatusTone.POSITIVE)
                            )
                        ) { Text("Finish & save") }
                        OutlinedButton(
                            onClick = { DrishyaState.onMappingCommand?.invoke("CANCEL_MAPPING") },
                            modifier = Modifier.weight(1f)
                        ) { Text("Cancel") }
                    }

                    Text(
                        text = "Say “mark kitchen” to name where you're standing. " +
                            "No wake word needed while recording.",
                        color = textSecondary,
                        fontSize = 11.sp
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
            }

            if (!mappingActive) {
                Button(
                    onClick = { DrishyaState.onMappingCommand?.invoke("START_MAPPING") },
                    modifier = Modifier.fillMaxWidth(),
                    colors = ButtonDefaults.buttonColors(containerColor = accentColor)
                ) { Text("Start recording here") }
                Spacer(modifier = Modifier.height(12.dp))
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.surfaceSubtle)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                SectionLabel(text = "HOW TO RECORD", palette = palette)
                RecorderStep(
                    1,
                    "Hold the phone flat against your chest, screen facing out. " +
                        "Direction comes from the phone, so swinging it in your hand blurs every turn.",
                    palette
                )
                RecorderStep(
                    2,
                    "Stand where you normally come in, facing into the building. " +
                        "That spot becomes the Entrance — you don't name it yourself.",
                    palette
                )
                RecorderStep(
                    3,
                    "Tap “Start recording here”, or trigger the mic and say “start mapping”.",
                    palette
                )
                RecorderStep(
                    4,
                    "Walk to each place at a normal pace, stop, then say “mark kitchen”. " +
                        "No wake word is needed once recording has started.",
                    palette
                )
                RecorderStep(
                    5,
                    "Listen to the distance it reads back. If it says 4 metres where you " +
                        "walked 7, the stride estimate is off and the walk is worth redoing.",
                    palette
                )
                RecorderStep(
                    6,
                    "Walk back to a place you already marked and name it again. " +
                        "That closes the loop and cancels the drift built up along the way.",
                    palette
                )
                RecorderStep(
                    7,
                    "Say “finish mapping”, or tap Finish & save. It becomes your active map.",
                    palette
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "Turns are recorded for you — walk the corridor as you normally would and " +
                    "its corners are kept, so guidance can tell you where to turn instead of " +
                    "sending you diagonally through a wall.",
                color = textSecondary,
                fontSize = 11.sp,
                lineHeight = 16.sp
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "“Stop mapping” and “finish mapping” both SAVE. Only “discard mapping” " +
                    "throws the walk away — and “undo” brings it back if that was a mistake.",
                color = textSecondary,
                fontSize = 11.sp,
                lineHeight = 16.sp
            )
        }

        // ── New map ──
        Panel(
            palette = palette,
            modifier = Modifier.fillMaxWidth(),
            icon = Icons.Filled.Add,
            title = "Create from a floor plan",
            subtitle = "One photo per floor. Rooms are read from their printed labels."
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(10.dp))
                    .background(palette.surfaceSubtle)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(9.dp)
            ) {
                SectionLabel(text = "HOW TO CREATE", palette = palette)
                RecorderStep(
                    1,
                    "Find a printed floor plan — a fire-escape board, a lobby directory, " +
                        "or a builder's drawing.",
                    palette
                )
                RecorderStep(
                    2,
                    "Photograph it straight on, filling the frame, with the room labels " +
                        "readable. Angled or blurred labels are the usual reason this fails.",
                    palette
                )
                RecorderStep(
                    3,
                    "Tap the box below to choose the photo, then Compile. " +
                        "The AI reads the rooms and the corridors joining them.",
                    palette
                )
                RecorderStep(
                    4,
                    "Check the result: it lists the places it found and any it skipped for " +
                        "not connecting to anything.",
                    palette
                )
                RecorderStep(
                    5,
                    "Open “View map + floor plan” on the saved entry and compare the drawing " +
                        "with your photo. That is the only way to catch a misread plan.",
                    palette
                )
                RecorderStep(
                    6,
                    "Walk the main route once to check the distances. They are proportions " +
                        "the AI inferred from the drawing, not measurements.",
                    palette
                )
            }
            Spacer(modifier = Modifier.height(12.dp))
            Text(
                text = "Needs a printed plan and a working connection. Recording by walking " +
                    "needs neither, and its distances are your own measured strides — so for " +
                    "a home, walk it instead.",
                color = textSecondary,
                fontSize = 11.sp,
                lineHeight = 16.sp
            )
            Spacer(modifier = Modifier.height(14.dp))

            val bmp = previewBitmap
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(190.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(
                        if (isLightMode) Color(0xFFF1F5F9) else Color(0x22FFFFFF)
                    )
                    .border(
                        width = if (bmp == null) 1.dp else 2.dp,
                        color = if (bmp == null) cardBorderColor else accentColor.copy(alpha = 0.55f),
                        shape = RoundedCornerShape(14.dp)
                    )
                    .clickable { pickImage.launch("image/*") },
                contentAlignment = Alignment.Center
            ) {
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "Selected floor plan",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                    // The picker stays tappable once a photo is chosen, but nothing said so —
                    // users assumed the choice was locked in and re-opened the tab to change it.
                    Box(
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(10.dp)
                            .clip(RoundedCornerShape(20.dp))
                            .background(Color.Black.copy(alpha = 0.66f))
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                    ) {
                        Text(
                            text = "Tap to change",
                            color = Color.White,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                } else {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Box(
                            modifier = Modifier
                                .size(44.dp)
                                .clip(CircleShape)
                                .background(accentColor.copy(alpha = 0.12f)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Add,
                                contentDescription = null,
                                tint = accentColor,
                                modifier = Modifier.size(22.dp)
                            )
                        }
                        Spacer(modifier = Modifier.height(10.dp))
                        Text(
                            text = "Tap to select a floor plan photo",
                            color = textPrimary,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = "Straight-on, with readable room labels",
                            color = textSecondary,
                            fontSize = 11.sp,
                            textAlign = TextAlign.Center,
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                    }
                }
            }
            Spacer(modifier = Modifier.height(14.dp))
            val canProcess = selectedUri != null && state != IngestState.Loading && keyReady
            Button(
                onClick = { processMap() },
                enabled = canProcess,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(46.dp),
                shape = RoundedCornerShape(10.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = accentColor,
                    // A tinted-accent disabled state read as "pressable but broken"; a plain
                    // inset surface reads as "not yet".
                    disabledContainerColor = palette.surfaceSubtle
                )
            ) {
                // A flat "PROCESS MAP" that simply wouldn't press left the reason invisible;
                // the label now states what is missing.
                Text(
                    text = when {
                        state == IngestState.Loading -> "COMPILING…"
                        !keyReady -> "AI KEY REQUIRED"
                        selectedUri == null -> "SELECT A PHOTO FIRST"
                        else -> "PROCESS FLOOR PLAN"
                    },
                    color = if (canProcess) palette.onAccent else textSecondary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.6.sp
                )
            }
        }

        // ── Status ──
        when (val s = state) {
            IngestState.Loading -> {
                val pulse by rememberInfiniteTransition(label = "pulse").animateFloat(
                    initialValue = 0.4f,
                    targetValue = 1f,
                    animationSpec = infiniteRepeatable(
                        tween(700, easing = LinearEasing), RepeatMode.Reverse
                    ),
                    label = "pulseAlpha"
                )
                Panel(
                    palette = palette,
                    modifier = Modifier.fillMaxWidth(),
                    borderColor = accentColor.copy(alpha = pulse)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(
                            color = accentColor,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = "Compiling indoor walking paths",
                                color = textPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.SemiBold
                            )
                            Spacer(modifier = Modifier.height(2.dp))
                            Text(
                                text = "Usually 10–30 seconds. Keep this screen open.",
                                color = textSecondary,
                                fontSize = 11.sp
                            )
                        }
                    }
                }
            }
            is IngestState.Done -> Panel(
                palette = palette,
                modifier = Modifier.fillMaxWidth(),
                borderColor = (if (s.isError) dangerRed else successGreen).copy(alpha = 0.55f)
            ) {
                StatusChip(
                    text = if (s.isError) "FAILED" else "MAP INSTALLED",
                    tone = if (s.isError) StatusTone.DANGER else StatusTone.POSITIVE,
                    palette = palette,
                    icon = if (s.isError) Icons.Filled.Warning else Icons.Filled.CheckCircle
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text(text = s.summary, color = textPrimary, fontSize = 13.sp, lineHeight = 19.sp)
            }
            IngestState.Idle -> {}
        }

        // ── Map library ──
        // The bundled map is listed as an ordinary row rather than a stray "revert" button
        // below everything else: going back to it is the same action as switching between
        // saved maps, so it should look and sit like one.
        Spacer(modifier = Modifier.height(2.dp))
        SectionLabel(text = "MAP LIBRARY · ${savedMaps.size + 1}", palette = palette)

        MapLibraryRow(
            name = BUNDLED_MAP_NAME,
            subtitle = "Ships with the app · demo layout",
            isActive = activeMapId == MapStore.BUNDLED_MAP_ID,
            armedForDelete = false,
            palette = palette,
            onUse = {
                MapStore.revertToBundled(context)
                activeMapId = MapStore.BUNDLED_MAP_ID
                confirmingDeleteId = null
                state = IngestState.Done(
                    "Reverted to the built-in map. Saved maps are kept.", isError = false
                )
                onSpeak("Reverted to the built-in map.")
                onMapInstalled()
            },
            onDelete = null,
            geometry = if (previewMapId == MapStore.BUNDLED_MAP_ID) {
                remember { MapStore.readGeometry(context, MapStore.BUNDLED_MAP_ID) }
            } else null,
            isPreviewOpen = previewMapId == MapStore.BUNDLED_MAP_ID,
            onTogglePreview = {
                previewMapId = if (previewMapId == MapStore.BUNDLED_MAP_ID) null
                else MapStore.BUNDLED_MAP_ID
            },
            accent = accentColor,
            textPrimary = textPrimary,
            textSecondary = textSecondary
        )

        savedMaps.forEach { map ->
            val isActive = map.id == activeMapId
            val previewOpen = previewMapId == map.id
            MapLibraryRow(
                name = map.name,
                subtitle = "${map.locationCount} locations",
                isActive = isActive,
                armedForDelete = confirmingDeleteId == map.id,
                palette = palette,
                geometry = if (previewOpen) {
                    remember(map.id) { MapStore.readGeometry(context, map.id) }
                } else null,
                sourcePlan = if (previewOpen) {
                    remember(map.id) { MapStore.readSourceImage(context, map.id) }
                } else null,
                hasPlan = remember(map.id) { MapStore.hasSourceImage(context, map.id) },
                isPreviewOpen = previewOpen,
                onTogglePreview = { previewMapId = if (previewOpen) null else map.id },
                accent = accentColor,
                textPrimary = textPrimary,
                textSecondary = textSecondary,
                onUse = {
                    if (MapStore.activateFromLibrary(context, map.id)) {
                        activeMapId = map.id
                        confirmingDeleteId = null
                        state = IngestState.Done("Now using: ${map.name}", isError = false)
                        onSpeak("Switched to map: ${map.name}.")
                        onMapInstalled()
                    } else {
                        state = IngestState.Done(
                            "Could not load that map — it may be damaged.", isError = true
                        )
                        onSpeak("Could not switch maps.")
                    }
                },
                onDelete = {
                    if (confirmingDeleteId != map.id) {
                        // First tap arms; second tap actually deletes.
                        confirmingDeleteId = map.id
                    } else {
                        confirmingDeleteId = null
                        val wasActive = isActive
                        if (MapStore.deleteFromLibrary(context, map.id)) {
                            if (wasActive) {
                                MapStore.revertToBundled(context)
                                onMapInstalled()
                            }
                            savedMaps = MapStore.listLibrary(context)
                            activeMapId = MapStore.activeMapId(context)
                            state = IngestState.Done(
                                "Deleted: ${map.name}" +
                                    if (wasActive) " — back on the built-in map." else "",
                                isError = false
                            )
                            onSpeak(
                                "Map deleted." +
                                    if (wasActive) " Using the built-in map again." else ""
                            )
                        }
                    }
                }
            )
        }

        if (savedMaps.isEmpty()) {
            EmptyState(
                text = "Floor plans you process are saved here — keep one map per place " +
                    "(home, hostel, department) and switch between them any time.",
                palette = palette
            )
        }

        Spacer(modifier = Modifier.height(6.dp))
    }
}

private const val PREF_GEMINI_KEY = "gemini_api_key"

/** Display name for the map bundled in assets — shown wherever the active map is named. */
private const val BUNDLED_MAP_NAME = "Built-in demo map"

/**
 * The map as it is being built, drawn from the recorder's live dead-reckoned coordinates.
 *
 * This is the same (x, y) data that gets written to the saved map, so what is on screen is
 * literally the map — not an illustration of it. That matters: a drifting corridor or a
 * missed turn is obvious here while the walk can still be redone, whereas a saved file only
 * reveals it during navigation.
 *
 * Auto-fits to whatever has been walked so far, so it stays readable from the first stride
 * to a whole floor. Pure Canvas drawing — no map service, no network, works in a basement.
 */
@Composable
private fun LiveMapCanvas(
    path: List<DrishyaState.MapPoint>,
    marks: List<DrishyaState.MapPoint>,
    position: DrishyaState.MapPoint,
    palette: DrishyaPalette,
    accent: Color,
    textPrimary: Color,
    textSecondary: Color
) {
    val textMeasurer = rememberTextMeasurer()
    val all = path + marks + position

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(220.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(palette.surfaceSubtle)
    ) {
        if (all.size < 2) {
            Text(
                text = "Start walking — your path will draw here.",
                color = textSecondary,
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.Center)
            )
            return@Box
        }

        Canvas(modifier = Modifier.fillMaxSize().padding(14.dp)) {
            val minX = all.minOf { it.x }
            val maxX = all.maxOf { it.x }
            val minY = all.minOf { it.y }
            val maxY = all.maxOf { it.y }

            // A minimum span keeps a short walk from being blown up to absurd scale, and
            // prevents a divide-by-zero on a perfectly straight line.
            val spanX = (maxX - minX).coerceAtLeast(4f)
            val spanY = (maxY - minY).coerceAtLeast(4f)
            // One scale for both axes: a squashed map would misrepresent the geometry.
            val scale = minOf(size.width / spanX, size.height / spanY)
            val offsetX = (size.width - spanX * scale) / 2f
            val offsetY = (size.height - spanY * scale) / 2f
            val centreX = (minX + maxX) / 2f
            val centreY = (minY + maxY) / 2f

            fun px(p: DrishyaState.MapPoint) = Offset(
                x = size.width / 2f + (p.x - centreX) * scale,
                // Screen Y grows downward; the recorder's +Y is forward, so flip it.
                y = size.height / 2f - (p.y - centreY) * scale
            )

            // Walked trail.
            if (path.size >= 2) {
                val stroke = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                for (i in 0 until path.size - 1) {
                    drawLine(
                        color = accent.copy(alpha = 0.45f),
                        start = px(path[i]),
                        end = px(path[i + 1]),
                        strokeWidth = stroke.width,
                        cap = StrokeCap.Round
                    )
                }
            }

            // Named places.
            marks.forEach { mark ->
                val c = px(mark)
                drawCircle(color = accent, radius = 6.dp.toPx(), center = c)
                drawCircle(
                    color = palette.surfaceSubtle,
                    radius = 2.5f.dp.toPx(),
                    center = c
                )
                if (mark.label.isNotBlank()) {
                    val layout = textMeasurer.measure(
                        text = mark.label,
                        style = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                    )
                    drawText(
                        textLayoutResult = layout,
                        color = textPrimary,
                        topLeft = Offset(
                            x = (c.x - layout.size.width / 2f)
                                .coerceIn(0f, (size.width - layout.size.width).coerceAtLeast(0f)),
                            y = (c.y + 8.dp.toPx())
                                .coerceAtMost((size.height - layout.size.height).coerceAtLeast(0f))
                        )
                    )
                }
            }

            // Where the user is standing right now.
            val here = px(position)
            drawCircle(color = accent.copy(alpha = 0.20f), radius = 12.dp.toPx(), center = here)
            drawCircle(color = accent, radius = 5.dp.toPx(), center = here)

            // Scale bar: without it the auto-fit hides how big the space actually is.
            val barMetres = niceScaleMetres(spanX)
            val barPx = barMetres * scale
            if (barPx > 8f && barPx < size.width) {
                val y = size.height - 2.dp.toPx()
                drawLine(
                    color = textSecondary,
                    start = Offset(0f, y),
                    end = Offset(barPx, y),
                    strokeWidth = 2.dp.toPx()
                )
                val label = textMeasurer.measure(
                    text = "$barMetres m",
                    style = TextStyle(fontSize = 9.sp)
                )
                drawText(
                    textLayoutResult = label,
                    color = textSecondary,
                    topLeft = Offset(0f, y - label.size.height - 2.dp.toPx())
                )
            }
        }
    }
}

/** Rounds a span down to a readable scale-bar length (1, 2, 5, 10 m …). */
private fun niceScaleMetres(spanM: Float): Int {
    val target = spanM / 3f
    val candidates = intArrayOf(1, 2, 5, 10, 20, 50, 100)
    return candidates.lastOrNull { it <= target } ?: 1
}

/**
 * A SAVED map, drawn. Same auto-fit renderer as the live recorder view, so a recorded map
 * looks on the shelf exactly as it did while being walked.
 *
 * A list of room names cannot tell you whether a map matches your building. The shape can:
 * a corridor that drifted, a turn recorded at the wrong angle, or two rooms collapsed into
 * one are all obvious here and invisible in a name list.
 */
@Composable
private fun SavedMapCanvas(
    geometry: MapStore.MapGeometry,
    palette: DrishyaPalette,
    accent: Color,
    textPrimary: Color,
    textSecondary: Color
) {
    val textMeasurer = rememberTextMeasurer()
    val places = geometry.places

    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(240.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(palette.surfaceSubtle)
    ) {
        if (places.isEmpty()) {
            Text(
                text = "This map has no places to draw.",
                color = textSecondary,
                fontSize = 12.sp,
                modifier = Modifier.align(Alignment.Center)
            )
            return@Box
        }

        Canvas(modifier = Modifier.fillMaxSize().padding(16.dp)) {
            val minX = places.minOf { it.x }
            val maxX = places.maxOf { it.x }
            val minY = places.minOf { it.y }
            val maxY = places.maxOf { it.y }
            val spanX = (maxX - minX).coerceAtLeast(4f)
            val spanY = (maxY - minY).coerceAtLeast(4f)
            val scale = minOf(size.width / spanX, size.height / spanY)
            val centreX = (minX + maxX) / 2f
            val centreY = (minY + maxY) / 2f

            fun px(p: MapStore.MapGeometry.Place) = Offset(
                x = size.width / 2f + (p.x - centreX) * scale,
                y = size.height / 2f - (p.y - centreY) * scale
            )

            // Walkable links, labelled with the distance actually recorded between them.
            geometry.links.forEach { (a, b) ->
                val pa = places[a]
                val pb = places[b]
                drawLine(
                    color = accent.copy(alpha = 0.5f),
                    start = px(pa),
                    end = px(pb),
                    strokeWidth = 3.dp.toPx(),
                    cap = StrokeCap.Round
                )
                // roundToInt, NOT toInt: truncating turned an announced "3 meters" into
                // a "2 m" label on the saved map for anything measuring 2.5-2.9.
                val metres = kotlin.math.sqrt(
                    ((pa.x - pb.x) * (pa.x - pb.x) + (pa.y - pb.y) * (pa.y - pb.y)).toDouble()
                ).roundToInt()
                if (metres > 0) {
                    val mid = Offset((px(pa).x + px(pb).x) / 2f, (px(pa).y + px(pb).y) / 2f)
                    val layout = textMeasurer.measure(
                        text = "$metres m",
                        style = TextStyle(fontSize = 9.sp)
                    )
                    drawText(
                        textLayoutResult = layout,
                        color = textSecondary,
                        topLeft = Offset(mid.x - layout.size.width / 2f, mid.y - layout.size.height - 2.dp.toPx())
                    )
                }
            }

            places.forEach { place ->
                val c = px(place)
                drawCircle(color = accent, radius = 6.dp.toPx(), center = c)
                drawCircle(color = palette.surfaceSubtle, radius = 2.5f.dp.toPx(), center = c)
                val layout = textMeasurer.measure(
                    text = place.name,
                    style = TextStyle(fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
                )
                drawText(
                    textLayoutResult = layout,
                    color = textPrimary,
                    topLeft = Offset(
                        x = (c.x - layout.size.width / 2f)
                            .coerceIn(0f, (size.width - layout.size.width).coerceAtLeast(0f)),
                        y = (c.y + 8.dp.toPx())
                            .coerceAtMost((size.height - layout.size.height).coerceAtLeast(0f))
                    )
                )
            }
        }
    }
}

/** One numbered instruction in the walk-to-record explainer. */
@Composable
private fun RecorderStep(number: Int, text: String, palette: DrishyaPalette) {
    Row(verticalAlignment = Alignment.Top) {
        Box(
            modifier = Modifier
                .size(20.dp)
                .clip(CircleShape)
                .background(palette.accent.copy(alpha = 0.15f)),
            contentAlignment = Alignment.Center
        ) {
            Text(
                text = number.toString(),
                color = palette.accent,
                fontSize = 11.sp,
                fontWeight = FontWeight.Bold
            )
        }
        Spacer(modifier = Modifier.width(10.dp))
        Text(
            text = text,
            color = palette.textPrimary,
            fontSize = 12.sp,
            lineHeight = 17.sp,
            modifier = Modifier.padding(top = 2.dp)
        )
    }
}

/**
 * One entry in the map library. The bundled map and every saved map render through this, so
 * the active state, the Use action, and the arm-then-confirm delete look identical wherever
 * they appear. [onDelete] is null for the bundled map, which cannot be removed.
 */
@Composable
private fun MapLibraryRow(
    name: String,
    subtitle: String,
    isActive: Boolean,
    armedForDelete: Boolean,
    palette: DrishyaPalette,
    onUse: () -> Unit,
    onDelete: (() -> Unit)?,
    geometry: MapStore.MapGeometry? = null,
    sourcePlan: Bitmap? = null,
    hasPlan: Boolean = false,
    isPreviewOpen: Boolean = false,
    onTogglePreview: (() -> Unit)? = null,
    accent: Color = palette.accent,
    textPrimary: Color = palette.textPrimary,
    textSecondary: Color = palette.textSecondary
) {
    val dangerRed = palette.toneColor(StatusTone.DANGER)
    Panel(
        palette = palette,
        modifier = Modifier.fillMaxWidth(),
        emphasized = isActive,
        borderColor = if (armedForDelete) dangerRed else null
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth()
        ) {
            // Filled dot when active, hollow ring when not: the state reads at a glance
            // without having to find and parse the badge.
            Box(
                modifier = Modifier
                    .size(10.dp)
                    .clip(CircleShape)
                    .background(if (isActive) palette.accent else Color.Transparent)
                    .border(
                        width = 1.5.dp,
                        color = if (isActive) palette.accent else palette.cardBorder,
                        shape = CircleShape
                    )
            )
            Spacer(modifier = Modifier.width(11.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    color = palette.textPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(1.dp))
                Text(text = subtitle, color = palette.textSecondary, fontSize = 11.sp)
            }
            if (isActive) {
                StatusChip(text = "ACTIVE", tone = StatusTone.ACCENT, palette = palette)
            }
        }

        // Seeing the map is how you tell whether it matches the building. Collapsed by
        // default so a long library stays scannable.
        if (onTogglePreview != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = when {
                    isPreviewOpen -> "Hide map ▲"
                    hasPlan -> "View map + floor plan ▼"
                    else -> "View map ▼"
                },
                color = palette.accent,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clickable { onTogglePreview() }
            )
            if (isPreviewOpen) {
                Spacer(modifier = Modifier.height(10.dp))
                if (sourcePlan != null) {
                    Text(
                        text = "FLOOR PLAN IT WAS BUILT FROM",
                        color = palette.textSecondary,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Image(
                        bitmap = sourcePlan.asImageBitmap(),
                        contentDescription = "Original floor plan photo for $name",
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(200.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(palette.surfaceSubtle)
                    )
                    Spacer(modifier = Modifier.height(12.dp))
                    Text(
                        text = "WHAT DRISHYA UNDERSTOOD",
                        color = palette.textSecondary,
                        fontSize = 9.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                }
                if (geometry != null) {
                    SavedMapCanvas(
                        geometry = geometry,
                        palette = palette,
                        accent = accent,
                        textPrimary = textPrimary,
                        textSecondary = textSecondary
                    )
                } else {
                    Text(
                        text = "This map could not be read.",
                        color = palette.textSecondary,
                        fontSize = 12.sp
                    )
                }
            }
        }

        // The active bundled map has neither action; don't leave an empty strip under it.
        if (!isActive || onDelete != null) {
            Spacer(modifier = Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (!isActive) {
                    Button(
                        onClick = onUse,
                        shape = RoundedCornerShape(9.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 20.dp,
                            vertical = 8.dp
                        ),
                        colors = ButtonDefaults.buttonColors(containerColor = palette.accent)
                    ) {
                        Text(
                            text = "USE",
                            color = palette.onAccent,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.5.sp
                        )
                    }
                }
                if (onDelete != null) {
                    OutlinedButton(
                        onClick = onDelete,
                        shape = RoundedCornerShape(9.dp),
                        contentPadding = androidx.compose.foundation.layout.PaddingValues(
                            horizontal = 16.dp,
                            vertical = 8.dp
                        ),
                        border = BorderStroke(
                            1.dp,
                            if (armedForDelete) dangerRed else palette.cardBorder
                        )
                    ) {
                        Text(
                            text = if (armedForDelete) "TAP AGAIN TO CONFIRM" else "DELETE",
                            color = if (armedForDelete) dangerRed else palette.textSecondary,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.5.sp
                        )
                    }
                }
            }
        }
    }
}

/** Small on-screen preview; heavy decode kept off the upload path. */
private fun decodePreview(context: Context, uri: Uri): Bitmap? = try {
    context.contentResolver.openInputStream(uri)?.use { stream ->
        val opts = BitmapFactory.Options().apply { inSampleSize = 4 }
        BitmapFactory.decodeStream(stream, null, opts)
    }
} catch (e: Exception) {
    null
}

/**
 * Loads the picked image and re-encodes it as a ≤ ~1600px JPEG. Floor-plan photos
 * from modern phones are 10MP+; the model doesn't need that, and shrinking cuts
 * upload time and free-tier token usage dramatically.
 */
private fun loadUploadableJpeg(context: Context, uri: Uri): ByteArray? = try {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    var sample = 1
    while (maxOf(bounds.outWidth, bounds.outHeight) / sample > 1600) sample *= 2

    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    val bitmap = context.contentResolver.openInputStream(uri)?.use {
        BitmapFactory.decodeStream(it, null, opts)
    } ?: return null
    val out = ByteArrayOutputStream()
    bitmap.compress(Bitmap.CompressFormat.JPEG, 85, out)
    bitmap.recycle()
    out.toByteArray()
} catch (e: Exception) {
    null
}
