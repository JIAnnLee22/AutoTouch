package jiannlee22.funnytool.image

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import jiannlee22.funnytool.FunnyToolApp
import jiannlee22.funnytool.GroupEndAction
import jiannlee22.funnytool.MainActivity
import jiannlee22.funnytool.PrivilegedEndActions
import jiannlee22.funnytool.R
import jiannlee22.funnytool.ShizukuAccess
import jiannlee22.funnytool.TapAccessibilityService
import jiannlee22.funnytool.shizukuAccess
import java.util.concurrent.Executors
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class ImagePurpose { RUN, CROP, TEST }
internal enum class ImageMode { IDLE, STARTING, RUNNING, PAUSED, PREVIEW }
internal data class ImagePreview(val bitmap: Bitmap, val match: ImageMatch?, val purpose: ImagePurpose)
internal data class ImageLog(val at: Long, val message: String)
internal data class ImageRuntime(
    val mode: ImageMode = ImageMode.IDLE,
    val message: String = "等待启动",
    val enabled: Int = 0,
    val groupName: String? = null,
    val remainingMs: Long? = null,
    val captureProvider: String? = null,
    val computeBackend: String? = null,
    val lastMatch: ImageMatch? = null,
    val scans: Long = 0,
    val clicks: Long = 0,
    val pending: Int = 0,
    val conflicts: Long = 0,
    val errors: Long = 0,
    val preview: ImagePreview? = null,
    val logs: List<ImageLog> = emptyList(),
)

internal class ImageCaptureService : Service() {
    companion object {
        private const val CHANNEL = "image_capture"
        private const val NOTIFICATION = 41
        private const val EXPIRE_LOG_MS = 24 * 60 * 60 * 1000L
        private val mutableState = MutableStateFlow(ImageRuntime())
        val state = mutableState.asStateFlow()
        private var current: ImageCaptureService? = null
        private data class Request(
            val code: Int,
            val data: Intent?,
            val purpose: ImagePurpose,
            val template: ImageTemplate?,
            val options: ImageOptions,
            val groupId: String?,
        )
        private var request: Request? = null
        private var visible = false
        private val main = android.os.Handler(android.os.Looper.getMainLooper())

        fun request(context: Context): Intent {
            val manager = context.getSystemService(MediaProjectionManager::class.java)
            return if (Build.VERSION.SDK_INT >= 34) manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            else manager.createScreenCaptureIntent()
        }

        fun resolveCandidates(
            context: Context,
            options: ImageOptions,
            group: ImageGroup?,
            purpose: ImagePurpose,
        ): List<CaptureProvider> {
            val hasAccessibility = TapAccessibilityService.instance != null
            val hasShizuku = shizukuAccess() == ShizukuAccess.GRANTED
            return resolveCaptureOrder(options, group, purpose, hasAccessibility, hasShizuku)
        }

        fun needsConsent(
            context: Context,
            options: ImageOptions,
            group: ImageGroup?,
            purpose: ImagePurpose,
        ): Boolean = resolveCandidates(context, options, group, purpose).firstOrNull() == CaptureProvider.MEDIA_PROJECTION

        fun start(
            context: Context,
            resultCode: Int,
            data: Intent,
            purpose: ImagePurpose,
            template: ImageTemplate? = null,
            options: ImageOptions,
            groupId: String? = null,
        ) {
            if (resultCode != Activity.RESULT_OK) return
            launchService(context, Request(resultCode, data, purpose, template, options, groupId))
        }

        fun startDirect(
            context: Context,
            purpose: ImagePurpose,
            template: ImageTemplate? = null,
            options: ImageOptions,
            groupId: String? = null,
        ) {
            launchService(context, Request(Activity.RESULT_CANCELED, null, purpose, template, options, groupId))
        }

        private fun launchService(context: Context, pending: Request) {
            if (state.value.mode != ImageMode.IDLE) return
            if ((context.applicationContext as FunnyToolApp).images.importing) {
                report("正在导入图像识别配置，请稍候")
                return
            }
            request = pending
            mutableState.value = ImageRuntime(mode = ImageMode.STARTING, message = "正在启动屏幕捕获", logs = state.value.logs)
            val token = request
            try {
                context.startForegroundService(Intent(context, ImageCaptureService::class.java))
                main.postDelayed({
                    if (request === token && state.value.mode == ImageMode.STARTING) {
                        request = null
                        mutableState.value = state.value.copy(mode = ImageMode.IDLE, message = "捕获服务启动超时，请重试")
                    }
                }, 8000)
            } catch (error: Exception) {
                request = null
                mutableState.value = state.value.copy(mode = ImageMode.IDLE, message = "无法启动捕获：${error.message}")
            }
        }

        fun stop() {
            request = null
            if (state.value.mode == ImageMode.STARTING && (current == null || current?.finishing == true)) {
                mutableState.value = state.value.copy(mode = ImageMode.IDLE, message = "图像功能已停止")
            } else current?.end("图像功能已停止")
        }

        fun screenOff() { current?.end("屏幕已关闭，图像功能已停止") }
        fun pause() { current?.pauseRun() }
        fun resume() { current?.resumeRun() }
        fun clearLogs() { mutableState.value = state.value.copy(logs = emptyList()) }
        fun clearPreview() { mutableState.value = state.value.copy(preview = null) }
        fun report(message: String) { mutableState.value = state.value.copy(message = message) }
        fun setVisible(value: Boolean) {
            visible = value
            if (!value && current?.foregroundOnly == true) current?.end("已离开应用，前台图像识别已停止")
        }

        fun accessibilityLost() {
            current?.takeIf { it.runningPurpose == ImagePurpose.RUN }?.end("无障碍服务已断开：两种模式都无法点击", error = true)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val worker = Executors.newSingleThreadExecutor { run ->
        Thread({
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND)
            run.run()
        }, "FunnyToolMatch")
    }.asCoroutineDispatcher()
    private var coordinator: CaptureCoordinator? = null
    private var scanJob: Job? = null
    private var tapJob: Job? = null
    private var countdownJob: Job? = null
    private var countdownBudgetMs: Long? = null
    private var runEndAction = GroupEndAction.NONE
    private var countdownStartedAt: Long? = null
    private var tasks: ImageTasks? = null
    private var finishing = false
    private var logging = true
    private var foregroundOnly = false
    private var runningPurpose: ImagePurpose? = null
    private var epoch = 0L
    private var scanEpoch = 0L

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "stop" || intent?.action == "stop_all") {
            if (intent.action == "stop_all") {
                PrivilegedEndActions.cancelPending()
                TapAccessibilityService.instance?.let {
                    it.stop("已紧急停止全部任务")
                    it.closeImageToolbar()
                }
            }
            stop()
            stopSelf()
            return START_NOT_STICKY
        }
        val input = request.also { request = null }
        if (input == null && coordinator != null && !finishing) return START_NOT_STICKY
        if (finishing) finishing = false
        try {
            val fgsType = when {
                Build.VERSION.SDK_INT >= 29 && input?.data != null -> ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                Build.VERSION.SDK_INT >= 34 -> ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
                else -> 0
            }
            ServiceCompat.startForeground(this, NOTIFICATION, notification(input?.purpose), fgsType)
            current = this
            if (input == null) { end("图像功能已停止"); return START_NOT_STICKY }
            runningPurpose = input.purpose
            logging = input.options.logging
            foregroundOnly = input.purpose == ImagePurpose.RUN && !input.options.background
            if (foregroundOnly && !visible) { end("已离开应用，前台图像识别已停止"); return START_NOT_STICKY }
            if (input.purpose == ImagePurpose.RUN && TapAccessibilityService.instance == null) {
                end("请先连接无障碍服务", error = true); return START_NOT_STICKY
            }
            val group = if (input.purpose == ImagePurpose.RUN) {
                (application as FunnyToolApp).images.state.value.config.groups.firstOrNull { it.id == input.groupId }
                    ?: error("运行组不存在，请重新选择")
            } else {
                input.groupId?.let { id ->
                    (application as FunnyToolApp).images.state.value.config.groups.firstOrNull { it.id == id }
                }
            }
            val rawCandidates = resolveCandidates(this, input.options, group, input.purpose)
            val candidates = if (input.data != null) rawCandidates else rawCandidates.filter { it != CaptureProvider.MEDIA_PROJECTION }
            if (candidates.isEmpty()) {
                val hint = when (input.options.captureMode) {
                    CaptureMode.ACCESSIBILITY -> "无障碍截图需要 Android 11+ 且已连接无障碍服务"
                    CaptureMode.SHIZUKU -> shizukuAccess().label
                    else -> "没有可用的屏幕获取方式，请授权录屏、连接无障碍（Android 11+）或启动 Shizuku"
                }
                end(hint, error = true)
                return START_NOT_STICKY
            }
            val captureMs = group?.scanIntervalMs ?: input.options.captureMs
            val generation = ++epoch
            lateinit var capture: CaptureCoordinator
            val projectionFactory: (() -> ProjectionFrames)? = input.data?.let { consentData ->
                {
                    val projection = getSystemService(MediaProjectionManager::class.java)
                        .getMediaProjection(input.code, consentData)
                        ?: error("没有有效的屏幕捕获授权")
                    ProjectionFrames(this, projection) { message ->
                        scope.launch {
                            if (epoch == generation) {
                                capture.onProjectionError(message)
                            }
                        }
                    }
                }
            }
            capture = CaptureCoordinator(this, candidates, projectionFactory, ::log)
            coordinator = capture
            if (input.purpose != ImagePurpose.RUN) TapAccessibilityService.instance?.setImageToolbarSampling(true)
            scanJob = scope.launch {
                try {
                    if (input.purpose != ImagePurpose.RUN) waitBeforePreview()
                    capture.start()
                    log("开始屏幕捕获：${if (input.purpose == ImagePurpose.RUN) "图像点击" else "单次预览（不点击）"}")
                    process(input, group, captureMs, capture)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    end("图像功能异常：${failure.message}", error = true)
                } catch (_: LinkageError) {
                    end("图像匹配动态库加载失败，请检查安装包架构", error = true)
                } catch (_: OutOfMemoryError) {
                    end("图像处理内存不足，已停止", error = true)
                }
            }
        } catch (error: Exception) {
            end("屏幕授权或前台服务启动失败：${error.message}", error = true)
        }
        return START_NOT_STICKY
    }

    private suspend fun waitBeforePreview() {
        val deadline = now() + 3000L
        while (true) {
            val left = deadline - now()
            if (left <= 0) break
            val shown = ((left + 999) / 1000) * 1000
            mutableState.value = state.value.copy(mode = ImageMode.PREVIEW,
                message = "$shown ms 后取样，请切到目标画面；不会点击")
            delay(left - shown + 1000)
        }
        mutableState.value = state.value.copy(message = "正在取样，不会点击")
    }

    private fun notification(purpose: ImagePurpose?): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel(CHANNEL, "图像识别 / 屏幕捕获", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1, Intent(this, ImageCaptureService::class.java).setAction("stop"), PendingIntent.FLAG_IMMUTABLE)
        val all = PendingIntent.getService(this, 2, Intent(this, ImageCaptureService::class.java).setAction("stop_all"), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL).setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(if (purpose == ImagePurpose.RUN) "FunnyTool 正在捕获屏幕" else "FunnyTool 单次取样")
            .setContentText("图像仅在本机处理，点击可返回控制界面")
            .setContentIntent(open).addAction(0, "停止图像功能", stop).addAction(0, "全部停止", all).setOngoing(true).build()
    }

    private suspend fun process(
        input: Request,
        group: ImageGroup?,
        captureMs: Int,
        capture: CaptureCoordinator,
    ) {
        val store = (application as FunnyToolApp).images
        val config = store.state.value.config
        val configured = when (input.purpose) {
            ImagePurpose.RUN -> config.templates.filter { it.groupId == group!!.id && it.enabled }.sortedByDescending { it.priority }
            ImagePurpose.TEST -> listOfNotNull(input.template)
            ImagePurpose.CROP -> emptyList()
        }
        if (input.purpose != ImagePurpose.CROP) check(configured.isNotEmpty()) { "没有可用模板" }
        val loaded = mutableListOf<ImageTemplate>()
        var resource: TemplateMatcher? = null
        try {
            val matcher = if (input.purpose == ImagePurpose.CROP) null else withContext(worker) {
                TemplateMatcher(input.options).also { resource = it }
            }
            if (matcher != null) for (template in configured) {
                try {
                    withContext(worker) {
                        val bitmap = store.loadBitmap(template.id)
                        try { matcher.add(template, bitmap) } finally { bitmap.recycle() }
                    }
                    loaded += template
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    issue("${template.name} 无法加载：${error.message}")
                }
            }
            if (matcher != null) {
                check(loaded.isNotEmpty()) { "没有可读取的图像模板" }
                val backendLabel = withContext(worker) { matcher.backendLabel() }
                log("计算后端：$backendLabel")
                mutableState.value = state.value.copy(computeBackend = backendLabel)
            }
            if (input.purpose != ImagePurpose.RUN) {
                val frame = awaitPreviewFrame(capture) ?: error("没有可用的屏幕画面")
                try {
                    val slice = if (matcher == null) null else withContext(worker) { matcher.match(frame, loaded) }
                    check(slice == null || slice.slowTemplates.isEmpty()) { "模板匹配超时，请缩小搜索区域、关闭多尺度或裁小模板" }
                    val result = slice?.matches?.values?.firstOrNull()
                    check(frame.geometry == CaptureGeometry.read(this)) { "预览时屏幕已变化，请重新取样" }
                    val sourceBitmap = checkNotNull(frame.bitmap) { "预览图像不可用" }
                    val preview = sourceBitmap.copy(Bitmap.Config.ARGB_8888, false) ?: error("无法生成预览")
                    mutableState.value = state.value.copy(
                        captureProvider = frame.sourceLabel,
                        preview = ImagePreview(preview, result, input.purpose),
                    )
                    end("预览已就绪（${frame.sourceLabel}），返回 FunnyTool 查看")
                } finally {
                    frame.release()
                }
                return
            }
            val queue = ImageTasks(loaded, ::log)
            tasks = queue
            val runningGroup = checkNotNull(group)
            runEndAction = runningGroup.endAction
            countdownBudgetMs = runningGroup.stopAfterMs.takeIf { it > 0 }
            mutableState.value = state.value.copy(
                mode = ImageMode.RUNNING,
                enabled = loaded.size,
                groupName = runningGroup.name,
                remainingMs = countdownBudgetMs,
                captureProvider = capture.currentProvider?.title,
                message = "${runningGroup.name} · 正在识别屏幕",
            )
            startCountdown()
            val options = input.options
            val scanMs = runningGroup.scanIntervalMs ?: options.recognitionMs
            val firstFrameTimeout = maxOf(8000L, 2L * captureMs + 2000)
            var nextScan = 0L
            var firstFrameAt = now()
            var lastScannedAt = 0L
            var scanned = false
            var roiGeo: CaptureGeometry? = null
            var cachedRoi: PixelBox? = null
            val firstPass = if (options.continuous) null else loaded.mapTo(linkedSetOf()) { it.id }
            while (!finishing) {
                if (state.value.mode == ImageMode.PAUSED) { firstFrameAt = now(); delay(40); continue }
                if (expireCountdown()) break
                if (TapAccessibilityService.instance == null) { end("无障碍服务已断开：两种模式都无法点击", error = true); break }
                val timestamp = now()
                expireLogs()
                if (timestamp >= nextScan && (firstPass == null || firstPass.isNotEmpty() || queue.count > 0)) {
                    val curGeo = CaptureGeometry.read(this)
                    if (roiGeo != curGeo) {
                        roiGeo = curGeo
                        cachedRoi = checkNotNull(matcher).roiFor(curGeo, loaded)
                    }
                    val frame = capture.acquire(cachedRoi, options.color, needBitmap = false)
                    val sampledAt = now()
                    if (frame != null) {
                        val started = now()
                        val thisEpoch = scanEpoch
                        try {
                            val confirmationIds = queue.confirmationIds(sampledAt)
                            val armIds = firstPass?.toSet()
                            val only = armIds?.plus(confirmationIds)
                            val slice = withContext(worker) {
                                checkNotNull(matcher).match(frame, loaded, only, confirmationIds.firstOrNull())
                            }
                            if (expireCountdown()) break
                            if (thisEpoch == scanEpoch && state.value.mode == ImageMode.RUNNING && frame.geometry == CaptureGeometry.read(this)) {
                                slice.slowTemplates.forEach { issue("模板「$it」匹配超时，已跳过本次；可缩小搜索区域或关闭多尺度") }
                                val last = loaded.firstNotNullOfOrNull { template ->
                                    slice.matches[template.id]?.takeIf { it.score >= template.threshold }
                                }
                                if (slice.attempted.isNotEmpty()) {
                                    mutableState.value = state.value.copy(
                                        scans = state.value.scans + 1,
                                        captureProvider = frame.sourceLabel,
                                        lastMatch = last ?: state.value.lastMatch,
                                    )
                                }
                                queue.observe(ImageObservation(frame.geometry, sampledAt, slice), now(), armIds)
                                firstPass?.removeAll(slice.attempted)
                                updatePending()
                                if (!scanned) {
                                    scanned = true
                                    launchTapLoop(queue, scanMs, captureMs)
                                }
                                lastScannedAt = now()
                            }
                            val work = now() - started
                            val interval = maxOf(scanMs.toLong(), capture.minIntervalMs(), work + 50)
                            nextScan = started + interval
                        } finally {
                            frame.release()
                        }
                    } else if (!scanned && timestamp - firstFrameAt > firstFrameTimeout || scanned && timestamp - lastScannedAt > 30_000) {
                        error("无法继续读取屏幕画面")
                    }
                }
                if (state.value.mode == ImageMode.RUNNING && firstPass?.isEmpty() == true && queue.count == 0 && queue.active == null) {
                    finishRun("单次识别已完成")
                    break
                }
                delay((nextScan - now()).coerceIn(25L, 250L))
            }
        } finally {
            resource?.close()
        }
    }

    private suspend fun awaitPreviewFrame(capture: CaptureCoordinator): CapturedFrame? = withTimeoutOrNull(5000) {
        while (true) {
            val frame = capture.acquire(roi = null, color = true, needBitmap = true)
            if (frame != null) {
                if (frame.geometry == CaptureGeometry.read(this@ImageCaptureService)) return@withTimeoutOrNull frame
                frame.release()
            }
            delay(50)
        }
        @Suppress("UNREACHABLE_CODE") null
    }

    private fun launchTapLoop(queue: ImageTasks, scanMs: Int, captureMs: Int) {
        val ttl = maxOf(3000L, 2L * maxOf(scanMs, captureMs) + 200)
        tapJob = scope.launch {
            try {
                while (!finishing) {
                    if (expireCountdown()) break
                    if (state.value.mode == ImageMode.RUNNING && queue.count > 0) {
                        val item = queue.next(now(), ttl, CaptureGeometry.read(this@ImageCaptureService))
                        if (item != null) {
                            val (batch, match) = item
                            val service = TapAccessibilityService.instance
                            val press = batch.press ?: batch.template.pressMs.sample().also { batch.press = it }
                            val result = service?.tapImage(batch.template, match, batch.geometry, press,
                                canSubmit = { remainingCountdown() != 0L }) { x, y ->
                                log("${batch.template.name} 提交点击 ($x, $y)，按压 $press ms")
                            } ?: ImageTapResult.FAILED
                            if (expireCountdown()) break
                            queue.result(batch, result, now())
                            when (result) {
                                ImageTapResult.COMPLETED -> {
                                    mutableState.value = state.value.copy(clicks = state.value.clicks + 1)
                                    log("${batch.template.name} 手势完成")
                                }
                                ImageTapResult.BUSY, ImageTapResult.PREEMPTED -> if (batch.lastConflictDue != batch.due) {
                                    batch.lastConflictDue = batch.due
                                    mutableState.value = state.value.copy(conflicts = state.value.conflicts + 1)
                                    log("${batch.template.name} 手势避让；超时会取消")
                                }
                                ImageTapResult.INVALID, ImageTapResult.FAILED -> issue("${batch.template.name} 手势未完成")
                                ImageTapResult.TIMEOUT -> end("图像手势回调超时；请重新连接无障碍服务后重试", error = true)
                            }
                        }
                        updatePending()
                    }
                    delay(25)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                end("图像点击异常：${error.message}", error = true)
            }
        }
    }

    private fun remainingCountdown(): Long? = countdownBudgetMs?.let { budget ->
        val elapsed = countdownStartedAt?.let { now() - it } ?: 0L
        (budget - elapsed).coerceAtLeast(0)
    }

    private fun expireCountdown(): Boolean {
        if (state.value.mode != ImageMode.RUNNING || remainingCountdown() != 0L) return false
        finishRun("${state.value.groupName} · 结束倒计时已到，已停止图像识别", countdownExpired = true)
        return true
    }

    private fun startCountdown() {
        if (countdownBudgetMs == null) return
        countdownStartedAt = now()
        countdownJob = scope.launch {
            while (!expireCountdown()) {
                val left = remainingCountdown() ?: break
                mutableState.value = state.value.copy(remainingMs = left)
                delay(minOf(250L, left))
            }
        }
    }

    private fun pauseRun() {
        if (state.value.mode != ImageMode.RUNNING || expireCountdown()) return
        val left = remainingCountdown()
        if (left == 0L) { expireCountdown(); return }
        countdownJob?.cancel()
        countdownBudgetMs = left
        countdownStartedAt = null
        scanEpoch++
        tasks?.invalidate()
        mutableState.value = state.value.copy(mode = ImageMode.PAUSED, pending = 0, remainingMs = left,
            message = "已暂停，已清空待提交图像点击")
        log("图像点击暂停")
    }

    private fun resumeRun() {
        if (state.value.mode != ImageMode.PAUSED) return
        mutableState.value = state.value.copy(mode = ImageMode.RUNNING, message = "继续识别屏幕")
        startCountdown()
        log("图像点击恢复")
    }

    private fun updatePending() { mutableState.value = state.value.copy(pending = tasks?.count ?: 0) }
    private fun issue(message: String) { mutableState.value = state.value.copy(errors = state.value.errors + 1, message = message); log(message) }
    private fun log(message: String) {
        if (!logging) return
        val at = System.currentTimeMillis()
        mutableState.value = state.value.copy(logs = (state.value.logs.filter { it.at >= at - EXPIRE_LOG_MS } + ImageLog(at, message)).takeLast(300))
    }

    private fun expireLogs() {
        val logs = state.value.logs
        if (logs.firstOrNull()?.let { it.at < System.currentTimeMillis() - EXPIRE_LOG_MS } == true) {
            mutableState.value = state.value.copy(logs = logs.dropWhile { it.at < System.currentTimeMillis() - EXPIRE_LOG_MS })
        }
    }

    private fun finishRun(message: String, countdownExpired: Boolean = false) {
        if (finishing) return
        val action = runEndAction
        end(message, countdownExpired = countdownExpired)
        if (action != GroupEndAction.NONE) {
            fun onResult(result: String) {
                if (state.value.mode == ImageMode.IDLE && state.value.message == message) {
                    log(result)
                    report("$message；$result")
                }
                if (action.type.privileged) Toast.makeText(applicationContext, result, Toast.LENGTH_LONG).show()
            }
            val service = TapAccessibilityService.instance
            if (service != null) service.performEndAction(action, ::onResult)
            else onResult("无障碍服务未连接，未执行结束动作")
        }
    }

    private fun end(message: String, error: Boolean = false, countdownExpired: Boolean = false) {
        if (finishing) return
        finishing = true
        epoch++
        scanEpoch++
        tasks?.invalidate()
        tasks = null
        coordinator?.close()
        coordinator = null
        scanJob?.cancel()
        tapJob?.cancel()
        countdownJob?.cancel()
        countdownStartedAt = null
        countdownBudgetMs = null
        runEndAction = GroupEndAction.NONE
        if (error) issue(message) else log(message)
        mutableState.value = state.value.copy(
            mode = ImageMode.IDLE,
            pending = 0,
            remainingMs = if (countdownExpired) 0 else null,
            captureProvider = null,
            computeBackend = null,
            message = message,
        )
        TapAccessibilityService.instance?.setImageToolbarSampling(false)
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (current === this) {
            end("图像服务已关闭")
            current = null
        }
        scope.cancel()
        worker.close()
        super.onDestroy()
    }

    private fun now() = SystemClock.elapsedRealtime()
}
