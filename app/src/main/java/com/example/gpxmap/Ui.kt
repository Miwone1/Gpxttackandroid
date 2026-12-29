package com.example.gpxmap

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlin.math.atan2

private val LightColors = lightColorScheme(
    primary = Color(0xFF2563EB),
    secondary = Color(0xFF6366F1),
    background = Color(0xFFF9FAFB),
    surface = Color.White
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF60A5FA),
    secondary = Color(0xFFA5B4FC),
    background = Color(0xFF111827),
    surface = Color(0xFF1F2937)
)

@Composable
fun GpxMapTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (darkTheme) DarkColors else LightColors, content = content)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ProjectsScreen(onOpen: (Long) -> Unit) {
    val ctx = LocalContext.current
    val app = ctx.applicationContext as GpxMapApp
    val projects by app.projectRepo.observeAll().collectAsState(initial = emptyList())
    val scope = rememberCoroutineScope()

    Scaffold(
        topBar = { TopAppBar(title = { Text("Проекты") }) },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                text = { Text("Новый проект") },
                icon = { Icon(Icons.Default.Add, contentDescription = null) },
                onClick = {
                    scope.launch {
                        val id = app.projectRepo.create("Новый проект")
                        onOpen(id)
                    }
                }
            )
        }
    ) { pad ->
        if (projects.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) {
                Text(
                    "Нажмите «Новый проект», чтобы начать",
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(contentPadding = pad, modifier = Modifier.fillMaxSize()) {
                items(projects, key = { it.id }) { p ->
                    Card(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 4.dp)
                            .clickable { onOpen(p.id) }
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(p.name, style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "Обновлён ${
                                        java.text.SimpleDateFormat(
                                            "dd.MM.yy HH:mm",
                                            java.util.Locale.getDefault()
                                        ).format(java.util.Date(p.updatedAt))
                                    }",
                                    style = MaterialTheme.typography.bodySmall
                                )
                            }
                            IconButton(onClick = {
                                scope.launch { app.projectRepo.deleteById(p.id) }
                            }) {
                                Icon(Icons.Default.Delete, contentDescription = "Удалить")
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MapScreen(projectId: Long, onBack: () -> Unit) {
    val app = LocalContext.current.applicationContext as GpxMapApp
    val vm: MapViewModel = viewModel()
    val state by vm.state.collectAsState()
    LaunchedEffect(projectId) { vm.loadProject(projectId) }

    val mapPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.loadMap(it) }
    }
    val gpxPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let { vm.loadGpx(it) }
    }
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(state.errorMessage) {
        state.errorMessage?.let {
            snackbar.showSnackbar(it)
            vm.clearError()
        }
    }
    val currentPoint = remember(state.currentTime, state.track) {
        state.track?.interpolateAtTime(state.currentTime)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(state.projectName, maxLines = 1) },
                navigationIcon = {
                    IconButton(onClick = {
                        vm.persist()
                        onBack()
                    }) {
                        Icon(Icons.Default.ArrowBack, contentDescription = "Назад")
                    }
                },
                actions = {
                    IconButton(onClick = { vm.resetView() }) {
                        Icon(Icons.Default.CenterFocusStrong, contentDescription = "Сброс вида")
                    }
                    IconButton(onClick = { vm.setShowSpeedSheet(true) }) {
                        Icon(Icons.Default.Palette, contentDescription = "Цвета")
                    }
                    IconButton(onClick = { vm.setShowSplitsSheet(true) }) {
                        Icon(Icons.Default.Flag, contentDescription = "КП")
                    }
                }
            )
        },
        snackbarHost = { SnackbarHost(snackbar) }
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            MapCanvas(
                mapBitmap = state.mapBitmap,
                track = state.track,
                transform = state.transform,
                viewport = state.viewport,
                splits = state.splits,
                speedScale = state.speedScale,
                currentTime = state.currentTime,
                currentPoint = currentPoint,
                calibrationPairs = state.calibrationPairs,
                pendingPixel = state.pendingPixel,
                onViewportChange = { vm.updateViewport(it) },
                onTap = { wx, wy -> vm.onCanvasTap(wx, wy) },
                modifier = Modifier.fillMaxSize()
            )

            if (state.mapBitmap == null && state.track == null) {
                Column(
                    modifier = Modifier.align(Alignment.Center),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text("Загрузите карту и GPX-трек", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Используйте кнопки ниже",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (state.track != null) {
                Hud(
                    state,
                    currentPoint,
                    Modifier.align(Alignment.TopStart).padding(12.dp)
                )
            }

            Column(
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SmallFloatingActionButton(onClick = { mapPicker.launch(arrayOf("image/*")) }) {
                        Icon(Icons.Default.Map, contentDescription = "Карта")
                    }
                    SmallFloatingActionButton(onClick = { gpxPicker.launch(arrayOf("*/*")) }) {
                        Icon(Icons.Default.Route, contentDescription = "GPX")
                    }
                    SmallFloatingActionButton(
                        onClick = {
                            vm.setMode(
                                if (state.mode == EditMode.Calibrate) EditMode.Idle else EditMode.Calibrate
                            )
                        },
                        containerColor = if (state.mode == EditMode.Calibrate)
                            MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
                    ) { Icon(Icons.Default.GpsFixed, contentDescription = "Калибровка") }
                    SmallFloatingActionButton(
                        onClick = {
                            vm.setMode(
                                if (state.mode == EditMode.PlaceSplit) EditMode.Idle else EditMode.PlaceSplit
                            )
                        },
                        containerColor = if (state.mode == EditMode.PlaceSplit)
                            MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant
                    ) { Icon(Icons.Default.Flag, contentDescription = "Поставить КП") }
                }

                if (state.mode == EditMode.Calibrate) {
                    CalibrationHint(state)
                    val tr = state.track
                    if (tr != null) {
                        ProfileChart(
                            track = tr,
                            currentTime = state.currentTime,
                            splits = emptyList(),
                            onSeek = { vm.onProfileTap(it) },
                            modifier = Modifier.fillMaxWidth().height(60.dp)
                        )
                    }
                }

                val tr = state.track
                if (tr != null) {
                    ReplayControls(
                        track = tr,
                        currentTime = state.currentTime,
                        playing = state.playing,
                        loop = state.loop,
                        speed = state.playbackSpeed,
                        onPlayPause = { vm.togglePlay() },
                        onSeek = { vm.seekTo(it) },
                        onSeekStart = { vm.seekToStart() },
                        onSeekEnd = { vm.seekToEnd() },
                        onToggleLoop = { vm.toggleLoop() },
                        onSpeedChange = { vm.setPlaybackSpeed(it) },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    }

    if (state.showSplitsSheet) {
        ModalBottomSheet(onDismissRequest = { vm.setShowSplitsSheet(false) }) {
            Box(Modifier.fillMaxWidth().height(400.dp)) {
                SplitsPanel(
                    track = state.track,
                    splits = state.splits,
                    splitMetrics = vm.splitMetrics(),
                    onRename = vm::renameSplit,
                    onDelete = vm::deleteSplit,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }
    }

    if (state.showSpeedSheet) {
        ModalBottomSheet(onDismissRequest = { vm.setShowSpeedSheet(false) }) {
            SpeedColorPanel(
                scale = state.speedScale,
                onChange = { vm.updateSpeedScale(it) },
                modifier = Modifier.fillMaxWidth()
            )
        }
    }
}

@Composable
private fun Hud(state: MapUiState, currentPoint: TrackPoint?, modifier: Modifier = Modifier) {
    Surface(
        modifier = modifier,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
        tonalElevation = 2.dp
    ) {
        Column(Modifier.padding(10.dp)) {
            val tr = state.track ?: return@Column
            Text(
                "⏱ ${Formatters.duration((state.currentTime - tr.startTime).coerceAtLeast(0))}",
                style = MaterialTheme.typography.labelMedium
            )
            currentPoint?.let {
                Text(
                    "📏 ${Formatters.distance(it.cumulativeDistance)}",
                    style = MaterialTheme.typography.labelMedium
                )
                Text(
                    "⚡ ${Formatters.speedKmh(it.speed)}",
                    style = MaterialTheme.typography.labelMedium
                )
            }
        }
    }
}

@Composable
private fun CalibrationHint(state: MapUiState) {
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.primaryContainer,
        tonalElevation = 2.dp
    ) {
        Column(Modifier.padding(10.dp)) {
            Text(
                "Калибровка: коснитесь карты → затем коснитесь профиля ниже",
                style = MaterialTheme.typography.bodySmall
            )
            Text(
                "Пар: ${state.calibrationPairs.size} • Пиксель: ${state.pendingPixel?.let { "✓" } ?: "—"} • Трек: ${state.pendingTrackLatLon?.let { "✓" } ?: "—"}",
                style = MaterialTheme.typography.labelSmall
            )
        }
    }
}

@Composable
fun MapCanvas(
    mapBitmap: ImageBitmap?,
    track: GpxTrack?,
    transform: AffineTransform,
    viewport: ViewportState,
    splits: List<Split>,
    speedScale: SpeedScale,
    currentTime: Long,
    currentPoint: TrackPoint?,
    calibrationPairs: List<CalibrationPair>,
    pendingPixel: Pair<Float, Float>?,
    onViewportChange: (ViewportState) -> Unit,
    onTap: (Float, Float) -> Unit,
    modifier: Modifier = Modifier
) {
    val currentViewport by rememberUpdatedState(viewport)

    Canvas(
        modifier = modifier
            .pointerInput(Unit) {
                detectTransformGestures { centroid, pan, zoom, _ ->
                    val s = currentViewport
                    val worldCx = centroid.x / s.zoom + s.offsetX
                    val worldCy = centroid.y / s.zoom + s.offsetY
                    val newZoom = (s.zoom * zoom).coerceIn(0.1f, 30f)
                    val newOffX = worldCx - centroid.x / newZoom
                    val newOffY = worldCy - centroid.y / newZoom
                    onViewportChange(
                        ViewportState(
                            zoom = newZoom,
                            offsetX = newOffX - pan.x / newZoom,
                            offsetY = newOffY - pan.y / newZoom
                        )
                    )
                }
            }
            .pointerInput(Unit) {
                detectTapGestures { offset ->
                    val (wx, wy) = currentViewport.screenToWorld(offset.x, offset.y)
                    onTap(wx, wy)
                }
            }
    ) {
        if (mapBitmap != null) {
            val (sx, sy) = viewport.worldToScreen(0f, 0f)
            val (ex, ey) = viewport.worldToScreen(
                mapBitmap.width.toFloat(),
                mapBitmap.height.toFloat()
            )
            drawImage(
                image = mapBitmap,
                dstOffset = IntOffset(sx.toInt(), sy.toInt()),
                dstSize = IntSize(
                    (ex - sx).toInt().coerceAtLeast(1),
                    (ey - sy).toInt().coerceAtLeast(1)
                )
            )
        }
        if (track != null && track.points.size >= 2) {
            drawTrack(track, transform, viewport, speedScale, currentTime)
        }
        if (track != null) {
            splits.forEach { sp ->
                val p = track.points.getOrNull(sp.pointIndex) ?: return@forEach
                val (wx, wy) = transform.apply(p.lon, p.lat)
                val (sx, sy) = viewport.worldToScreen(wx, wy)
                drawSplitMarker(Offset(sx, sy))
            }
        }
        if (currentPoint != null) {
            val (wx, wy) = transform.apply(currentPoint.lon, currentPoint.lat)
            val (sx, sy) = viewport.worldToScreen(wx, wy)
            val heading = track?.let { computeHeading(it, currentTime) } ?: 0f
            drawPositionMarker(Offset(sx, sy), heading)
        }
        calibrationPairs.forEach { p ->
            val (sx, sy) = viewport.worldToScreen(p.px, p.py)
            drawCircle(Color.Magenta, radius = 8f, center = Offset(sx, sy), style = Stroke(3f))
            drawCircle(Color.Magenta.copy(alpha = 0.3f), radius = 8f, center = Offset(sx, sy))
        }
        pendingPixel?.let { (wx, wy) ->
            val (sx, sy) = viewport.worldToScreen(wx, wy)
            drawCircle(Color.Yellow, radius = 10f, center = Offset(sx, sy), style = Stroke(3f))
        }
    }
}

private fun DrawScope.drawTrack(
    track: GpxTrack,
    transform: AffineTransform,
    viewport: ViewportState,
    speedScale: SpeedScale,
    currentTime: Long
) {
    val pts = track.points
    val step = if (pts.size > 2000) pts.size / 1000 else 1
    var prevScreen: Offset? = null
    var prevTime = 0L
    var i = 0
    while (i < pts.size) {
        val p = pts[i]
        val (wx, wy) = transform.apply(p.lon, p.lat)
        val (sx, sy) = viewport.worldToScreen(wx, wy)
        val cur = Offset(sx, sy)
        if (prevScreen != null) {
            val past = prevTime <= currentTime
            val color = if (past) ColorScale.speedToColor(p.speed, speedScale)
            else Color.Gray.copy(alpha = 0.35f)
            val width = if (speedScale.widthBySpeed) {
                val t = ((p.speed - speedScale.minSpeed) /
                    (speedScale.maxSpeed - speedScale.minSpeed).coerceAtLeast(0.1f))
                    .coerceIn(0f, 1f)
                (2f + t * 6f) * viewport.zoom * 0.4f
            } else 4f * viewport.zoom.coerceIn(0.5f, 2f)
            drawLine(
                color,
                prevScreen!!,
                cur,
                strokeWidth = width.coerceIn(1.5f, 20f),
                cap = StrokeCap.Round
            )
        }
        prevScreen = cur
        prevTime = p.timeMillis
        i += step
    }
    val last = pts.lastOrNull()
    val ps = prevScreen
    if (ps != null && last != null && i - step != pts.lastIndex) {
        val (wx, wy) = transform.apply(last.lon, last.lat)
        val (sx, sy) = viewport.worldToScreen(wx, wy)
        val past = prevTime <= currentTime
        val color = if (past) ColorScale.speedToColor(last.speed, speedScale)
        else Color.Gray.copy(alpha = 0.35f)
        drawLine(color, ps, Offset(sx, sy), strokeWidth = 4f, cap = StrokeCap.Round)
    }
}

private fun DrawScope.drawSplitMarker(center: Offset) {
    drawCircle(Color.White, radius = 14f, center = center)
    drawCircle(Color(0xFFEF4444), radius = 14f, center = center, style = Stroke(3f))
    drawCircle(Color(0xFFEF4444), radius = 10f, center = center)
}

private fun DrawScope.drawPositionMarker(center
