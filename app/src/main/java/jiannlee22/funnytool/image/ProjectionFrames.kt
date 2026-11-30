package jiannlee22.funnytool.image

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Display

internal data class CaptureGeometry(val width: Int, val height: Int, val rotation: Int, val density: Int) {
    @Suppress("DEPRECATION")
    companion object {
        fun read(context: Context): CaptureGeometry {
            val display = context.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
                ?: error("默认显示屏已断开")
            val metrics = android.util.DisplayMetrics().also(display::getRealMetrics)
            return CaptureGeometry(metrics.widthPixels, metrics.heightPixels, display.rotation, metrics.densityDpi)
        }
    }
}

internal class ScreenFrame(val bitmap: Bitmap, val geometry: CaptureGeometry, val sequence: Long) {
    private var references = 1
    @Synchronized fun retain() = apply { references++ }
    @Synchronized fun release() { if (--references == 0) bitmap.recycle() }
}

/** Owns the reader and virtual display on a capture thread; only the newest unused frame is retained. */
internal class ProjectionFrames(
    private val context: Context,
    private val projection: MediaProjection,
    private val captureMs: Int,
    private val ended: (String) -> Unit,
) {
    private val thread = HandlerThread("FunnyToolCapture", android.os.Process.THREAD_PRIORITY_BACKGROUND).apply { start() }
    private val handler = Handler(thread.looper)
    private val displayManager = context.getSystemService(DisplayManager::class.java)
    private val lock = Any()
    private var latest: ScreenFrame? = null
    private var reader: ImageReader? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var geometry: CaptureGeometry? = null
    private val poll = object : Runnable {
        override fun run() {
            safely { reader?.let { sender -> geometry?.let { readFrame(sender, it) } } }
            if (!closed) handler.postDelayed(this, captureMs.toLong())
        }
    }
    @Volatile private var closed = false
    private var sizeCompatible = true
    private var registered = false
    private var listening = false

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() { if (!closed) ended("屏幕共享授权已失效，需重新授权") }
        override fun onCapturedContentResize(width: Int, height: Int) {
            safely {
                val actual = CaptureGeometry.read(context)
                updateDisplay(actual)
                sizeCompatible = width == actual.width && height == actual.height
                if (!sizeCompatible) {
                    clearLatest()
                    // A resize/rotation can deliver the old size first. Reject persistent mismatches.
                    handler.postDelayed({ if (!closed && !sizeCompatible) ended("捕获范围不是完整屏幕，请重新授权并选择整个屏幕") }, 2000)
                }
            }
        }
    }
    private val listener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(id: Int) = Unit
        override fun onDisplayRemoved(id: Int) { if (id == Display.DEFAULT_DISPLAY && !closed) ended("默认显示屏已断开") }
        override fun onDisplayChanged(id: Int) { if (id == Display.DEFAULT_DISPLAY) safely { updateDisplay(CaptureGeometry.read(context)) } }
    }

    fun start() {
        handler.post {
            safely {
                projection.registerCallback(projectionCallback, handler)
                registered = true
                displayManager.registerDisplayListener(listener, handler)
                listening = true
                updateDisplay(CaptureGeometry.read(context))
                handler.post(poll)
            }
        }
    }

    // A static screen may not produce another buffer. Polling first drains the newest available
    // image, then retains the last unchanged screen, tagged with this new observation time.
    fun sample(after: Long = 0): Pair<ScreenFrame, Long>? = synchronized(lock) {
        if (sampledAt < after) null else latest?.let { it.retain() to sampledAt }
    }
    private var sampledAt = 0L
    private var frameSequence = 0L
    private fun clearLatest() = synchronized(lock) { latest?.release(); latest = null; sampledAt = 0L }

    private inline fun safely(block: () -> Unit) {
        if (closed) return
        try { block() } catch (error: Exception) { ended("屏幕捕获失败：${error.message}") }
        catch (_: OutOfMemoryError) { ended("屏幕捕获内存不足，已停止") }
    }

    @SuppressLint("WrongConstant") // ImageReader's RGBA_8888 is expressed as PixelFormat.
    private fun updateDisplay(size: CaptureGeometry) {
        if (geometry == size) return
        clearLatest()
        val old = reader
        val fresh = ImageReader.newInstance(size.width, size.height, PixelFormat.RGBA_8888, 3)
        reader = fresh
        try {
            val display = virtualDisplay
            if (display == null) {
                virtualDisplay = checkNotNull(projection.createVirtualDisplay("FunnyToolCapture", size.width,
                    size.height, size.density, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, fresh.surface, null, handler))
            } else {
                // Android 14+ permits only one virtual display per consent token.
                display.surface = null
                display.resize(size.width, size.height, size.density)
                display.surface = fresh.surface
            }
            geometry = size
        } finally { old?.close() }
    }

    private fun readFrame(sender: ImageReader, size: CaptureGeometry) {
        if (reader !== sender) return
        if (!sizeCompatible) {
            sender.acquireLatestImage()?.close()
            return
        }
        val polledAt = SystemClock.elapsedRealtime()
        sender.acquireLatestImage()?.use { image ->
            if (image.width != size.width || image.height != size.height) return
            val plane = image.planes[0]
            check(plane.pixelStride == 4) { "屏幕缓冲格式不受支持" }
            val buffer = plane.buffer
            val rowWidth = plane.rowStride / 4
            val padded = Bitmap.createBitmap(rowWidth, size.height, Bitmap.Config.ARGB_8888)
            val bitmap = try {
                // Some devices omit trailing padding on the last row.
                if (buffer.remaining() >= padded.byteCount) padded.copyPixelsFromBuffer(buffer)
                else {
                    val bytes = java.nio.ByteBuffer.allocateDirect(padded.byteCount)
                    bytes.put(buffer).rewind()
                    padded.copyPixelsFromBuffer(bytes)
                }
                if (rowWidth == size.width) padded else Bitmap.createBitmap(padded, 0, 0, size.width, size.height)
            } catch (error: Throwable) { padded.recycle(); throw error }
            if (bitmap !== padded) padded.recycle()
            synchronized(lock) {
                if (closed) bitmap.recycle() else {
                    latest?.release()
                    latest = ScreenFrame(bitmap, size, ++frameSequence)
                    sampledAt = polledAt
                }
            }
        }
        synchronized(lock) { if (!closed && latest != null) sampledAt = polledAt }
    }

    fun close() {
        closed = true
        clearLatest()
        handler.removeCallbacks(poll)
        handler.post {
            if (listening) runCatching { displayManager.unregisterDisplayListener(listener) }
            if (registered) runCatching { projection.unregisterCallback(projectionCallback) }
            runCatching { virtualDisplay?.release() }
            runCatching { reader?.close() }
            runCatching { projection.stop() }
            thread.quitSafely()
        }
    }
}
