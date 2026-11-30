package jiannlee22.funnytool

import android.os.Build
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.unit.dp

/** Persisted by name in each group's configuration. */
enum class GroupEndAction(val title: String) {
    NONE("无"), HOME("返回桌面"), LOCK_SCREEN("锁屏");

    val supported get() = this != LOCK_SCREEN || Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
}

@Composable
internal fun GroupEndActionPicker(action: GroupEndAction, onSelect: (GroupEndAction) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text("结束动作")
        OutlinedButton(onClick = { expanded = true }) { Text(action.title + if (action.supported) " ▾" else "（不可用） ▾") }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            GroupEndAction.entries.forEach { option ->
                DropdownMenuItem(enabled = option.supported,
                    text = { Text(option.title + if (option.supported) "" else "（需 Android 9+）") },
                    onClick = { expanded = false; onSelect(option) })
            }
        }
    }
    Text("只在本次运行正常结束时执行。返回桌面或锁屏会改变整台设备的状态。",
        style = MaterialTheme.typography.bodySmall)
}
