package jiannlee22.funnytool.image

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.safeDrawing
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import android.graphics.Bitmap
import jiannlee22.funnytool.CompactToolbarChip

@Composable
internal fun ImageOverlayToolbar(move: (Float, Float) -> Unit, start: () -> Unit, capture: () -> Unit,
    crop: () -> Unit, close: () -> Unit) {
    val runtime by ImageCaptureService.state.collectAsStateWithLifecycle()
    var collapsed by remember { mutableStateOf(false) }
    Surface(shape = RoundedCornerShape(12.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shadowElevation = 6.dp) {
        Column(Modifier.pointerInput(Unit) {
            detectDragGestures { change, amount -> change.consume(); move(amount.x, amount.y) }
        }.padding(8.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            val status = when (runtime.mode) {
                ImageMode.IDLE -> "待机"
                ImageMode.STARTING -> "启动中"
                ImageMode.RUNNING -> "运行中"
                ImageMode.PAUSED -> "已暂停"
                ImageMode.PREVIEW -> "取样中"
            }
            Text("图像识别 · $status ${if (collapsed) "▸" else "▾"}",
                Modifier.clickable { collapsed = !collapsed }.padding(4.dp), style = MaterialTheme.typography.labelMedium)
            if (!collapsed) {
                val message = runtime.remainingMs?.let { "剩余 $it ms" } ?: runtime.message
                Text(message, Modifier.widthIn(max = 222.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                    style = MaterialTheme.typography.labelSmall)
                runtime.captureProvider?.let { provider ->
                    Text("$provider · ${runtime.computeBackend.orEmpty()}", Modifier.widthIn(max = 222.dp),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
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
                    if (runtime.preview?.purpose == ImagePurpose.CROP) CompactToolbarChip("框选保存", primary = true, onClick = crop)
                }
            }
        }
    }
}

@Composable
internal fun ImageOverlayCrop(preview: ImagePreview, message: String?, saving: Boolean, close: () -> Unit,
    save: (Bitmap) -> Unit) {
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing).padding(16.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("框选图像模板", style = MaterialTheme.typography.titleMedium)
                CompactToolbarChip("关闭", enabled = !saving, onClick = close)
            }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                val imageWidth = (maxHeight - 120.dp).coerceAtLeast(48.dp) *
                    (preview.bitmap.width.toFloat() / preview.bitmap.height)
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                    message?.let { Text(it, color = MaterialTheme.colorScheme.primary) }
                    CropPanel(preview.bitmap, locked = saving, onUseCrop = save, actionLabel = "保存到当前图像组",
                        numericFields = false, previewModifier = Modifier.widthIn(max = imageWidth))
                }
            }
        }
    }
}
