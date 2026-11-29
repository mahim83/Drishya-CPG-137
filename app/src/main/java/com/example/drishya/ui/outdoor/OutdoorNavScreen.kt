package com.example.drishya.ui.outdoor

import android.Manifest
import android.content.pm.PackageManager
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.example.drishya.core.DrishyaState
import com.example.drishya.navigation.Geo
import com.example.drishya.navigation.GuidancePhraser
import com.example.drishya.navigation.PlaceSearchProvider
import com.example.drishya.navigation.RouteGeometry
import com.google.android.gms.maps.CameraUpdateFactory
import com.google.android.gms.maps.model.BitmapDescriptorFactory
import com.google.android.gms.maps.model.CameraPosition
import com.google.android.gms.maps.model.LatLngBounds
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.geometry.Offset as UiOffset
import com.google.maps.android.compose.Circle
import kotlinx.coroutines.launch
import com.google.android.gms.maps.model.LatLng
import com.google.maps.android.compose.CameraPositionState
import com.google.maps.android.compose.CameraMoveStartedReason
import com.google.maps.android.compose.GoogleMap
import com.google.maps.android.compose.MapProperties
import com.google.maps.android.compose.MapType
import com.google.maps.android.compose.MapUiSettings
import com.google.maps.android.compose.Marker
import com.google.maps.android.compose.MarkerState
import com.google.maps.android.compose.Polyline
import com.google.maps.android.compose.rememberCameraPositionState
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * Outdoor walking navigation — the street-level counterpart to the indoor recorder.
 *
 * This screen OBSERVES; it never computes. Route planning, off-route detection, heading
 * fusion and every spoken instruction live in NavigationForegroundService, because they all
 * have to keep working with the screen off and the phone in a pocket. A UI that re-derived
 * any of it would give two answers to one question — the failure mode that has already cost
 * this project a black viewfinder and a map whose distances disagreed with its own
 * announcements.
 *
 * It also binds no camera, so the service keeps hazard detection running while the user
 * looks at the map.
 *
 * Sized for low vision throughout: large type, full-width controls, and every state also
 * available by voice for users who can't see it at all.
 */
@Composable
fun OutdoorNavScreen(
    onSpeak: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val placeSearch = remember { PlaceSearchProvider() }

    // Maps throws if the blue dot is enabled without permission, so this is checked rather
    // than assumed — the app requests it at launch but the user can decline.
    val hasLocationPermission = remember {
        ContextCompat.checkSelfPermission(
            context, Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.ACCESS_COARSE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
    }

    var query by remember { mutableStateOf("") }
    var results by remember { mutableStateOf<List<PlaceSearchProvider.Place>>(emptyList()) }
    var searching by remember { mutableStateOf(false) }

    // Mirrored service state. Polled rather than pushed: the service is the source of
    // truth and must not depend on whether this screen happens to be alive.
    var lat by remember { mutableStateOf(DrishyaState.currentLatitude) }
    var lng by remember { mutableStateOf(DrishyaState.currentLongitude) }
    var accuracy by remember { mutableStateOf(DrishyaState.currentAccuracy) }
    var headingDeg by remember { mutableStateOf(DrishyaState.outdoorHeadingDeg) }
    var routePath by remember { mutableStateOf(DrishyaState.outdoorRoutePath) }
    var navigating by remember { mutableStateOf(DrishyaState.isNavigating) }
    var maneuver by remember { mutableStateOf(DrishyaState.nextManeuver) }
    var maneuverDistance by remember { mutableStateOf(DrishyaState.nextManeuverDistanceM) }
    var maneuverType by remember { mutableStateOf(DrishyaState.nextManeuverType) }
    var alongM by remember { mutableStateOf(DrishyaState.routeAlongM) }
    var remainingM by remember { mutableStateOf(DrishyaState.routeRemainingM) }
    var etaSeconds by remember { mutableStateOf(DrishyaState.routeEtaSeconds) }
    var destination by remember { mutableStateOf(DrishyaState.destinationName) }
    var destinationAt by remember { mutableStateOf(DrishyaState.destinationLatLng) }
    var environment by remember { mutableStateOf(DrishyaState.environment) }

    LaunchedEffect(Unit) {
        while (true) {
            lat = DrishyaState.currentLatitude
            lng = DrishyaState.currentLongitude
            accuracy = DrishyaState.currentAccuracy
            headingDeg = DrishyaState.outdoorHeadingDeg
            routePath = DrishyaState.outdoorRoutePath
            navigating = DrishyaState.isNavigating
            maneuver = DrishyaState.nextManeuver
            maneuverDistance = DrishyaState.nextManeuverDistanceM
            maneuverType = DrishyaState.nextManeuverType
            alongM = DrishyaState.routeAlongM
            remainingM = DrishyaState.routeRemainingM
            etaSeconds = DrishyaState.routeEtaSeconds
            destination = DrishyaState.destinationName
            destinationAt = DrishyaState.destinationLatLng
            environment = DrishyaState.environment
            delay(if (navigating) 1000 else 2000)
        }
    }

    val hasFix = lat != 0.0 || lng != 0.0
    val cameraPositionState = rememberCameraPositionState()

    // Whether the camera is glued to the user. Panning releases it; the re-centre button
    // takes it back. Without this the map fought anyone trying to look ahead down the
    // route, snapping back on every GPS tick.
    var following by remember { mutableStateOf(true) }

    // A drag is the user saying "let me look" — nothing else moves the camera by gesture.
    LaunchedEffect(cameraPositionState.isMoving) {
        if (cameraPositionState.isMoving &&
            cameraPositionState.cameraMoveStartedReason == CameraMoveStartedReason.GESTURE
        ) {
            following = false
        }
    }

    val scope = rememberCoroutineScope()

    /**
     * Glides the camera to the walker, Google-Maps style: heading-up and tilted while
     * navigating, zoomed by how close the next turn is. Animated rather than set, so the
     * map moves smoothly between fixes instead of jumping every second.
     */
    suspend fun centreOnUser() {
        if (!hasFix) return
        val target = CameraPosition.Builder()
            .target(LatLng(lat, lng))
            .zoom(NavCamera.zoomFor(navigating, maneuverDistance.takeIf { maneuver.isNotBlank() }))
            // Turn the map so "up" is the way they're walking — the same thing Google Maps
            // does in navigation mode, and the reason a route ahead reads as ahead rather
            // than as an arbitrary direction on a north-up map.
            .bearing(if (navigating) headingDeg ?: 0f else 0f)
            .tilt(if (navigating) NAV_TILT else 0f)
            .build()
        try {
            cameraPositionState.animate(CameraUpdateFactory.newCameraPosition(target), CAMERA_GLIDE_MS)
        } catch (e: Exception) {
            // Animation cancelled by a newer fix or a user gesture — both are fine.
        }
    }

    /** The whole route on screen at once — Google Maps' "overview". */
    suspend fun showOverview() {
        if (routePath.size < 2) return
        val bounds = LatLngBounds.builder().apply {
            routePath.forEach { include(LatLng(it.first, it.second)) }
            if (hasFix) include(LatLng(lat, lng))
        }.build()
        try {
            cameraPositionState.animate(CameraUpdateFactory.newLatLngBounds(bounds, OVERVIEW_PADDING_PX), 700)
        } catch (e: Exception) {
        }
    }

    LaunchedEffect(lat, lng, navigating, headingDeg, following, maneuverDistance) {
        if (following) centreOnUser()
    }

    // Voice-issued camera commands. The service posts them because it runs whether or not
    // this screen exists; nothing is queued, so a "zoom in" said with no map open simply
    // expires rather than firing later out of nowhere.
    LaunchedEffect(Unit) {
        while (true) {
            when (DrishyaState.consumeMapAction()) {
                DrishyaState.MapAction.RECENTER -> {
                    following = true
                    centreOnUser()
                }
                DrishyaState.MapAction.ZOOM_IN -> {
                    cameraPositionState.position = CameraPosition.Builder()
                        .target(cameraPositionState.position.target)
                        .zoom((cameraPositionState.position.zoom + 1f).coerceAtMost(MAX_ZOOM))
                        .bearing(cameraPositionState.position.bearing)
                        .tilt(cameraPositionState.position.tilt)
                        .build()
                }
                DrishyaState.MapAction.ZOOM_OUT -> {
                    cameraPositionState.position = CameraPosition.Builder()
                        .target(cameraPositionState.position.target)
                        .zoom((cameraPositionState.position.zoom - 1f).coerceAtLeast(MIN_ZOOM))
                        .bearing(cameraPositionState.position.bearing)
                        .tilt(cameraPositionState.position.tilt)
                        .build()
                }
                null -> {}
            }
            delay(300)
        }
    }
    LaunchedEffect(hasFix) {
        if (hasFix && cameraPositionState.position.zoom < 2f) centreOnUser()
    }

    Box(modifier = modifier.fillMaxSize().background(Color(0xFFF8FAFC))) {

        GoogleMap(
            modifier = Modifier.fillMaxSize(),
            cameraPositionState = cameraPositionState,
            properties = MapProperties(
                mapType = MapType.NORMAL,
                // The platform's own blue dot, which is better than anything drawn here:
                // it fuses sensors itself and — the part that matters — shows an ACCURACY
                // HALO. A bare marker asserts a position the phone does not actually know
                // to that precision, which is a bad thing to imply to someone deciding
                // where to step.
                // While navigating, our own heading arrow replaces the plain dot (below).
                isMyLocationEnabled = hasLocationPermission && !navigating
            ),
            uiSettings = MapUiSettings(
                zoomControlsEnabled = false,
                // Ours instead: the platform button neither restores heading-up nor has a
                // touch target this app's users can reliably hit.
                myLocationButtonEnabled = false,
                mapToolbarEnabled = false
            )
        ) {
            destinationAt?.let { (dLat, dLng) ->
                if (dLat != 0.0 || dLng != 0.0) {
                    Marker(
                        state = MarkerState(position = LatLng(dLat, dLng)),
                        title = destination.ifBlank { "Destination" }
                    )
                }
            }
            if (routePath.size >= 2) {
                // Walked part grey, part still ahead blue — the way Google Maps draws it, so
                // a helper glancing at the screen sees at once how much is left.
                val geometry = remember(routePath) {
                    RouteGeometry(routePath.map { Geo.LatLng(it.first, it.second) })
                }
                val (walked, ahead) = remember(geometry, alongM) { geometry.split(alongM.toDouble()) }
                if (walked.size >= 2) {
                    Polyline(
                        points = walked.map { LatLng(it.lat, it.lng) },
                        color = ROUTE_WALKED,
                        width = 14f
                    )
                }
                // A darker outline under the route line, so it stands off the street map.
                Polyline(
                    points = ahead.map { LatLng(it.lat, it.lng) },
                    color = ROUTE_OUTLINE,
                    width = 24f
                )
                Polyline(
                    points = ahead.map { LatLng(it.lat, it.lng) },
                    color = ROUTE_BLUE,
                    width = 16f
                )
            }

            // ── Navigation puck ──
            // Blue arrow pointing the way the walker faces, inside a halo the size of the
            // GPS uncertainty — as honest about position as the platform's own dot.
            if (navigating && hasFix) {
                val here = LatLng(lat, lng)
                if (accuracy > 0f) {
                    Circle(
                        center = here,
                        radius = accuracy.toDouble(),
                        fillColor = ROUTE_BLUE.copy(alpha = 0.12f),
                        strokeColor = ROUTE_BLUE.copy(alpha = 0.35f),
                        strokeWidth = 2f
                    )
                }
                val puck = remember { BitmapDescriptorFactory.fromBitmap(NavCamera.puckBitmap(PUCK_PX)) }
                Marker(
                    state = MarkerState(position = here),
                    icon = puck,
                    rotation = headingDeg ?: 0f,
                    flat = true,
                    anchor = UiOffset(0.5f, 0.5f),
                    zIndex = 2f
                )
            }
        }

        // ── Turn banner (navigating) ──
        if (navigating && hasFix) {
            TurnBanner(
                type = maneuverType,
                distanceM = maneuverDistance,
                text = maneuver,
                remainingM = remainingM,
                modifier = Modifier.fillMaxWidth().padding(12.dp)
            )
        }

        // ── Search (not navigating) ──
        if (!navigating) Column(modifier = Modifier.fillMaxWidth().padding(12.dp)) {
            OutlinedTextField(
                value = query,
                onValueChange = { query = it },
                singleLine = true,
                label = { Text("Search a place") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                modifier = Modifier
                    .fillMaxWidth()
                    .background(Color.White, RoundedCornerShape(12.dp))
            )

            if (query.isNotBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Button(
                    onClick = {
                        searching = true
                        results = emptyList()
                        placeSearch.searchPlaces(query.trim(), lat, lng) { found ->
                            results = found
                            searching = false
                            onSpeak(
                                if (found.isEmpty()) "No places found for $query."
                                else "${found.size} results. Nearest is ${found.first().name}."
                            )
                        }
                    },
                    enabled = !searching,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = ACCENT)
                ) {
                    if (searching) {
                        CircularProgressIndicator(
                            color = Color.White,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(20.dp)
                        )
                    } else {
                        Text("Search", fontSize = 16.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }

            if (results.isNotEmpty()) {
                Spacer(modifier = Modifier.height(8.dp))
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 260.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.White)
                ) {
                    items(results) { place ->
                        PlaceRow(place) {
                            results = emptyList()
                            query = ""
                            // The service owns routing; this just names the target.
                            DrishyaState.onOutdoorDestinationChosen?.invoke(
                                place.name, place.lat, place.lng
                            )
                        }
                    }
                }
            }
        }

        // ── Overview ──
        if (navigating && routePath.size >= 2) {
            Button(
                onClick = {
                    following = false
                    scope.launch { showOverview() }
                },
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 16.dp, bottom = RECENTRE_BOTTOM_INSET)
                    .height(56.dp)
                    .semantics { contentDescription = "Show the whole route" },
                colors = ButtonDefaults.buttonColors(containerColor = Color.White)
            ) {
                Text("Overview", color = TEXT_PRIMARY, fontWeight = FontWeight.SemiBold)
            }
        }

        // ── Re-centre ──
        // Only offered when the camera has actually drifted off the user; a button that is
        // always there but usually does nothing trains people to ignore it.
        if (hasFix && !following) {
            Button(
                onClick = { following = true; scope.launch { centreOnUser() } },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(end = 16.dp, bottom = RECENTRE_BOTTOM_INSET)
                    .height(56.dp)
                    .semantics { contentDescription = "Re-centre the map on your location" },
                colors = ButtonDefaults.buttonColors(containerColor = Color.White)
            ) {
                Icon(
                    Icons.Filled.LocationOn,
                    contentDescription = null,
                    tint = ACCENT,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text("Re-centre", color = TEXT_PRIMARY, fontWeight = FontWeight.SemiBold)
            }
        }

        // ── Guidance sheet ──
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth()
                .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
                .background(Color.White)
                .padding(16.dp)
        ) {
            if (!hasFix) {
                Text(
                    text = "Waiting for GPS…",
                    color = TEXT_SECONDARY,
                    fontSize = 14.sp
                )
            } else if (navigating) {
                // Google Maps' bottom bar: minutes left in large type, then distance and
                // the clock time of arrival.
                Row(verticalAlignment = Alignment.Bottom) {
                    Text(
                        text = if (etaSeconds > 0) "${(etaSeconds / 60f).roundToInt().coerceAtLeast(1)} min" else "—",
                        color = ETA_GREEN,
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = summaryLine(remainingM, etaSeconds),
                        color = TEXT_SECONDARY,
                        fontSize = 15.sp,
                        modifier = Modifier.padding(bottom = 4.dp)
                    )
                }
                if (destination.isNotBlank()) {
                    Text(
                        text = destination,
                        color = TEXT_PRIMARY,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = { DrishyaState.onStopNavigation?.invoke() },
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFDC2626))
                ) { Text("Stop navigation", fontSize = 17.sp, fontWeight = FontWeight.Bold) }
            } else {
                Text(
                    text = "Search a place to start walking directions.",
                    color = TEXT_PRIMARY,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = statusLine(environment, accuracy, headingDeg),
                    color = TEXT_SECONDARY,
                    fontSize = 12.sp,
                    modifier = Modifier.semantics {
                        contentDescription = statusLine(environment, accuracy, headingDeg)
                    }
                )
            }
        }
    }
}

@Composable
private fun PlaceRow(place: PlaceSearchProvider.Place, onPick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onPick() }
            .padding(horizontal = 14.dp, vertical = 14.dp)
    ) {
        Box(
            modifier = Modifier.size(30.dp).clip(CircleShape).background(ACCENT.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                Icons.Filled.LocationOn,
                contentDescription = null,
                tint = ACCENT,
                modifier = Modifier.size(17.dp)
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = place.name,
                color = TEXT_PRIMARY,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold
            )
            place.distanceM?.let {
                Text(text = formatDistance(it), color = TEXT_SECONDARY, fontSize = 12.sp)
            }
        }
    }
}

private fun summaryLine(remainingM: Float, etaSeconds: Int): String {
    val parts = mutableListOf<String>()
    if (remainingM > 0f) parts.add(formatDistance(remainingM))
    if (etaSeconds > 0) {
        val arrive = java.time.LocalTime.now().plusSeconds(etaSeconds.toLong())
        parts.add("arrive " + arrive.format(java.time.format.DateTimeFormatter.ofPattern("h:mm a")))
    }
    return parts.joinToString(" · ").ifBlank { "Route active" }
}

/**
 * The green instruction card across the top of the map in navigation, as in Google Maps:
 * an arrow for the turn, the distance in large type, and the turn with its street.
 * Read as a single sentence by TalkBack.
 */
@Composable
private fun TurnBanner(
    type: String,
    distanceM: Float,
    text: String,
    remainingM: Float,
    modifier: Modifier = Modifier
) {
    val hasTurn = text.isNotBlank()
    val distanceText = when {
        hasTurn && distanceM > 0f -> GuidancePhraser.distance(distanceM.toDouble()).replace(" meters", " m")
            .replace(" kilometers", " km")
        !hasTurn && remainingM > 0f -> formatDistance(remainingM)
        else -> ""
    }
    val line = if (hasTurn) text.replaceFirstChar { it.uppercaseChar() } else "Continue to your destination"
    val spoken = if (hasTurn && distanceM > 0f) {
        "In ${GuidancePhraser.distance(distanceM.toDouble())}, $text"
    } else line

    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .background(BANNER_GREEN)
            .padding(horizontal = 16.dp, vertical = 14.dp)
            .semantics { contentDescription = spoken }
    ) {
        TurnArrow(type = if (hasTurn) type else "STRAIGHT", modifier = Modifier.size(52.dp))
        Spacer(modifier = Modifier.width(14.dp))
        Column(modifier = Modifier.weight(1f)) {
            if (distanceText.isNotBlank()) {
                Text(distanceText, color = Color.White, fontSize = 30.sp, fontWeight = FontWeight.Bold)
            }
            Text(line, color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** A white arrow pointing the way to turn. Drawn, so no icon pack is needed. */
@Composable
private fun TurnArrow(type: String, modifier: Modifier = Modifier) {
    val angle = when (type) {
        "LEFT" -> -90f
        "RIGHT" -> 90f
        "SLIGHT_LEFT" -> -45f
        "SLIGHT_RIGHT" -> 45f
        "SHARP_LEFT" -> -135f
        "SHARP_RIGHT" -> 135f
        "KEEP_LEFT" -> -25f
        "KEEP_RIGHT" -> 25f
        "UTURN" -> 180f
        else -> 0f
    }
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val stroke = w * 0.13f
        if (type == "ROUNDABOUT") {
            drawCircle(Color.White, radius = w * 0.26f, center = Offset(w / 2, h * 0.42f), style = Stroke(stroke))
            drawLine(Color.White, Offset(w / 2, h * 0.68f), Offset(w / 2, h * 0.95f), stroke, StrokeCap.Round)
            return@Canvas
        }
        rotate(angle) {
            drawLine(Color.White, Offset(w / 2, h * 0.88f), Offset(w / 2, h * 0.28f), stroke, StrokeCap.Round)
            val head = Path().apply {
                moveTo(w / 2, h * 0.06f)
                lineTo(w * 0.80f, h * 0.40f)
                lineTo(w * 0.20f, h * 0.40f)
                close()
            }
            drawPath(head, Color.White)
        }
    }
}

private fun statusLine(
    environment: DrishyaState.Environment,
    accuracy: Float,
    headingDeg: Float?
): String {
    val where = when (environment) {
        DrishyaState.Environment.OUTDOOR -> "Outdoors"
        DrishyaState.Environment.INDOOR -> "Indoors — outdoor guidance is limited here"
        else -> "Working out where you are"
    }
    val gps = if (accuracy > 0f) "GPS ±${accuracy.roundToInt()} m" else "no GPS fix"
    val facing = headingDeg?.let {
        "facing ${com.example.drishya.navigation.OutdoorHeading.compassPoint(it)}"
    } ?: "heading unknown"
    return "$where · $gps · $facing"
}

private fun formatDistance(metres: Float): String =
    if (metres >= 1000f) "%.1f km".format(metres / 1000f) else "${metres.roundToInt()} m"

private val ACCENT = Color(0xFF4F46E5)
private val ROUTE_BLUE = Color(0xFF1A73E8)
private val ROUTE_OUTLINE = Color(0xFF0B4FB3)
private const val CAMERA_GLIDE_MS = 900
private const val OVERVIEW_PADDING_PX = 160
private const val PUCK_PX = 96
private val TEXT_PRIMARY = Color(0xFF0F172A)
private val TEXT_SECONDARY = Color(0xFF64748B)
private val BANNER_GREEN = Color(0xFF0B6E4F)
private val ETA_GREEN = Color(0xFF0B7A3E)
private val ROUTE_WALKED = Color(0xFF9AA5B1)
private const val NAV_ZOOM = 17f

/** A slight lean forward while navigating, so more of the route ahead is on screen. */
private const val NAV_TILT = 35f

/** Voice zoom bounds, so "zoom out" can't strand the user looking at the whole planet. */
private const val MIN_ZOOM = 12f
private const val MAX_ZOOM = 20f

/** Clears the guidance sheet so the button never sits underneath it. */
private val RECENTRE_BOTTOM_INSET = 190.dp
