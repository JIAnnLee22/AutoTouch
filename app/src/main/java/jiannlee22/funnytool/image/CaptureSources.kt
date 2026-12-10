package jiannlee22.funnytool.image

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import android.os.IBinder
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import jiannlee22.funnytool.GroupEndActionUserService
import jiannlee22.funnytool.IGroupEndActions
import jiannlee22.funnytool.ShizukuAccess
import jiannlee22.funnytool.TapAccessibilityService
import jiannlee22.funnytool.shizukuAccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import kotlin.coroutines.resume

internal class ScreenshotThrottledException : IllegalStateException("无障碍截图受系统 1000 ms 节流限制")

internal enum class CaptureProvider(val title: String) {
    MEDIA_PROJECTION("MediaProjection 录屏"),
    ACCESSIBILITY("无障碍截图"),
    SHIZUKU("Shizuku 截屏"),
}

internal fun resolveCaptureOrder(
    options: ImageOptions,
    group: ImageGroup?,
    purpose: ImagePurpose,
    hasAccessibility: Boolean,
    hasShizuku: Boolean,
): List<CaptureProvider> {
    val canAccessibility = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && hasAccessibility
    val effectiveMs = if (purpose == ImagePurpose.CROP && options.captureMode == CaptureMode.AUTO_FREQUENCY) {
        1000
    } else {
        group?.scanIntervalMs ?: options.recognitionMs
    }
    return when (options.captureMode) {
        CaptureMode.MEDIA_PROJECTION -> listOf(CaptureProvider.MEDIA_PROJECTION)
        CaptureMode.ACCESSIBILITY -> if (canAccessibility) listOf(CaptureProvider.ACCESSIBILITY) else emptyList()
        CaptureMode.SHIZUKU -> if (hasShizuku) listOf(CaptureProvider.SHIZUKU) else emptyList()
        CaptureMode.PERFORMANCE_FIRST -> buildList {
            add(CaptureProvider.MEDIA_PROJECTION)
            if (canAccessibility) add(CaptureProvider.ACCESSIBILITY)
            if (hasShizuku) add(CaptureProvider.SHIZUKU)
        }
        CaptureMode.AUTO_FREQUENCY -> buildList {
            if (effectiveMs < 1000) {
                add(CaptureProvider.MEDIA_PROJECTION)
                if (hasShizuku) add(CaptureProvider.SHIZUKU)
                if (canAccessibility) add(CaptureProvider.ACCESSIBILITY)
            } else {
                if (canAccessibility) add(CaptureProvider.ACCESSIBILITY)
                add(CaptureProvider.MEDIA_PROJECTION)
                if (hasShizuku) add(CaptureProvider.SHIZUKU)
            }
        }
    }
}

internal class ShizukuScreenClient(private val context: Context) {
    private val args = Shizuku.UserServiceArgs(
        ComponentName(context.packageName, GroupEndActionUserService::class.java.name),
    ).processNameSuffix("end_actions").daemon(false).version(2)
    private var connection: ServiceConnection? = null
    private var service: IGroupEndActions? = null
    private var preferRaw = true
    private var directScratch: ByteBuffer? = null

    private suspend fun ensureService(): IGroupEndActions {
        service?.takeIf { it.asBinder().isBinderAlive }?.let { return it }
        unbind()
        check(shizukuAccess() == ShizukuAccess.GRANTED) { shizukuAccess().label }
        return withTimeoutOrNull(5000L) {
            suspendCancellableCoroutine { cont ->
                val client = object : ServiceConnection {
                    override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                        val iface = IGroupEndActions.Stub.asInterface(binder)
                        service = iface
                        if (cont.isActive) cont.resume(iface)
                    }

                    override fun onServiceDisconnected(name: ComponentName) {
                        service = null
                        if (cont.isActive) cont.resume(null)
                    }
                }
                connection = client
                Shizuku.bindUserService(args, client)
            }
        } ?: error("无法连接 Shizuku 截屏服务")
    }

    suspend fun acquire(
        geometry: CaptureGeometry,
        sequence: Long,
        roi: PixelBox?,
        color: Boolean,
        needBitmap: Boolean,
    ): CapturedFrame = withContext(Dispatchers.IO) {
        val iface = ensureService()
        val tryRaw = preferRaw
        val bytes = readScreenBytes(iface, raw = tryRaw)
        if (tryRaw) {
            val parsed = parseRawHeader(bytes)
            if (parsed != null) {
                val (w, h, headerLen) = parsed
                val actualGeo = if (w == geometry.width && h == geometry.height) geometry
                else geometry.copy(width = w, height = h)
                val pixelBytes = w * h * 4
                if (needBitmap) {
                    val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    bitmap.copyPixelsFromBuffer(ByteBuffer.wrap(bytes, headerLen, pixelBytes))
                    return@withContext CapturedFrame.fromBitmap(actualGeo, sequence, bitmap, "Shizuku")
                }
                val direct = directScratch?.takeIf { it.capacity() >= pixelBytes }
                    ?: ByteBuffer.allocateDirect(pixelBytes).also { directScratch = it }
                direct.clear()
                direct.put(bytes, headerLen, pixelBytes)
                direct.flip()
                val box = (roi ?: PixelBox(0, 0, w, h)).intersect(PixelBox(0, 0, w, h)) ?: PixelBox(0, 0, w, h)
                return@withContext CapturedFrame.fromRgbaBuffer(
                    geometry = actualGeo,
                    sequence = sequence,
                    buffer = direct,
                    pixelStride = 4,
                    rowStride = w * 4,
                    roi = box,
                    color = color,
                    sourceLabel = "Shizuku",
                )
            }
            // Fallback permanently to PNG for this session if raw screencap header differs.
            preferRaw = false
            val pngBytes = readScreenBytes(iface, raw = false)
            return@withContext decodePngFrame(pngBytes, geometry, sequence, roi, color, needBitmap)
        }
        decodePngFrame(bytes, geometry, sequence, roi, color, needBitmap)
    }

    private suspend fun readScreenBytes(iface: IGroupEndActions, raw: Boolean): ByteArray = coroutineScope {
        val pipe = ParcelFileDescriptor.createPipe()
        val readEnd = pipe[0]
        val writeEnd = pipe[1]
        val reader = async(Dispatchers.IO) {
            ParcelFileDescriptor.AutoCloseInputStream(readEnd).use { input ->
                val out = ByteArrayOutputStream(1024 * 1024)
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
                out.toByteArray()
            }
        }
        val err = try {
            iface.captureScreen(writeEnd, raw)
        } finally {
            runCatching { writeEnd.close() }
        }
        val data = reader.await()
        if (err.isNotBlank() && data.isEmpty()) error(err)
        if (data.isEmpty()) error("Shizuku 截屏返回空数据")
        data
    }

    private fun parseRawHeader(bytes: ByteArray): Triple<Int, Int, Int>? {
        if (bytes.size < 16) return null
        val header = ByteBuffer.wrap(bytes, 0, 12).order(ByteOrder.LITTLE_ENDIAN)
        val w = header.getInt(0)
        val h = header.getInt(4)
        val fmt = header.getInt(8)
        if (w !in 64..8192 || h !in 64..8192 || fmt != 1) return null
        val pixelBytes = w.toLong() * h * 4L
        val headerLen = bytes.size - pixelBytes
        if (headerLen != 12L && headerLen != 16L) return null
        return Triple(w, h, headerLen.toInt())
    }

    private fun decodePngFrame(
        png: ByteArray,
        geometry: CaptureGeometry,
        sequence: Long,
        roi: PixelBox?,
        color: Boolean,
        needBitmap: Boolean,
    ): CapturedFrame {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmp = BitmapFactory.decodeByteArray(png, 0, png.size, opts) ?: error("无法解码 Shizuku 截屏图像")
        val actualGeo = if (bmp.width == geometry.width && bmp.height == geometry.height) geometry
        else geometry.copy(width = bmp.width, height = bmp.height)
        if (needBitmap) return CapturedFrame.fromBitmap(actualGeo, sequence, bmp, "Shizuku")
        return try {
            val box = (roi ?: PixelBox(0, 0, bmp.width, bmp.height)).intersect(PixelBox(0, 0, bmp.width, bmp.height))
                ?: PixelBox(0, 0, bmp.width, bmp.height)
            val handle = NativeMatcher.createRoi(bmp, box.left, box.top, box.right, box.bottom, color)
            CapturedFrame.fromNative(actualGeo, sequence, handle, "Shizuku")
        } finally {
            bmp.recycle()
        }
    }

    fun unbind() {
        val conn = connection ?: return
        connection = null
        service = null
        runCatching { Shizuku.unbindUserService(args, conn, true) }
    }

    fun close() {
        unbind()
        directScratch = null
    }
}

/**
 * Coordinates screen capture across MediaProjection, AccessibilityService.takeScreenshot,
 * and Shizuku screencap with automatic fallback on failure.
 */
internal class CaptureCoordinator(
    private val context: Context,
    private val candidates: List<CaptureProvider>,
    private val projectionFactory: (() -> ProjectionFrames)?,
    private val log: (String) -> Unit,
) : AutoCloseable {
    private var index = 0
    private var projectionFrames: ProjectionFrames? = null
    private var projectionFailedReason: String? = null
    private var shizukuClient: ShizukuScreenClient? = null
    private var sequence = 0L
    private var lastAccessibilityAt = 0L
    private var consecutiveErrors = 0
    private var lastFailureMessage: String? = null

    val currentProvider: CaptureProvider? get() = candidates.getOrNull(index)

    fun minIntervalMs(): Long = if (currentProvider == CaptureProvider.ACCESSIBILITY) 1020L else 0L

    fun start() {
        while (index < candidates.size) {
            if (initCurrent()) return
            index++
        }
        error(lastFailureMessage ?: "没有可用的屏幕获取方式")
    }

    private fun initCurrent(): Boolean {
        val provider = candidates.getOrNull(index) ?: return false
        return when (provider) {
            CaptureProvider.MEDIA_PROJECTION -> {
                val factory = projectionFactory
                if (factory == null) {
                    lastFailureMessage = "未持有 MediaProjection 录屏授权"
                    false
                } else {
                    try {
                        projectionFailedReason = null
                        val pf = factory()
                        pf.start()
                        projectionFrames = pf
                        log("屏幕获取方式：${provider.title}")
                        true
                    } catch (e: Exception) {
                        lastFailureMessage = e.message
                        false
                    }
                }
            }
            CaptureProvider.ACCESSIBILITY -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && TapAccessibilityService.instance != null) {
                    log("屏幕获取方式：${provider.title}")
                    true
                } else {
                    lastFailureMessage = "无障碍截图需 Android 11+ 且已连接无障碍服务"
                    false
                }
            }
            CaptureProvider.SHIZUKU -> {
                if (shizukuAccess() == ShizukuAccess.GRANTED) {
                    shizukuClient = ShizukuScreenClient(context)
                    log("屏幕获取方式：${provider.title}")
                    true
                } else {
                    lastFailureMessage = shizukuAccess().label
                    false
                }
            }
        }
    }

    fun onProjectionError(reason: String) {
        projectionFailedReason = reason
        projectionFrames?.close()
        projectionFrames = null
    }

    private fun advance(reason: String): Boolean {
        lastFailureMessage = reason
        projectionFrames?.close()
        projectionFrames = null
        shizukuClient?.close()
        shizukuClient = null
        consecutiveErrors = 0
        val failed = candidates.getOrNull(index)?.title ?: "当前方式"
        index++
        while (index < candidates.size) {
            if (initCurrent()) {
                log("$failed 不可用（$reason），已自动回退到${currentProvider?.title}")
                return true
            }
            index++
        }
        return false
    }

    suspend fun acquire(roi: PixelBox?, color: Boolean, needBitmap: Boolean): CapturedFrame? {
        while (index < candidates.size) {
            val provider = candidates[index]
            when (provider) {
                CaptureProvider.MEDIA_PROJECTION -> {
                    val failure = projectionFailedReason
                    if (failure != null) {
                        if (!advance(failure)) error(failure)
                        continue
                    }
                    return projectionFrames?.acquire(roi, color, needBitmap)
                }
                CaptureProvider.ACCESSIBILITY -> {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
                        if (!advance("系统版本低于 Android 11")) error("无障碍截图需要 Android 11 及以上系统")
                        continue
                    }
                    val service = TapAccessibilityService.instance
                    if (service == null) {
                        if (!advance("无障碍服务已断开")) error("无障碍服务已断开")
                        continue
                    }
                    val elapsed = SystemClock.elapsedRealtime() - lastAccessibilityAt
                    if (elapsed < 1020L) delay(1020L - elapsed)
                    lastAccessibilityAt = SystemClock.elapsedRealtime()
                    val result = service.takeScreenBitmap()
                    val bitmap = result.getOrNull()
                    if (bitmap != null) {
                        consecutiveErrors = 0
                        val geometry = CaptureGeometry.read(context)
                        val actualGeo = if (bitmap.width == geometry.width && bitmap.height == geometry.height) geometry
                        else geometry.copy(width = bitmap.width, height = bitmap.height)
                        val seq = ++sequence
                        if (needBitmap) return CapturedFrame.fromBitmap(actualGeo, seq, bitmap, provider.title)
                        return try {
                            val fullBox = PixelBox(0, 0, bitmap.width, bitmap.height)
                            val box = (roi ?: fullBox).intersect(fullBox) ?: fullBox
                            val handle = NativeMatcher.createRoi(bitmap, box.left, box.top, box.right, box.bottom, color)
                            CapturedFrame.fromNative(actualGeo, seq, handle, provider.title)
                        } finally {
                            bitmap.recycle()
                        }
                    }
                    val error = result.exceptionOrNull()
                    if (error is ScreenshotThrottledException) {
                        if (++consecutiveErrors < 5) {
                            delay(250L)
                            return null
                        }
                    }
                    val msg = error?.message ?: "无障碍截屏失败"
                    if (!advance(msg)) error(msg)
                }
                CaptureProvider.SHIZUKU -> {
                    val client = shizukuClient ?: ShizukuScreenClient(context).also { shizukuClient = it }
                    val geometry = CaptureGeometry.read(context)
                    try {
                        val frame = client.acquire(geometry, ++sequence, roi, color, needBitmap)
                        consecutiveErrors = 0
                        return frame
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (e: Exception) {
                        consecutiveErrors++
                        if (consecutiveErrors < 2) {
                            delay(100L)
                            return null
                        }
                        val msg = e.message ?: "Shizuku 截屏失败"
                        if (!advance(msg)) error(msg)
                    }
                }
            }
        }
        error(lastFailureMessage ?: "没有可用的屏幕获取方式")
    }

    override fun close() {
        projectionFrames?.close()
        projectionFrames = null
        shizukuClient?.close()
        shizukuClient = null
    }
}
