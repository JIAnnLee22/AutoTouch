package jiannlee22.funnytool.image

import android.app.Activity
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import jiannlee22.funnytool.ConfigTransferCard
import jiannlee22.funnytool.ExplicitAlertDialog
import jiannlee22.funnytool.FunnyToolApp
import jiannlee22.funnytool.GroupEndActionPicker
import jiannlee22.funnytool.MainViewModel
import jiannlee22.funnytool.RegionMoveHandle
import jiannlee22.funnytool.TapAccessibilityService
import jiannlee22.funnytool.configFileActions
import jiannlee22.funnytool.explicitDialogProperties

@Composable
private fun ImageRuntimeCard(localBusy: Boolean, requestCapture: (PendingCapture) -> Unit) {
    val context = LocalContext.current
    val store = remember(context) { (context.applicationContext as FunnyToolApp).images }
    val stored by store.state.collectAsStateWithLifecycle()
    val runtime by ImageCaptureService.state.collectAsStateWithLifecycle()
    val config = stored.config
    val ready = stored.ready && stored.error == null
    val group = config.selectedGroup
    val groupTemplates = config.selectedTemplates
    val enabledCount = if (runtime.mode in setOf(ImageMode.RUNNING, ImageMode.PAUSED)) runtime.enabled
        else groupTemplates.count { it.enabled }
    val timed by TapAccessibilityService.state.collectAsStateWithLifecycle()
    val canStart = ready && timed.connected && enabledCount > 0 && !localBusy && runtime.mode == ImageMode.IDLE
    val statusColor = when (runtime.mode) {
        ImageMode.RUNNING -> MaterialTheme.colorScheme.primary
        ImageMode.STARTING, ImageMode.PAUSED -> MaterialTheme.colorScheme.secondary
        ImageMode.PREVIEW -> MaterialTheme.colorScheme.tertiary
        ImageMode.IDLE -> MaterialTheme.colorScheme.onSurfaceVariant
    }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer)) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text("●  图像识别 · ${runtime.mode.label()}", color = statusColor, fontWeight = FontWeight.SemiBold)
                Text("$enabledCount 个模板启用", style = MaterialTheme.typography.labelLarge)
            }
            Text("图像组：${if (runtime.mode.isSessionActive) runtime.groupName ?: group.name else group.name}",
                style = MaterialTheme.typography.titleSmall)
            Text(when (runtime.mode) {
                ImageMode.RUNNING, ImageMode.PAUSED -> runtime.remainingMs?.let { "剩余 $it ms" } ?: "不限时"
                else -> groupCountdownLabel(group)
            }, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            val plannedCapture = remember(config.options, group, timed.connected) {
                ImageCaptureService.resolveCandidates(context, config.options, group, ImagePurpose.RUN)
                    .firstOrNull()?.title ?: "暂无可用方式"
            }
            val activeCapture = runtime.captureProvider ?: plannedCapture
            val activeCompute = runtime.computeBackend ?: config.options.computeBackend.title
            Text("捕获：$activeCapture · 计算：$activeCompute",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(runtime.message, style = MaterialTheme.typography.bodyMedium)
            val lastMatch = runtime.lastMatch
            if (lastMatch == null) {
                Text("最近：暂无匹配", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text("最近：${lastMatch.name} · 分数 ${scoreText(lastMatch.score)} · ${lastMatch.box.width}×${lastMatch.box.height} px · 耗时 ${lastMatch.elapsedMs} ms",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
            Text("扫描 ${runtime.scans} · 点击 ${runtime.clicks} · 待执行 ${runtime.pending} · 冲突 ${runtime.conflicts} · 异常 ${runtime.errors}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                when (runtime.mode) {
                    ImageMode.RUNNING -> Button(onClick = { ImageCaptureService.pause() },
                        modifier = Modifier.weight(1f)) { Text("暂停") }
                    ImageMode.PAUSED -> Button(onClick = { ImageCaptureService.resume() },
                        modifier = Modifier.weight(1f)) { Text("恢复") }
                    ImageMode.STARTING -> Button(onClick = {}, enabled = false,
                        modifier = Modifier.weight(1f)) { Text("启动中…") }
                    ImageMode.PREVIEW -> Button(onClick = {}, enabled = false,
                        modifier = Modifier.weight(1f)) { Text("取样中…") }
                    ImageMode.IDLE -> Button(onClick = {
                        requestCapture(PendingCapture(ImagePurpose.RUN, null, config.options, group))
                    }, enabled = canStart, modifier = Modifier.weight(1f)) {
                        Text(if (localBusy) "处理中…" else "启动识别")
                    }
                }
                OutlinedButton(onClick = { ImageCaptureService.stop() }, enabled = runtime.mode != ImageMode.IDLE,
                    modifier = Modifier.weight(1f)) { Text("停止") }
            }
            OutlinedButton(onClick = { TapAccessibilityService.instance?.openImageToolbar() },
                enabled = timed.connected && runtime.mode != ImageMode.PREVIEW,
                modifier = Modifier.fillMaxWidth()) { Text("打开图像识别悬浮窗") }
            Text("支持 MediaProjection 录屏、无障碍截图（API 30+）与 Shizuku 截屏自动回退；点击依赖无障碍手势，与串行计时独立控制。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
internal fun ImageScreen(model: MainViewModel) {
    val context = LocalContext.current
    val store = remember(context) { (context.applicationContext as FunnyToolApp).images }
    val stored by store.state.collectAsStateWithLifecycle()
    val runtime by ImageCaptureService.state.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    val config = stored.config
    val locked = runtime.mode.isSessionActive
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    var editor by remember { mutableStateOf<EditorTarget?>(null) }
    var deleting by remember { mutableStateOf<ImageTemplate?>(null) }
    var groupEditor by remember { mutableStateOf<ImageGroup?>(null) }
    val groupTemplates = config.selectedTemplates
    var testTemplateId by remember(config.selectedGroupId) { mutableStateOf<String?>(null) }
    val testTemplate = groupTemplates.firstOrNull { it.id == testTemplateId }
        ?: groupTemplates.firstOrNull { it.enabled }
        ?: groupTemplates.firstOrNull()
    val requestCapture = rememberCaptureRequester()
    val transfer by model.imageTransfer.collectAsStateWithLifecycle()
    val canImport = !locked && !saving && !transfer.busy && (stored.ready || stored.error != null)
    val configEditable = canImport && stored.error == null
    val fileActions = configFileActions(image = true, canImport = canImport) { uri, importing ->
        model.transferConfig(uri, image = true, importing = importing)
    }
    val logs = remember(runtime.logs) { runtime.logs.sortedByDescending { it.at } }
    val logTime = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

    fun mutate(success: String, block: suspend () -> Unit) {
        if (!configEditable || saving) return
        saving = true
        scope.launch {
            try { block(); notice = success }
            catch (e: Exception) { error = e.message ?: "操作失败" }
            finally { saving = false }
        }
    }

    fun importImage(uri: Uri) {
        if (!configEditable || saving) return
        saving = true
        scope.launch {
            try {
                val bitmap = store.importBitmap(uri)
                editor = EditorTarget(ImageTemplate(name = nextTemplateName(groupTemplates), groupId = config.selectedGroupId), bitmap)
                notice = "图片已读取，请确认模板参数后保存"
            } catch (e: Exception) {
                error = e.message ?: "图片读取失败"
            } finally {
                saving = false
            }
        }
    }

    val galleryPicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        uri?.let(::importImage)
    }
    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        uri?.let(::importImage)
    }

    LaunchedEffect(notice) {
        if (notice != null) {
            delay(3000)
            notice = null
        }
    }

    LazyColumn(Modifier.fillMaxSize(),
        contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
        item { ImageRuntimeCard(saving || transfer.busy, requestCapture) }
        item { ConfigTransferCard(true, transfer, canImport, stored.ready && stored.error == null && !saving, fileActions) }
        stored.error?.let { message -> item { ImageErrorCard(message) } }
        notice?.let { message ->
            item {
                Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(12.dp)) {
                    Text(message, Modifier.padding(12.dp), color = MaterialTheme.colorScheme.primary,
                        style = MaterialTheme.typography.bodyMedium)
                }
            }
        }
        if (!stored.ready) {
            item { Text("正在读取图像配置…") }
        } else if (stored.error == null) {
            if (locked) {
                item {
                    Surface(color = MaterialTheme.colorScheme.secondaryContainer,
                        shape = RoundedCornerShape(12.dp)) {
                        Text("识别会话运行中，模板与参数已锁定；请先停止图像识别再修改。",
                            Modifier.padding(12.dp), color = MaterialTheme.colorScheme.onSecondaryContainer,
                            style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            item {
                ImageGroupsCard(config, configEditable,
                    onSelect = { id -> mutate("已切换图像组") {
                        store.selectGroup(id)
                        ImageCaptureService.clearPreview()
                    } },
                    onAdd = { groupEditor = ImageGroup(name = "图像组 ${config.groups.size + 1}") },
                    onEdit = { groupEditor = config.selectedGroup },
                    onDelete = { mutate("已删除空组") {
                        store.deleteGroup(config.selectedGroupId)
                        ImageCaptureService.clearPreview()
                    } })
            }
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${config.selectedGroup.name} · ${groupTemplates.size} 个模板", style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold)
                    Text("共 ${config.templates.size}/$MAX_IMAGE_TEMPLATES · 从相册、文件或截屏裁剪导入图片",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(
                            onClick = { galleryPicker.launch("image/*") },
                            enabled = configEditable && config.templates.size < MAX_IMAGE_TEMPLATES,
                            modifier = Modifier.weight(1f),
                        ) { Text("相册导入") }
                        OutlinedButton(
                            onClick = { filePicker.launch(arrayOf("image/*")) },
                            enabled = configEditable && config.templates.size < MAX_IMAGE_TEMPLATES,
                            modifier = Modifier.weight(1f),
                        ) { Text("文件导入") }
                    }
                    if (saving) Text("正在读取图片或保存配置…", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary)
                }
            }
            if (groupTemplates.isEmpty()) {
                item {
                    Card {
                        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("还没有图像模板", style = MaterialTheme.typography.titleSmall)
                            Text("先导入一张目标图案图片，或在下方截取当前屏幕并裁剪。模板图片只保存在应用私有目录。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            items(groupTemplates, key = { it.id }) { template ->
                TemplateCard(
                    template = template,
                    assetGeneration = stored.assetGeneration,
                    imageRevision = stored.imageRevision,
                    editable = configEditable,
                    onEdit = { editor = EditorTarget(template) },
                    onDuplicate = { mutate("模板已复制") { store.duplicate(template) } },
                    onToggle = { enabled ->
                        mutate(if (enabled) "模板已启用" else "模板已停用") {
                            store.save(template.copy(enabled = enabled))
                        }
                    },
                    onDelete = { deleting = template },
                )
            }
            item {
                OptionsCard(
                    options = config.options,
                    editable = configEditable,
                    onSave = { options ->
                        mutate("识别参数已保存") { store.saveOptions(options) }
                    },
                )
            }
            item {
                ScreenToolsCard(
                    templates = groupTemplates,
                    selected = testTemplate,
                    captureEnabled = configEditable,
                    onSelect = { testTemplateId = it.id },
                    onCrop = {
                        requestCapture(PendingCapture(ImagePurpose.CROP, null, config.options, config.selectedGroup))
                    },
                    onTest = {
                        testTemplate?.let { template ->
                            requestCapture(PendingCapture(ImagePurpose.TEST, template, config.options, config.selectedGroup))
                        }
                    },
                )
            }
            runtime.preview?.let { preview ->
                item(key = "image-preview") {
                    ImagePreviewCard(
                        preview = preview,
                        locked = locked,
                        onClose = { ImageCaptureService.clearPreview() },
                        onUseCrop = { cropped ->
                            ImageCaptureService.clearPreview()
                            editor = EditorTarget(ImageTemplate(name = nextTemplateName(groupTemplates), groupId = config.selectedGroupId), cropped)
                        },
                    )
                }
            }
            item {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("运行日志", style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold)
                        Text("${logs.size} 条 · 只记录本机识别与点击事件", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(onClick = { ImageCaptureService.clearLogs() },
                        enabled = runtime.logs.isNotEmpty()) { Text("清空") }
                }
            }
            if (logs.isEmpty()) {
                item {
                    Text("暂无图像识别日志", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                items(logs) { log -> ImageLogRow(log, logTime.format(Date(log.at))) }
            }
        }
    }

    error?.let { message ->
        ExplicitAlertDialog(title = { Text("请检查") },
            text = { Text(message) }, confirmButton = {
                TextButton(onClick = { error = null }) { Text("知道了") }
            })
    }
    deleting?.let { template ->
        ExplicitAlertDialog(title = { Text("删除 ${template.name}？") },
            text = { Text("模板参数和已保存的模板图片都会删除，无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deleting = null
                        mutate("模板已删除") { store.delete(template.id) }
                    },
                    enabled = configEditable,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { deleting = null }) { Text("取消") } })
    }
    groupEditor?.let { group ->
        ImageGroupDialog(group, group.id !in config.groups.map { it.id },
            onDismiss = { groupEditor = null }, onSave = { updated ->
                groupEditor = null
                mutate("图像组已保存") {
                    store.saveGroup(updated)
                    if (group.id != config.selectedGroupId) ImageCaptureService.clearPreview()
                }
            })
    }
    editor?.let { target ->
        TemplateEditorDialog(
            template = target.template,
            groups = config.groups,
            bitmap = target.bitmap,
            locked = locked || saving,
            onDismiss = { editor = null },
            onSave = { saved, updatedBitmap ->
                store.save(saved, updatedBitmap)
                notice = "模板已保存"
            },
        )
    }
}

@Composable
private fun ImageGroupsCard(config: ImageConfig, editable: Boolean, onSelect: (String) -> Unit,
    onAdd: () -> Unit, onEdit: () -> Unit, onDelete: () -> Unit) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("图像分组", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            config.groups.forEach { group ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(selected = group.id == config.selectedGroupId, enabled = editable,
                        onClick = { if (group.id != config.selectedGroupId) onSelect(group.id) })
                    Column {
                        Text("${group.name} · ${config.templates.count { it.groupId == group.id }} 个模板")
                        Text(groupCountdownLabel(group), style = MaterialTheme.typography.bodySmall)
                        val interval = group.scanIntervalMs?.let { "$it ms" } ?: "沿用全局"
                        Text("扫描间隔：$interval", style = MaterialTheme.typography.bodySmall)
                        Text("结束动作：${group.endAction.title}", style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
            Row {
                TextButton(onClick = onAdd, enabled = editable) { Text("新建组") }
                TextButton(onClick = onEdit, enabled = editable) { Text("编辑组") }
                TextButton(onClick = onDelete, enabled = editable && config.groups.size > 1 &&
                    config.selectedTemplates.isEmpty()) { Text("删除空组") }
            }
            Text("每次只运行选中组；模板可在编辑时移到其他组。", style = MaterialTheme.typography.bodySmall)
        }
    }
}

private fun groupCountdownLabel(group: ImageGroup) = if (group.stopAfterMs == 0L) "结束倒计时：不限时"
    else "结束倒计时：${group.stopAfterMs} ms"

@Composable
private fun ImageGroupDialog(group: ImageGroup, isNew: Boolean, onDismiss: () -> Unit, onSave: (ImageGroup) -> Unit) {
    var name by remember(group.id) { mutableStateOf(group.name) }
    var duration by remember(group.id) { mutableStateOf(group.stopAfterMs.toString()) }
    var endAction by remember(group.id) { mutableStateOf(group.endAction) }
    var scanInterval by remember(group.id) { mutableStateOf(group.scanIntervalMs?.toString().orEmpty()) }
    val durationMs = duration.toLongOrNull()?.takeIf { it >= 0 }
    val scanMs = scanInterval.toIntOrNull()?.takeIf { it in IMAGE_SCAN_INTERVAL_MS }
    ExplicitAlertDialog(title = { Text(if (isNew) "新建图像组" else "编辑图像组") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("组名") },
                    singleLine = true, modifier = Modifier.fillMaxWidth())
                NumberField("扫描间隔 (ms，200～10000)", scanInterval, true) { scanInterval = it }
                Text("留空沿用全局设置。填得越大，截图与识别越少，但反应越慢。",
                    style = MaterialTheme.typography.bodySmall)
                NumberField("结束倒计时 (ms)", duration, true) { duration = it }
                Text("0 = 不限时。暂停时冻结，恢复后继续。到期或单次识别完成后可执行结束动作。",
                    style = MaterialTheme.typography.bodySmall)
                GroupEndActionPicker(endAction) { endAction = it }
            }
        }, confirmButton = {
            TextButton(enabled = name.trim().length in 1..80 && durationMs != null &&
                (scanInterval.isEmpty() || scanMs != null) && endAction.error() == null,
                onClick = { durationMs?.let { onSave(group.copy(name = name.trim(), stopAfterMs = it, endAction = endAction,
                    scanIntervalMs = scanMs)) } }) { Text("保存") }
        }, dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } })
}

@Composable
private fun ImageErrorCard(message: String) {
    Surface(color = MaterialTheme.colorScheme.errorContainer, shape = RoundedCornerShape(16.dp)) {
        Text(message, Modifier.padding(16.dp), color = MaterialTheme.colorScheme.onErrorContainer)
    }
}

private fun ImageMode.label(): String = when (this) {
    ImageMode.IDLE -> "未运行"
    ImageMode.STARTING -> "正在启动"
    ImageMode.RUNNING -> "识别中"
    ImageMode.PAUSED -> "已暂停"
    ImageMode.PREVIEW -> "预览结果"
}

private val ImageMode.isSessionActive: Boolean
    get() = this != ImageMode.IDLE

private fun scoreText(value: Double): String = String.format(Locale.US, "%.3f", value)

private fun rangeText(range: SampleRange, unit: String = "ms"): String =
    if (range.min == range.max) "${range.min} $unit" else "${range.min}~${range.max} $unit"

private fun boxText(box: RelativeBox): String = "${box.left},${box.top}–${box.right},${box.bottom}"

private fun nextTemplateName(templates: List<ImageTemplate>): String {
    val used = templates.map { it.name }.toSet()
    var index = templates.size + 1
    while ("模板 $index" in used) index++
    return "模板 $index"
}

private data class PendingCapture(
    val purpose: ImagePurpose,
    val template: ImageTemplate?,
    val options: ImageOptions,
    val group: ImageGroup? = null,
)

@Composable
private fun rememberCaptureRequester(): (PendingCapture) -> Unit {
    val context = LocalContext.current
    val pending = remember { mutableStateOf<PendingCapture?>(null) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val request = pending.value
        pending.value = null
        if (request == null) return@rememberLauncherForActivityResult
        val data = result.data
        ImageCaptureService.clearPreview()
        if (result.resultCode != Activity.RESULT_OK || data == null) {
            val fallback = ImageCaptureService.resolveCandidates(context, request.options, request.group, request.purpose)
                .any { it != CaptureProvider.MEDIA_PROJECTION }
            if (fallback && request.options.captureMode in setOf(CaptureMode.AUTO_FREQUENCY, CaptureMode.PERFORMANCE_FIRST)) {
                runCatching {
                    ImageCaptureService.startDirect(
                        context = context,
                        purpose = request.purpose,
                        template = request.template,
                        options = request.options,
                        groupId = request.group?.id,
                    )
                }.onFailure { ImageCaptureService.report("回退屏幕获取失败：${it.message}") }
            } else {
                ImageCaptureService.report("未获得屏幕录制授权，已取消本次操作")
            }
            return@rememberLauncherForActivityResult
        }
        runCatching {
            ImageCaptureService.start(
                context = context,
                resultCode = result.resultCode,
                data = data,
                purpose = request.purpose,
                template = request.template,
                options = request.options,
                groupId = request.group?.id,
            )
        }.onFailure { ImageCaptureService.report("无法启动屏幕识别：${it.message}") }
    }
    return remember(launcher) {
        { request ->
            if (ImageCaptureService.needsConsent(context, request.options, request.group, request.purpose)) {
                pending.value = request
                runCatching { launcher.launch(ImageCaptureService.request(context)) }
                    .onFailure {
                        pending.value = null
                        ImageCaptureService.report("无法请求屏幕录制授权：${it.message}")
                    }
            } else {
                ImageCaptureService.clearPreview()
                runCatching {
                    ImageCaptureService.startDirect(
                        context = context,
                        purpose = request.purpose,
                        template = request.template,
                        options = request.options,
                        groupId = request.group?.id,
                    )
                }.onFailure { ImageCaptureService.report("无法启动屏幕识别：${it.message}") }
            }
        }
    }
}

@Composable
private fun TemplateCard(
    template: ImageTemplate,
    assetGeneration: String?,
    imageRevision: Long,
    editable: Boolean,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onToggle: (Boolean) -> Unit,
    onDelete: () -> Unit,
) {
    val context = LocalContext.current
    val store = remember(context) { (context.applicationContext as FunnyToolApp).images }
    val thumbnail by produceState<Bitmap?>(initialValue = null, template.id, assetGeneration, imageRevision) {
        value = withContext(Dispatchers.IO) {
            runCatching { store.loadBitmap(template.id, thumbnail = true) }.getOrNull()
        }
    }
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TemplateThumbnail(thumbnail)
                Column(Modifier.weight(1f).padding(horizontal = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(template.name, style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold)
                    Text(if (template.enabled) "参与实时识别" else "已停用",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (template.enabled) MaterialTheme.colorScheme.primary
                        else MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Switch(checked = template.enabled, enabled = editable, onCheckedChange = onToggle)
            }
            Text("阈值 ${scoreText(template.threshold)} · 优先级 ${template.priority} · ${template.trigger.title}",
                style = MaterialTheme.typography.bodySmall)
            Text("搜索 ${boxText(template.search)} · 点击 ${boxText(template.click)}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("${template.pointMode.title}" +
                (if (template.pointMode == PointMode.OFFSET) " (偏移 ${template.offsetX}, ${template.offsetY}‰)" else "") +
                " · 延迟 ${rangeText(template.delayMs)} · 按压 ${rangeText(template.pressMs)}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("连点 ${rangeText(template.count, "次")} · 间隔 ${rangeText(template.intervalMs)} · 冷却 ${rangeText(template.cooldownMs)} · 二次确认${if (template.confirm) "开" else "关"}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onEdit, enabled = editable) { Text("编辑") }
                TextButton(onClick = onDuplicate, enabled = editable) { Text("复制") }
                TextButton(onClick = onDelete, enabled = editable,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text("删除")
                }
            }
        }
    }
}

@Composable
private fun TemplateThumbnail(bitmap: Bitmap?) {
    val shape = RoundedCornerShape(10.dp)
    if (bitmap != null) {
        Image(bitmap = bitmap.asImageBitmap(), contentDescription = "模板图片",
            modifier = Modifier.size(64.dp).clip(shape), contentScale = ContentScale.Crop)
    } else {
        Box(Modifier.size(64.dp).clip(shape).background(MaterialTheme.colorScheme.surfaceContainerHigh),
            contentAlignment = Alignment.Center) {
            Text("无图", style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun OptionsCard(options: ImageOptions, editable: Boolean, onSave: (ImageOptions) -> Unit) {
    var captureMs by remember(options) { mutableStateOf(options.captureMs.toString()) }
    var recognitionMs by remember(options) { mutableStateOf(options.recognitionMs.toString()) }
    val search = remember(options) { BoxInput(options.search) }
    var color by remember(options) { mutableStateOf(options.color) }
    var multiScale by remember(options) { mutableStateOf(options.multiScale) }
    var continuous by remember(options) { mutableStateOf(options.continuous) }
    var background by remember(options) { mutableStateOf(options.background) }
    var logging by remember(options) { mutableStateOf(options.logging) }
    var captureMode by remember(options) { mutableStateOf(options.captureMode) }
    var computeBackend by remember(options) { mutableStateOf(options.computeBackend) }
    var error by remember(options) { mutableStateOf<String?>(null) }
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("识别参数", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text("全部时间为 ms；范围上下限均包含，每次重新抽取。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            ChoiceButton(
                label = "屏幕获取：${captureMode.title}",
                options = CaptureMode.entries.toList(),
                title = { it.title },
                enabled = editable,
            ) { captureMode = it }
            Text(
                when (captureMode) {
                    CaptureMode.AUTO_FREQUENCY -> "高频（<1000 ms）优先 MediaProjection 录屏；低频（≥1000 ms）优先无障碍截图免弹窗，不可用或拒授时自动按性能链路回退。"
                    CaptureMode.PERFORMANCE_FIRST -> "按 MediaProjection → 无障碍截图（≥1000 ms）→ Shizuku 截屏顺序尝试并自动回退。"
                    CaptureMode.MEDIA_PROJECTION -> "仅使用 MediaProjection 录屏；延迟最低，需每次授予系统录屏。"
                    CaptureMode.ACCESSIBILITY -> "仅使用无障碍截图（Android 11+，受系统 1000 ms 节流限制）；无需录屏弹窗。"
                    CaptureMode.SHIZUKU -> "仅使用 Shizuku 截屏（需 Shizuku 13+ 已授权）；免录屏弹窗，优先直传未压缩像素。"
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            ChoiceButton(
                label = "计算后端：${computeBackend.title}",
                options = ComputeBackend.entries.toList(),
                title = { it.title },
                enabled = editable,
            ) { computeBackend = it }
            Text(
                "GPU 使用 OpenGL ES 3.1 Compute Shader 粗筛 + CPU NEON 精验；CPU 启用 ROI 零拷贝直传、静态帧跳过、NEON SIMD 与 2× 金字塔优化。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            NumberField("截图间隔 (ms，100～5000)", captureMs, editable) { captureMs = it }
            NumberField("识别间隔 (ms，200～10000)", recognitionMs, editable) { recognitionMs = it }
            Text("全局识别范围（相对屏幕，左/上/右/下 0～1000）", style = MaterialTheme.typography.labelLarge)
            BoxFields("识别范围", search, editable)
            SwitchRow("彩色识别", "关闭后使用灰度匹配，通常更快", color, editable) { color = it }
            SwitchRow("多尺度匹配", "适配不同图案尺寸，计算量更高", multiScale, editable) { multiScale = it }
            SwitchRow("连续识别", "持续读取最新画面，不积压过期截图", continuous, editable) { continuous = it }
            SwitchRow("后台运行", "通过前台服务保持识别，受系统后台限制", background, editable) { background = it }
            SwitchRow("记录运行日志", "记录识别、点击、冲突与异常", logging, editable) { logging = it }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            Button(onClick = {
                error = null
                val result = runCatching {
                    ImageOptions(
                        captureMs = captureMs.intOr("截图间隔"),
                        recognitionMs = recognitionMs.intOr("识别间隔"),
                        search = search.read("识别范围"),
                        color = color,
                        multiScale = multiScale,
                        continuous = continuous,
                        background = background,
                        logging = logging,
                        captureMode = captureMode,
                        computeBackend = computeBackend,
                    )
                }
                val failure = result.exceptionOrNull()
                if (failure != null) {
                    error = failure.message ?: "参数无效"
                } else {
                    onSave(result.getOrThrow())
                }
            }, enabled = editable) { Text("保存识别参数") }
        }
    }
}

@Composable
private fun ScreenToolsCard(
    templates: List<ImageTemplate>,
    selected: ImageTemplate?,
    captureEnabled: Boolean,
    onSelect: (ImageTemplate) -> Unit,
    onCrop: () -> Unit,
    onTest: () -> Unit,
) {
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("截图与匹配测试", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text("若当前策略需 MediaProjection 录屏，授权后约 3 秒抓取一帧；无障碍或 Shizuku 方式免弹窗，同样等待约 3 秒取样。截图只在本机处理。",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (templates.isEmpty()) {
                Text("需要先导入至少一个模板才能测试识别。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.secondary)
            } else {
                ChoiceButton(
                    label = "测试模板：${selected?.name ?: "未选择"}",
                    options = templates,
                    title = { it.name },
                    enabled = captureEnabled,
                    onSelect = onSelect,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = onCrop, enabled = captureEnabled,
                    modifier = Modifier.weight(1f)) { Text("截取并裁剪") }
                FilledTonalButton(onClick = onTest, enabled = captureEnabled && selected != null,
                    modifier = Modifier.weight(1f)) { Text("测试识别") }
            }
            Text("裁剪结果可保存为新模板；测试结果会显示匹配框和分数。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ImagePreviewCard(
    preview: ImagePreview,
    locked: Boolean,
    onClose: () -> Unit,
    onUseCrop: (Bitmap) -> Unit,
) {
    Card {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(when (preview.purpose) {
                        ImagePurpose.CROP -> "截屏裁剪"
                        ImagePurpose.TEST -> "匹配测试结果"
                        ImagePurpose.RUN -> "识别截图"
                    }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(if (preview.purpose == ImagePurpose.CROP) "拖动框选，支持移动位置与调整右/下边界"
                    else "匹配信息显示在截图上方", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                TextButton(onClick = onClose) { Text("关闭预览") }
            }
            when (preview.purpose) {
                ImagePurpose.CROP -> CropPanel(preview.bitmap, locked, onUseCrop)
                else -> MatchPanel(preview.bitmap, preview.match, preview.purpose)
            }
        }
    }
}

@Composable
private fun MatchPanel(bitmap: Bitmap, match: ImageMatch?, purpose: ImagePurpose) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (purpose == ImagePurpose.TEST) {
            if (match == null) {
                Text("未匹配到目标图案：画面中不存在，或分数未达到模板阈值。",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.secondary)
            } else {
                Text("模板：${match.name}\n分数 ${scoreText(match.score)} · 区域 (${match.box.left}, ${match.box.top})–(${match.box.right}, ${match.box.bottom}) · 耗时 ${match.elapsedMs} ms",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
            }
        } else if (match != null) {
            Text("匹配 ${match.name} · 分数 ${scoreText(match.score)} · 耗时 ${match.elapsedMs} ms",
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
        }
        Box(Modifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height)
            .clip(RoundedCornerShape(12.dp))) {
            Image(bitmap = bitmap.asImageBitmap(), contentDescription = "屏幕截图",
                modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
            Canvas(Modifier.fillMaxSize()) {
                match?.let { drawMatch(it, bitmap.width, bitmap.height) }
            }
        }
        if (match != null) {
            Text("绿色描边为最佳候选区域；运行时只有达到阈值才会触发。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private enum class CropDragAction { DRAW, MOVE, RESIZE_RIGHT, RESIZE_BOTTOM }

@Composable
internal fun CropPanel(
    bitmap: Bitmap,
    locked: Boolean,
    onUseCrop: (Bitmap) -> Unit,
    actionLabel: String = "用裁剪图新建模板",
    numericFields: Boolean = true,
    initialSelected: Boolean = false,
    previewModifier: Modifier = Modifier,
    hintText: String? = null,
    onCancel: (() -> Unit)? = null,
) {
    val input = remember(bitmap) { BoxInput(RelativeBox(100, 100, 900, 900)) }
    var selected by remember(bitmap) { mutableStateOf(initialSelected) }
    var moveMode by remember(bitmap) { mutableStateOf(false) }
    var dragAction by remember(bitmap) { mutableStateOf<CropDragAction?>(null) }
    var dragStartPos by remember(bitmap) { mutableStateOf(Offset.Zero) }
    var dragStartBox by remember(bitmap) { mutableStateOf<RelativeBox?>(null) }
    var previewSize by remember(bitmap) { mutableStateOf(IntSize.Zero) }
    var assistPosition by remember(bitmap) { mutableStateOf<Offset?>(null) }
    var error by remember(bitmap) { mutableStateOf<String?>(null) }
    val box = input.readOrNull("裁剪范围")
    val minUnitW = maxOf(1, ceil(2f / bitmap.width.coerceAtLeast(2) * 1000f).toInt()).coerceAtMost(999)
    val minUnitH = maxOf(1, ceil(2f / bitmap.height.coerceAtLeast(2) * 1000f).toInt()).coerceAtMost(999)
    val latestSelected by rememberUpdatedState(selected)
    val latestMoveMode by rememberUpdatedState(moveMode)
    val latestBox by rememberUpdatedState(box)

    val dynamicHint = when {
        !selected && dragAction == null -> hintText ?: "没有选框：在截图上拖动手指框出目标图案。"
        selected && moveMode -> "移动模式：在截图任意处拖动可平移选框；调整好后可点「完成移动」。"
        selected -> "拖动「✥ 移动」或选框内部可平移；拖动右边/下边把手可调整大小。"
        else -> hintText ?: "拖动手指框出目标图案。"
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            dynamicHint,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
            Box(previewModifier.fillMaxWidth().aspectRatio(bitmap.width.toFloat() / bitmap.height)
                .onSizeChanged { previewSize = it }
                .clip(RoundedCornerShape(12.dp))
                .pointerInput(bitmap, locked) {
                    if (locked) return@pointerInput
                    detectDragGestures(
                        onDragStart = { start ->
                            if (assistPosition != null) return@detectDragGestures
                            dragStartPos = start
                            val currentBox = latestBox
                            if (!latestSelected || currentBox == null) {
                                dragAction = CropDragAction.DRAW
                                dragStartBox = null
                                input.set(boxFrom(start, start, size.width, size.height, minUnitW, minUnitH))
                                return@detectDragGestures
                            }
                            if (latestMoveMode) {
                                dragAction = CropDragAction.MOVE
                                dragStartBox = currentBox
                                return@detectDragGestures
                            }
                            val l = currentBox.left / 1000f * size.width
                            val t = currentBox.top / 1000f * size.height
                            val r = currentBox.right / 1000f * size.width
                            val b = currentBox.bottom / 1000f * size.height
                            val boxW = r - l
                            val boxH = b - t
                            val midX = (l + r) / 2f
                            val midY = (t + b) / 2f
                            val outerTol = 24.dp.toPx()
                            val baseInner = minOf(12.dp.toPx(), minOf(boxW, boxH) * 0.28f)
                            val innerRight = if (r >= size.width - 8.dp.toPx()) maxOf(baseInner, 16.dp.toPx()) else baseInner
                            val innerBottom = if (b >= size.height - 8.dp.toPx()) maxOf(baseInner, 16.dp.toPx()) else baseInner
                            val edgePad = 10.dp.toPx()
                            val rightHandleDist = hypot(start.x - r, start.y - midY)
                            val bottomHandleDist = hypot(start.x - midX, start.y - b)
                            val nearRight = rightHandleDist <= outerTol ||
                                (start.x in (r - innerRight)..(r + outerTol) && start.y in (t - edgePad)..(b + edgePad))
                            val nearBottom = bottomHandleDist <= outerTol ||
                                (start.y in (b - innerBottom)..(b + outerTol) && start.x in (l - edgePad)..(r + edgePad))
                            dragAction = when {
                                nearRight && nearBottom ->
                                    if (rightHandleDist <= bottomHandleDist) CropDragAction.RESIZE_RIGHT else CropDragAction.RESIZE_BOTTOM
                                nearRight -> CropDragAction.RESIZE_RIGHT
                                nearBottom -> CropDragAction.RESIZE_BOTTOM
                                start.x in l..r && start.y in t..b -> CropDragAction.MOVE
                                else -> null
                            }
                            dragStartBox = currentBox
                        },
                        onDrag = { change, _ ->
                            val action = dragAction ?: return@detectDragGestures
                            change.consume()
                            val wPx = size.width.coerceAtLeast(1)
                            val hPx = size.height.coerceAtLeast(1)
                            when (action) {
                                CropDragAction.DRAW -> {
                                    input.set(boxFrom(dragStartPos, change.position, wPx, hPx, minUnitW, minUnitH))
                                }
                                CropDragAction.MOVE -> {
                                    val base = dragStartBox ?: return@detectDragGestures
                                    val w = base.right - base.left
                                    val h = base.bottom - base.top
                                    val dLeft = ((change.position.x - dragStartPos.x) / wPx * 1000f).roundToInt()
                                    val dTop = ((change.position.y - dragStartPos.y) / hPx * 1000f).roundToInt()
                                    val newLeft = (base.left + dLeft).coerceIn(0, 1000 - w)
                                    val newTop = (base.top + dTop).coerceIn(0, 1000 - h)
                                    input.set(RelativeBox(newLeft, newTop, newLeft + w, newTop + h))
                                }
                                CropDragAction.RESIZE_RIGHT -> {
                                    val base = dragStartBox ?: return@detectDragGestures
                                    val dRight = ((change.position.x - dragStartPos.x) / wPx * 1000f).roundToInt()
                                    val newRight = (base.right + dRight).coerceIn(base.left + minUnitW, 1000)
                                    input.set(RelativeBox(base.left, base.top, newRight, base.bottom))
                                }
                                CropDragAction.RESIZE_BOTTOM -> {
                                    val base = dragStartBox ?: return@detectDragGestures
                                    val dBottom = ((change.position.y - dragStartPos.y) / hPx * 1000f).roundToInt()
                                    val newBottom = (base.bottom + dBottom).coerceIn(base.top + minUnitH, 1000)
                                    input.set(RelativeBox(base.left, base.top, base.right, newBottom))
                                }
                            }
                        },
                        onDragEnd = {
                            if (dragAction == CropDragAction.DRAW) selected = true
                            dragAction = null
                            dragStartBox = null
                        },
                        onDragCancel = {
                            dragAction = null
                            dragStartBox = null
                        },
                    )
                }) {
                Image(bitmap = bitmap.asImageBitmap(), contentDescription = "待裁剪截图",
                    modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                Canvas(Modifier.fillMaxSize()) {
                    if (selected || dragAction == CropDragAction.DRAW) {
                        val action = if (assistPosition != null) CropDragAction.MOVE else dragAction
                        box?.let { drawCrop(it, action, moveMode, showHandles = selected) }
                    }
                }
            }
        }
        if (bitmap.width >= 2 && bitmap.height >= 2) {
            val previewRect = box?.let { cropRect(bitmap, it) }
            val info = if ((selected || dragAction == CropDragAction.DRAW) && previewRect != null) {
                "原图 ${bitmap.width}×${bitmap.height} px · 选中 ${previewRect.width}×${previewRect.height} px"
            } else {
                "原图 ${bitmap.width}×${bitmap.height} px · 尚未框选"
            }
            Text(info, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (selected) {
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                RegionMoveHandle(
                    dragKey = bitmap,
                    description = "按住拖动移动选框",
                    enabled = !locked && box != null && previewSize.width > 0 && previewSize.height > 0,
                    onDragStart = {
                        if (dragAction == null) {
                            assistPosition = box?.let { Offset(it.left.toFloat(), it.top.toFloat()) }
                        }
                    },
                    onDragEnd = { assistPosition = null },
                    onDragCancel = { assistPosition = null },
                ) move@{ delta ->
                    val position = assistPosition ?: return@move
                    val selection = input.readOrNull("裁剪范围") ?: return@move
                    val width = selection.right - selection.left
                    val height = selection.bottom - selection.top
                    // Accumulate fractional units and clamp every step so reversing at an edge moves immediately.
                    val x = (position.x + delta.x * 1000f / previewSize.width).coerceIn(0f, 1000f - width)
                    val y = (position.y + delta.y * 1000f / previewSize.height).coerceIn(0f, 1000f - height)
                    assistPosition = Offset(x, y)
                    val left = x.roundToInt()
                    val top = y.roundToInt()
                    input.set(RelativeBox(left, top, left + width, top + height))
                }
                if (moveMode) {
                    FilledTonalButton(
                        onClick = { moveMode = false },
                        enabled = !locked,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) { Text("完成移动") }
                } else {
                    OutlinedButton(
                        onClick = { moveMode = true },
                        enabled = !locked,
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    ) { Text("移动位置") }
                }
                OutlinedButton(
                    onClick = {
                        selected = false
                        moveMode = false
                        assistPosition = null
                        error = null
                    },
                    enabled = !locked,
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                ) { Text("重框") }
            }
        } else if (numericFields) {
            OutlinedButton(
                onClick = { selected = true },
                enabled = !locked,
                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
            ) { Text("手动输入边界") }
        }
        if (numericFields && selected) BoxFields("裁剪范围", input, !locked) { selected = true }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (onCancel != null) {
                OutlinedButton(
                    onClick = onCancel,
                    enabled = !locked,
                    modifier = Modifier.weight(1f),
                ) { Text("取消") }
            }
            Button(
                onClick = {
                    error = null
                    val selection = input.readOrNull("裁剪范围")
                    if (selection == null) {
                        error = "请输入有效的 0～1000 整数边界"
                        return@Button
                    }
                    if (bitmap.width < 2 || bitmap.height < 2) {
                        error = "截图尺寸太小，无法裁剪"
                        return@Button
                    }
                    val rect = cropRect(bitmap, selection)
                    if (rect.width < 2 || rect.height < 2) {
                        error = "裁剪区域太小，请扩大框选范围"
                        return@Button
                    }
                    val cropped = runCatching {
                        Bitmap.createBitmap(bitmap, rect.left, rect.top, rect.width, rect.height)
                    }.getOrNull()
                    if (cropped == null) {
                        error = "无法裁剪该区域"
                        return@Button
                    }
                    onUseCrop(cropped)
                },
                enabled = !locked && selected,
                modifier = if (onCancel != null) Modifier.weight(1f) else Modifier,
            ) { Text(actionLabel) }
        }
    }
}

private fun cropRect(bitmap: Bitmap, selection: RelativeBox): PixelBox {
    val left = (selection.left * bitmap.width / 1000f).roundToInt().coerceIn(0, bitmap.width - 1)
    val top = (selection.top * bitmap.height / 1000f).roundToInt().coerceIn(0, bitmap.height - 1)
    val right = (selection.right * bitmap.width / 1000f).roundToInt().coerceIn(left + 1, bitmap.width)
    val bottom = (selection.bottom * bitmap.height / 1000f).roundToInt().coerceIn(top + 1, bitmap.height)
    return PixelBox(left, top, right, bottom)
}

private fun boxFrom(start: Offset, end: Offset, width: Int, height: Int, minUnitW: Int = 1, minUnitH: Int = 1): RelativeBox {
    if (width <= 0 || height <= 0) return RelativeBox()
    fun x(value: Float) = (value.coerceIn(0f, width.toFloat()) / width * 1000f)
        .roundToInt().coerceIn(0, 1000)
    fun y(value: Float) = (value.coerceIn(0f, height.toFloat()) / height * 1000f)
        .roundToInt().coerceIn(0, 1000)
    var left = min(x(start.x), x(end.x)).coerceAtMost(1000 - minUnitW)
    var right = max(x(start.x), x(end.x)).coerceAtLeast(left + minUnitW).coerceAtMost(1000)
    if (right - left < minUnitW) left = (right - minUnitW).coerceAtLeast(0)
    var top = min(y(start.y), y(end.y)).coerceAtMost(1000 - minUnitH)
    var bottom = max(y(start.y), y(end.y)).coerceAtLeast(top + minUnitH).coerceAtMost(1000)
    if (bottom - top < minUnitH) top = (bottom - minUnitH).coerceAtLeast(0)
    return RelativeBox(left, top, right, bottom)
}

private fun DrawScope.drawCrop(
    box: RelativeBox,
    dragAction: CropDragAction?,
    moveMode: Boolean,
    showHandles: Boolean,
) {
    val left = box.left / 1000f * size.width
    val top = box.top / 1000f * size.height
    val right = box.right / 1000f * size.width
    val bottom = box.bottom / 1000f * size.height
    val shade = Color.Black.copy(alpha = 0.45f)
    if (top > 0f) drawRect(shade, Offset(0f, 0f), Size(size.width, top))
    if (bottom < size.height) drawRect(shade, Offset(0f, bottom), Size(size.width, size.height - bottom))
    if (left > 0f) drawRect(shade, Offset(0f, top), Size(left, bottom - top))
    if (right < size.width) drawRect(shade, Offset(right, top), Size(size.width - right, bottom - top))

    val baseGreen = Color(0xFF5BE6BC)
    val accentGold = Color(0xFFFFD166)
    val darkOutline = Color(0xFF101D2D)
    val borderColor = if (moveMode || dragAction == CropDragAction.MOVE) accentGold else baseGreen
    drawRect(borderColor, Offset(left, top), Size(right - left, bottom - top),
        style = Stroke(width = 2.dp.toPx()))

    if (showHandles) {
        val midX = (left + right) / 2f
        val midY = (top + bottom) / 2f
        if (moveMode || dragAction == CropDragAction.MOVE) {
            val cross = minOf(6.dp.toPx(), minOf(right - left, bottom - top) * 0.25f)
            if (cross >= 2.dp.toPx()) {
                drawLine(accentGold, Offset(midX - cross, midY), Offset(midX + cross, midY), strokeWidth = 1.6.dp.toPx())
                drawLine(accentGold, Offset(midX, midY - cross), Offset(midX, midY + cross), strokeWidth = 1.6.dp.toPx())
            }
        }
        val pillLong = 20.dp.toPx()
        val pillThick = 5.dp.toPx()
        val pad = 1.5.dp.toPx()
        val rightX = right.coerceIn(pillThick / 2f + pad, (size.width - pillThick / 2f - pad).coerceAtLeast(pillThick / 2f + pad))
        val rightColor = if (dragAction == CropDragAction.RESIZE_RIGHT) accentGold else baseGreen
        drawRoundRect(
            color = darkOutline,
            topLeft = Offset(rightX - pillThick / 2f - pad, midY - pillLong / 2f - pad),
            size = Size(pillThick + pad * 2f, pillLong + pad * 2f),
            cornerRadius = CornerRadius(pillThick, pillThick),
        )
        drawRoundRect(
            color = rightColor,
            topLeft = Offset(rightX - pillThick / 2f, midY - pillLong / 2f),
            size = Size(pillThick, pillLong),
            cornerRadius = CornerRadius(pillThick / 2f, pillThick / 2f),
        )

        val bottomY = bottom.coerceIn(pillThick / 2f + pad, (size.height - pillThick / 2f - pad).coerceAtLeast(pillThick / 2f + pad))
        val bottomColor = if (dragAction == CropDragAction.RESIZE_BOTTOM) accentGold else baseGreen
        drawRoundRect(
            color = darkOutline,
            topLeft = Offset(midX - pillLong / 2f - pad, bottomY - pillThick / 2f - pad),
            size = Size(pillLong + pad * 2f, pillThick + pad * 2f),
            cornerRadius = CornerRadius(pillThick, pillThick),
        )
        drawRoundRect(
            color = bottomColor,
            topLeft = Offset(midX - pillLong / 2f, bottomY - pillThick / 2f),
            size = Size(pillLong, pillThick),
            cornerRadius = CornerRadius(pillThick / 2f, pillThick / 2f),
        )
    }
}

private fun DrawScope.drawMatch(match: ImageMatch, imageWidth: Int, imageHeight: Int) {
    if (imageWidth <= 0 || imageHeight <= 0) return
    val scale = min(size.width / imageWidth, size.height / imageHeight)
    val dx = (size.width - imageWidth * scale) / 2f
    val dy = (size.height - imageHeight * scale) / 2f
    drawRect(Color(0xFF5BE6BC),
        Offset(dx + match.box.left * scale, dy + match.box.top * scale),
        Size(match.box.width * scale, match.box.height * scale),
        style = Stroke(width = 3.dp.toPx()))
}

@Composable
private fun ImageLogRow(log: ImageLog, time: String) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainer, shape = RoundedCornerShape(10.dp)) {
        Row(Modifier.padding(10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(time, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(log.message, style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f))
        }
    }
}

@Composable
private fun TemplateEditorDialog(
    template: ImageTemplate,
    groups: List<ImageGroup>,
    bitmap: Bitmap?,
    locked: Boolean,
    onDismiss: () -> Unit,
    onSave: suspend (ImageTemplate, Bitmap?) -> Unit,
) {
    val context = LocalContext.current
    val store = remember(context) { (context.applicationContext as FunnyToolApp).images }
    val form = remember(template) { TemplateForm(template) }
    val scope = rememberCoroutineScope()
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var sourceBitmap by remember(template.id, bitmap) { mutableStateOf(bitmap) }
    var workingBitmap by remember(template.id, bitmap) { mutableStateOf(bitmap) }
    var imageLoading by remember(template.id, bitmap) { mutableStateOf(bitmap == null) }
    var imageError by remember(template.id, bitmap) { mutableStateOf<String?>(null) }
    var cropping by remember(template.id, bitmap) { mutableStateOf(false) }
    LaunchedEffect(template.id, bitmap) {
        if (bitmap == null) {
            imageLoading = true
            imageError = null
            runCatching { store.loadBitmap(template.id) }
                .onSuccess {
                    sourceBitmap = it
                    workingBitmap = it
                }
                .onFailure {
                    imageError = it.message ?: "无法读取模板图片"
                }
            imageLoading = false
        }
    }
    val enabled = !locked && !saving
    ExplicitAlertDialog(
        title = { Text(if (bitmap != null) "新建图像模板" else "编辑图像模板") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when {
                    imageLoading -> Text(
                        "正在读取已保存的模板图片…",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    workingBitmap != null -> {
                        val current = workingBitmap!!
                        Image(
                            bitmap = current.asImageBitmap(),
                            contentDescription = "模板图片",
                            modifier = Modifier.fillMaxWidth().heightIn(max = 160.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(MaterialTheme.colorScheme.surfaceContainerHigh),
                            contentScale = ContentScale.Fit,
                        )
                        val modified = sourceBitmap != null && current !== sourceBitmap
                        val sizeText = if (modified) {
                            "当前 ${current.width}×${current.height} px（已裁剪，原图 ${sourceBitmap!!.width}×${sourceBitmap!!.height} px）"
                        } else {
                            "当前尺寸 ${current.width}×${current.height} px"
                        }
                        Text(
                            sizeText,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (modified) MaterialTheme.colorScheme.primary
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { cropping = true },
                                enabled = enabled && current.width >= 2 && current.height >= 2,
                            ) { Text("进一步裁剪") }
                            if (modified) {
                                TextButton(
                                    onClick = { workingBitmap = sourceBitmap },
                                    enabled = enabled,
                                ) { Text("还原原图") }
                            }
                        }
                    }
                    else -> Text(
                        imageError ?: "无法读取已保存的模板图片；仍可修改参数并保存。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedTextField(value = form.name, onValueChange = { form.name = it },
                    label = { Text("模板名称（1～80 个字符）") }, singleLine = true, enabled = enabled,
                    modifier = Modifier.fillMaxWidth())
                if (groups.size > 1) ChoiceButton("所属组：${groups.firstOrNull { it.id == form.groupId }?.name.orEmpty()}",
                    groups, { it.name }, enabled) { form.groupId = it.id }
                SwitchRow("参与实时识别", "关闭后保留配置但不参与匹配", form.enabled, enabled) {
                    form.enabled = it
                }
                NumberField("匹配阈值（0～1）", form.threshold, enabled, decimal = true) {
                    form.threshold = it
                }
                Text("搜索范围（相对屏幕）", style = MaterialTheme.typography.labelLarge)
                BoxFields("搜索", form.search, enabled)
                Text("点击范围（相对图案）", style = MaterialTheme.typography.labelLarge)
                BoxFields("点击", form.click, enabled)
                ChoiceButton("点击位置：${form.pointMode.title}", PointMode.entries.toList(),
                    { it.title }, enabled) { form.pointMode = it }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField("偏移 X（-500～500）", form.offsetX, enabled, signed = true,
                        modifier = Modifier.weight(1f)) { form.offsetX = it }
                    NumberField("偏移 Y（-500～500）", form.offsetY, enabled, signed = true,
                        modifier = Modifier.weight(1f)) { form.offsetY = it }
                }
                Text("偏移按图案宽高的千分比计算；仅固定偏移模式使用。", style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                RangeFields("识别后点击延迟 (ms，0～600000)", form.delay, enabled)
                RangeFields("连点间隔 (ms，0～60000)", form.interval, enabled)
                RangeFields("按压时长 (ms，1～200)", form.press, enabled)
                RangeFields("每次点击次数 (1～100)", form.count, enabled)
                RangeFields("重复触发冷却 (ms，0～600000)", form.cooldown, enabled)
                ChoiceButton("触发模式：${form.trigger.title}", ImageTrigger.entries.toList(),
                    { it.title }, enabled) { form.trigger = it }
                NumberField("匹配优先级（-1000～1000）", form.priority, enabled, signed = true) {
                    form.priority = it
                }
                SwitchRow("点击前二次确认", "等待后重新确认图案仍存在并使用最新位置", form.confirm, enabled) {
                    form.confirm = it
                }
                error?.let {
                    Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                if (saving) {
                    return@TextButton
                }
                val result = runCatching { form.build(template.id) }
                val failure = result.exceptionOrNull()
                if (failure != null) {
                    error = failure.message ?: "参数无效"
                    return@TextButton
                }
                saving = true
                scope.launch {
                    error = null
                    try {
                        val bitmapToSave = if (bitmap != null || workingBitmap !== sourceBitmap) workingBitmap else null
                        onSave(result.getOrThrow(), bitmapToSave)
                        onDismiss()
                    } catch (e: Exception) {
                        error = e.message ?: "保存失败"
                    } finally {
                        saving = false
                    }
                }
            }, enabled = enabled) { Text(if (saving) "保存中…" else "保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !saving) { Text("取消") }
        },
    )
    if (cropping) {
        workingBitmap?.let { current ->
            TemplateCropDialog(
                bitmap = current,
                onDismiss = { cropping = false },
                onApply = { cropped ->
                    workingBitmap = cropped
                    cropping = false
                },
            )
        }
    }
}

@Composable
private fun TemplateCropDialog(
    bitmap: Bitmap,
    onDismiss: () -> Unit,
    onApply: (Bitmap) -> Unit,
) {
    Dialog(
        onDismissRequest = {},
        properties = explicitDialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            tonalElevation = 6.dp,
        ) {
            BoxWithConstraints(Modifier.fillMaxWidth().padding(20.dp)) {
                val maxPreviewHeight = (maxHeight * 0.42f).coerceIn(120.dp, 320.dp)
                val previewWidth = (maxPreviewHeight * (bitmap.width.toFloat() / bitmap.height)).coerceAtLeast(48.dp)
                Column(
                    Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("进一步裁剪模板", style = MaterialTheme.typography.titleLarge)
                    CropPanel(
                        bitmap = bitmap,
                        locked = false,
                        onUseCrop = onApply,
                        actionLabel = "应用裁剪",
                        numericFields = true,
                        initialSelected = true,
                        previewModifier = Modifier.widthIn(max = previewWidth),
                        hintText = "在模板图上拖动框选要保留的区域，也可微调 0～1000 边界。",
                        onCancel = onDismiss,
                    )
                }
            }
        }
    }
}

private data class EditorTarget(val template: ImageTemplate, val bitmap: Bitmap? = null)

private class TemplateForm(template: ImageTemplate) {
    var name by mutableStateOf(template.name)
    var groupId by mutableStateOf(template.groupId)
    var enabled by mutableStateOf(template.enabled)
    var threshold by mutableStateOf(template.threshold.toString())
    val search = BoxInput(template.search)
    val click = BoxInput(template.click)
    var pointMode by mutableStateOf(template.pointMode)
    var offsetX by mutableStateOf(template.offsetX.toString())
    var offsetY by mutableStateOf(template.offsetY.toString())
    val delay = RangeInput(template.delayMs)
    val interval = RangeInput(template.intervalMs)
    val press = RangeInput(template.pressMs)
    val count = RangeInput(template.count)
    val cooldown = RangeInput(template.cooldownMs)
    var trigger by mutableStateOf(template.trigger)
    var priority by mutableStateOf(template.priority.toString())
    var confirm by mutableStateOf(template.confirm)

    fun build(id: String): ImageTemplate = ImageTemplate(
        id = id,
        name = name.trim(),
        enabled = enabled,
        threshold = threshold.doubleOr("匹配阈值"),
        search = search.read("搜索范围"),
        click = click.read("点击范围"),
        pointMode = pointMode,
        offsetX = offsetX.intOr("偏移 X"),
        offsetY = offsetY.intOr("偏移 Y"),
        delayMs = delay.read("识别后点击延迟"),
        intervalMs = interval.read("连点间隔"),
        pressMs = press.read("按压时长"),
        count = count.read("每次点击次数"),
        cooldownMs = cooldown.read("重复触发冷却"),
        trigger = trigger,
        priority = priority.intOr("匹配优先级"),
        confirm = confirm,
        groupId = groupId,
    )
}

private class BoxInput(box: RelativeBox) {
    var left by mutableStateOf(box.left.toString())
    var top by mutableStateOf(box.top.toString())
    var right by mutableStateOf(box.right.toString())
    var bottom by mutableStateOf(box.bottom.toString())

    fun set(box: RelativeBox) {
        left = box.left.toString()
        top = box.top.toString()
        right = box.right.toString()
        bottom = box.bottom.toString()
    }

    fun read(label: String): RelativeBox = RelativeBox(
        left = left.intOr("$label 左边界"),
        top = top.intOr("$label 上边界"),
        right = right.intOr("$label 右边界"),
        bottom = bottom.intOr("$label 下边界"),
    )

    fun readOrNull(label: String): RelativeBox? = runCatching { read(label) }.getOrNull()
}

private class RangeInput(range: SampleRange) {
    var min by mutableStateOf(range.min.toString())
    var max by mutableStateOf(range.max.toString())

    fun read(label: String): SampleRange = SampleRange(min.intOr("$label 下限"), max.intOr("$label 上限"))
}

private fun String.intOr(label: String): Int = trim().toIntOrNull() ?: error("$label 须为整数")

private fun String.doubleOr(label: String): Double =
    trim().replace(',', '.').toDoubleOrNull() ?: error("$label 须为数字")

@Composable
private fun NumberField(
    label: String,
    value: String,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    decimal: Boolean = false,
    signed: Boolean = false,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(
            keyboardType = when {
                decimal -> KeyboardType.Decimal
                signed -> KeyboardType.Text
                else -> KeyboardType.Number
            }
        ),
        modifier = modifier.fillMaxWidth())
}

@Composable
private fun RangeFields(label: String, input: RangeInput, enabled: Boolean) {
    Text(label, style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NumberField("下限", input.min, enabled, modifier = Modifier.weight(1f)) { input.min = it }
        NumberField("上限", input.max, enabled, modifier = Modifier.weight(1f)) { input.max = it }
    }
}

@Composable
private fun BoxFields(label: String, input: BoxInput, enabled: Boolean, onEdited: () -> Unit = {}) {
    Text("$label（左/上/右/下，0～1000）", style = MaterialTheme.typography.labelLarge)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NumberField("左", input.left, enabled, modifier = Modifier.weight(1f)) { input.left = it; onEdited() }
        NumberField("上", input.top, enabled, modifier = Modifier.weight(1f)) { input.top = it; onEdited() }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NumberField("右", input.right, enabled, modifier = Modifier.weight(1f)) { input.right = it; onEdited() }
        NumberField("下", input.bottom, enabled, modifier = Modifier.weight(1f)) { input.bottom = it; onEdited() }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    enabled: Boolean,
    onChange: (Boolean) -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(subtitle, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = onChange)
    }
}

@Composable
private fun <T> ChoiceButton(
    label: String,
    options: List<T>,
    title: (T) -> String,
    enabled: Boolean = true,
    onSelect: (T) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled,
            modifier = Modifier.fillMaxWidth()) { Text("$label ▾") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { option ->
                DropdownMenuItem(text = { Text(title(option)) }, onClick = {
                    onSelect(option)
                    expanded = false
                })
            }
        }
    }
}
