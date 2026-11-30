package jiannlee22.funnytool.image

import android.graphics.Bitmap
import android.os.SystemClock
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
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

/** Confined to the recognition worker. Cached native buffers belong to this instance. */
internal class TemplateMatcher(private val options: ImageOptions) : AutoCloseable {
    private data class Entry(val handle: Long, val width: Int, val height: Int)
    private val cache = mutableMapOf<String, Entry>()
    private var cachedBytes = 0L
    private var cursor = 0
    private var lastSequence = -1L
    private var allowUrgent = true
    private val frameResults = mutableMapOf<String, ImageMatch?>()
    private val retryAfter = mutableMapOf<String, Long>()
    private val peak = DoubleArray(3)

    private companion object {
        const val SLICE_MS = 450L
        const val TEMPLATE_MS = 3000L
        const val RETRY_MS = 5000L
    }

    private class SlowTemplate : Exception()

    fun add(template: ImageTemplate, bitmap: Bitmap) {
        val bytes = bitmap.width.toLong() * bitmap.height * if (options.color) 3 else 1
        require(bytes + cachedBytes <= 48L * 1024 * 1024) { "模板缓存已满，请缩小图片或减少启用模板" }
        check(template.id !in cache)
        cache[template.id] = Entry(convert(bitmap), bitmap.width, bitmap.height)
        cachedBytes += bytes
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
        var source = 0L
        suspend fun scan(template: ImageTemplate) {
            coroutineContext.ensureActive()
            if (only != null && template.id !in only) return
            if (template.id in attempted || (retryAfter[template.id] ?: 0L) > SystemClock.elapsedRealtime()) return
            attempted += template.id
            val entry = cache[template.id] ?: return
            if (!frameResults.containsKey(template.id)) {
                val area = template.search.map(bounds).intersect(global)
                try {
                    frameResults[template.id] = if (area == null) null else {
                        if (source == 0L) source = convert(bitmap)
                        best(source, area, template, entry)
                    }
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
        } finally { if (source != 0L) NativeMatcher.destroy(source) }
    }

    private suspend fun best(source: Long, area: PixelBox, template: ImageTemplate, entry: Entry): ImageMatch? {
        val start = SystemClock.elapsedRealtime()
        val scales = if (options.multiScale) doubleArrayOf(1.0, 0.8, 1.2, 0.6, 1.4) else doubleArrayOf(1.0)
        val sizes = mutableSetOf<Pair<Int, Int>>()
        var best: ImageMatch? = null
        for (scale in scales) {
            coroutineContext.ensureActive()
            val w = (entry.width * scale).roundToInt()
            val h = (entry.height * scale).roundToInt()
            if (w !in 2..area.width || h !in 2..area.height || !sizes.add(w to h)) continue
            val budget = TEMPLATE_MS - (SystemClock.elapsedRealtime() - start)
            when (NativeMatcher.find(source, entry.handle, area.left, area.top, area.right, area.bottom, w, h, budget, peak)) {
                -1 -> throw SlowTemplate()
                0 -> continue
            }
            val score = peak[2]
            if (best == null || score > best.score) {
                val x = peak[0].toInt()
                val y = peak[1].toInt()
                best = ImageMatch(template.id, template.name, score,
                    PixelBox(x, y, x + w, y + h), System.currentTimeMillis(), 0)
            }
            if (score >= 1.0) break
        }
        return best?.let { it.copy(score = it.score.coerceIn(0.0, 1.0), elapsedMs = SystemClock.elapsedRealtime() - start) }
    }

    private fun convert(bitmap: Bitmap): Long {
        if (bitmap.config == Bitmap.Config.ARGB_8888) return NativeMatcher.create(bitmap, options.color)
        val software = bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: error("无法转换图像像素")
        try { return NativeMatcher.create(software, options.color) } finally { software.recycle() }
    }

    override fun close() {
        if (cache.isNotEmpty()) cache.values.forEach { NativeMatcher.destroy(it.handle) }
        cache.clear()
        cachedBytes = 0L
    }
}
