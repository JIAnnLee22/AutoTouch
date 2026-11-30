package jiannlee22.funnytool.image

import android.graphics.Bitmap
import android.os.SystemClock
import kotlinx.coroutines.ensureActive
import org.opencv.android.OpenCVLoader
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.CvType
import org.opencv.core.Mat
import org.opencv.core.MatOfDouble
import org.opencv.core.Rect
import org.opencv.core.Size
import org.opencv.imgproc.Imgproc
import kotlin.coroutines.coroutineContext
import kotlin.math.ceil
import kotlin.math.roundToInt

internal data class ImageMatch(
    val id: String, val name: String, val score: Double, val box: PixelBox,
    val recognizedAt: Long, val elapsedMs: Long,
)

internal data class MatchSlice(
    val matches: Map<String, ImageMatch>,
    val checked: Set<String>,
    val attempted: Set<String>,
    val slowTemplates: List<String>,
)

/** Confined to the recognition worker. Template Mats belong to this instance. */
internal class TemplateMatcher(private val options: ImageOptions) : AutoCloseable {
    private data class Entry(val pixels: Mat, val flat: Boolean)
    private val cache = mutableMapOf<String, Entry>()
    private var cachedBytes = 0L
    private var cursor = 0
    private var lastSequence = -1L
    private var allowUrgent = true
    private val frameResults = mutableMapOf<String, ImageMatch?>()
    private val retryAfter = mutableMapOf<String, Long>()

    private companion object {
        const val SLICE_MS = 450L
        const val TEMPLATE_MS = 3000L
        const val RETRY_MS = 5000L
        const val COARSE_EDGE = 960.0
        const val COARSE_AREA = 1_500_000
    }

    private class SlowTemplate : Exception()

    init {
        check(OpenCVLoader.initLocal()) { "OpenCV 初始化失败" }
        // Don't let a matching pass occupy the device's entire CPU while timed clicks run.
        Core.setNumThreads(1)
    }

    fun add(template: ImageTemplate, bitmap: Bitmap) {
        val bytes = bitmap.width.toLong() * bitmap.height * if (options.color) 3 else 1
        require(bytes + cachedBytes <= 48L * 1024 * 1024) { "模板缓存已满，请缩小图片或减少启用模板" }
        val mat = convert(bitmap)
        val means = MatOfDouble()
        val deviations = MatOfDouble()
        try {
            Core.meanStdDev(mat, means, deviations)
            cache[template.id] = Entry(mat, deviations.toArray().all { it < 1.0 })
            cachedBytes += bytes
        } catch (error: Throwable) { mat.release(); throw error }
        finally { means.release(); deviations.release() }
    }

    suspend fun match(bitmap: Bitmap, sequence: Long, templates: List<ImageTemplate>,
        only: Set<String>? = null, urgentId: String? = null): MatchSlice {
        if (lastSequence != sequence) {
            lastSequence = sequence
            frameResults.clear()
        }
        val bounds = PixelBox(0, 0, bitmap.width, bitmap.height)
        val global = options.search.map(bounds)
        val started = SystemClock.elapsedRealtime()
        val checked = linkedSetOf<String>()
        val attempted = linkedSetOf<String>()
        val matches = linkedMapOf<String, ImageMatch>()
        val slow = mutableListOf<String>()
        var converted: Mat? = null
        var blackFrame = false
        suspend fun scan(template: ImageTemplate) {
            coroutineContext.ensureActive()
            if (only != null && template.id !in only) return
            if (template.id in attempted || (retryAfter[template.id] ?: 0L) > SystemClock.elapsedRealtime()) return
            attempted += template.id
            val entry = cache[template.id] ?: return
            if (!frameResults.containsKey(template.id)) {
                val source = converted ?: convert(bitmap).also {
                    converted = it
                    // Protected content can appear black; do not match against a wholly black frame.
                    val mean = Core.mean(it)
                    blackFrame = (0 until it.channels()).all { channel -> mean.`val`[channel] == 0.0 }
                }
                val area = template.search.map(bounds).intersect(global)
                try {
                    frameResults[template.id] = if (blackFrame || area == null) null else
                        best(source, area, template, entry, SystemClock.elapsedRealtime() + TEMPLATE_MS)
                } catch (_: SlowTemplate) {
                    retryAfter[template.id] = SystemClock.elapsedRealtime() + RETRY_MS
                    slow += template.name
                    return
                }
            }
            checked += template.id
            frameResults[template.id]?.let { matches[template.id] = it }
        }
        try {
            // Alternate priority with normal round-robin slices so clicks can't starve other templates.
            if (urgentId != null && allowUrgent) templates.firstOrNull { it.id == urgentId }?.let { scan(it) }
            allowUrgent = urgentId == null || !allowUrgent
            var visited = 0
            while (visited++ < templates.size) {
                if (attempted.isNotEmpty() && SystemClock.elapsedRealtime() - started >= SLICE_MS) break
                val template = templates[cursor % templates.size]
                cursor = (cursor + 1) % templates.size
                scan(template)
            }
            return MatchSlice(matches, checked, attempted, slow)
        } finally { converted?.release() }
    }

    private suspend fun best(screen: Mat, area: PixelBox, template: ImageTemplate, entry: Entry, deadline: Long): ImageMatch? {
        val start = SystemClock.elapsedRealtime()
        val source = screen.submat(Rect(area.left, area.top, area.width, area.height))
        val scaled = Mat()
        val response = Mat()
        var best: ImageMatch? = null
        try {
            val scales = if (options.multiScale) doubleArrayOf(1.0, 0.8, 1.2, 0.6, 1.4) else doubleArrayOf(1.0)
            val sizes = mutableSetOf<Pair<Int, Int>>()
            for (scale in scales) {
                coroutineContext.ensureActive()
                if (SystemClock.elapsedRealtime() >= deadline) throw SlowTemplate()
                val w = (entry.pixels.cols() * scale).roundToInt()
                val h = (entry.pixels.rows() * scale).roundToInt()
                if (w !in 2..area.width || h !in 2..area.height || !sizes.add(w to h)) continue
                val target = if (scale == 1.0) entry.pixels else {
                    Imgproc.resize(entry.pixels, scaled, Size(w.toDouble(), h.toDouble()), 0.0, 0.0,
                        if (scale < 1) Imgproc.INTER_AREA else Imgproc.INTER_LINEAR)
                    scaled
                }
                // Correlation reports 1 everywhere for a flat template. Fall back to absolute squared error.
                val method = if (entry.flat) Imgproc.TM_SQDIFF else Imgproc.TM_CCOEFF_NORMED
                val peak = findPeak(source, target, response, method, entry.flat, template.threshold, deadline)
                val score = if (entry.flat) 1.0 - kotlin.math.sqrt(peak.value.coerceAtLeast(0.0) / (w.toDouble() * h * target.channels())) / 255
                    else peak.value
                if (!score.isFinite()) continue
                if (best == null || score > best.score) {
                    val x = area.left + peak.x
                    val y = area.top + peak.y
                    best = ImageMatch(template.id, template.name, score,
                        PixelBox(x, y, x + w, y + h), System.currentTimeMillis(), 0)
                }
                if (score >= 1.0) break
            }
            return best?.let { it.copy(score = it.score.coerceIn(0.0, 1.0), elapsedMs = SystemClock.elapsedRealtime() - start) }
        } finally { source.release(); scaled.release(); response.release() }
    }

    private data class Peak(val x: Int, val y: Int, val value: Double)

    private fun findPeak(source: Mat, target: Mat, response: Mat, method: Int, flat: Boolean,
        threshold: Double, deadline: Long): Peak {
        fun match(image: Mat, pattern: Mat): Peak {
            if (SystemClock.elapsedRealtime() >= deadline) throw SlowTemplate()
            Imgproc.matchTemplate(image, pattern, response, method)
            if (SystemClock.elapsedRealtime() >= deadline) throw SlowTemplate()
            val extrema = Core.minMaxLoc(response)
            val point = if (flat) extrema.minLoc else extrema.maxLoc
            return Peak(point.x.toInt(), point.y.toInt(), if (flat) extrema.minVal else extrema.maxVal)
        }
        val factor = maxOf(COARSE_EDGE / maxOf(source.cols(), source.rows()), 16.0 / minOf(target.cols(), target.rows()))
        if (flat || factor >= 0.75 || source.total() <= COARSE_AREA) return match(source, target)

        // Try a cheap candidate first; use the original pixels and threshold for every accepted match.
        val smallSource = Mat()
        val smallTarget = Mat()
        try {
            fun shrink(mat: Mat, into: Mat) = Imgproc.resize(mat, into, Size(
                (mat.cols() * factor).roundToInt().toDouble(), (mat.rows() * factor).roundToInt().toDouble()),
                0.0, 0.0, Imgproc.INTER_AREA)
            shrink(source, smallSource)
            shrink(target, smallTarget)
            val coarse = match(smallSource, smallTarget)
            val pad = ceil(3 / factor).toInt()
            val left = ((coarse.x / factor).roundToInt() - pad).coerceIn(0, source.cols() - target.cols())
            val top = ((coarse.y / factor).roundToInt() - pad).coerceIn(0, source.rows() - target.rows())
            val right = minOf(source.cols(), left + target.cols() + 2 * pad)
            val bottom = minOf(source.rows(), top + target.rows() + 2 * pad)
            val neighborhood = source.submat(Rect(left, top, right - left, bottom - top))
            try {
                val exact = match(neighborhood, target)
                if (exact.value >= maxOf(0.98, threshold)) return exact.copy(x = exact.x + left, y = exact.y + top)
            } finally { neighborhood.release() }
        } finally { smallSource.release(); smallTarget.release() }
        return match(source, target)
    }

    private fun convert(bitmap: Bitmap): Mat {
        val raw = Mat()
        val output = Mat()
        try {
            if (bitmap.config == Bitmap.Config.ARGB_8888 || bitmap.config == Bitmap.Config.RGB_565) {
                Utils.bitmapToMat(bitmap, raw)
            } else {
                val converted = bitmap.copy(Bitmap.Config.ARGB_8888, false)
                try { Utils.bitmapToMat(converted, raw) } finally { converted.recycle() }
            }
            Imgproc.cvtColor(raw, output, if (options.color) Imgproc.COLOR_RGBA2RGB else Imgproc.COLOR_RGBA2GRAY)
            check(output.depth() == CvType.CV_8U)
            return output
        } catch (error: Throwable) { output.release(); throw error }
        finally { raw.release() }
    }

    override fun close() { cache.values.forEach { it.pixels.release() }; cache.clear() }
}
