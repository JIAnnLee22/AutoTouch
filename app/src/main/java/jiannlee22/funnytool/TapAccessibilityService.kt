package jiannlee22.funnytool

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Path
import android.graphics.Rect
import android.graphics.Bitmap
import android.view.View
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import jiannlee22.funnytool.image.CaptureGeometry
import jiannlee22.funnytool.image.ImageCaptureService
import jiannlee22.funnytool.image.ImageMatch
import jiannlee22.funnytool.image.ImageMode
import jiannlee22.funnytool.image.ImagePurpose
import jiannlee22.funnytool.image.ImageOverlayConsentActivity
import jiannlee22.funnytool.image.ImageOverlayToolbar
import jiannlee22.funnytool.image.ImageOverlayCrop
import jiannlee22.funnytool.image.MAX_IMAGE_TEMPLATES
import jiannlee22.funnytool.image.ImageTapResult
import jiannlee22.funnytool.image.ImageTemplate
import jiannlee22.funnytool.image.PixelBox
import jiannlee22.funnytool.image.ScreenshotThrottledException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

@Suppress("DEPRECATION")
@SuppressLint("DiscouragedApi") // Android 26-29 fallback: system bar resource IDs are not public.
fun Context.screenSpace(): ScreenSpace {
    val manager = getSystemService(WindowManager::class.java)
    if (Build.VERSION.SDK_INT >= 30) {
        val metrics = manager.maximumWindowMetrics
        val bounds = metrics.bounds
        val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
        )
        return ScreenSpace(bounds.width(), bounds.height(), insets.left, insets.top,
            bounds.width() - insets.right, bounds.height() - insets.bottom)
    }
    val metrics = android.util.DisplayMetrics()
    manager.defaultDisplay.getRealMetrics(metrics)
    fun dimension(name: String): Int {
        val id = resources.getIdentifier(name, "dimen", "android")
        return if (id == 0) 0 else resources.getDimensionPixelSize(id)
    }
    val landscape = metrics.widthPixels > metrics.heightPixels
    val nav = dimension(if (landscape) "navigation_bar_width" else "navigation_bar_height")
    // Conservative rectangle on old devices, also excluding likely display-cutout areas.
    val status = dimension("status_bar_height")
    return ScreenSpace(metrics.widthPixels, metrics.heightPixels,
        if (landscape) status else 0, status,
        metrics.widthPixels - if (landscape) maxOf(nav, status) else 0,
        metrics.heightPixels - if (landscape) status else nav)
}

fun Context.isAccessibilityEnabledInSettings(): Boolean {
    val expected = ComponentName(this, TapAccessibilityService::class.java)
    val manager = getSystemService(AccessibilityManager::class.java)
    val inManager = manager?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
        ?.any { info ->
            val service = info.resolveInfo?.serviceInfo
            service != null && service.packageName == expected.packageName && service.name == expected.className
        } == true
    if (inManager) return true
    val enabled = Settings.Secure.getInt(contentResolver, Settings.Secure.ACCESSIBILITY_ENABLED, 0) == 1
    if (!enabled) return false
    val raw = Settings.Secure.getString(contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES) ?: return false
    return raw.split(':').any { ComponentName.unflattenFromString(it) == expected }
}

fun Context.isIgnoringBatteryOptimizations(): Boolean =
    getSystemService(PowerManager::class.java)?.isIgnoringBatteryOptimizations(packageName) == true

class TapAccessibilityService : AccessibilityService(), LifecycleOwner, SavedStateRegistryOwner {
    companion object {
        private const val KEY_TOOLBAR_VISIBLE = "toolbar_visible"
        private const val KEY_TOOLBAR_X = "toolbar_x"
        private const val KEY_TOOLBAR_Y = "toolbar_y"
        private const val KEY_TOOLBAR_COLLAPSED = "toolbar_collapsed"
        private const val KEY_IMAGE_TOOLBAR_X = "image_toolbar_x"
        private const val KEY_IMAGE_TOOLBAR_Y = "image_toolbar_y"
        private const val KEY_IMAGE_TOOLBAR_COLLAPSED = "image_toolbar_collapsed"
        private val mutableState = MutableStateFlow(RuntimeState())
        val state = mutableState.asStateFlow()
        fun setTargetTriggerCount(count: Long) {
            if (count > 0 && state.value.mode == RunMode.IDLE) {
                mutableState.value = state.value.copy(targetTriggerCount = count, completed = 0,
                    completedRegionIds = emptySet(), completedClicksByRegion = emptyMap(), runGroupId = null)
            }
        }
        fun resetProgress() {
            if (state.value.mode != RunMode.IDLE) return
            instance?.stop("配置已更新，等待主动开始")
            mutableState.value = state.value.copy(completed = 0, completedRegionIds = emptySet(),
                completedClicksByRegion = emptyMap(), runGroupId = null)
        }
        var instance: TapAccessibilityService? = null
            private set
    }

    private val registry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = registry
    override val savedStateRegistry get() = savedState.savedStateRegistry
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val store get() = (application as FunnyToolApp).store
    private val runtimePrefs by lazy { getSharedPreferences("funnytool_runtime", MODE_PRIVATE) }
    private val windows by lazy { getSystemService(WindowManager::class.java) }
    private val displays by lazy { getSystemService(DisplayManager::class.java) }
    private var toolbar: ComposeView? = null
    private var editor: ComposeView? = null
    private var imageToolbar: ComposeView? = null
    private var imageToolbarParams: WindowManager.LayoutParams? = null
    private var imageCrop: ComposeView? = null
    private var imageSampling = false
    private var pendingAutoCrop = false
    private var sawAutoCropActive = false
    private var imageStateObserverStarted = false
    private var cropSaving by mutableStateOf(false)
    private var cropMessage by mutableStateOf<String?>(null)
    val hasImageToolbar get() = imageToolbar != null
    private var editingConfig by mutableStateOf<AppConfig?>(null)
    private var editorReturnMode = RunMode.IDLE
    private var roundRegionIds: Set<String> = emptySet()
    private var runEndAction = GroupEndAction.NONE
    val isBusy get() = saving || inFlight
    private var capturedScreen: ScreenSpace? = null
    private var inFlight = false // Timed gesture only: image gestures never block the timed scheduler.
    private var imageInFlight = false
    private var imagePreempted = false
    private var connectionGeneration = 0L
    private var saving = false
    private var receiverRegistered = false
    private var displayRegistered = false
    private var toolbarParams: WindowManager.LayoutParams? = null
    private val scheduler = ClickScheduler(
        scope = scope,
        tap = ::tap,
        progress = { state.value },
        onError = { stop(it) },
    )

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            stop("屏幕已关闭，已停止")
            ImageCaptureService.screenOff()
            closeImageToolbar()
        }
    }
    private val displayListener = object : DisplayManager.DisplayListener {
        override fun onDisplayAdded(displayId: Int) = Unit
        override fun onDisplayRemoved(displayId: Int) {
            // MediaProjection owns a separate virtual display; removing it cannot stop timed clicks.
            if (displayId == Display.DEFAULT_DISPLAY) stop("显示设备已变化，已停止")
        }
        override fun onDisplayChanged(displayId: Int) {
            if (displayId == Display.DEFAULT_DISPLAY && capturedScreen != null && capturedScreen != screenSpace()) {
                stop("屏幕边界已变化，请重新编辑区域")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        savedState.performAttach()
        savedState.performRestore(null)
        registry.currentState = Lifecycle.State.CREATED
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        val restoreToolbar = runtimePrefs.getBoolean(KEY_TOOLBAR_VISIBLE, false)
        stop(clearToolbarPref = false)
        connectionGeneration++
        inFlight = false
        imageInFlight = false
        instance = this
        registry.currentState = Lifecycle.State.RESUMED
        if (!receiverRegistered) {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF), RECEIVER_NOT_EXPORTED)
            else registerReceiver(screenReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
            receiverRegistered = true
        }
        if (!displayRegistered) {
            displays.registerDisplayListener(displayListener, Handler(Looper.getMainLooper()))
            displayRegistered = true
        }
        if (!imageStateObserverStarted) {
            imageStateObserverStarted = true
            scope.launch {
                ImageCaptureService.state.collect { runtime ->
                    if (!pendingAutoCrop) {
                        sawAutoCropActive = false
                        return@collect
                    }
                    if (runtime.mode != ImageMode.IDLE) {
                        sawAutoCropActive = true
                        return@collect
                    }
                    if (sawAutoCropActive) {
                        pendingAutoCrop = false
                        sawAutoCropActive = false
                        if (runtime.preview?.purpose == ImagePurpose.CROP && imageToolbar != null) {
                            openImageCrop()
                        }
                    }
                }
            }
        }
        if (restoreToolbar) {
            val space = screenSpace()
            if (space.valid()) {
                runCatching {
                    capturedScreen = space
                    showToolbar(space)
                }.onSuccess {
                    mutableState.value = RuntimeState(connected = true, message = "服务已重连，等待主动开始")
                    return
                }.onFailure {
                    removeToolbar()
                    capturedScreen = null
                }
            }
        }
        mutableState.value = RuntimeState(connected = true, message = "服务已连接，等待主动开始")
    }

    fun startRun() {
        if (store.importing) { report("正在导入串行配置，请稍候"); return }
        if (imageCrop != null) { report("请先关闭图像框选"); return }
        if (saving) return
        if (state.value.mode == RunMode.EDITING) { report("请先保存或取消悬浮编辑"); return }
        if (inFlight) { report("上次手势尚未结束；若持续不恢复，请关闭后重新开启无障碍服务"); return }
        val settings = store.state.value
        if (!settings.loaded || settings.error != null) { report(settings.error ?: "配置加载中"); return }
        val space = screenSpace()
        settings.config.runError(space)?.let { report(it); return }
        if (!unlocked()) { report("请解锁并保持屏幕亮起"); return }
        scheduler.stop()
        try {
            capturedScreen = space
            showToolbar(space)
            val resuming = state.value.mode == RunMode.PAUSED && state.value.runGroupId == settings.config.selectedGroupId
            if (!resuming) runEndAction = settings.config.selectedGroup.endAction
            roundRegionIds = settings.config.regions.filter { it.enabled }.map { it.id }.toSet()
            mutableState.value = state.value.copy(mode = RunMode.RUNNING,
                message = "${settings.config.selectedGroup.name} 运行中 · 本次 ${state.value.targetTriggerCount} 次组触发",
                completed = if (resuming) state.value.completed else 0,
                completedRegionIds = if (resuming) state.value.completedRegionIds else emptySet(),
                completedClicksByRegion = if (resuming) state.value.completedClicksByRegion else emptyMap(),
                runGroupId = settings.config.selectedGroupId)
            scheduler.start(settings.config)
        } catch (e: Exception) { stop("无法显示停止工具条：${e.message}") }
    }

    fun pause() {
        if (state.value.mode != RunMode.RUNNING) return
        scheduler.stop()
        mutableState.value = state.value.copy(mode = RunMode.PAUSED, message = "已暂停，恢复时重新计时")
    }

    fun openToolbar() {
        if (saving || state.value.mode == RunMode.EDITING) return
        val space = screenSpace()
        if (!space.valid()) { report("屏幕安全边界不可用"); return }
        runCatching {
            capturedScreen = space
            showToolbar(space)
            report("悬浮控制条已打开，可切换应用后点击开始")
        }.onFailure { stop("无法显示悬浮控制条：${it.message}") }
    }

    fun stop(message: String = "已停止", clearToolbarPref: Boolean = true) {
        scheduler.stop()
        removeEditor()
        removeToolbar()
        if (clearToolbarPref) {
            runtimePrefs.edit()
                .putBoolean(KEY_TOOLBAR_VISIBLE, false)
                .putBoolean(KEY_TOOLBAR_COLLAPSED, false)
                .commit()
        }
        capturedScreen = null
        roundRegionIds = emptySet()
        runEndAction = GroupEndAction.NONE
        mutableState.value = state.value.copy(mode = RunMode.IDLE, message = message,
            completedRegionIds = emptySet(), completedClicksByRegion = emptyMap(), runGroupId = null)
    }

    private fun finishRun() {
        scheduler.stop()
        removeEditor()
        val message = "执行完成：本次 ${state.value.completed} 次组触发已全部完成"
        mutableState.value = state.value.copy(mode = RunMode.IDLE, message = message,
            completedRegionIds = emptySet(), completedClicksByRegion = emptyMap(), runGroupId = null)
        roundRegionIds = emptySet()
        val action = runEndAction
        runEndAction = GroupEndAction.NONE
        if (action == GroupEndAction.NONE) Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        else performEndAction(action) { result ->
            if (state.value.mode == RunMode.IDLE && state.value.message == message) report("$message；$result")
            Toast.makeText(this, "$message；$result", Toast.LENGTH_LONG).show()
        }
        // Keep the final count visible until the user closes or starts another run.
    }

    /** Reports the result for a configured action without submitting a touch gesture. */
    internal fun performEndAction(action: GroupEndAction, result: (String) -> Unit) {
        if (action.type == EndActionType.NONE) return
        if (action.type.privileged) return PrivilegedEndActions.perform(applicationContext, action, result)
        if (!action.type.supported) return result("结束动作「${action.title}」需要 Android 9+")
        val performed = runCatching {
            if (instance !== this || !unlocked()) false
            else when (action.type) {
                EndActionType.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
                EndActionType.LOCK_SCREEN -> if (Build.VERSION.SDK_INT >= 28) performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN) else false
                else -> false
            }
        }.getOrDefault(false)
        result(if (performed) "已请求${action.title}" else "结束动作「${action.title}」未执行（系统不可用或屏幕已锁定）")
    }

    private fun removeToolbar() {
        toolbar?.let { runCatching { windows.removeViewImmediate(it) } }
        toolbar = null
        toolbarParams = null
    }

    private fun report(message: String) { mutableState.value = state.value.copy(message = message) }

    fun editRegions() {
        if (store.importing) { report("正在导入串行配置，请稍候"); return }
        if (imageCrop != null) { report("请先关闭图像框选"); return }
        if (saving || inFlight) { report("请等待保存或手势完成"); return }
        val settings = store.state.value
        if (!settings.loaded || settings.error != null) { report(settings.error ?: "配置加载中"); return }
        if (state.value.mode == RunMode.RUNNING) pause()
        editorReturnMode = if (state.value.mode == RunMode.PAUSED) RunMode.PAUSED else RunMode.IDLE
        scheduler.stop()
        removeEditor()
        removeToolbar()
        val space = screenSpace()
        if (!space.valid()) { stop("屏幕安全边界不可用，已停止"); return }
        capturedScreen = space
        editingConfig = settings.config.updateSelected { group ->
            group.copy(screen = space, regions = group.regions.map { it.fitted(space) })
        }
        mutableState.value = state.value.copy(mode = RunMode.EDITING, message = "仅编辑 ${settings.config.selectedGroup.name} · 滑块缩放 / 拖动移动")
        try {
            editor = composeWindow().apply {
                setContent {
                    OverlayTheme {
                        editingConfig?.let { config ->
                            RegionEditor(config) { editingConfig = it }
                        }
                    }
                }
            }
            windows.addView(editor, params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT))
            showToolbar(space, forceExpanded = true)
        } catch (e: Exception) { stop("悬浮编辑无法打开：${e.message}") }
    }

    fun addEditorRegion() {
        val config = editingConfig ?: return
        val space = config.screen ?: return
        if (saving) return
        if (!canAddEditorRegion()) { report("请先结束本轮任务，再新增节点"); return }
        if (space != screenSpace()) { stop("屏幕已变化，请重新打开悬浮编辑"); return }
        val used = config.regions.mapTo(mutableSetOf()) { it.name }
        val name = generateSequence(config.regions.size + 1) { it + 1 }.map { "区域 $it" }.first { it !in used }
        val region = ClickRegion(name = name, centerX = space.leftPx + space.usableWidth / 2f,
            centerY = space.topPx + space.usableHeight / 2f).fitted(space)
        editingConfig = config.updateSelected { it.copy(regions = it.regions + region) }
        report("已新增 $name，调整位置后保存")
    }

    fun canAddEditorRegion(): Boolean = state.value.mode == RunMode.EDITING && editorReturnMode == RunMode.IDLE

    fun saveEditor() {
        val config = editingConfig ?: return
        if (saving) return
        if (config.screen != screenSpace()) { stop("屏幕已变化，未保存编辑"); return }
        saving = true
        scope.launch {
            try {
                store.update { current ->
                    require(current.selectedGroupId == config.selectedGroupId) { "选定组已变化，未保存编辑" }
                    current.updateSelected { it.copy(regions = config.regions, screen = config.screen) }
                }
                if (state.value.mode == RunMode.EDITING) {
                    removeEditor()
                    mutableState.value = state.value.copy(mode = editorReturnMode, message = "当前组区域已保存，等待主动开始或恢复")
                }
            } catch (e: Exception) { report("保存失败：${e.message}") }
            finally { saving = false }
        }
    }

    fun cancelEditor() {
        if (saving || state.value.mode != RunMode.EDITING) return
        removeEditor()
        mutableState.value = state.value.copy(mode = editorReturnMode, message = "已取消位置编辑")
    }

    private fun removeEditor() {
        editor?.let { runCatching { windows.removeViewImmediate(it) } }
        editor = null
        editingConfig = null
    }

    private fun composeWindow() = ComposeView(this).apply {
        setViewTreeLifecycleOwner(this@TapAccessibilityService)
        setViewTreeSavedStateRegistryOwner(this@TapAccessibilityService)
        setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
    }

    @Composable
    private fun OverlayTheme(content: @Composable () -> Unit) {
        val darkTheme by (application as FunnyToolApp).store.darkTheme.collectAsStateWithLifecycle()
        FunnyTheme(darkTheme, content)
    }

    @SuppressLint("RtlHardcoded") // Physical screen coordinates must use a fixed left origin.
    private fun params(width: Int, height: Int) = WindowManager.LayoutParams(
        width, height, WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
        android.graphics.PixelFormat.TRANSLUCENT,
    ).apply { gravity = Gravity.TOP or Gravity.LEFT }

    private fun showToolbar(space: ScreenSpace, forceExpanded: Boolean = false) {
        if (toolbar != null) return
        val savedX = runtimePrefs.getInt(KEY_TOOLBAR_X, Int.MIN_VALUE)
        val savedY = runtimePrefs.getInt(KEY_TOOLBAR_Y, Int.MIN_VALUE)
        val initialCollapsed = if (forceExpanded) false else runtimePrefs.getBoolean(KEY_TOOLBAR_COLLAPSED, false)
        if (forceExpanded) runtimePrefs.edit().putBoolean(KEY_TOOLBAR_COLLAPSED, false).apply()
        runtimePrefs.edit().putBoolean(KEY_TOOLBAR_VISIBLE, true).commit()
        val layout = params(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT)
        layout.x = if (savedX == Int.MIN_VALUE) space.leftPx else savedX.coerceIn(space.leftPx, maxOf(space.leftPx, space.rightPx - 1))
        layout.y = if (savedY == Int.MIN_VALUE) space.topPx else savedY.coerceIn(space.topPx, maxOf(space.topPx, space.bottomPx - 1))
        toolbarParams = layout
        toolbar = composeWindow().apply {
            setContent {
                OverlayTheme {
                    OverlayToolbar(
                        service = this@TapAccessibilityService,
                        initialCollapsed = initialCollapsed,
                        onCollapsedChange = { collapsed ->
                            runtimePrefs.edit().putBoolean(KEY_TOOLBAR_COLLAPSED, collapsed).apply()
                        },
                        move = ::moveToolbar,
                        onMoveEnd = ::saveToolbarPosition,
                        onSnapEdge = ::snapToolbarToEdge,
                    )
                }
            }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> moveToolbar(0f, 0f) }
        }
        windows.addView(toolbar, layout)
    }

    private fun saveToolbarPosition() {
        val layout = toolbarParams ?: return
        runtimePrefs.edit().putInt(KEY_TOOLBAR_X, layout.x).putInt(KEY_TOOLBAR_Y, layout.y).apply()
    }

    private fun snapToolbarToEdge() {
        val view = toolbar ?: return
        val layout = toolbarParams ?: return
        val space = capturedScreen ?: return
        val midX = space.leftPx + space.usableWidth / 2
        val targetX = if (layout.x + view.width / 2 < midX) space.leftPx
        else maxOf(space.leftPx, space.rightPx - view.width)
        if (layout.x != targetX) {
            layout.x = targetX
            runCatching { windows.updateViewLayout(view, layout) }.onFailure { stop("工具条不可用，已停止") }
        }
        saveToolbarPosition()
    }

    private fun moveToolbar(dx: Float, dy: Float) {
        val view = toolbar ?: return
        val layout = toolbarParams ?: return
        val space = capturedScreen ?: return
        val x = (layout.x + dx.toInt()).coerceIn(space.leftPx, maxOf(space.leftPx, space.rightPx - view.width))
        val y = (layout.y + dy.toInt()).coerceIn(space.topPx, maxOf(space.topPx, space.bottomPx - view.height))
        if (layout.x == x && layout.y == y) return
        layout.x = x
        layout.y = y
        runCatching { windows.updateViewLayout(view, layout) }.onFailure { stop("工具条不可用，已停止") }
    }

    fun openImageToolbar() {
        if (imageToolbar != null || !unlocked()) return
        val space = screenSpace()
        if (!space.valid()) return
        val savedX = runtimePrefs.getInt(KEY_IMAGE_TOOLBAR_X, Int.MIN_VALUE)
        val savedY = runtimePrefs.getInt(KEY_IMAGE_TOOLBAR_Y, Int.MIN_VALUE)
        val initialCollapsed = runtimePrefs.getBoolean(KEY_IMAGE_TOOLBAR_COLLAPSED, false)
        val layout = params(WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT)
        layout.x = if (savedX == Int.MIN_VALUE) space.leftPx + space.usableWidth / 2
        else savedX.coerceIn(space.leftPx, maxOf(space.leftPx, space.rightPx - 1))
        layout.y = if (savedY == Int.MIN_VALUE) space.topPx + space.usableHeight / 5
        else savedY.coerceIn(space.topPx, maxOf(space.topPx, space.bottomPx - 1))
        layout.title = "FunnyTool image controls"
        val view = composeWindow().apply {
            visibility = if (imageSampling) View.INVISIBLE else View.VISIBLE
            setContent { OverlayTheme {
                ImageOverlayToolbar(
                    initialCollapsed = initialCollapsed,
                    onCollapsedChange = { collapsed ->
                        runtimePrefs.edit().putBoolean(KEY_IMAGE_TOOLBAR_COLLAPSED, collapsed).apply()
                    },
                    move = ::moveImageToolbar,
                    onMoveEnd = ::saveImageToolbarPosition,
                    onSnapEdge = ::snapImageToolbarToEdge,
                    start = { requestOverlayCapture(ImagePurpose.RUN) },
                    capture = { requestOverlayCapture(ImagePurpose.CROP) },
                    crop = ::openImageCrop,
                    close = {
                        ImageCaptureService.stop()
                        closeImageToolbar()
                    },
                )
            } }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> moveImageToolbar(0f, 0f) }
        }
        imageToolbar = view
        imageToolbarParams = layout
        runCatching { windows.addView(view, layout) }.onFailure {
            closeImageToolbar()
            ImageCaptureService.report("无法打开图像识别悬浮窗：${it.message}")
        }
    }

    private fun saveImageToolbarPosition() {
        val layout = imageToolbarParams ?: return
        runtimePrefs.edit().putInt(KEY_IMAGE_TOOLBAR_X, layout.x).putInt(KEY_IMAGE_TOOLBAR_Y, layout.y).apply()
    }

    private fun snapImageToolbarToEdge() {
        val view = imageToolbar ?: return
        val layout = imageToolbarParams ?: return
        val space = screenSpace()
        if (!space.valid()) return
        val midX = space.leftPx + space.usableWidth / 2
        val targetX = if (layout.x + view.width / 2 < midX) space.leftPx
        else maxOf(space.leftPx, space.rightPx - view.width)
        if (layout.x != targetX) {
            layout.x = targetX
            runCatching { windows.updateViewLayout(view, layout) }.onFailure { closeImageToolbar() }
        }
        saveImageToolbarPosition()
    }

    private fun moveImageToolbar(dx: Float, dy: Float) {
        val view = imageToolbar ?: return
        val layout = imageToolbarParams ?: return
        val space = screenSpace()
        if (!space.valid()) return
        val x = (layout.x + dx.toInt()).coerceIn(space.leftPx, maxOf(space.leftPx, space.rightPx - view.width))
        val y = (layout.y + dy.toInt()).coerceIn(space.topPx, maxOf(space.topPx, space.bottomPx - view.height))
        if (layout.x == x && layout.y == y) return
        layout.x = x
        layout.y = y
        runCatching { windows.updateViewLayout(view, layout) }.onFailure { closeImageToolbar() }
    }

    internal fun setImageToolbarSampling(sampling: Boolean) {
        imageSampling = sampling
        updateImageToolbarVisibility()
    }

    private fun updateImageToolbarVisibility() {
        imageToolbar?.visibility = if (imageSampling || imageCrop != null) View.INVISIBLE else View.VISIBLE
    }

    internal fun cancelPendingAutoCrop() {
        pendingAutoCrop = false
        sawAutoCropActive = false
    }

    private fun requestOverlayCapture(purpose: ImagePurpose): Boolean {
        cancelPendingAutoCrop()
        if (ImageCaptureService.state.value.mode != ImageMode.IDLE || imageCrop != null) return false
        val images = (application as FunnyToolApp).images
        val stored = images.state.value
        if (images.importing || !stored.ready) { ImageCaptureService.report(stored.error ?: "请等待图像配置加载完成"); return false }
        val config = stored.config
        if (purpose == ImagePurpose.RUN && !config.options.background) {
            ImageCaptureService.report("跨应用启动需在图像识别配置中开启后台运行"); return false
        }
        if (purpose == ImagePurpose.RUN && config.selectedTemplates.none { it.enabled }) {
            ImageCaptureService.report("当前图像组没有启用模板"); return false
        }
        if (purpose == ImagePurpose.CROP && config.templates.size >= MAX_IMAGE_TEMPLATES) {
            ImageCaptureService.report("模板已达上限，请先删除不用的模板"); return false
        }
        if (purpose == ImagePurpose.CROP && state.value.mode == RunMode.EDITING) {
            ImageCaptureService.report("请先结束串行悬浮编辑"); return false
        }
        ImageCaptureService.clearPreview()
        return if (ImageCaptureService.needsConsent(this, config.options, config.selectedGroup, purpose)) {
            val intent = Intent(this, ImageOverlayConsentActivity::class.java)
                .setAction(if (purpose == ImagePurpose.RUN) "opencv_run" else "opencv_crop")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runCatching {
                startActivity(intent)
                true
            }.getOrElse {
                ImageCaptureService.report("无法打开屏幕共享授权：${it.message}")
                false
            }
        } else {
            ImageCaptureService.startDirect(
                context = this,
                purpose = purpose,
                options = config.options,
                groupId = config.selectedGroupId,
            )
            true
        }
    }

    private fun retakeImageCrop() {
        if (cropSaving) return
        closeImageCrop()
        if (requestOverlayCapture(ImagePurpose.CROP)) {
            pendingAutoCrop = true
            sawAutoCropActive = false
        }
    }

    private fun openImageCrop() {
        if (imageCrop != null || ImageCaptureService.state.value.mode != ImageMode.IDLE) return
        val preview = ImageCaptureService.state.value.preview?.takeIf { it.purpose == ImagePurpose.CROP } ?: return
        if (state.value.mode in listOf(RunMode.EDITING, RunMode.RUNNING) || inFlight || imageInFlight) {
            ImageCaptureService.report("请先暂停串行任务或退出悬浮编辑，再框选模板"); return
        }
        val selectedGroup = (application as FunnyToolApp).images.state.value.config.selectedGroup
        val groupId = selectedGroup.id
        cropMessage = null
        val layout = params(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        layout.title = "FunnyTool image crop"
        val view = composeWindow().apply {
            setContent { OverlayTheme {
                ImageOverlayCrop(
                    preview = preview,
                    groupName = selectedGroup.name,
                    message = cropMessage,
                    saving = cropSaving,
                    retake = ::retakeImageCrop,
                    close = ::closeImageCrop,
                ) { bitmap -> saveImageCrop(groupId, bitmap) }
            } }
        }
        imageCrop = view
        updateImageToolbarVisibility()
        runCatching { windows.addView(view, layout) }.onFailure {
            closeImageCrop()
            ImageCaptureService.report("无法打开框选窗口：${it.message}")
        }
    }

    private fun saveImageCrop(groupId: String, bitmap: Bitmap) {
        if (cropSaving || imageCrop == null) return
        val images = (application as FunnyToolApp).images
        val config = images.state.value.config
        if (images.importing || !images.state.value.ready || config.selectedGroupId != groupId) {
            cropMessage = "图像组已变化，请重新打开框选"; return
        }
        val used = config.selectedTemplates.mapTo(mutableSetOf()) { it.name }
        val name = generateSequence(1) { it + 1 }.map { "模板 $it" }.first { it !in used }
        cropSaving = true
        scope.launch {
            try {
                images.save(ImageTemplate(name = name, groupId = groupId), bitmap)
                ImageCaptureService.clearPreview()
                closeImageCrop()
                ImageCaptureService.report("已保存 $name，可在图像识别页面修改参数")
            } catch (error: Exception) { cropMessage = "保存失败：${error.message}" }
            finally { cropSaving = false }
        }
    }

    private fun closeImageCrop() {
        imageCrop?.let { runCatching { windows.removeViewImmediate(it) } }
        imageCrop = null
        updateImageToolbarVisibility()
    }

    internal fun closeImageToolbar() {
        cancelPendingAutoCrop()
        closeImageCrop()
        imageToolbar?.let { runCatching { windows.removeViewImmediate(it) } }
        imageToolbar = null
        imageToolbarParams = null
    }

    private fun overlayBounds(view: View?): Rect? {
        if (view == null || !view.isShown || view.width <= 0 || view.height <= 0) return null
        val location = IntArray(2).also(view::getLocationOnScreen)
        return Rect(location[0] - 12, location[1] - 12, location[0] + view.width + 12, location[1] + view.height + 12)
    }

    private fun unlocked(): Boolean = getSystemService(PowerManager::class.java).isInteractive &&
        !getSystemService(KeyguardManager::class.java).isKeyguardLocked

    private fun recordCompletion(region: ClickRegion) {
        val current = state.value
        if (current.mode !in listOf(RunMode.RUNNING, RunMode.PAUSED) || current.runGroupId == null ||
            region.id in current.completedRegionIds || current.completed >= current.targetTriggerCount) return
        val previousClicks = current.completedClicksByRegion[region.id] ?: 0L
        if (previousClicks >= region.clicksPerTrigger) return
        val clicks = previousClicks + 1
        val done = if (clicks == region.clicksPerTrigger) current.completedRegionIds + region.id else current.completedRegionIds
        val triggerComplete = roundRegionIds.isNotEmpty() && done.containsAll(roundRegionIds)
        mutableState.value = current.copy(
            completed = current.completed + if (triggerComplete) 1 else 0,
            completedRegionIds = if (triggerComplete) emptySet() else done,
            completedClicksByRegion = if (triggerComplete) emptyMap() else current.completedClicksByRegion + (region.id to clicks),
            message = if (current.mode == RunMode.RUNNING) "${region.name} ${clicks}/${region.clicksPerTrigger} 次完成" else current.message,
        )
        if (triggerComplete && state.value.completed == state.value.targetTriggerCount) finishRun()
    }

    private suspend fun tap(region: ClickRegion): Boolean {
        if (state.value.mode != RunMode.RUNNING || !unlocked() || capturedScreen != screenSpace() || inFlight) return false
        val view = toolbar ?: return false
        var layoutWaitMs = 0
        while ((view.width == 0 || view.height == 0) && layoutWaitMs < 1000) {
            delay(16)
            layoutWaitMs += 16
        }
        if (!view.isShown || view.width == 0 || view.height == 0 ||
            state.value.mode != RunMode.RUNNING || !unlocked() || capturedScreen != screenSpace()) return false
        val blocked = listOfNotNull(overlayBounds(view), overlayBounds(imageToolbar))
        val point = (1..128).asSequence().map { region.randomPoint() }
            .firstOrNull { (x, y) -> blocked.none { it.contains(x.toInt(), y.toInt()) } } ?: return false
        val path = Path().apply { moveTo(point.first, point.second) }
        val pressDurationMs = region.samplePressDurationMs()
        val gesture = GestureDescription.Builder().addStroke(
            GestureDescription.StrokeDescription(path, 0, pressDurationMs),
        ).build()
        // Cancellation does not clear inFlight: a submitted Android gesture may finish later.
        // Until its callback arrives, restart is refused, avoiding concurrent gesture cancellation.
        val generation = connectionGeneration
        return withTimeout(pressDurationMs + 5000) {
            suspendCancellableCoroutine { continuation ->
                inFlight = true
                var finished = false
                fun finish(success: Boolean) {
                    if (finished || generation != connectionGeneration) return
                    finished = true
                    inFlight = false
                    // A paused in-flight gesture still consumes a click on success. Only the
                    // live scheduler may propagate dependencies; counting never does so.
                    if (success) recordCompletion(region)
                    if (continuation.isActive) continuation.resume(success)
                }
                val callback = object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) { finish(true) }
                    override fun onCancelled(gestureDescription: GestureDescription?) { finish(false) }
                }
                try {
                    if (imageInFlight) imagePreempted = true
                    if (!dispatchGesture(gesture, callback, null)) finish(false)
                } catch (e: Exception) {
                    finish(false)
                }
            }
        }
    }

    internal suspend fun tapImage(template: ImageTemplate, match: ImageMatch, geometry: CaptureGeometry,
        duration: Int, canSubmit: () -> Boolean, onSubmit: (Float, Float) -> Unit): ImageTapResult {
        if (instance !== this || !unlocked() || CaptureGeometry.read(this) != geometry) return ImageTapResult.INVALID
        val remaining = scheduler.nextDueMs?.let { it - SystemClock.elapsedRealtime() } ?: 0L
        if (imageInFlight || inFlight || imageCrop != null || state.value.mode == RunMode.EDITING ||
            (state.value.mode == RunMode.RUNNING && remaining <= duration + 40L)) return ImageTapResult.BUSY
        val space = screenSpace()
        if (!space.valid() || space.widthPx != geometry.width || space.heightPx != geometry.height) return ImageTapResult.INVALID
        val safe = PixelBox(space.leftPx, space.topPx, space.rightPx, space.bottomPx)
        val blocked = listOfNotNull(overlayBounds(toolbar), overlayBounds(imageToolbar))
        val point = (1..24).asSequence().mapNotNull { template.point(match.box, safe) }
            .firstOrNull { (x, y) -> blocked.none { it.contains(x.toInt(), y.toInt()) } } ?: return ImageTapResult.INVALID
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(
            Path().apply { moveTo(point.first, point.second) }, 0, duration.toLong(),
        )).build()
        // Dispatched on the same main thread as timed gestures. The latter never wait for these callbacks.
        val generation = connectionGeneration
        return withTimeoutOrNull(duration + 5000L) {
            if (!canSubmit()) return@withTimeoutOrNull ImageTapResult.BUSY
            suspendCancellableCoroutine { continuation ->
                imageInFlight = true
                imagePreempted = false
                var finished = false
                fun finish(result: ImageTapResult) {
                    if (finished || generation != connectionGeneration) return
                    finished = true
                    imageInFlight = false
                    if (continuation.isActive) continuation.resume(result)
                }
                val accepted = try {
                    dispatchGesture(gesture, object : GestureResultCallback() {
                        override fun onCompleted(gestureDescription: GestureDescription?) { finish(ImageTapResult.COMPLETED) }
                        override fun onCancelled(gestureDescription: GestureDescription?) {
                            finish(if (imagePreempted) ImageTapResult.PREEMPTED else ImageTapResult.FAILED)
                        }
                    }, null)
                } catch (_: Exception) { false }
                if (accepted) onSubmit(point.first, point.second) else finish(ImageTapResult.FAILED)
            }
        } ?: ImageTapResult.TIMEOUT
    }

    @RequiresApi(Build.VERSION_CODES.R)
    internal suspend fun takeScreenBitmap(timeoutMs: Long = 3000L): Result<Bitmap> {
        if (instance !== this) return Result.failure(IllegalStateException("无障碍服务未连接"))
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { continuation ->
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val buffer = screenshot.hardwareBuffer
                            val result = try {
                                val wrapped = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                                if (wrapped == null) {
                                    Result.failure(IllegalStateException("无法读取无障碍截图缓冲"))
                                } else {
                                    try {
                                        val software = wrapped.copy(Bitmap.Config.ARGB_8888, false)
                                        if (software == null) Result.failure(IllegalStateException("无法转换无障碍截图格式"))
                                        else Result.success(software)
                                    } finally {
                                        wrapped.recycle()
                                    }
                                }
                            } catch (e: Throwable) {
                                Result.failure(e)
                            } finally {
                                buffer.close()
                            }
                            if (continuation.isActive) continuation.resume(result)
                        }

                        override fun onFailure(errorCode: Int) {
                            val error: Throwable = when (errorCode) {
                                ERROR_TAKE_SCREENSHOT_INTERVAL_TIME_SHORT -> ScreenshotThrottledException()
                                ERROR_TAKE_SCREENSHOT_SECURE_WINDOW -> IllegalStateException("当前界面受系统安全保护，禁止无障碍截屏")
                                ERROR_TAKE_SCREENSHOT_NO_ACCESSIBILITY_ACCESS -> IllegalStateException("无障碍服务缺少截屏权限，请重新启用")
                                else -> IllegalStateException("无障碍截屏失败（错误码 $errorCode）")
                            }
                            if (continuation.isActive) continuation.resume(Result.failure(error))
                        }
                    },
                )
            }
        } ?: Result.failure(IllegalStateException("无障碍截屏超时"))
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() {
        stop("无障碍服务中断，已停止")
        ImageCaptureService.accessibilityLost()
    }
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        stop("屏幕配置变化，已停止；请重新确认区域")
        closeImageCrop()
        moveImageToolbar(0f, 0f)
    }
    override fun onUnbind(intent: Intent?): Boolean {
        stop("无障碍服务已断开")
        closeImageToolbar()
        connectionGeneration++
        if (instance === this) {
            instance = null
            ImageCaptureService.accessibilityLost()
        }
        mutableState.value = RuntimeState(message = "服务已断开，请检查系统无障碍开关或后台限制")
        return super.onUnbind(intent)
    }
    override fun onDestroy() {
        connectionGeneration++
        stop("服务已关闭", clearToolbarPref = false)
        closeImageToolbar()
        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            receiverRegistered = false
        }
        if (displayRegistered) {
            runCatching { displays.unregisterDisplayListener(displayListener) }
            displayRegistered = false
        }
        registry.currentState = Lifecycle.State.DESTROYED
        scope.cancel()
        if (instance === this) {
            instance = null
            ImageCaptureService.accessibilityLost()
            mutableState.value = RuntimeState(message = "服务已关闭")
        }
        super.onDestroy()
    }
}
