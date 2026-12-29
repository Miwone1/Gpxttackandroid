package com.example.gpxmap

import android.app.Application
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.ui.graphics.Color
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import kotlinx.serialization.Serializable
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.math.*

class GpxMapApp : Application() {
    val database by lazy { AppDatabase.build(this) }
    val projectRepo by lazy { ProjectRepository(database.projectDao()) }
    val fileRepo by lazy { FileRepository(this) }
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            GpxMapTheme {
                val nav = rememberNavController()
                NavHost(navController = nav, startDestination = "projects") {
                    composable("projects") {
                        ProjectsScreen(onOpen = { id -> nav.navigate("map/$id") })
                    }
                    composable(
                        "map/{projectId}",
                        arguments = listOf(navArgument("projectId") { type = NavType.LongType })
                    ) { entry ->
                        val id = entry.arguments?.getLong("projectId") ?: 0L
                        MapScreen(projectId = id, onBack = { nav.popBackStack() })
                    }
                }
            }
        }
    }
}

@Serializable
data class LatLon(val lat: Double, val lon: Double)

@Serializable
data class TrackPoint(
    val lat: Double,
    val lon: Double,
    val timeMillis: Long,
    val ele: Double? = null,
    val hr: Int? = null,
    val speed: Float = 0f,
    val cumulativeDistance: Double = 0.0
)

@Serializable
data class GpxTrack(
    val points: List<TrackPoint> = emptyList(),
    val totalDistance: Double = 0.0,
    val startTime: Long = 0L,
    val endTime: Long = 0L
) {
    val duration: Long get() = (endTime - startTime).coerceAtLeast(1L)

    fun interpolateAtTime(t: Long): TrackPoint? {
        if (points.isEmpty()) return null
        if (t <= startTime) return points.first()
        if (t >= endTime) return points.last()
        var lo = 0
        var hi = points.size - 1
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (points[mid].timeMillis < t) lo = mid + 1 else hi = mid
        }
        val idx2 = lo
        val idx1 = maxOf(0, idx2 - 1)
        if (idx1 == idx2) return points[idx1]
        val p1 = points[idx1]
        val p2 = points[idx2]
        if (p2.timeMillis - p1.timeMillis > 30_000L) return p1
        val f = ((t - p1.timeMillis).toDouble() / (p2.timeMillis - p1.timeMillis)).toFloat()
        return TrackPoint(
            lat = p1.lat + (p2.lat - p1.lat) * f,
            lon = p1.lon + (p2.lon - p1.lon) * f,
            timeMillis = t,
            ele = if (p1.ele != null && p2.ele != null) p1.ele + (p2.ele - p1.ele) * f else p1.ele,
            hr = p1.hr,
            speed = p1.speed + (p2.speed - p1.speed) * f,
            cumulativeDistance = p1.cumulativeDistance + (p2.cumulativeDistance - p1.cumulativeDistance) * f
        )
    }
}

@Serializable
data class Split(val id: Long = System.nanoTime(), val pointIndex: Int, val name: String = "")

@Serializable
data class CalibrationPair(val lat: Double, val lon: Double, val px: Float, val py: Float)

@Serializable
data class SpeedScale(
    val minSpeed: Float = 5f,
    val maxSpeed: Float = 20f,
    val gamma: Float = 1f,
    val c0: Long = 0xFF3B82F6,
    val c1: Long = 0xFF22C55E,
    val c2: Long = 0xFFFACC15,
    val c3: Long = 0xFFEF4444,
    val widthBySpeed: Boolean = false
)

@Serializable
data class ViewportState(
    val zoom: Float = 1f,
    val offsetX: Float = 0f,
    val offsetY: Float = 0f
) {
    fun screenToWorld(sx: Float, sy: Float): Pair<Float, Float> =
        (sx / zoom + offsetX) to (sy / zoom + offsetY)

    fun worldToScreen(wx: Float, wy: Float): Pair<Float, Float> =
        ((wx - offsetX) * zoom) to ((wy - offsetY) * zoom)
}

enum class EditMode { Idle, Calibrate, PlaceSplit }

object GpxParser {
    private val timeFormats = listOf(
        "yyyy-MM-dd'T'HH:mm:ss'Z'",
        "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'",
        "yyyy-MM-dd'T'HH:mm:ssXXX",
        "yyyy-MM-dd'T'HH:mm:ss.SSSXXX"
    )

    fun parse(input: InputStream): GpxTrack {
        val raw = mutableListOf<TrackPoint>()
        val parser = XmlPullParserFactory.newInstance().apply { isNamespaceAware = false }.newPullParser()
        parser.setInput(input, null)

        var lat: Double? = null
        var lon: Double? = null
        var ele: Double? = null
        var time: Long = 0L
        var hr: Int? = null

        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            when (event) {
                XmlPullParser.START_TAG -> when (parser.name) {
                    "trkpt" -> {
                        lat = parser.getAttributeValue(null, "lat")?.toDoubleOrNull()
                        lon = parser.getAttributeValue(null, "lon")?.toDoubleOrNull()
                        ele = null
                        time = 0L
                        hr = null
                    }
                    "ele" -> ele = parser.nextText().trim().toDoubleOrNull()
                    "time" -> time = parseTime(parser.nextText().trim())
                    "hr" -> hr = parser.nextText().trim().toIntOrNull()
                }
                XmlPullParser.END_TAG -> if (parser.name == "trkpt") {
                    if (lat != null && lon != null) {
                        raw.add(TrackPoint(lat!!, lon!!, time, ele, hr))
                    }
                    lat = null
                    lon = null
                    ele = null
                    time = 0L
                    hr = null
                }
            }
            event = parser.next()
        }
        return TrackProcessor.process(raw)
    }

    private fun parseTime(s: String): Long {
        for (fmt in timeFormats) {
            try {
                return SimpleDateFormat(fmt, Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }.parse(s)?.time ?: continue
            } catch (_: Exception) {
            }
        }
        return 0L
    }
}

object TrackProcessor {
    fun process(raw: List<TrackPoint>): GpxTrack {
        if (raw.isEmpty()) return GpxTrack()
        var dist = 0.0
        val withDist = ArrayList<TrackPoint>(raw.size)
        raw.forEachIndexed { i, p ->
            var speed = 0f
            if (i > 0) {
                val prev = raw[i - 1]
                val d = Haversine.distance(prev.lat, prev.lon, p.lat, p.lon)
                dist += d
                val dt = (p.timeMillis - prev.timeMillis) / 1000.0
                speed = if (dt > 0.1) ((d / dt) * 3.6).toFloat() else 0f
            }
            withDist.add(p.copy(speed = speed, cumulativeDistance = dist))
        }
        return GpxTrack(
            points = smoothSpeeds(withDist, 7),
            totalDistance = dist,
            startTime = raw.first().timeMillis,
            endTime = raw.last().timeMillis
        )
    }

    private fun smoothSpeeds(pts: List<TrackPoint>, window: Int): List<TrackPoint> {
        if (pts.size < window) return pts
        val half = window / 2
        return pts.mapIndexed { i, p ->
            val from = maxOf(0, i - half)
            val to = minOf(pts.size, i + half + 1)
            var sum = 0f
            for (k in from until to) sum += pts[k].speed
            p.copy(speed = sum / (to - from))
        }
    }
}

object Haversine {
    private const val EARTH_RADIUS_M = 6_371_000.0
    fun distance(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val f1 = Math.toRadians(lat1)
        val f2 = Math.toRadians(lat2)
        val df = Math.toRadians(lat2 - lat1)
        val dl = Math.toRadians(lon2 - lon1)
        val a = sin(df / 2).pow(2) + cos(f1) * cos(f2) * sin(dl / 2).pow(2)
        return 2 * EARTH_RADIUS_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }
}

data class AffineTransform(
    val a: Double = 1.0, val b: Double = 0.0, val tx: Double = 0.0,
    val c: Double = 0.0, val d: Double = 1.0, val ty: Double = 0.0
) {
    fun apply(lon: Double, lat: Double): Pair<Float, Float> {
        val px = a * lon + b * lat + tx
        val py = c * lon + d * lat + ty
        return px.toFloat() to py.toFloat()
    }

    companion object {
        fun fit(pairs: List<CalibrationPair>): AffineTransform {
            require(pairs.size >= 2) { "Need at least 2 pairs" }
            return if (pairs.size == 2) fitSimilarity(pairs) else fitAffine(pairs)
        }

        private fun fitSimilarity(ps: List<CalibrationPair>): AffineTransform {
            val p1 = ps[0]
            val p2 = ps[1]
            val dxp = p2.lon - p1.lon
            val dyp = p2.lat - p1.lat
            val dxq = (p2.px - p1.px).toDouble()
            val dyq = (p2.py - p1.py).toDouble()
            val lenP = hypot(dxp, dyp).coerceAtLeast(1e-12)
            val lenQ = hypot(dxq, dyq).coerceAtLeast(1e-12)
            val scale = lenQ / lenP
            val angle = atan2(dyq, dxq) - atan2(dyp, dxp)
            val ca = cos(angle) * scale
            val sa = sin(angle) * scale
            val a = ca
            val b = -sa
            val c = sa
            val d = ca
            val tx = p1.px - (a * p1.lon + b * p1.lat)
            val ty = p1.py - (c * p1.lon + d * p1.lat)
            return AffineTransform(a, b, tx, c, d, ty)
        }

        private fun fitAffine(ps: List<CalibrationPair>): AffineTransform {
            val n = ps.size
            var sLon = 0.0
            var sLat = 0.0
            var sLon2 = 0.0
            var sLat2 = 0.0
            var sLonLat = 0.0
            var sLonPx = 0.0
            var sLatPx = 0.0
            var sPx = 0.0
            var sLonPy = 0.0
            var sLatPy = 0.0
            var sPy = 0.0
            for (p in ps) {
                sLon += p.lon
                sLat += p.lat
                sLon2 += p.lon * p.lon
                sLat2 += p.lat * p.lat
                sLonLat += p.lon * p.lat
                sLonPx += p.lon * p.px
                sLatPx += p.lat * p.px
                sPx += p.px
                sLonPy += p.lon * p.py
                sLatPy += p.lat * p.py
                sPy += p.py
            }
            val m = arrayOf(
                doubleArrayOf(sLon2, sLonLat, sLon),
                doubleArrayOf(sLonLat, sLat2, sLat),
                doubleArrayOf(sLon, sLat, n.toDouble())
            )
            val solx = solve3x3(m, doubleArrayOf(sLonPx, sLatPx, sPx))
            val soly = solve3x3(m, doubleArrayOf(sLonPy, sLatPy, sPy))
            return AffineTransform(solx[0], solx[1], solx[2], soly[0], soly[1], soly[2])
        }

        private fun solve3x3(m: Array<DoubleArray>, v: DoubleArray): DoubleArray {
            val a = Array(3) { i -> DoubleArray(4) { j -> if (j < 3) m[i][j] else v[i] } }
            for (i in 0..2) {
                var maxRow = i
                for (k in i + 1..2) if (abs(a[k][i]) > abs(a[maxRow][i])) maxRow = k
                val tmp = a[i]
                a[i] = a[maxRow]
                a[maxRow] = tmp
                if (abs(a[i][i]) < 1e-15) continue
                for (k in i + 1..2) {
                    val f = a[k][i] / a[i][i]
                    for (j in i..3) a[k][j] -= f * a[i][j]
                }
            }
            val x = DoubleArray(3)
            for (i in 2 downTo 0) {
                var sum = a[i][3]
                for (j in i + 1..2) sum -= a[i][j] * x[j]
                x[i] = if (abs(a[i][i]) > 1e-15) sum / a[i][i] else 0.0
            }
            return x
        }
    }
}

object ColorScale {
    fun speedToColor(speed: Float, scale: SpeedScale): Color {
        val range = (scale.maxSpeed - scale.minSpeed).coerceAtLeast(0.1f)
        val t = ((speed - scale.minSpeed) / range).coerceIn(0f, 1f)
        val a = t.toDouble().pow(scale.gamma.toDouble()).toFloat()
        val stops = arrayOf(
            0f to Color(scale.c0),
            0.33f to Color(scale.c1),
            0.66f to Color(scale.c2),
            1f to Color(scale.c3)
        )
        for (i in 0 until stops.size - 1) {
            val (t1, c1) = stops[i]
            val (t2, c2) = stops[i + 1]
            if (a in t1..t2) {
                val localT = (a - t1) / (t2 - t1)
                return Color(
                    red = c1.red + (c2.red - c1.red) * localT,
                    green = c1.green + (c2.green - c1.green) * localT,
                    blue = c1.blue + (c2.blue - c1.blue) * localT,
                    alpha = 1f
                )
            }
        }
        return Color(scale.c3)
    }
}

object Palettes {
    val blueRed = SpeedScale(5f, 20f, 1f, 0xFF3B82F6, 0xFF22C55E, 0xFFFACC15, 0xFFEF4444)
    val purpleOrange = SpeedScale(5f, 20f, 1f, 0xFF8B5CF6, 0xFFEC4899, 0xFFF97316, 0xFFEF4444)
    val grayRed = SpeedScale(5f, 20f, 1f, 0xFF9CA3AF, 0xFFF59E0B, 0xFFF97316, 0xFFEF4444)
}

object Formatters {
    fun distance(meters: Double): String =
        if (meters < 1000) "%.0f м".format(Locale.US, meters)
        else "%.2f км".format(Locale.US, meters / 1000.0)

    fun speedKmh(speed: Float): String = "%.1f км/ч".format(Locale.US, speed)

    fun paceMinPerKm(speedKmh: Float): String {
        if (speedKmh < 0.5f) return "—"
        val secPerKm = 3600f / speedKmh
        val min = (secPerKm / 60).toInt()
        val sec = (secPerKm % 60).toInt()
        return "%d:%02d /км".format(Locale.US, min, sec)
    }

    fun duration(millis: Long): String {
        if (millis <= 0) return "0:00"
        val totalSec = millis / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) "%d:%02d:%02d".format(Locale.US, h, m, s)
        else "%d:%02d".format(Locale.US, m, s)
    }
}
