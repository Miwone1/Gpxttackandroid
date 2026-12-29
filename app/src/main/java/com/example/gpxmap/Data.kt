package com.example.gpxmap

import android.app.Application
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.room.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.util.UUID

@Entity(tableName = "projects")
data class ProjectEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val mapPath: String? = null,
    val gpxPath: String? = null,
    val calibrationJson: String = "[]",
    val splitsJson: String = "[]",
    val speedScaleJson: String = "{}",
    val viewportJson: String = "{}",
    val updatedAt: Long = System.currentTimeMillis()
)

@Dao
interface ProjectDao {
    @Query("SELECT * FROM projects ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ProjectEntity>>

    @Query("SELECT * FROM projects WHERE id = :id")
    suspend fun getById(id: Long): ProjectEntity?

    @Insert suspend fun insert(e: ProjectEntity): Long
    @Update suspend fun update(e: ProjectEntity)
    @Delete suspend fun delete(e: ProjectEntity)

    @Query("DELETE FROM projects WHERE id = :id")
    suspend fun deleteById(id: Long)
}

@Database(entities = [ProjectEntity::class], version = 1, exportSchema = false)
abstract class AppDatabase : RoomDatabase() {
    abstract fun projectDao(): ProjectDao

    companion object {
        fun build(context: Context) =
            Room.databaseBuilder(context, AppDatabase::class.java, "gpxmap.db")
                .fallbackToDestructiveMigration()
                .build()
    }
}

class ProjectRepository(private val dao: ProjectDao) {
    fun observeAll(): Flow<List<ProjectEntity>> = dao.observeAll()
    suspend fun getById(id: Long) = dao.getById(id)
    suspend fun create(name: String): Long = dao.insert(ProjectEntity(name = name))
    suspend fun save(entity: ProjectEntity) = dao.update(entity.copy(updatedAt = System.currentTimeMillis()))
    suspend fun deleteById(id: Long) = dao.deleteById(id)
}

class FileRepository(private val context: Context) {
    private val mapsDir = File(context.filesDir, "maps").apply { mkdirs() }
    private val gpxDir = File(context.filesDir, "gpx").apply { mkdirs() }

    fun copyImage(uri: Uri): File {
        val ext = context.contentResolver.getType(uri)?.substringAfter("/") ?: "png"
        val file = File(mapsDir, "map_${UUID.randomUUID()}.$ext")
        context.contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        return file
    }

    fun copyGpx(uri: Uri): File {
        val file = File(gpxDir, "track_${UUID.randomUUID()}.gpx")
        context.contentResolver.openInputStream(uri)?.use { input ->
            file.outputStream().use { input.copyTo(it) }
        }
        return file
    }
}

data class MapUiState(
    val projectId: Long = 0,
    val projectName: String = "Project",
    val mapBitmap: ImageBitmap? = null,
    val mapPath: String? = null,
    val gpxPath: String? = null,
    val track: GpxTrack? = null,
    val transform: AffineTransform = AffineTransform(),
    val calibrationPairs: List<CalibrationPair> = emptyList(),
    val pendingPixel: Pair<Float, Float>? = null,
    val pendingTrackLatLon: LatLon? = null,
    val splits: List<Split> = emptyList(),
    val speedScale: SpeedScale = SpeedScale(),
    val viewport: ViewportState = ViewportState(),
    val mode: EditMode = EditMode.Idle,
    val playing: Boolean = false,
    val loop: Boolean = false,
    val currentTime: Long = 0L,
    val playbackSpeed: Float = 1f,
    val errorMessage: String? = null,
    val loading: Boolean = false,
    val showSplitsSheet: Boolean = false,
    val showSpeedSheet: Boolean = false
)

class MapViewModel(app: Application) : AndroidViewModel(app) {
    private val repo = (app as GpxMapApp).projectRepo
    private val fileRepo = (app as GpxMapApp).fileRepo
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    private val _state = MutableStateFlow(MapUiState())
    val state: StateFlow<MapUiState> = _state.asStateFlow()

    private var playbackJob: Job? = null

    fun loadProject(id: Long) = viewModelScope.launch {
        _state.update { it.copy(loading = true) }
        val e = repo.getById(id) ?: return@launch
        val track = e.gpxPath?.let { path ->
            File(path).takeIf { it.exists() }?.let { f ->
                try {
                    f.inputStream().use { GpxParser.parse(it) }
                } catch (_: Exception) {
                    null
                }
            }
        }
        val bitmap = e.mapPath?.let { path ->
            File(path).takeIf { it.exists() }?.let { f ->
                try {
                    BitmapFactory.decodeFile(f.absolutePath)?.asImageBitmap()
                } catch (_: Exception) {
                    null
                }
            }
        }
        val pairs = runCatching { json.decodeFromString<List<CalibrationPair>>(e.calibrationJson) }
            .getOrDefault(emptyList())
        val splits = runCatching { json.decodeFromString<List<Split>>(e.splitsJson) }
            .getOrDefault(emptyList())
        val scale = runCatching { json.decodeFromString<SpeedScale>(e.speedScaleJson) }
            .getOrDefault(SpeedScale())
        val viewport = runCatching { json.decodeFromString<ViewportState>(e.viewportJson) }
            .getOrDefault(ViewportState())

        _state.update {
            it.copy(
                projectId = e.id,
                projectName = e.name,
                mapBitmap = bitmap,
                mapPath = e.mapPath,
                gpxPath = e.gpxPath,
                track = track,
                calibrationPairs = pairs,
                transform = if (pairs.size >= 2) AffineTransform.fit(pairs) else AffineTransform(),
                splits = splits,
                speedScale = scale,
                viewport = viewport,
                currentTime = track?.startTime ?: 0L,
                loading = false
            )
        }
    }

    fun loadMap(uri: Uri) = viewModelScope.launch {
        try {
            val file = withContext(Dispatchers.IO) { fileRepo.copyImage(uri) }
            val bmp = withContext(Dispatchers.IO) { BitmapFactory.decodeFile(file.absolutePath) }
            if (bmp == null) {
                _state.update { it.copy(errorMessage = "Не удалось открыть изображение") }
                return@launch
            }
            _state.update { it.copy(mapBitmap = bmp.asImageBitmap(), mapPath = file.absolutePath) }
            persist()
        } catch (e: Exception) {
            _state.update { it.copy(errorMessage = "Ошибка загрузки карты: ${e.message}") }
        }
    }

    fun loadGpx(uri: Uri) = viewModelScope.launch {
        try {
            val file = withContext(Dispatchers.IO) { fileRepo.copyGpx(uri) }
            val track = withContext(Dispatchers.IO) {
                file.inputStream().use { GpxParser.parse(it) }
            }
            if (track.points.isEmpty()) {
                _state.update { it.copy(errorMessage = "GPX не содержит точек трека") }
                return@launch
            }
            _state.update {
                it.copy(
                    gpxPath = file.absolutePath,
                    track = track,
                    currentTime = track.startTime,
                    splits = emptyList()
                )
            }
            persist()
        } catch (e: Exception) {
            _state.update { it.copy(errorMessage = "Ошибка GPX: ${e.message}") }
        }
    }

    fun updateViewport(v: ViewportState) {
        _state.update { it.copy(viewport = v) }
    }

    fun resetView() {
        _state.update { it.copy(viewport = ViewportState()) }
    }

    fun setMode(mode: EditMode) {
        _state.update { it.copy(mode = mode, pendingPixel = null, pendingTrackLatLon = null) }
    }

    fun onCanvasTap(worldX: Float, worldY: Float) {
        val s = _state.value
        when (s.mode) {
            EditMode.Idle -> {}
            EditMode.Calibrate -> {
                _state.update { it.copy(pendingPixel = worldX to worldY) }
                tryAddPair()
            }
            EditMode.PlaceSplit -> {
                val tr = s.track ?: return
                val idx = nearestTrackPoint(tr, s.transform, worldX, worldY, 60f / s.viewport.zoom)
                if (idx != null) addSplit(idx)
            }
        }
    }

    fun onProfileTap(timeMillis: Long) {
        if (_state.value.mode != EditMode.Calibrate) return
        val tr = _state.value.track ?: return
        var bestIdx = 0
        var bestDiff = Long.MAX_VALUE
        tr.points.forEachIndexed { i, p ->
            val d = kotlin.math.abs(p.timeMillis - timeMillis)
            if (d < bestDiff) {
                bestDiff = d
                bestIdx = i
            }
        }
        val p = tr.points[bestIdx]
        _state.update { it.copy(pendingTrackLatLon = LatLon(p.lat, p.lon)) }
        tryAddPair()
    }

    private fun tryAddPair() {
        val s = _state.value
        val px = s.pendingPixel ?: return
        val ll = s.pendingTrackLatLon ?: return
        val pair = CalibrationPair(ll.lat, ll.lon, px.first, px.second)
        val updated = s.calibrationPairs + pair
        val transform = if (updated.size >= 2) AffineTransform.fit(updated) else s.transform
        _state.update {
            it.copy(
                calibrationPairs = updated,
                transform = transform,
                pendingPixel = null,
                pendingTrackLatLon = null
            )
        }
        persist()
    }

    fun resetCalibration() {
        _state.update {
            it.copy(
                calibrationPairs = emptyList(),
                transform = AffineTransform(),
                pendingPixel = null,
                pendingTrackLatLon = null
            )
        }
        persist()
    }

    private fun nearestTrackPoint(
        track: GpxTrack,
        transform: AffineTransform,
        wx: Float,
        wy: Float,
        thresholdPx: Float
    ): Int? {
        var best = -1
        var bestD2 = thresholdPx * thresholdPx
        track.points.forEachIndexed { i, p ->
            val (px, py) = transform.apply(p.lon, p.lat)
            val dx = px - wx
            val dy = py - wy
            val d2 = dx * dx + dy * dy
            if (d2 < bestD2) {
                bestD2 = d2
                best = i
            }
        }
        return if (best >= 0) best else null
    }

    private fun addSplit(index: Int) {
        val s = _state.value
        if (s.splits.any { it.pointIndex == index }) return
        val newSplit = Split(pointIndex = index, name = "КП ${s.splits.size + 1}")
        val sorted = (s.splits + newSplit).sortedBy { it.pointIndex }
        _state.update { it.copy(splits = sorted) }
        persist()
    }

    fun renameSplit(id: Long, name: String) {
        _state.update { s ->
            s.copy(splits = s.splits.map { if (it.id == id) it.copy(name = name) else it })
        }
        persist()
    }

    fun deleteSplit(id: Long) {
        _state.update { s -> s.copy(splits = s.splits.filter { it.id != id }) }
        persist()
    }

    fun splitMetrics(): List<Triple<Split, Double, Long>> {
        val s = _state.value
        val tr = s.track ?: return emptyList()
        val sorted = s.splits.sortedBy { it.pointIndex }
        var prevDist = 0.0
        var prevTime = tr.startTime
        return sorted.map { sp ->
            val p = tr.points.getOrNull(sp.pointIndex)
            if (p == null) Triple(sp, 0.0, 0L)
            else {
                val d = p.cumulativeDistance - prevDist
                val t = p.timeMillis - prevTime
                prevDist = p.cumulativeDistance
                prevTime = p.timeMillis
                Triple(sp, d, t)
            }
        }
    }

    fun updateSpeedScale(scale: SpeedScale) {
        _state.update { it.copy(speedScale = scale) }
        persist()
    }

    fun play() {
        val tr = _state.value.track ?: return
        if (_state.value.currentTime >= tr.endTime) {
            _state.update { it.copy(currentTime = tr.startTime) }
        }
        _state.update { it.copy(playing = true) }
        startPlaybackLoop()
    }

    fun pause() {
        _state.update { it.copy(playing = false) }
        playbackJob?.cancel()
    }

    fun togglePlay() {
        if (_state.value.playing) pause() else play()
    }

    fun seekTo(timeMillis: Long) {
        val tr = _state.value.track ?: return
        _state.update { it.copy(currentTime = timeMillis.coerceIn(tr.startTime, tr.endTime)) }
    }

    fun setPlaybackSpeed(s: Float) {
        _state.update { it.copy(playbackSpeed = s.coerceIn(0.25f, 120f)) }
    }

    fun toggleLoop() {
        _state.update { it.copy(loop = !it.loop) }
    }

    fun seekToStart() {
        val tr = _state.value.track ?: return
        _state.update { it.copy(currentTime = tr.startTime) }
    }

    fun seekToEnd() {
        val tr = _state.value.track ?: return
        _state.update { it.copy(currentTime = tr.endTime) }
        pause()
    }

    private fun startPlaybackLoop() {
        playbackJob?.cancel()
        playbackJob = viewModelScope.launch {
            var last = System.currentTimeMillis()
            while (isActive && _state.value.playing) {
                val now = System.currentTimeMillis()
                val dt = now - last
                last = now
                val tr = _state.value.track ?: break
                val next = _state.value.currentTime + (dt * _state.value.playbackSpeed).toLong()
                if (next >= tr.endTime) {
                    if (_state.value.loop) {
                        _state.update { it.copy(currentTime = tr.startTime) }
                    } else {
                        _state.update { it.copy(currentTime = tr.endTime, playing = false) }
                        break
                    }
                } else {
                    _state.update { it.copy(currentTime = next) }
                }
                delay(16)
            }
        }
    }

    fun persist() {
        val s = _state.value
        if (s.projectId == 0L) return
        viewModelScope.launch(Dispatchers.IO) {
            val entity = ProjectEntity(
                id = s.projectId,
                name = s.projectName,
                mapPath = s.mapPath,
                gpxPath = s.gpxPath,
                calibrationJson = json.encodeToString(s.calibrationPairs),
                splitsJson = json.encodeToString(s.splits),
                speedScaleJson = json.encodeToString(s.speedScale),
                viewportJson = json.encodeToString(s.viewport)
            )
            repo.save(entity)
        }
    }

    fun clearError() = _state.update { it.copy(errorMessage = null) }
    fun setShowSplitsSheet(v: Boolean) = _state.update { it.copy(showSplitsSheet = v) }
    fun setShowSpeedSheet(v: Boolean) = _state.update { it.copy(showSpeedSheet = v) }

    override fun onCleared() {
        playbackJob?.cancel()
        persist()
        super.onCleared()
    }
}
