package com.traillog.steps.ui.components

import android.content.Context
import android.graphics.Color as AndroidColor
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.drawable.GradientDrawable
import java.io.File
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.outlined.CenterFocusWeak
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.traillog.steps.data.LeaderboardEntry
import com.traillog.steps.data.MemberRoute
import com.traillog.steps.data.RouteLapAnalyzer
import com.traillog.steps.data.RouteLapSummary
import com.traillog.steps.data.RoutePoint
import com.traillog.steps.data.WalkBreak
import com.traillog.steps.data.WalkLap
import com.traillog.steps.data.WalkSession
import com.traillog.steps.ui.theme.TrailPalette
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.BoundingBox
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.CustomZoomButtonsController
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import org.osmdroid.views.overlay.Polyline
import java.text.NumberFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max

private val LAP_RING_HEXES_DARK = listOf(
    "#669DF6", // Round 1: Google Fit Blue
    "#34A853", // Round 2: Google Fit Emerald
    "#FDD663", // Round 3: Google Amber
    "#F28B82", // Round 4: Google Coral
    "#AECBFA", // Round 5: Sky Blue
    "#81C995"  // Round 6: Mint Green
)

internal fun routeStartDotHex(isDark: Boolean): String = if (isDark) "#22C55E" else "#16A34A"

internal fun routeEndDotHex(isDark: Boolean): String = if (isDark) "#EF4444" else "#DC2626"

private fun buildMapDotDrawable(
    fillRgb: Int,
    casingRgb: Int,
    dotSizePx: Int,
    strokePx: Int
): GradientDrawable = GradientDrawable().apply {
    shape = GradientDrawable.OVAL
    setSize(dotSizePx, dotSizePx)
    setColor(fillRgb)
    setStroke(strokePx, casingRgb)
}

private fun addRouteStartEndMarkers(
    view: MapView,
    geoPoints: List<GeoPoint>,
    isDark: Boolean,
    casingRgb: Int,
    dotSizePx: Int,
    strokePx: Int,
    labelPrefix: String = ""
) {
    if (geoPoints.isEmpty()) return
    val startIcon = buildMapDotDrawable(
        fillRgb = AndroidColor.parseColor(routeStartDotHex(isDark)),
        casingRgb = casingRgb,
        dotSizePx = dotSizePx,
        strokePx = strokePx
    )
    val endIcon = buildMapDotDrawable(
        fillRgb = AndroidColor.parseColor(routeEndDotHex(isDark)),
        casingRgb = casingRgb,
        dotSizePx = dotSizePx,
        strokePx = strokePx
    )
    view.overlays.add(
        Marker(view).apply {
            position = geoPoints.first()
            title = if (labelPrefix.isNotBlank()) "$labelPrefix · Start" else "Start"
            icon = startIcon
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
        }
    )
    view.overlays.add(
        Marker(view).apply {
            position = geoPoints.last()
            title = if (labelPrefix.isNotBlank()) "$labelPrefix · End" else "End"
            icon = endIcon
            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
        }
    )
}

private val LAP_RING_HEXES_LIGHT = listOf(
    "#D9441A", // Round 1: Deep Vermilion
    "#B86B22", // Round 2: Ochre
    "#141412", // Round 3: Charcoal Ink
    "#6E675B", // Round 4: Warm Stone
    "#A63314", // Round 5: Rust
    "#8A7963"  // Round 6: Sandstone
)

@Composable
fun RoutePathThumbnail(
    points: List<RoutePoint>,
    lapSummary: RouteLapSummary? = null,
    selectedLapNumber: Int? = null,
    strokeColorOverride: Color? = null,
    cornerRadiusDp: Int = 16,
    modifier: Modifier = Modifier
) {
    val analyzed = remember(points, lapSummary) {
        lapSummary ?: RouteLapAnalyzer.analyze(points)
    }
    Box(
        modifier = modifier
            .clip(RoundedCornerShape(cornerRadiusDp.dp))
            .background(TrailPalette.DayMapCanvas),
        contentAlignment = Alignment.Center
    ) {
        if (points.size < 2) {
            Text(
                text = if (points.size == 1) "Acquiring GPS path..." else "Step walk (no GPS fix)",
                style = MaterialTheme.typography.bodyMedium,
                color = TrailPalette.InkSecondary
            )
        } else {
            val isDark = TrailPalette.isDark
            val ringHexes = if (isDark) LAP_RING_HEXES_DARK else LAP_RING_HEXES_LIGHT
            val routeColor = strokeColorOverride ?: TrailPalette.VermilionRoute
            val startColor = Color(AndroidColor.parseColor(routeStartDotHex(isDark)))
            val endColor = Color(AndroidColor.parseColor(routeEndDotHex(isDark)))
            val strokeRingColor = TrailPalette.StoneElevated
            Canvas(modifier = Modifier.fillMaxSize()) {
                val minSide = minOf(size.width, size.height)
                val isCompactThumb = minSide < 90.dp.toPx()
                val pad = if (isCompactThumb) (minSide * 0.16f).coerceAtLeast(4.dp.toPx()) else 18.dp.toPx()
                val w = (size.width - pad * 2f).coerceAtLeast(1f)
                val h = (size.height - pad * 2f).coerceAtLeast(1f)

                val avgLatRad = Math.toRadians(points.map { it.lat }.average())
                val lonScale = cos(avgLatRad).coerceAtLeast(0.2)

                val xs = points.map { it.lng * lonScale }
                val ys = points.map { it.lat }
                val minX = xs.min()
                val maxX = xs.max()
                val minY = ys.min()
                val maxY = ys.max()

                val spanX = (maxX - minX).coerceAtLeast(1e-5)
                val spanY = (maxY - minY).coerceAtLeast(1e-5)
                val scale = minOf(w / spanX, h / spanY)

                val drawnW = spanX * scale
                val drawnH = spanY * scale
                val offsetX = pad + (w - drawnW) / 2.0
                val offsetY = pad + (h - drawnH) / 2.0

                fun toOffset(pt: RoutePoint): Offset {
                    val px = (offsetX + (pt.lng * lonScale - minX) * scale).toFloat()
                    val py = (offsetY + (maxY - pt.lat) * scale).toFloat()
                    return Offset(px, py)
                }

                val lapsToDraw = analyzed.laps.filter { it.points.size >= 2 }
                if (lapsToDraw.size >= 2) {
                    val centerOffset = (lapsToDraw.size - 1) / 2f
                    val stepPx = if (isCompactThumb) 1.0.dp.toPx() else 2.2.dp.toPx()
                    lapsToDraw.forEachIndexed { idx, lap ->
                        val isFocused = selectedLapNumber == null || selectedLapNumber == lap.lapNumber
                        val baseColor = strokeColorOverride
                            ?: Color(AndroidColor.parseColor(ringHexes[idx % ringHexes.size]))
                        val color = if (isFocused) baseColor else baseColor.copy(alpha = 0.22f)
                        val strokeWidth = when {
                            isCompactThumb -> 2.0.dp.toPx()
                            selectedLapNumber == lap.lapNumber -> 4.6.dp.toPx()
                            else -> 3.2.dp.toPx()
                        }
                        val rawOffsets = lap.points.map(::toOffset)
                        val laneOffsets = offsetCanvasPolyline(rawOffsets, (idx - centerOffset) * stepPx)
                        val path = Path().apply {
                            moveTo(laneOffsets.first().x, laneOffsets.first().y)
                            for (i in 1 until laneOffsets.size) {
                                lineTo(laneOffsets[i].x, laneOffsets[i].y)
                            }
                        }
                        drawPath(
                            path = path,
                            color = color,
                            style = Stroke(
                                width = strokeWidth,
                                cap = StrokeCap.Round,
                                join = StrokeJoin.Round
                            )
                        )
                    }
                } else {
                    val screenPts = points.map(::toOffset)
                    val path = Path().apply {
                        moveTo(screenPts.first().x, screenPts.first().y)
                        for (i in 1 until screenPts.size) {
                            lineTo(screenPts[i].x, screenPts[i].y)
                        }
                    }
                    drawPath(
                        path = path,
                        color = routeColor,
                        style = Stroke(
                            width = if (isCompactThumb) 2.2.dp.toPx() else 4.dp.toPx(),
                            cap = StrokeCap.Round,
                            join = StrokeJoin.Round
                        )
                    )
                }

                val firstScreen = toOffset(points.first())
                val lastScreen = toOffset(points.last())
                val outerRadius = if (isCompactThumb) 3.4.dp.toPx() else 6.dp.toPx()
                val innerRadius = if (isCompactThumb) 2.2.dp.toPx() else 4.dp.toPx()
                drawCircle(color = strokeRingColor, radius = outerRadius, center = firstScreen)
                drawCircle(color = startColor, radius = innerRadius, center = firstScreen)
                drawCircle(color = strokeRingColor, radius = outerRadius, center = lastScreen)
                drawCircle(color = endColor, radius = innerRadius, center = lastScreen)
            }
        }
    }
}

private fun offsetCanvasPolyline(pts: List<Offset>, lateralPx: Float): List<Offset> {
    if (pts.size < 2 || lateralPx == 0f) return pts
    return pts.mapIndexed { idx, cur ->
        val prev = pts[(idx - 1).coerceAtLeast(0)]
        val next = pts[(idx + 1).coerceAtMost(pts.lastIndex)]
        val dx = next.x - prev.x
        val dy = next.y - prev.y
        val len = hypot(dx, dy)
        if (len < 1e-3f) {
            cur
        } else {
            val nx = -dy / len
            val ny = dx / len
            Offset(cur.x + nx * lateralPx, cur.y + ny * lateralPx)
        }
    }
}

@Composable
fun WalkSessionItem(
    walk: WalkSession,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val km = walk.distanceMeters / 1000.0
    val durationMin = max(1, (walk.durationMs / 60_000L).toInt())
    val lapSummary = remember(walk.id, walk.points.size) {
        RouteLapAnalyzer.analyze(walk.points)
    }
    val breakMs = remember(walk.id, walk.breaks, walk.points.size) { walk.totalBreakMs }

    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(18.dp))
            .background(TrailPalette.StoneSurface)
            .clickable(onClick = onClick)
            .padding(12.dp)
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(176.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(TrailPalette.DayMapCanvas)
        ) {
            if (walk.points.size >= 2) {
                RoutePathThumbnail(
                    points = walk.points,
                    lapSummary = lapSummary,
                    modifier = Modifier.fillMaxSize()
                )
                OsmRouteMapView(
                    points = walk.points,
                    lapSummary = lapSummary,
                    interactive = false,
                    modifier = Modifier.fillMaxSize()
                )
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(onClick = onClick)
                )
            } else {
                RoutePathThumbnail(
                    points = walk.points,
                    lapSummary = lapSummary,
                    modifier = Modifier.fillMaxSize()
                )
            }
            if (lapSummary.completedRounds >= 2) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(10.dp)
                        .clip(RoundedCornerShape(999.dp))
                        .background(TrailPalette.PuttyGround.copy(alpha = 0.90f))
                        .padding(horizontal = 10.dp, vertical = 5.dp)
                ) {
                    Text(
                        text = "${lapSummary.completedRounds} rounds",
                        style = MaterialTheme.typography.labelMedium,
                        color = TrailPalette.Vermilion
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = walk.title,
                    style = MaterialTheme.typography.titleMedium,
                    color = TrailPalette.InkPrimary
                )
                Spacer(modifier = Modifier.height(2.dp))
                val roundPrefix = if (lapSummary.completedRounds >= 2) {
                    "${lapSummary.completedRounds} rounds · "
                } else {
                    ""
                }
                val breakSuffix = if (breakMs >= 60_000L) {
                    " · ${formatDuration(breakMs)} break"
                } else {
                    ""
                }
                Text(
                    text = "$roundPrefix%.2f km · %s%s · %s".format(
                        km,
                        formatDuration(walk.durationMs, durationMin),
                        breakSuffix,
                        formatTimeRange(walk.startTimeMs, walk.endTimeMs)
                    ),
                    style = MaterialTheme.typography.bodyMedium,
                    color = TrailPalette.InkSecondary
                )
            }
            Spacer(modifier = Modifier.width(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    text = "Map",
                    style = MaterialTheme.typography.labelLarge,
                    color = TrailPalette.Vermilion
                )
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    imageVector = Icons.AutoMirrored.Outlined.ArrowForward,
                    contentDescription = "Open map",
                    tint = TrailPalette.Vermilion,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
    }
}

@Composable
fun RouteDetailDialog(
    walk: WalkSession,
    onDismiss: () -> Unit,
    onDelete: (Long) -> Unit,
    isLive: Boolean = false,
    canDelete: Boolean = true,
    subtitleOverride: String? = null
) {
    val context = LocalContext.current
    val nf = NumberFormat.getIntegerInstance()
    var confirmDelete by remember { mutableStateOf(false) }
    val lapSummary = remember(walk.id, walk.points.size) {
        RouteLapAnalyzer.analyze(walk.points)
    }
    val effectiveBreaks = remember(walk.id, walk.breaks, walk.points.size) {
        walk.effectiveBreaks
    }
    val totalBreakMs = remember(walk.id, effectiveBreaks, walk.elapsedSpanMs) {
        walk.totalBreakMs
    }
    var breakDetailsExpanded by remember(walk.id) { mutableStateOf(false) }
    // 0 means "All rounds"; > 0 highlights that specific round number
    var selectedLapNumber by remember(walk.id) { mutableIntStateOf(0) }
    var recenterTrigger by remember(walk.id) { mutableIntStateOf(0) }
    val prettyDate = remember(walk.date) {
        runCatching {
            LocalDate.parse(walk.date)
                .format(DateTimeFormatter.ofPattern("EEE, MMM d", Locale.getDefault()))
        }.getOrElse { walk.date }
    }

    BackHandler(onBack = onDismiss)

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = TrailPalette.PuttyGround
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = walk.title,
                        style = MaterialTheme.typography.headlineSmall,
                        color = TrailPalette.InkPrimary
                    )
                    Text(
                        text = when {
                            subtitleOverride != null -> subtitleOverride
                            isLive -> "Walking now · Saves automatically"
                            else -> "$prettyDate · ${formatTimeRange(walk.startTimeMs, walk.endTimeMs)}"
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = if (isLive) TrailPalette.Vermilion else TrailPalette.InkSecondary
                    )
                }
                IconButton(onClick = { renderAndShareWalkCard(context, walk, lapSummary) }) {
                    Icon(
                        imageVector = Icons.Outlined.Share,
                        contentDescription = "Share walk card",
                        tint = TrailPalette.InkPrimary
                    )
                }
                if (!isLive && canDelete) {
                    IconButton(onClick = { confirmDelete = !confirmDelete }) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "Delete walk",
                            tint = TrailPalette.InkSecondary
                        )
                    }
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Close map",
                        tint = TrailPalette.InkPrimary
                    )
                }
            }

            if (confirmDelete) {
                HorizontalDivider(color = TrailPalette.RuleLine)
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 20.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Delete this route?",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TrailPalette.InkPrimary
                    )
                    Row {
                        TextButton(onClick = { confirmDelete = false }) {
                            Text("Cancel", color = TrailPalette.InkSecondary)
                        }
                        TextButton(onClick = { onDelete(walk.id) }) {
                            Text("Delete", color = TrailPalette.CrimsonError, fontWeight = FontWeight.Bold)
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(TrailPalette.DayMapCanvas)
            ) {
                if (walk.points.size >= 2) {
                    val activeLapFilter = selectedLapNumber.takeIf { it > 0 }
                    RoutePathThumbnail(
                        points = walk.points,
                        lapSummary = lapSummary,
                        selectedLapNumber = activeLapFilter,
                        modifier = Modifier.fillMaxSize()
                    )
                    OsmRouteMapView(
                        points = walk.points,
                        lapSummary = lapSummary,
                        breaks = effectiveBreaks,
                        selectedLapNumber = activeLapFilter,
                        recenterTrigger = recenterTrigger,
                        interactive = true,
                        modifier = Modifier.fillMaxSize()
                    )
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = TrailPalette.PuttyGround.copy(alpha = 0.90f),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(12.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { recenterTrigger++ }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CenterFocusWeak,
                                contentDescription = "Fit route",
                                tint = TrailPalette.InkPrimary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "Fit",
                                style = MaterialTheme.typography.labelMedium,
                                color = TrailPalette.InkPrimary
                            )
                        }
                    }
                } else {
                    RoutePathThumbnail(
                        points = walk.points,
                        lapSummary = lapSummary,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }

            if (lapSummary.laps.size >= 2) {
                Spacer(modifier = Modifier.height(12.dp))
                val isDark = TrailPalette.isDark
                val ringHexes = if (isDark) LAP_RING_HEXES_DARK else LAP_RING_HEXES_LIGHT
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val allSelected = selectedLapNumber == 0
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (allSelected) TrailPalette.InkPrimary else TrailPalette.StoneSurface)
                            .clickable { selectedLapNumber = 0 }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = "All (${lapSummary.completedRounds} rounds)",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (allSelected) TrailPalette.PuttyGround else TrailPalette.InkPrimary
                        )
                    }
                    lapSummary.laps.forEachIndexed { idx, lap ->
                        val active = selectedLapNumber == lap.lapNumber
                        val dotColor = Color(AndroidColor.parseColor(ringHexes[idx % ringHexes.size]))
                        val label = if (lap.isComplete) {
                            "R${lap.lapNumber} · ${lap.distanceMeters.toInt()}m"
                        } else {
                            "Tail · ${lap.distanceMeters.toInt()}m"
                        }
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (active) TrailPalette.InkPrimary else TrailPalette.StoneSurface)
                                .clickable {
                                    selectedLapNumber = if (active) 0 else lap.lapNumber
                                }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(dotColor)
                            )
                            Text(
                                text = label,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (active) TrailPalette.PuttyGround else TrailPalette.InkPrimary
                            )
                        }
                    }
                }
            }

            val km = walk.distanceMeters / 1000.0
            val hours = walk.durationMs / 3_600_000.0
            val speedKmh = if (hours > 0.01 && km > 0.02) km / hours else 0.0
            val paceText = if (km > 0.05 && walk.durationMs > 0L) {
                val totalSecPerKm = ((walk.durationMs / 1000.0) / km).toInt()
                "%d:%02d /km".format(totalSecPerKm / 60, totalSecPerKm % 60)
            } else {
                "--"
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 24.dp, vertical = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    MinimalMetric("%.2f km".format(km), "Distance")
                    MinimalMetric(
                        value = formatDuration(walk.durationMs, max(1, (walk.durationMs / 60_000L).toInt())),
                        label = if (totalBreakMs >= 60_000L) "Walk time (active)" else "Walk time",
                        modifier = if (effectiveBreaks.isNotEmpty()) {
                            Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .clickable { breakDetailsExpanded = !breakDetailsExpanded }
                                .padding(horizontal = 4.dp, vertical = 2.dp)
                        } else {
                            Modifier
                        }
                    )
                    MinimalMetric(nf.format(walk.steps), "Steps")
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    if (lapSummary.completedRounds >= 1) {
                        MinimalMetric("${lapSummary.completedRounds}", if (lapSummary.completedRounds == 1) "Round" else "Rounds")
                    } else {
                        MinimalMetric(paceText, "Avg pace")
                    }
                    MinimalMetric(if (lapSummary.completedRounds >= 1) paceText else (if (speedKmh > 0.0) "%.1f km/h".format(speedKmh) else "--"), if (lapSummary.completedRounds >= 1) "Avg pace" else "Avg speed")
                    MinimalMetric("${walk.points.size} pts", "GPS trace")
                }
                if (effectiveBreaks.isNotEmpty()) {
                    val breakColor = if (TrailPalette.isDark) Color(0xFFE09F5A) else Color(0xFFB86B22)
                    val breakTitle = if (effectiveBreaks.size == 1) {
                        "Break time · ${formatDuration(totalBreakMs)} not counted"
                    } else {
                        "${effectiveBreaks.size} breaks · ${formatDuration(totalBreakMs)} not counted"
                    }
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(TrailPalette.StoneSurface)
                            .clickable { breakDetailsExpanded = !breakDetailsExpanded }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.weight(1f)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(breakColor)
                                )
                                Text(
                                    text = breakTitle,
                                    style = MaterialTheme.typography.labelLarge,
                                    color = TrailPalette.InkPrimary
                                )
                            }
                            Text(
                                text = if (breakDetailsExpanded) "Hide" else "Details",
                                style = MaterialTheme.typography.labelMedium,
                                color = TrailPalette.Vermilion
                            )
                        }
                        if (breakDetailsExpanded) {
                            HorizontalDivider(color = TrailPalette.RuleLine)
                            effectiveBreaks.forEachIndexed { idx, brk ->
                                val breakDur = formatDuration(brk.durationMs, fallbackMin = 1)
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = if (effectiveBreaks.size == 1) {
                                            "Break · ${formatTimeRange(brk.startTimeMs, brk.endTimeMs)}"
                                        } else {
                                            "Break ${idx + 1} · ${formatTimeRange(brk.startTimeMs, brk.endTimeMs)}"
                                        },
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = TrailPalette.InkSecondary
                                    )
                                    Text(
                                        text = "$breakDur break time",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = breakColor
                                    )
                                }
                            }
                            Text(
                                text = "Walked ${formatDuration(walk.durationMs)} + ${formatDuration(totalBreakMs)} break = ${formatDuration(walk.elapsedSpanMs)} span",
                                style = MaterialTheme.typography.labelMedium,
                                color = TrailPalette.InkSecondary
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DayWalksSheet(
    dateLabel: String,
    steps: Int,
    walks: List<WalkSession>,
    onDismiss: () -> Unit,
    onOpenWalk: (WalkSession) -> Unit,
    onMergeWalks: () -> Unit = {}
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val nf = NumberFormat.getIntegerInstance()
    val mappedKm = walks.sumOf { it.distanceMeters } / 1000.0
    val km = if (mappedKm > 0.0) mappedKm else steps * 0.00074
    val isDark = TrailPalette.isDark

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = TrailPalette.PuttyGround,
        contentColor = TrailPalette.InkPrimary,
        modifier = Modifier.statusBarsPadding()
    ) {
        val view = LocalView.current
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.let { window ->
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = !isDark
                controller.isAppearanceLightNavigationBars = !isDark
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = dateLabel,
                        style = MaterialTheme.typography.headlineSmall,
                        color = TrailPalette.InkPrimary
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "%s steps · %.2f km · %d %s".format(
                            nf.format(steps),
                            km,
                            walks.size,
                            if (walks.size == 1) "walk" else "walks"
                        ),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TrailPalette.InkSecondary
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Close",
                        tint = TrailPalette.InkPrimary
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(color = TrailPalette.RuleLine)

            if (walks.size >= 2) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp),
                    horizontalArrangement = Arrangement.End
                ) {
                    TextButton(onClick = onMergeWalks) {
                        Text(
                            text = "Combine into 1 walk",
                            style = MaterialTheme.typography.labelLarge,
                            color = TrailPalette.Vermilion
                        )
                    }
                }
            }

            if (walks.isEmpty()) {
                Text(
                    text = "No outdoor routes recorded on this day.\nYour step count for the day is still saved above.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = TrailPalette.InkSecondary,
                    modifier = Modifier.padding(top = 24.dp, bottom = 44.dp)
                )
            } else {
                LazyColumn(
                    verticalArrangement = Arrangement.spacedBy(16.dp),
                    contentPadding = PaddingValues(top = 18.dp, bottom = 32.dp)
                ) {
                    items(walks, key = { it.id }) { walk ->
                        WalkSessionItem(
                            walk = walk,
                            onClick = { onOpenWalk(walk) }
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun MinimalMetric(
    value: String,
    label: String,
    modifier: Modifier = Modifier
) {
    Column(modifier = modifier) {
        Text(
            text = value,
            style = MaterialTheme.typography.headlineSmall,
            color = TrailPalette.InkPrimary
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            color = TrailPalette.InkSecondary
        )
    }
}

@Volatile
private var osmConfigured = false

private fun ensureOsmConfigured(context: Context) {
    if (osmConfigured) return
    synchronized(TileSourceFactory.MAPNIK) {
        if (osmConfigured) return
        val appCtx = context.applicationContext
        val cfg = Configuration.getInstance()
        cfg.load(appCtx, appCtx.getSharedPreferences("osmdroid_prefs", Context.MODE_PRIVATE))
        val cacheBase = File(appCtx.cacheDir, "osmdroid").apply { mkdirs() }
        val tileCache = File(cacheBase, "tiles").apply { mkdirs() }
        cfg.osmdroidBasePath = cacheBase
        cfg.osmdroidTileCache = tileCache
        cfg.userAgentValue = "TrailLog/1.2 (com.traillog.steps)"
        cfg.tileDownloadThreads = 8.toShort()
        cfg.tileFileSystemThreads = 4.toShort()
        cfg.tileDownloadMaxQueueSize = 48.toShort()
        cfg.cacheMapTileCount = 256.toShort()
        cfg.tileFileSystemCacheMaxBytes = 150L * 1024L * 1024L
        cfg.expirationOverrideDuration = 7L * 24L * 3600L * 1000L
        osmConfigured = true
    }
}

@Composable
private fun rememberDarkTileFilter(): ColorMatrixColorFilter = remember {
    // Luminance invert keeping natural green parks, amber roads, and blue water on charcoal ground
    ColorMatrixColorFilter(
        ColorMatrix(
            floatArrayOf(
                0.4943f, -1.2301f, -0.1242f, 0f, 239.7f,
                -0.3657f, -0.3701f, -0.1242f, 0f, 239.7f,
                -0.3657f, -1.2301f, 0.7358f, 0f, 239.7f,
                0f, 0f, 0f, 1f, 0f
            )
        )
    )
}

@Composable
private fun rememberManagedOsmMapView(interactive: Boolean): MapView {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mapView = remember(context, interactive) {
        ensureOsmConfigured(context)
        object : MapView(context) {
            override fun onInterceptTouchEvent(ev: android.view.MotionEvent?): Boolean {
                return if (interactive) super.onInterceptTouchEvent(ev) else false
            }

            override fun dispatchTouchEvent(ev: android.view.MotionEvent?): Boolean {
                if (interactive) {
                    parent?.requestDisallowInterceptTouchEvent(true)
                    return super.dispatchTouchEvent(ev)
                }
                return false
            }
        }.apply {
            setTileSource(TileSourceFactory.MAPNIK)
            setUseDataConnection(true)
            setBackgroundColor(AndroidColor.TRANSPARENT)
            overlayManager.tilesOverlay.loadingBackgroundColor = AndroidColor.TRANSPARENT
            overlayManager.tilesOverlay.loadingLineColor = AndroidColor.TRANSPARENT
            isTilesScaledToDpi = true
            maxZoomLevel = 18.0
            minZoomLevel = 4.0
            setMultiTouchControls(interactive)
            isClickable = interactive
            isFocusable = interactive
            zoomController.setVisibility(
                if (interactive) {
                    CustomZoomButtonsController.Visibility.SHOW_AND_FADEOUT
                } else {
                    CustomZoomButtonsController.Visibility.NEVER
                }
            )
        }
    }

    DisposableEffect(lifecycleOwner, mapView) {
        if (lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) {
            mapView.onResume()
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_RESUME -> mapView.onResume()
                Lifecycle.Event.ON_PAUSE -> mapView.onPause()
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            mapView.onDetach()
        }
    }
    return mapView
}

internal fun computeClampedMapBounds(
    latitudes: List<Double>,
    longitudes: List<Double>,
    minSpanDeg: Double = 0.0028
): DoubleArray {
    val minLat = latitudes.minOrNull() ?: 0.0
    val maxLat = latitudes.maxOrNull() ?: 0.0
    val minLng = longitudes.minOrNull() ?: 0.0
    val maxLng = longitudes.maxOrNull() ?: 0.0
    val centerLat = (maxLat + minLat) / 2.0
    val centerLng = (maxLng + minLng) / 2.0
    val halfLat = max((maxLat - minLat) / 2.0, minSpanDeg / 2.0)
    val halfLng = max((maxLng - minLng) / 2.0, minSpanDeg / 2.0)
    return doubleArrayOf(
        (centerLat + halfLat).coerceIn(-85.0, 85.0),
        (centerLng + halfLng).coerceIn(-180.0, 180.0),
        (centerLat - halfLat).coerceIn(-85.0, 85.0),
        (centerLng - halfLng).coerceIn(-180.0, 180.0)
    )
}

private fun fitMapViewToGeoPoints(
    view: MapView,
    geoPoints: List<GeoPoint>,
    interactive: Boolean
) {
    if (geoPoints.isEmpty()) return
    val bounds = computeClampedMapBounds(
        latitudes = geoPoints.map { it.latitude },
        longitudes = geoPoints.map { it.longitude }
    )
    val clampedBox = BoundingBox(bounds[0], bounds[1], bounds[2], bounds[3])

    fun applyZoom() {
        if (!view.isAttachedToWindow) return
        val minDim = minOf(view.width, view.height)
        if (minDim > 0) {
            val pad = minOf(if (interactive) 72 else 36, (minDim / 5).coerceAtLeast(8))
            val fitOk = runCatching {
                view.zoomToBoundingBox(clampedBox, false, pad, 18.0, null)
            }.isSuccess
            if (!fitOk) {
                runCatching {
                    view.controller.setZoom(16.5)
                    view.controller.setCenter(geoPoints.first())
                }
            }
        }
    }

    if (view.width > 0 && view.height > 0) {
        view.post { applyZoom() }
    } else {
        val layoutListener = object : android.view.View.OnLayoutChangeListener {
            override fun onLayoutChange(
                v: android.view.View?,
                left: Int,
                top: Int,
                right: Int,
                bottom: Int,
                oldLeft: Int,
                oldTop: Int,
                oldRight: Int,
                oldBottom: Int
            ) {
                if (view.width > 0 && view.height > 0) {
                    view.removeOnLayoutChangeListener(this)
                    view.post { applyZoom() }
                }
            }
        }
        view.addOnLayoutChangeListener(layoutListener)
        view.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(v: android.view.View) {}
            override fun onViewDetachedFromWindow(v: android.view.View) {
                view.removeOnLayoutChangeListener(layoutListener)
                view.removeOnAttachStateChangeListener(this)
            }
        })
    }
}

@Composable
fun OsmRouteMapView(
    points: List<RoutePoint>,
    lapSummary: RouteLapSummary? = null,
    breaks: List<WalkBreak> = emptyList(),
    selectedLapNumber: Int? = null,
    recenterTrigger: Int = 0,
    interactive: Boolean = true,
    modifier: Modifier = Modifier
) {
    val isDark = TrailPalette.isDark
    val analyzed = remember(points, lapSummary) {
        lapSummary ?: RouteLapAnalyzer.analyze(points)
    }
    var hasFittedBounds by remember(points.isEmpty()) { mutableStateOf(false) }
    var lastRecenterTrigger by remember { mutableIntStateOf(recenterTrigger) }
    val darkTileFilter = rememberDarkTileFilter()
    val mapView = rememberManagedOsmMapView(interactive = interactive)

    AndroidView(
        factory = { mapView },
        modifier = modifier,
        update = { view ->
            view.setBackgroundColor(AndroidColor.TRANSPARENT)
            view.overlayManager.tilesOverlay.loadingBackgroundColor = AndroidColor.TRANSPARENT
            view.overlayManager.tilesOverlay.loadingLineColor = AndroidColor.TRANSPARENT
            view.overlayManager.tilesOverlay.setColorFilter(if (isDark) darkTileFilter else null)
            view.overlays.clear()
            val geoPoints = points.map { GeoPoint(it.lat, it.lng) }

            val casingHex = if (isDark) "#161513" else "#FAF8F2"
            val routeHex = if (isDark) "#E8643D" else "#D9441A"
            val ringHexes = if (isDark) LAP_RING_HEXES_DARK else LAP_RING_HEXES_LIGHT

            val lapsToRender = analyzed.laps.filter { it.points.size >= 2 }
            if (lapsToRender.size >= 2) {
                val centerLane = (lapsToRender.size - 1) / 2.0
                val laneStepMeters = 2.6
                val laneLines = lapsToRender.mapIndexed { idx, lap ->
                    val shifted = offsetGeoPoints(
                        points = lap.points,
                        lateralMeters = (idx - centerLane) * laneStepMeters
                    )
                    val focused = selectedLapNumber == null || selectedLapNumber == lap.lapNumber
                    val hexColor = AndroidColor.parseColor(ringHexes[idx % ringHexes.size])
                    Triple(lap, shifted, focused to hexColor)
                }

                // Draw unfocused laps underneath first, focused laps on top
                val orderedLanes = laneLines.sortedBy { if (it.third.first) 1 else 0 }
                orderedLanes.forEach { (lap, laneGeoPoints, focusColor) ->
                    val (focused, baseRgb) = focusColor
                    val alpha = if (focused) 245 else 72
                    val argb = (alpha shl 24) or (baseRgb and 0x00FFFFFF)
                    val casingAlpha = if (focused) 210 else 45
                    val casingRgb = AndroidColor.parseColor(casingHex)
                    val casingArgb = (casingAlpha shl 24) or (casingRgb and 0x00FFFFFF)

                    val casingLine = Polyline().apply {
                        setPoints(laneGeoPoints)
                        outlinePaint.color = casingArgb
                        outlinePaint.strokeWidth = if (selectedLapNumber == lap.lapNumber) 18f else 13f
                        outlinePaint.isAntiAlias = true
                    }
                    val coreLine = Polyline().apply {
                        setPoints(laneGeoPoints)
                        outlinePaint.color = argb
                        outlinePaint.strokeWidth = if (selectedLapNumber == lap.lapNumber) 11f else 7.5f
                        outlinePaint.isAntiAlias = true
                    }
                    view.overlays.add(casingLine)
                    view.overlays.add(coreLine)
                }
            } else {
                val casingLine = Polyline().apply {
                    setPoints(geoPoints)
                    outlinePaint.color = AndroidColor.parseColor(casingHex)
                    outlinePaint.strokeWidth = 17f
                    outlinePaint.isAntiAlias = true
                }
                val coreLine = Polyline().apply {
                    setPoints(geoPoints)
                    outlinePaint.color = AndroidColor.parseColor(routeHex)
                    outlinePaint.strokeWidth = 10f
                    outlinePaint.isAntiAlias = true
                }
                view.overlays.add(casingLine)
                view.overlays.add(coreLine)
            }

            if (geoPoints.isNotEmpty()) {
                val casingRgb = AndroidColor.parseColor(casingHex)
                val dotSizePx = (14 * view.context.resources.displayMetrics.density).toInt().coerceAtLeast(24)
                val strokePx = (3 * view.context.resources.displayMetrics.density).toInt().coerceAtLeast(4)
                addRouteStartEndMarkers(
                    view = view,
                    geoPoints = geoPoints,
                    isDark = isDark,
                    casingRgb = casingRgb,
                    dotSizePx = dotSizePx,
                    strokePx = strokePx
                )

                val breakHex = if (isDark) "#E09F5A" else "#B86B22"
                val breakSizePx = (12 * view.context.resources.displayMetrics.density).toInt().coerceAtLeast(20)
                val breakStrokePx = (2.5f * view.context.resources.displayMetrics.density).toInt().coerceAtLeast(3)
                val breakIcon = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setSize(breakSizePx, breakSizePx)
                    setColor(AndroidColor.parseColor(breakHex))
                    setStroke(breakStrokePx, AndroidColor.parseColor(casingHex))
                }
                for (brk in breaks) {
                    val bLat = brk.lat ?: continue
                    val bLng = brk.lng ?: continue
                    val breakDur = formatDuration(brk.durationMs, fallbackMin = 1)
                    view.overlays.add(
                        Marker(view).apply {
                            position = GeoPoint(bLat, bLng)
                            title = "Break time · $breakDur"
                            snippet = "${formatTimeRange(brk.startTimeMs, brk.endTimeMs)} · Not counted in walk time"
                            icon = breakIcon
                            setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                        }
                    )
                }

                val shouldFitBounds = !interactive || !hasFittedBounds || recenterTrigger != lastRecenterTrigger
                if (shouldFitBounds) {
                    hasFittedBounds = true
                    lastRecenterTrigger = recenterTrigger
                    fitMapViewToGeoPoints(view, geoPoints, interactive)
                }
            }
            view.invalidate()
        }
    )
}

private fun routeKey(route: MemberRoute): String = "${route.deviceId}:${route.remoteId}"

@Composable
fun OsmMultiRouteMapView(
    routes: List<MemberRoute>,
    selectedRouteKey: String? = null,
    recenterTrigger: Int = 0,
    interactive: Boolean = true,
    modifier: Modifier = Modifier
) {
    val isDark = TrailPalette.isDark
    var hasFittedBounds by remember(routes.isEmpty()) { mutableStateOf(false) }
    var lastRecenterTrigger by remember { mutableIntStateOf(recenterTrigger) }
    var lastFocusedKey by remember { mutableStateOf(selectedRouteKey) }
    val darkTileFilter = rememberDarkTileFilter()
    val mapView = rememberManagedOsmMapView(interactive = interactive)

    AndroidView(
        factory = { mapView },
        modifier = modifier,
        update = { view ->
            view.setBackgroundColor(AndroidColor.TRANSPARENT)
            view.overlayManager.tilesOverlay.loadingBackgroundColor = AndroidColor.TRANSPARENT
            view.overlayManager.tilesOverlay.loadingLineColor = AndroidColor.TRANSPARENT
            view.overlayManager.tilesOverlay.setColorFilter(if (isDark) darkTileFilter else null)
            view.overlays.clear()

            val casingHex = if (isDark) "#161513" else "#FAF8F2"
            val ringHexes = if (isDark) LAP_RING_HEXES_DARK else LAP_RING_HEXES_LIGHT
            val casingRgb = AndroidColor.parseColor(casingHex)
            val validRoutes = routes.filter { it.points.size >= 2 }

            // Assign a consistent editorial color per member (or per path if single member)
            val distinctDevices = validRoutes.map { it.deviceId }.distinct()
            val colorByKey = validRoutes.mapIndexed { idx, r ->
                val colorIdx = if (distinctDevices.size > 1) {
                    distinctDevices.indexOf(r.deviceId).coerceAtLeast(0)
                } else {
                    idx
                }
                routeKey(r) to AndroidColor.parseColor(ringHexes[colorIdx % ringHexes.size])
            }.toMap()

            val centerIdx = (validRoutes.size - 1) / 2.0
            val prepared = validRoutes.mapIndexed { idx, r ->
                val key = routeKey(r)
                val focused = selectedRouteKey == null || selectedRouteKey == key
                val geoPts = if (validRoutes.size >= 2) {
                    offsetGeoPoints(r.points, (idx - centerIdx) * 2.4)
                } else {
                    r.points.map { GeoPoint(it.lat, it.lng) }
                }
                Triple(r, geoPts, focused to (colorByKey[key] ?: casingRgb))
            }.sortedBy { if (it.third.first) 1 else 0 }

            prepared.forEach { (r, geoPts, focusPair) ->
                val (focused, baseRgb) = focusPair
                val alpha = if (focused) 245 else 68
                val casingAlpha = if (focused) 215 else 45
                val key = routeKey(r)
                val isExactSelected = selectedRouteKey == key

                view.overlays.add(
                    Polyline().apply {
                        setPoints(geoPts)
                        outlinePaint.color = (casingAlpha shl 24) or (casingRgb and 0x00FFFFFF)
                        outlinePaint.strokeWidth = if (isExactSelected) 18f else 13f
                        outlinePaint.isAntiAlias = true
                    }
                )
                view.overlays.add(
                    Polyline().apply {
                        setPoints(geoPts)
                        outlinePaint.color = (alpha shl 24) or (baseRgb and 0x00FFFFFF)
                        outlinePaint.strokeWidth = if (isExactSelected) 11f else 8f
                        outlinePaint.isAntiAlias = true
                    }
                )
            }

            val dotSizePx = (13 * view.context.resources.displayMetrics.density).toInt().coerceAtLeast(22)
            val strokePx = (2.5f * view.context.resources.displayMetrics.density).toInt().coerceAtLeast(3)
            prepared.filter { it.third.first }.forEach { (r, geoPts, _) ->
                val labelPrefix = if (r.displayName.isNotBlank()) "${r.displayName} · ${r.title}" else r.title
                addRouteStartEndMarkers(
                    view = view,
                    geoPoints = geoPts,
                    isDark = isDark,
                    casingRgb = casingRgb,
                    dotSizePx = dotSizePx,
                    strokePx = strokePx,
                    labelPrefix = labelPrefix
                )
            }

            val fitPoints = prepared
                .filter { it.third.first }
                .flatMap { it.second }
                .ifEmpty { prepared.flatMap { it.second } }

            val focusChanged = selectedRouteKey != lastFocusedKey
            if (fitPoints.isNotEmpty() && (!hasFittedBounds || recenterTrigger != lastRecenterTrigger || focusChanged)) {
                hasFittedBounds = true
                lastRecenterTrigger = recenterTrigger
                lastFocusedKey = selectedRouteKey
                fitMapViewToGeoPoints(view, fitPoints, interactive)
            }
            view.invalidate()
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemberRoutesSheet(
    member: LeaderboardEntry,
    periodLabel: String,
    routes: List<MemberRoute>,
    isLoading: Boolean,
    errorMessage: String?,
    onDismiss: () -> Unit,
    onOpenRoute: (MemberRoute) -> Unit,
    onOpenAllOnMap: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val nf = NumberFormat.getIntegerInstance()
    val km = if (routes.isNotEmpty()) {
        routes.sumOf { it.distanceMeters } / 1000.0
    } else {
        member.totalMeters / 1000.0
    }
    val pathCount = max(routes.size, member.routeCount)
    val isDark = TrailPalette.isDark

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = TrailPalette.PuttyGround,
        contentColor = TrailPalette.InkPrimary,
        modifier = Modifier.statusBarsPadding()
    ) {
        val view = LocalView.current
        SideEffect {
            (view.parent as? DialogWindowProvider)?.window?.let { window ->
                val controller = WindowCompat.getInsetsController(window, window.decorView)
                controller.isAppearanceLightStatusBars = !isDark
                controller.isAppearanceLightNavigationBars = !isDark
            }
        }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 20.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.Top
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = member.displayName,
                            style = MaterialTheme.typography.headlineSmall,
                            color = TrailPalette.InkPrimary
                        )
                        if (member.isLiveWalking || routes.any { it.isLive }) {
                            Box(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(TrailPalette.VermilionTint)
                                    .padding(horizontal = 8.dp, vertical = 3.dp)
                            ) {
                                Text(
                                    text = "Walking now",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = TrailPalette.Vermilion
                                )
                            }
                        }
                    }
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "$periodLabel · ${nf.format(member.totalSteps)} steps · %.2f km · $pathCount ${if (pathCount == 1) "path" else "paths"}".format(km),
                        style = MaterialTheme.typography.bodyMedium,
                        color = TrailPalette.InkSecondary
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Close",
                        tint = TrailPalette.InkPrimary
                    )
                }
            }

            if (routes.isNotEmpty()) {
                Spacer(modifier = Modifier.height(14.dp))
                Button(
                    onClick = onOpenAllOnMap,
                    shape = RoundedCornerShape(14.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = TrailPalette.Vermilion,
                        contentColor = TrailPalette.OnVermilion
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                ) {
                    Text(
                        text = if (routes.size == 1) "Open Interactive Map" else "View All ${routes.size} Paths on Map",
                        style = MaterialTheme.typography.labelLarge
                    )
                }
            }

            if (!errorMessage.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = TrailPalette.InkSecondary
                )
            }

            Spacer(modifier = Modifier.height(14.dp))
            HorizontalDivider(color = TrailPalette.RuleLine)

            when {
                isLoading && routes.isEmpty() -> {
                    Text(
                        text = "Loading shared paths...",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TrailPalette.InkSecondary,
                        modifier = Modifier.padding(top = 24.dp, bottom = 44.dp)
                    )
                }

                routes.isEmpty() -> {
                    Text(
                        text = "No outdoor GPS paths shared for $periodLabel yet.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TrailPalette.InkSecondary,
                        modifier = Modifier.padding(top = 24.dp, bottom = 44.dp)
                    )
                }

                else -> {
                    LazyColumn(
                        verticalArrangement = Arrangement.spacedBy(16.dp),
                        contentPadding = PaddingValues(top = 18.dp, bottom = 32.dp)
                    ) {
                        items(routes, key = { routeKey(it) }) { route ->
                            val walk = route.toWalkSession().let { base ->
                                if (route.isLive) base.copy(title = "${base.title} · Live") else base
                            }
                            WalkSessionItem(
                                walk = walk,
                                onClick = { onOpenRoute(route) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun MultiRouteMapDialog(
    title: String,
    subtitle: String,
    routes: List<MemberRoute>,
    errorMessage: String? = null,
    onDismiss: () -> Unit,
    onInspectSingleRoute: (MemberRoute) -> Unit
) {
    val nf = NumberFormat.getIntegerInstance()
    val validRoutes = remember(routes) { routes.filter { it.points.size >= 2 } }
    val validRouteKeys = remember(validRoutes) { validRoutes.map { routeKey(it) } }
    var selectedKey by remember(validRouteKeys) { mutableStateOf<String?>(null) }
    var recenterTrigger by remember { mutableIntStateOf(0) }
    val isDark = TrailPalette.isDark
    val ringHexes = if (isDark) LAP_RING_HEXES_DARK else LAP_RING_HEXES_LIGHT
    val distinctDevices = remember(validRoutes) { validRoutes.map { it.deviceId }.distinct() }
    val focusedRoute = validRoutes.firstOrNull { routeKey(it) == selectedKey }

    BackHandler(onBack = onDismiss)

    Surface(
        modifier = Modifier.fillMaxSize(),
        color = TrailPalette.PuttyGround
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.headlineSmall,
                        color = TrailPalette.InkPrimary
                    )
                    Text(
                        text = subtitle,
                        style = MaterialTheme.typography.bodyMedium,
                        color = TrailPalette.InkSecondary
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Close map",
                        tint = TrailPalette.InkPrimary
                    )
                }
            }

            if (!errorMessage.isNullOrBlank()) {
                Text(
                    text = errorMessage,
                    style = MaterialTheme.typography.bodyMedium,
                    color = TrailPalette.InkSecondary,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
                )
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(TrailPalette.DayMapCanvas),
                contentAlignment = Alignment.Center
            ) {
                if (validRoutes.isNotEmpty()) {
                    OsmMultiRouteMapView(
                        routes = validRoutes,
                        selectedRouteKey = selectedKey,
                        recenterTrigger = recenterTrigger,
                        interactive = true,
                        modifier = Modifier.fillMaxSize()
                    )
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = TrailPalette.PuttyGround.copy(alpha = 0.90f),
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(12.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .clickable { recenterTrigger++ }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CenterFocusWeak,
                                contentDescription = "Fit routes",
                                tint = TrailPalette.InkPrimary,
                                modifier = Modifier.size(16.dp)
                            )
                            Text(
                                text = "Fit",
                                style = MaterialTheme.typography.labelMedium,
                                color = TrailPalette.InkPrimary
                            )
                        }
                    }
                } else {
                    Text(
                        text = "No shared GPS paths yet for this period.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = TrailPalette.InkSecondary
                    )
                }
            }

            if (validRoutes.isNotEmpty()) {
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val allSelected = selectedKey == null
                    Box(
                        modifier = Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (allSelected) TrailPalette.InkPrimary else TrailPalette.StoneSurface)
                            .clickable { selectedKey = null }
                            .padding(horizontal = 12.dp, vertical = 8.dp)
                    ) {
                        Text(
                            text = "All (${validRoutes.size})",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (allSelected) TrailPalette.PuttyGround else TrailPalette.InkPrimary
                        )
                    }
                    validRoutes.forEachIndexed { idx, r ->
                        val key = routeKey(r)
                        val active = selectedKey == key
                        val colorIdx = if (distinctDevices.size > 1) {
                            distinctDevices.indexOf(r.deviceId).coerceAtLeast(0)
                        } else {
                            idx
                        }
                        val dotColor = Color(AndroidColor.parseColor(ringHexes[colorIdx % ringHexes.size]))
                        val ownerPrefix = if (distinctDevices.size > 1 && r.displayName.isNotBlank()) {
                            "${r.displayName} · "
                        } else {
                            ""
                        }
                        val liveSuffix = if (r.isLive) " · Live" else ""
                        Row(
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (active) TrailPalette.InkPrimary else TrailPalette.StoneSurface)
                                .clickable { selectedKey = if (active) null else key }
                                .padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(8.dp)
                                    .clip(RoundedCornerShape(999.dp))
                                    .background(dotColor)
                            )
                            Text(
                                text = "$ownerPrefix${r.title} · %.1f km$liveSuffix".format(r.distanceMeters / 1000.0),
                                style = MaterialTheme.typography.labelMedium,
                                color = if (active) TrailPalette.PuttyGround else TrailPalette.InkPrimary
                            )
                        }
                    }
                }

                val summaryRoutes = if (focusedRoute != null) listOf(focusedRoute) else validRoutes
                val totalKm = summaryRoutes.sumOf { it.distanceMeters } / 1000.0
                val totalSteps = summaryRoutes.sumOf { it.steps }
                val walkersCount = summaryRoutes.map { it.deviceId }.distinct().size

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 24.dp, vertical = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    MinimalMetric("%.2f km".format(totalKm), "Distance")
                    MinimalMetric("${summaryRoutes.size}", if (summaryRoutes.size == 1) "Path" else "Paths")
                    if (focusedRoute != null) {
                        Button(
                            onClick = { onInspectSingleRoute(focusedRoute) },
                            shape = RoundedCornerShape(12.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = TrailPalette.Vermilion,
                                contentColor = TrailPalette.OnVermilion
                            )
                        ) {
                            Text("Details", style = MaterialTheme.typography.labelLarge)
                        }
                    } else {
                        MinimalMetric(
                            if (distinctDevices.size > 1) "$walkersCount" else nf.format(totalSteps),
                            if (distinctDevices.size > 1) "Walkers" else "Path steps"
                        )
                    }
                }
            }
        }
    }
}

private fun offsetGeoPoints(
    points: List<RoutePoint>,
    lateralMeters: Double
): List<GeoPoint> {
    if (points.size < 2 || lateralMeters == 0.0) {
        return points.map { GeoPoint(it.lat, it.lng) }
    }
    val cosLat = cos(Math.toRadians(points.first().lat)).coerceAtLeast(0.2)
    val metersPerDegLat = 111_320.0
    val metersPerDegLng = 111_320.0 * cosLat

    return points.mapIndexed { idx, cur ->
        val prev = points[(idx - 1).coerceAtLeast(0)]
        val next = points[(idx + 1).coerceAtMost(points.lastIndex)]
        val eastM = (next.lng - prev.lng) * metersPerDegLng
        val northM = (next.lat - prev.lat) * metersPerDegLat
        val len = hypot(eastM, northM)
        if (len < 0.05) {
            GeoPoint(cur.lat, cur.lng)
        } else {
            val nEast = -northM / len
            val nNorth = eastM / len
            GeoPoint(
                cur.lat + (nNorth * lateralMeters) / metersPerDegLat,
                cur.lng + (nEast * lateralMeters) / metersPerDegLng
            )
        }
    }
}

fun formatTimeRange(startMs: Long, endMs: Long): String {
    val fmt = DateTimeFormatter.ofPattern("h:mm a", Locale.getDefault())
    val zone = ZoneId.systemDefault()
    val startStr = Instant.ofEpochMilli(startMs).atZone(zone).format(fmt)
    val endStr = Instant.ofEpochMilli(endMs).atZone(zone).format(fmt)
    return "$startStr – $endStr"
}

fun formatDuration(durationMs: Long, fallbackMin: Int = 0): String {
    val totalMin = (durationMs / 60_000L).toInt().coerceAtLeast(fallbackMin)
    val hours = totalMin / 60
    val mins = totalMin % 60
    return if (hours > 0) "${hours}h ${mins}m" else "${mins}m"
}
