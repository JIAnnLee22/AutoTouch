package jiannlee22.funnytool

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException

private val Context.settingsDataStore by preferencesDataStore("regions")
private const val TIMED_REGION_IMPORT_LIMIT = 1024

class FunnyToolApp : Application() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val store by lazy { SettingsStore(this, scope) }
    internal val images by lazy { jiannlee22.funnytool.image.ImageStore(this, scope) }
}

data class StoredSettings(
    val config: AppConfig = AppConfig(),
    val loaded: Boolean = false,
    val error: String? = null,
)

class SettingsStore(private val context: Context, scope: CoroutineScope) {
    // All callers that acquire this gate and the service's start/edit callbacks run on Main.
    internal var importing = false
        private set
    private val dataStore = context.settingsDataStore
    // This key is deliberately stable across schema versions.
    private val key = stringPreferencesKey("config_json_v1")
    private val themeKey = booleanPreferencesKey("dark_theme")
    val darkTheme = dataStore.data.map { it[themeKey] ?: true }
        .catch { if (it is IOException) emit(true) else throw it }
        .stateIn(scope, SharingStarted.Eagerly, true)

    suspend fun setDarkTheme(enabled: Boolean) {
        dataStore.edit { it[themeKey] = enabled }
    }

    val state = dataStore.data.map { preferences ->
        runCatching { decode(preferences[key]) }
            .fold({ StoredSettings(it, loaded = true) }, {
                StoredSettings(loaded = true, error = "配置无法读取，未覆盖原数据：${it.message}")
            })
    }.catch { emit(StoredSettings(loaded = true, error = "存储读取失败：${it.message}")) }
        .stateIn(scope, SharingStarted.Eagerly, StoredSettings())

    suspend fun update(transform: (AppConfig) -> AppConfig) {
        val committed = dataStore.edit { preferences ->
            val config = transform(decode(preferences[key]))
            require(config.error() == null) { config.error().orEmpty() }
            preferences[key] = encode(config)
        }
        val config = decode(committed[key])
        state.first { it.loaded && it.config == config }
    }

    internal suspend fun exportTo(uri: Uri) = withContext(Dispatchers.IO) {
        val snapshot = decode(dataStore.data.first()[key])
        val bytes = (JSONObject(encode(snapshot)).put("format", "funnytool-timed").toString(2) + "\n").toByteArray()
        require(bytes.size <= CONFIG_MAX_BYTES && snapshot.groups.all { it.regions.size <= TIMED_REGION_IMPORT_LIMIT }) { "串行计时配置过大" }
        context.contentResolver.openConfigOutput(uri).use { it.write(bytes) }
    }

    internal suspend fun importFrom(uri: Uri) {
        check(!importing && TapAccessibilityService.state.value.mode == RunMode.IDLE &&
            TapAccessibilityService.instance?.isBusy != true) { "请先停止串行计时并等待手势结束" }
        importing = true
        try {
            val imported = withContext(Dispatchers.IO) {
                val root = parseConfigJson(context.contentResolver.openConfigInput(uri).use { it.readConfigJson() })
                require(root.getString("format") == "funnytool-timed") { "请选择串行计时导出的 JSON" }
                decodeRoot(root, importingFile = true)
            }
            dataStore.edit { it[key] = encode(imported) }
            state.first { it.loaded && it.config == imported }
            TapAccessibilityService.resetProgress()
        } finally { importing = false }
    }

    private fun encode(config: AppConfig): String = JSONObject().apply {
        put("version", 6)
        put("selectedGroupId", config.selectedGroupId)
        put("groups", JSONArray().apply {
            config.groups.forEach { group -> put(JSONObject().apply {
                put("id", group.id); put("name", group.name); putEndAction(group.endAction)
                group.screen?.let { s ->
                    put("screen", JSONArray(listOf(s.widthPx, s.heightPx, s.leftPx, s.topPx, s.rightPx, s.bottomPx)))
                }
                put("regions", JSONArray().apply {
                    group.regions.forEach { r -> put(JSONObject().apply {
                        put("id", r.id); put("name", r.name)
                        put("centerX", r.centerX.toDouble()); put("centerY", r.centerY.toDouble())
                        put("radiusPx", r.radiusPx.toDouble()); put("enabled", r.enabled)
                        put("baseDelayMs", r.timing.baseDelayMs)
                        put("randomDelayMinMs", r.timing.randomDelayMinMs)
                        put("randomDelayMaxMs", r.timing.randomDelayMaxMs)
                        r.sourceRegionId?.let { put("sourceRegionId", it) }
                        put("repeatPolicy", r.repeatPolicy.name)
                        put("pressDurationMinMs", r.pressDurationMinMs)
                        put("pressDurationMaxMs", r.pressDurationMaxMs)
                        put("clicksPerTrigger", r.clicksPerTrigger)
                        put("clickIntervalMinMs", r.clickIntervalMinMs)
                        put("clickIntervalMaxMs", r.clickIntervalMaxMs)
                    }) }
                })
            }) }
        })
    }.toString()

    private fun decodeGroup(root: JSONObject, version: Int, importingFile: Boolean): RegionGroup {
        fun JSONObject.number(name: String): Long = if (importingFile) configLong(name) else getLong(name)
        val screen = root.optJSONArray("screen")?.let {
            fun n(i: Int): Int = if (importingFile) it.configInt(i) else it.getInt(i)
            if (importingFile) require(it.length() == 6) { "屏幕范围须包含 6 个整数" }
            ScreenSpace(n(0), n(1), n(2), n(3), n(4), n(5))
        }
        val array = root.getJSONArray("regions")
        if (importingFile) require(array.length() <= TIMED_REGION_IMPORT_LIMIT) { "单组最多可导入 1024 个区域" }
        val regions = List(array.length()) { index ->
            val r = array.getJSONObject(index)
            ClickRegion(
                id = r.getString("id"), name = r.getString("name"),
                centerX = r.getDouble("centerX").toFloat(), centerY = r.getDouble("centerY").toFloat(),
                radiusPx = r.getDouble("radiusPx").toFloat(), enabled = r.getBoolean("enabled"),
                timing = TimingRule(r.number("baseDelayMs"), r.number("randomDelayMinMs"), r.number("randomDelayMaxMs")),
                sourceRegionId = if (r.has("sourceRegionId")) r.getString("sourceRegionId") else null,
                repeatPolicy = RepeatPolicy.valueOf(r.getString("repeatPolicy")),
                pressDurationMinMs = r.number(if (version == 1) "pressDurationMs" else "pressDurationMinMs"),
                pressDurationMaxMs = r.number(if (version == 1) "pressDurationMs" else "pressDurationMaxMs"),
                clicksPerTrigger = if (version < 4) 1 else r.number("clicksPerTrigger"),
                clickIntervalMinMs = if (version < 4) 100 else r.number("clickIntervalMinMs"),
                clickIntervalMaxMs = if (version < 4) 100 else r.number("clickIntervalMaxMs"),
            )
        }
        return RegionGroup(
            id = if (version < 3) DEFAULT_GROUP_ID else root.getString("id"),
            name = if (version < 3) "默认组" else root.getString("name"),
            regions = regions, screen = screen,
            endAction = if (version < 5) GroupEndAction.NONE else root.readEndAction(allowPrivileged = version >= 6),
        )
    }

    private fun decode(raw: String?): AppConfig {
        if (raw == null) return AppConfig()
        return decodeRoot(JSONObject(raw))
    }

    private fun decodeRoot(root: JSONObject, importingFile: Boolean = false): AppConfig {
        val version = if (importingFile) root.configInt("version") else root.getInt("version")
        require(version in 1..6) { "不支持的配置版本" }
        val config = if (version < 3) AppConfig(groups = listOf(decodeGroup(root, version, importingFile))) else {
            val groups = root.getJSONArray("groups")
            AppConfig(List(groups.length()) { decodeGroup(groups.getJSONObject(it), version, importingFile) }, root.getString("selectedGroupId"))
        }
        return config.also { require(it.error() == null) { it.error().orEmpty() } }
    }
}
