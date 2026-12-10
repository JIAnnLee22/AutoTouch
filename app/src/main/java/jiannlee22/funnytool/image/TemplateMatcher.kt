package jiannlee22.funnytool.image

import android.graphics.Bitmap
import android.os.SystemClock
import java.nio.ByteBuffer
import kotlinx.coroutines.ensureActive
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

internal data class ImageMatch(
    val id: String,
    val name: String,
    val score: Double,
    val box: PixelBox,
    val recognizedAt: Long,
    val elapsedMs: Long,
)

internal data class MatchSlice(
    val matches: Map<String, ImageMatch>,
    val checked: Set<String>,
    val attempted: Set<String>,
    val slowTemplates: List<String>,
    val usedGpu: Boolean = false,
)

/**
 * Holds either a Bitmap (preview/test or software fallback) or a pre-converted native ROI image handle.
 * Reference-counted so capture and matcher workers never free pixels prematurely.
 */
internal class CapturedFrame private constructor(
    val geometry: CaptureGeometry,
    val sequence: Long,
    val bitmap: Bitmap?,
    private var nativeHandle: Long,
    val sourceLabel: String,
) {
    private var references = 1

    val hasNative get() = nativeHandle != 0L

    @Synchronized
    fun retain() = apply { references++ }

    @Synchronized
    fun nativeHandle(): Long = nativeHandle

    @Synchronized
    fun release() {
        if (--references == 0) {
            bitmap?.recycle()
            if (nativeHandle != 0L) {
                NativeMatcher.destroy(nativeHandle)
                nativeHandle = 0L
            }
        }
    }

    companion object {
        fun fromBitmap(geometry: CaptureGeometry, sequence: Long, bitmap: Bitmap, sourceLabel: String) =
            CapturedFrame(geometry, sequence, bitmap, 0L, sourceLabel)

        fun fromNative(geometry: CaptureGeometry, sequence: Long, nativeHandle: Long, sourceLabel: String) =
            CapturedFrame(geometry, sequence, null, nativeHandle, sourceLabel)

        fun fromRgbaBuffer(
            geometry: CaptureGeometry,
            sequence: Long,
            buffer: ByteBuffer,
            pixelStride: Int,
            rowStride: Int,
            roi: PixelBox,
            color: Boolean,
            sourceLabel: String,
        ): CapturedFrame {
            val handle = NativeMatcher.createFromRgba(
                buffer, geometry.width, geometry.height, pixelStride, rowStride,
                roi.left, roi.top, roi.right, roi.bottom, color,
            )
            return CapturedFrame(geometry, sequence, null, handle, sourceLabel)
        }
    }
}

/** Confined to the recognition worker. Cached native buffers and EGL/GLES context belong to this instance. */
internal class TemplateMatcher(private val options: ImageOptions) : AutoCloseable {
    private data class Entry(val handle: Long, val width: Int, val height: Int)
    private val cache = mutableMapOf<String, Entry>()
    private var cachedBytes = 0L
    private var cursor = 0
    private var lastSequence = -1L
    private var allowUrgent = true
    private var prevFrame: CapturedFrame? = null
    private var prevSourceHandle = 0L
    private var ownedPrevHandle = false
    private val frameResults = mutableMapOf<String, ImageMatch?>()
    private val retryAfter = mutableMapOf<String, Long>()
    private val peak = DoubleArray(4)
    private var gpuHandle = 0L
    private var gpuInitialized = false
    var gpuAvailable = false
        private set

    private companion object {
        const val SLICE_MS = 450L
        const val TEMPLATE_MS = 3000L
        const val RETRY_MS = 5000L
    }

    private class SlowTemplate : Exception()

    private fun ensureGpu(): Long {
        if (options.computeBackend == ComputeBackend.CPU) return 0L
        if (!gpuInitialized) {
            gpuInitialized = true
            gpuHandle = NativeMatcher.gpuCreate()
            gpuAvailable = gpuHandle != 0L
        }
        return gpuHandle
    }

    fun backendLabel(): String = when (options.computeBackend) {
        ComputeBackend.CPU -> "CPU 深度优化"
        ComputeBackend.GPU -> if (ensureGpu() != 0L) "GPU 加速 (GLES 3.1)" else "GPU 不可用，回退 CPU"
        ComputeBackend.AUTO -> if (ensureGpu() != 0L) "自动 (GPU 优先 + CPU 兜底)" else "自动 (CPU 深度优化)"
    }

    fun add(template: ImageTemplate, bitmap: Bitmap) {
        val bytes = bitmap.width.toLong() * bitmap.height * if (options.color) 3 else 1
        require(bytes + cachedBytes <= 48L * 1024 * 1024) { "模板缓存已满，请缩小图片或减少启用模板" }
        check(template.id !in cache)
        cache[template.id] = Entry(convertBitmap(bitmap, null), bitmap.width, bitmap.height)
        cachedBytes += bytes
    }

    fun roiFor(geometry: CaptureGeometry, templates: List<ImageTemplate>): PixelBox? {
        val bounds = PixelBox(0, 0, geometry.width, geometry.height)
        val global = options.search.map(bounds)
        return templates.mapNotNull { it.search.map(bounds).intersect(global) }
            .reduceOrNull { acc, box -> acc.union(box) }
    }

    suspend fun match(
        frame: CapturedFrame,
        templates: List<ImageTemplate>,
        only: Set<String>? = null,
        urgentId: String? = null,
    ): MatchSlice {
        val sameSequence = lastSequence == frame.sequence
        val bounds = PixelBox(0, 0, frame.geometry.width, frame.geometry.height)
        val global = options.search.map(bounds)
        val started = SystemClock.elapsedRealtime()
        val checked = linkedSetOf<String>()
        val attempted = linkedSetOf<String>()
        val matches = linkedMapOf<String, ImageMatch>()
        val slow = mutableListOf<String>()
        val gpu = ensureGpu()
        val backendMode = when (options.computeBackend) {
            ComputeBackend.AUTO -> NativeMatcher.BACKEND_AUTO
            ComputeBackend.GPU -> NativeMatcher.BACKEND_GPU
            ComputeBackend.CPU -> NativeMatcher.BACKEND_CPU
        }

        var source = frame.nativeHandle()
        var ownsSource = false
        var frameUsedGpu = false

        fun ensureSource(): Long {
            if (source == 0L) {
                val bmp = checkNotNull(frame.bitmap) { "帧数据为空" }
                val roi = roiFor(frame.geometry, templates) ?: bounds
                source = convertBitmap(bmp, roi)
                ownsSource = true
            }
            return source
        }

        suspend fun scan(template: ImageTemplate) {
            coroutineContext.ensureActive()
            if (only != null && template.id !in only) return
            if (template.id in attempted || (retryAfter[template.id] ?: 0L) > SystemClock.elapsedRealtime()) return
            attempted += template.id
            val entry = cache[template.id] ?: return
            val area = template.search.map(bounds).intersect(global)

            val canReuse = sameSequence && frameResults.containsKey(template.id)
            var reusedStatic = false
            if (!canReuse && area != null && prevSourceHandle != 0L && frameResults.containsKey(template.id)) {
                val cur = ensureSource()
                if (NativeMatcher.sameRegion(prevSourceHandle, cur, area.left, area.top, area.right, area.bottom)) {
                    frameResults[template.id] = frameResults[template.id]?.copy(
                        recognizedAt = System.currentTimeMillis(),
                        elapsedMs = 0,
                    )
                    reusedStatic = true
                }
            }

            if (!canReuse && !reusedStatic) {
                try {
                    if (area == null) {
                        frameResults[template.id] = null
                    } else {
                        val cur = ensureSource()
                        val (found, usedGpu) = best(cur, gpu, backendMode, area, template, entry)
                        if (usedGpu) frameUsedGpu = true
                        frameResults[template.id] = found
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
            if (urgentId != null && allowUrgent) templates.firstOrNull { it.id == urgentId }?.let { scan(it) }
            allowUrgent = urgentId == null || !allowUrgent
            var visited = 0
            while (visited++ < templates.size) {
                if (attempted.isNotEmpty() && SystemClock.elapsedRealtime() - started >= SLICE_MS) break
                val template = templates[cursor % templates.size]
                cursor = (cursor + 1) % templates.size
                scan(template)
            }
            if (!sameSequence && source != 0L) {
                clearPrevSource()
                if (ownsSource) {
                    prevSourceHandle = source
                    ownedPrevHandle = true
                    ownsSource = false
                } else {
                    prevFrame = frame.retain()
                    prevSourceHandle = source
                    ownedPrevHandle = false
                }
            }
            lastSequence = frame.sequence
            return MatchSlice(matches, checked, attempted, slow, frameUsedGpu)
        } finally {
            if (ownsSource && source != 0L) NativeMatcher.destroy(source)
        }
    }

    private suspend fun best(
        source: Long,
        gpu: Long,
        backendMode: Int,
        area: PixelBox,
        template: ImageTemplate,
        entry: Entry,
    ): Pair<ImageMatch?, Boolean> {
        val start = SystemClock.elapsedRealtime()
        val scales = if (options.multiScale) doubleArrayOf(1.0, 0.8, 1.2, 0.6, 1.4) else doubleArrayOf(1.0)
        val sizes = mutableSetOf<Pair<Int, Int>>()
        var best: ImageMatch? = null
        var anyGpu = false
        for (scale in scales) {
            coroutineContext.ensureActive()
            val w = (entry.width * scale).roundToInt()
            val h = (entry.height * scale).roundToInt()
            if (w !in 2..area.width || h !in 2..area.height || !sizes.add(w to h)) continue
            val budget = TEMPLATE_MS - (SystemClock.elapsedRealtime() - start)
            when (NativeMatcher.find(source, entry.handle, gpu, backendMode, area.left, area.top, area.right, area.bottom, w, h, budget, peak)) {
                -1 -> throw SlowTemplate()
                0 -> continue
            }
            if (peak[3] > 0.5) anyGpu = true
            val score = peak[2]
            if (best == null || score > best.score) {
                val x = peak[0].toInt()
                val y = peak[1].toInt()
                best = ImageMatch(template.id, template.name, score, PixelBox(x, y, x + w, y + h), System.currentTimeMillis(), 0)
            }
            if (score >= 1.0) break
        }
        return best?.let { it.copy(score = it.score.coerceIn(0.0, 1.0), elapsedMs = SystemClock.elapsedRealtime() - start) } to anyGpu
    }

    private fun convertBitmap(bitmap: Bitmap, roi: PixelBox?): Long {
        val software = if (bitmap.config == Bitmap.Config.ARGB_8888) bitmap
        else bitmap.copy(Bitmap.Config.ARGB_8888, false) ?: error("无法转换图像像素")
        try {
            return if (roi == null) NativeMatcher.create(software, options.color)
            else NativeMatcher.createRoi(software, roi.left, roi.top, roi.right, roi.bottom, options.color)
        } finally {
            if (software !== bitmap) software.recycle()
        }
    }

    private fun clearPrevSource() {
        prevFrame?.release()
        prevFrame = null
        if (ownedPrevHandle && prevSourceHandle != 0L) {
            NativeMatcher.destroy(prevSourceHandle)
        }
        prevSourceHandle = 0L
        ownedPrevHandle = false
    }

    override fun close() {
        clearPrevSource()
        if (cache.isNotEmpty()) cache.values.forEach { NativeMatcher.destroy(it.handle) }
        cache.clear()
        cachedBytes = 0L
        if (gpuHandle != 0L) {
            NativeMatcher.gpuDestroy(gpuHandle)
            gpuHandle = 0L
        }
    }
}
