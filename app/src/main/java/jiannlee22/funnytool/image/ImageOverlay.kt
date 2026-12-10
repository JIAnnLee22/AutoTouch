package jiannlee22.funnytool.image

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import jiannlee22.funnytool.CollapsedToolbarCapsule
import jiannlee22.funnytool.CompactToolbarChip
import jiannlee22.funnytool.OverlayStatusDot

private fun formatCountdown(ms: Long): String {
    if (ms < 10_000L) return "${"%.1f".format(ms / 1000.0)}s"
    val totalSeconds = (ms + 999L) / 1000L
    return if (totalSeconds < 60L) "${totalSeconds}s" else "%d:%02d".format(totalSeconds / 60L, totalSeconds % 60L)
}

@Composable
internal fun ImageOverlayToolbar(
    initialCollapsed: Boolean = false,
    onCollapsedChange: (Boolean) -> Unit = {},
    move: (Float, Float) -> Unit,
    onMoveEnd: () -> Unit = {},
    onSnapEdge: () -> Unit = {},
    start: () -> Unit,
    capture: () -> Unit,
    crop: () -> Unit,
    close: () -> Unit,
) {
    val runtime by ImageCaptureService.state.collectAsStateWithLifecycle()
    var collapsed by remember(initialCollapsed) { mutableStateOf(initialCollapsed) }
    val latestMove by rememberUpdatedState(move)
    val latestOnMoveEnd by rememberUpdatedState(onMoveEnd)
    val latestOnCollapsedChange by rememberUpdatedState(onCollapsedChange)
    val latestOnSnapEdge by rememberUpdatedState(onSnapEdge)
    val dotColor = when (runtime.mode) {
        ImageMode.RUNNING -> Color(0xFF5BE6BC)
        ImageMode.PAUSED -> Color(0xFFFFD166)
        ImageMode.STARTING, ImageMode.PREVIEW -> Color(0xFF7CC6FE)
        ImageMode.IDLE -> Color(0xFFAFBAC8)
    }
    val drag = Modifier.pointerInput(Unit) {
        detectDragGestures(
            onDragEnd = { latestOnMoveEnd() },
            onDragCancel = { latestOnMoveEnd() },
        ) { change, amount ->
            change.consume()
            latestMove(amount.x, amount.y)
        }
    }
    if (collapsed) {
        val capsuleLabel = when {
            runtime.remainingMs != null -> "图 ${formatCountdown(runtime.remainingMs!!)}"
            runtime.mode == ImageMode.RUNNING || runtime.mode == ImageMode.PAUSED -> "图 · ${runtime.clicks}"
            else -> "图像"
        }
        CollapsedToolbarCapsule(
            dotColor = dotColor,
            label = capsuleLabel,
            contentDesc = "展开图像悬浮窗",
            dragModifier = drag,
            onExpand = {
                collapsed = false
                latestOnCollapsedChange(false)
            },
        )
    } else {
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f),
            contentColor = MaterialTheme.colorScheme.onSurface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
            shadowElevation = 6.dp,
            modifier = Modifier.sizeIn(maxWidth = 228.dp),
        ) {
            Column(
                drag.padding(horizontal = 9.dp, vertical = 7.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                val status = when (runtime.mode) {
                    ImageMode.IDLE -> "待机"
                    ImageMode.STARTING -> "启动中"
                    ImageMode.RUNNING -> "运行中"
                    ImageMode.PAUSED -> "已暂停"
                    ImageMode.PREVIEW -> "取样中"
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    OverlayStatusDot(dotColor)
                    Text(
                        "图像 · $status",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    runtime.remainingMs?.let { left ->
                        Surface(
                            shape = RoundedCornerShape(6.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                        ) {
                            Text(
                                formatCountdown(left),
                                modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                        }
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        "⇤",
                        modifier = Modifier
                            .clickable { latestOnSnapEdge() }
                            .padding(horizontal = 5.dp, vertical = 3.dp)
                            .semantics { contentDescription = "贴边停靠" },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        "▾",
                        modifier = Modifier
                            .clickable {
                                collapsed = true
                                latestOnCollapsedChange(true)
                            }
                            .padding(horizontal = 6.dp, vertical = 3.dp)
                            .semantics { contentDescription = "折叠图像悬浮窗" },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    runtime.message,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (runtime.captureProvider != null || runtime.clicks > 0) {
                    val info = buildString {
                        runtime.captureProvider?.let { append(it) }
                        if (!runtime.computeBackend.isNullOrBlank()) {
                            if (isNotEmpty()) append(" · ")
                            append(runtime.computeBackend)
                        }
                        if (runtime.clicks > 0) {
                            if (isNotEmpty()) append(" · ")
                            append("已点 ${runtime.clicks}")
                        }
                    }
                    Text(
                        info,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    when (runtime.mode) {
                        ImageMode.IDLE -> CompactToolbarChip("开始", primary = true, onClick = start)
                        ImageMode.RUNNING -> CompactToolbarChip("暂停", primary = true, onClick = ImageCaptureService::pause)
                        ImageMode.PAUSED -> CompactToolbarChip("恢复", primary = true, onClick = ImageCaptureService::resume)
                        else -> Unit
                    }
                    if (runtime.mode != ImageMode.IDLE) CompactToolbarChip("停止", onClick = ImageCaptureService::stop)
                    CompactToolbarChip("关闭", onClick = close)
                }
                if (runtime.mode == ImageMode.IDLE) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CompactToolbarChip("＋ 新增模板", onClick = capture)
                    if (runtime.preview?.purpose == ImagePurpose.CROP) {
                        CompactToolbarChip("框选保存", primary = true, onClick = crop)
                    }
                }
            }
        }
    }
}

@Composable
internal fun ImageOverlayCrop(
    preview: ImagePreview,
    groupName: String,
    message: String?,
    saving: Boolean,
    retake: () -> Unit,
    close: () -> Unit,
    save: (Bitmap) -> Unit,
) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("框选图像模板", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text("目标组：$groupName", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CompactToolbarChip("重拍", enabled = !saving, onClick = retake)
                    CompactToolbarChip("关闭", enabled = !saving, onClick = close)
                }
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val imageWidth = (maxHeight - 160.dp).coerceAtLeast(48.dp) *
                    (preview.bitmap.width.toFloat() / preview.bitmap.height)
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
                    CropPanel(
                        preview.bitmap,
                        locked = saving,
                        onUseCrop = save,
                        actionLabel = "保存到当前图像组",
                        numericFields = false,
                        previewModifier = Modifier.widthIn(max = imageWidth),
                    )
                }
            }
        }
    }
}
