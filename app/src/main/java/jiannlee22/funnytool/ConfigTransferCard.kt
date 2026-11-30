package jiannlee22.funnytool

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp

internal data class ConfigTransferState(val busy: Boolean = false, val message: String? = null, val failed: Boolean = false)

internal data class ConfigFileActions(val open: () -> Unit, val create: () -> Unit)

@Composable
internal fun configFileActions(image: Boolean, canImport: Boolean, onTransfer: (Uri, Boolean) -> Unit): ConfigFileActions {
    val mime = if (image) "application/zip" else "application/json"
    val name = if (image) "funnytool-opencv.zip" else "funnytool-timed.json"
    var selectedUri by rememberSaveable { mutableStateOf<String?>(null) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        selectedUri = uri?.toString()
    }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(mime)) { uri ->
        if (uri != null) onTransfer(uri, false)
    }
    selectedUri?.let { source ->
        AlertDialog(onDismissRequest = { selectedUri = null }, title = { Text("覆盖现有${if (image) " OpenCV" else "串行计时"}配置？") },
            text = { Text(if (image) "文件校验通过后将替换所有图像组、参数和模板图片，不影响串行计时。建议先导出备份。"
                else "文件校验通过后将替换所有串行组和区域，不影响 OpenCV。建议先导出备份。") },
            confirmButton = {
                TextButton(enabled = canImport, onClick = {
                    selectedUri = null
                    onTransfer(Uri.parse(source), true)
                }) { Text("确认导入") }
            }, dismissButton = { TextButton(onClick = { selectedUri = null }) { Text("取消") } })
    }
    return ConfigFileActions({ open.launch(arrayOf("*/*")) }, { create.launch(name) })
}

@Composable
internal fun ConfigTransferCard(image: Boolean, state: ConfigTransferState, canImport: Boolean, canExport: Boolean,
    actions: ConfigFileActions) {
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("配置导入 / 导出", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(if (image) "ZIP 包含全部图像组、识别参数和模板图片。可在电脑上解压后编辑 config.json。"
                else "JSON 包含全部串行组和区域参数，可直接在电脑上编辑。", style = MaterialTheme.typography.bodySmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = actions.open, enabled = canImport && !state.busy,
                    modifier = Modifier.weight(1f)) { Text("导入配置") }
                OutlinedButton(onClick = actions.create, enabled = canExport && !state.busy,
                    modifier = Modifier.weight(1f)) { Text("导出配置") }
            }
            if (state.busy) Text("正在处理配置文件…", style = MaterialTheme.typography.bodySmall)
            if (!canImport && !state.busy) Text("停止当前模式后可导入。", style = MaterialTheme.typography.bodySmall)
            state.message?.let {
                Text(it, style = MaterialTheme.typography.bodySmall,
                    color = if (state.failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            }
        }
    }
}
