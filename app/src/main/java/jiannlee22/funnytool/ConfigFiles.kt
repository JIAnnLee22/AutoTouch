package jiannlee22.funnytool

import android.content.ContentResolver
import android.net.Uri
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener

internal const val CONFIG_MAX_BYTES = 4L * 1024 * 1024

internal suspend fun InputStream.copyConfigBytesTo(target: OutputStream, maxBytes: Long): Long {
    var total = 0L
    val buffer = ByteArray(32 * 1024)
    while (true) {
        currentCoroutineContext().ensureActive()
        val count = read(buffer)
        if (count < 0) return total
        total += count
        require(total <= maxBytes) { "配置文件或条目过大" }
        target.write(buffer, 0, count)
    }
}

internal suspend fun InputStream.readConfigJson(): String = ByteArrayOutputStream().also {
    copyConfigBytesTo(it, CONFIG_MAX_BYTES)
}.toString(Charsets.UTF_8.name()).removePrefix("\uFEFF")

internal fun ContentResolver.openConfigInput(uri: Uri): InputStream =
    openInputStream(uri) ?: error("无法打开所选文件")

internal fun ContentResolver.openConfigOutput(uri: Uri): OutputStream =
    openOutputStream(uri, "wt") ?: error("无法写入所选文件")

internal fun parseConfigJson(raw: String): JSONObject {
    val source = JSONTokener(raw)
    val result = source.nextValue()
    require(result is JSONObject && source.nextClean() == '\u0000') { "配置必须为一个 JSON 对象" }
    return result
}

private fun integer(value: Any, label: String): Long = when (value) {
    is Int -> value.toLong()
    is Long -> value
    else -> error("$label 必须是整数")
}

internal fun JSONObject.configLong(name: String): Long = integer(get(name), name)
internal fun JSONObject.configInt(name: String): Int = configLong(name).checkedInt(name)
internal fun JSONArray.configInt(index: Int): Int = integer(get(index), "数组第 ${index + 1} 项").checkedInt("数组值")
private fun Long.checkedInt(name: String): Int {
    require(this in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong()) { "$name 超出整数范围" }
    return toInt()
}
