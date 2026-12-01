package jiannlee22.funnytool

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/** Persisted by name in each group's configuration. */
enum class EndActionType(val title: String) {
    NONE("无"), HOME("返回桌面"), LOCK_SCREEN("锁屏"), FORCE_STOP("强行停止应用"), REBOOT("重启设备");

    val supported get() = this != LOCK_SCREEN || Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
    val privileged get() = this == FORCE_STOP || this == REBOOT
}

data class GroupEndAction(
    val type: EndActionType,
    val packageName: String = "",
    val allUsers: Boolean = false,
) {
    val title get() = if (type != EndActionType.FORCE_STOP) type.title
        else "${type.title} $packageName" + if (allUsers) "（所有用户）" else "（当前用户）"

    fun error(): String? = when {
        type != EndActionType.FORCE_STOP -> null
        packageName == BuildConfig.APPLICATION_ID -> "不能强行停止 FunnyTool 本身"
        !validForceStopPackage(packageName) -> "请输入有效的应用包名（例如 com.example.app）"
        else -> null
    }

    companion object { val NONE = GroupEndAction(EndActionType.NONE) }
}

private val packagePattern = Regex("[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+")
internal fun validForceStopPackage(value: String) = value.length <= 255 && packagePattern.matches(value)

internal fun JSONObject.putEndAction(action: GroupEndAction) {
    put("endAction", action.type.name)
    if (action.type == EndActionType.FORCE_STOP) {
        put("endActionPackage", action.packageName)
        put("endActionAllUsers", action.allUsers)
    }
}

internal fun JSONObject.readEndAction(allowPrivileged: Boolean): GroupEndAction {
    val type = EndActionType.valueOf(getString("endAction"))
    require(allowPrivileged || !type.privileged) { "此配置版本不支持${type.title}" }
    return if (type == EndActionType.FORCE_STOP) {
        val pkg = get("endActionPackage") as? String ?: error("结束动作的包名须为字符串")
        val all = opt("endActionAllUsers")?.let { it as? Boolean ?: error("endActionAllUsers 须为布尔值") } ?: false
        GroupEndAction(type, pkg, all).also { require(it.error() == null) { it.error().orEmpty() } }
    } else GroupEndAction(type)
}

@Composable
internal fun GroupEndActionPicker(action: GroupEndAction, onSelect: (GroupEndAction) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("结束动作")
        OutlinedButton(onClick = { expanded = true }) { Text(action.type.title + if (action.type.supported) " ▾" else "（不可用） ▾") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            EndActionType.entries.forEach { option ->
                DropdownMenuItem(enabled = option.supported,
                    text = { Text(option.title + if (option.supported) "" else "（需 Android 9+）") },
                    onClick = { expanded = false; if (option != action.type) onSelect(GroupEndAction(option)) })
            }
        }
    }
    if (action.type == EndActionType.FORCE_STOP) {
        OutlinedTextField(value = action.packageName, onValueChange = { onSelect(action.copy(packageName = it.trim())) },
            label = { Text("应用包名") }, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii),
            supportingText = { Text(action.error()?.takeIf { action.packageName.isNotEmpty() } ?: "例如 com.example.app") },
            isError = action.packageName.isNotEmpty() && action.error() != null,
            singleLine = true, modifier = Modifier.fillMaxWidth())
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = action.allUsers, onCheckedChange = { onSelect(action.copy(allUsers = it)) })
            Text("所有 Android 用户（包括同包名分身）")
        }
    }
    Text("仅在本次运行正常结束时执行。", style = MaterialTheme.typography.bodySmall)
    if (action.type.privileged) {
        Text(if (action.type == EndActionType.REBOOT) "正常结束后会重启整台设备，请先保存其他应用的工作。"
            else "未勾选时仅停止当前 Android 前台用户中的应用。部分厂商的分身或工作资料可能不受支持。",
            style = MaterialTheme.typography.bodySmall)
        Text("需在「权限确认」中授权 Shizuku；仅无障碍权限无法执行。", style = MaterialTheme.typography.bodySmall)
    }
}
