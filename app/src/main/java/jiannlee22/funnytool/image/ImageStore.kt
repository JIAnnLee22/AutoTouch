package jiannlee22.funnytool.image

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.AtomicFile
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.CheckedInputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import jiannlee22.funnytool.CONFIG_MAX_BYTES
import jiannlee22.funnytool.GroupEndAction
import jiannlee22.funnytool.putEndAction
import jiannlee22.funnytool.readEndAction
import jiannlee22.funnytool.configInt
import jiannlee22.funnytool.configLong
import jiannlee22.funnytool.copyConfigBytesTo
import jiannlee22.funnytool.openConfigInput
import jiannlee22.funnytool.openConfigOutput
import jiannlee22.funnytool.parseConfigJson
import jiannlee22.funnytool.readConfigJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

private val Context.imageDataStore by preferencesDataStore("image_click")
internal data class StoredImages(val config: ImageConfig = ImageConfig(), val ready: Boolean = false,
    val error: String? = null, val assetGeneration: String? = null, val imageRevision: Long = 0L)

private const val IMAGE_ARCHIVE_LIMIT = 256L * 1024 * 1024
private const val IMAGE_ENTRY_LIMIT = 68L * 1024 * 1024
private const val IMAGE_FORMAT = "funnytool-opencv"
private val HANDWRITTEN_TEMPLATE_ID = Regex("[A-Za-z][A-Za-z0-9_-]{0,63}")
private const val TEMPLATE_ID_HINT = "请使用以英文字母开头的 1～64 位字母、数字、下划线或连字符，或保留原 UUID"

internal class ImageStore(private val context: Context, scope: CoroutineScope) {
    private val store = context.imageDataStore
    private val key = stringPreferencesKey("config_v1")
    private val generationKey = stringPreferencesKey("asset_generation")
    private val lock = Mutex()
    private val directory = File(context.filesDir, "image_templates")
    private val imageRevision = MutableStateFlow(0L)
    // Accessed by UI and MediaProjection start on Main.
    var importing = false
        private set
    val state = combine(store.data, imageRevision) { values, revision ->
        runCatching { StoredImages(decode(values[key]), ready = true, assetGeneration = values[generationKey], imageRevision = revision) }
            .getOrElse { StoredImages(error = "图像配置读取失败，未覆盖原数据：${it.message}") }
    }.catch { emit(StoredImages(error = "图像存储读取失败：${it.message}")) }
        .stateIn(scope, SharingStarted.Eagerly, StoredImages())

    private fun isUuid(id: String): Boolean = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
    private fun isTemplateId(id: String): Boolean = HANDWRITTEN_TEMPLATE_ID.matches(id) || isUuid(id)

    private fun assetDir(generation: String?): File {
        if (generation == null) return directory
        require(isUuid(generation)) { "图像存储目录无效" }
        return File(directory, generation)
    }

    private fun file(id: String, generation: String?): File {
        require(isTemplateId(id)) { "模板编号无效：$TEMPLATE_ID_HINT" }
        return File(assetDir(generation), "$id.png")
    }

    suspend fun loadBitmap(id: String, thumbnail: Boolean = false): Bitmap = withContext(Dispatchers.IO) {
        lock.withLock { decodeBitmap(file(id, store.data.first()[generationKey]).path, thumbnail) }
    }

    private fun decodeBitmap(path: String, thumbnail: Boolean): Bitmap {
        val options = BitmapFactory.Options()
        if (thumbnail) {
            options.inJustDecodeBounds = true
            BitmapFactory.decodeFile(path, options)
            options.inSampleSize = 1
            while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 256) options.inSampleSize *= 2
            options.inJustDecodeBounds = false
        }
        return BitmapFactory.decodeFile(path, options) ?: error("模板图片不可读取")
    }

    suspend fun importBitmap(uri: Uri): Bitmap = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        require(options.outWidth >= 2 && options.outHeight >= 2) { "无法读取图片或尺寸太小" }
        options.inSampleSize = 1
        while (maxOf(options.outWidth, options.outHeight) / options.inSampleSize > 2048) options.inSampleSize *= 2
        options.inJustDecodeBounds = false
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) } ?: error("图片读取失败")
    }

    suspend fun save(template: ImageTemplate, bitmap: Bitmap? = null) = withContext(Dispatchers.IO) {
        lock.withLock {
            val values = store.data.first()
            val saved = decode(values[key])
            require(saved.groups.any { it.id == template.groupId }) { "目标图像组不存在" }
            val alreadySaved = saved.templates.any { it.id == template.id }
            require(alreadySaved || (bitmap != null && saved.templates.size < MAX_IMAGE_TEMPLATES)) { "最多保存 $MAX_IMAGE_TEMPLATES 个模板" }
            if (bitmap != null) {
                require(bitmap.width >= 2 && bitmap.height >= 2 && maxOf(bitmap.width, bitmap.height) <= 4096) { "模板尺寸须为 2～4096 像素" }
                val image = file(template.id, values[generationKey])
                image.parentFile?.mkdirs()
                val target = AtomicFile(image)
                val output = target.startWrite()
                try {
                    check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)) { "无法保存模板" }
                    target.finishWrite(output)
                } catch (error: Exception) {
                    target.failWrite(output)
                    throw error
                }
            }
            update { config ->
                val exists = config.templates.any { it.id == template.id }
                require(exists || (bitmap != null && config.templates.size < MAX_IMAGE_TEMPLATES)) { "最多保存 $MAX_IMAGE_TEMPLATES 个模板" }
                config.copy(templates = if (exists) config.templates.map { if (it.id == template.id) template else it }
                    else config.templates + template)
            }
            if (bitmap != null) imageRevision.update { it + 1 }
        }
    }

    suspend fun duplicate(template: ImageTemplate) {
        val bitmap = loadBitmap(template.id)
        try { save(template.copy(id = UUID.randomUUID().toString(), name = template.name.take(76) + " 副本"), bitmap) }
        finally { bitmap.recycle() }
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        lock.withLock {
            update { it.copy(templates = it.templates.filterNot { template -> template.id == id }) }
            file(id, store.data.first()[generationKey]).delete()
            Unit
        }
    }

    suspend fun saveOptions(options: ImageOptions) = lock.withLock { update { it.copy(options = options) } }

    suspend fun selectGroup(id: String) = lock.withLock {
        update { config ->
            require(config.groups.any { it.id == id }) { "目标图像组不存在" }
            config.copy(selectedGroupId = id)
        }
    }

    suspend fun saveGroup(group: ImageGroup) = lock.withLock {
        update { config ->
            if (config.groups.any { it.id == group.id }) {
                config.copy(groups = config.groups.map { if (it.id == group.id) group else it })
            } else config.copy(groups = config.groups + group, selectedGroupId = group.id)
        }
    }

    suspend fun deleteGroup(id: String) = lock.withLock {
        update { config ->
            require(config.groups.size > 1 && config.templates.none { it.groupId == id }) { "只能删除空组，并保留至少一组" }
            val groups = config.groups.filterNot { it.id == id }
            config.copy(groups = groups, selectedGroupId = if (config.selectedGroupId == id) groups.first().id else config.selectedGroupId)
        }
    }

    suspend fun exportTo(uri: Uri) = withContext(Dispatchers.IO) {
        lock.withLock {
            val values = store.data.first()
            val snapshot = decode(values[key])
            val json = (JSONObject(encode(snapshot)).put("format", IMAGE_FORMAT).toString(2) + "\n").toByteArray()
            val images = snapshot.templates.associateWith { file(it.id, values[generationKey]) }
            require(json.size <= CONFIG_MAX_BYTES && images.values.all { it.isFile && it.length() in 1..IMAGE_ENTRY_LIMIT } &&
                json.size + images.values.sumOf { it.length() } <= IMAGE_ARCHIVE_LIMIT) { "模板图片缺失或备份过大" }
            ZipOutputStream(context.contentResolver.openConfigOutput(uri).buffered()).use { zip ->
                zip.putNextEntry(ZipEntry("config.json"))
                zip.write(json)
                zip.closeEntry()
                for ((template, image) in images) {
                    zip.putNextEntry(ZipEntry("templates/${template.id}.png"))
                    image.inputStream().use { it.copyConfigBytesTo(zip, IMAGE_ENTRY_LIMIT) }
                    zip.closeEntry()
                }
            }
        }
    }

    suspend fun importFrom(uri: Uri) {
        check(!importing && ImageCaptureService.state.value.mode == ImageMode.IDLE) { "请先停止图像识别或截屏" }
        importing = true
        try {
            withContext(Dispatchers.IO) {
                lock.withLock {
                    val archive = File.createTempFile("opencv-import-", ".zip", context.cacheDir)
                    val generation = UUID.randomUUID().toString()
                    val staged = assetDir(generation)
                    var committed = false
                    try {
                        context.contentResolver.openConfigInput(uri).use { input ->
                            archive.outputStream().use { input.copyConfigBytesTo(it, IMAGE_ARCHIVE_LIMIT + 2 * CONFIG_MAX_BYTES) }
                        }
                        check(staged.mkdirs()) { "无法创建图像暂存目录" }
                        val config = ZipFile(archive).use { readArchive(it, staged) }
                        val oldGeneration = store.data.first()[generationKey]
                        // Only publish the new paths after every asset is complete. Cancellation cannot
                        // delete files after DataStore has committed their generation pointer.
                        withContext(NonCancellable) {
                            store.edit { values ->
                                values[key] = encode(config)
                                values[generationKey] = generation
                            }
                            committed = true
                            runCatching {
                                if (oldGeneration != null) assetDir(oldGeneration).deleteRecursively()
                                else directory.listFiles()?.filter {
                                    it.isFile && it.name.endsWith(".png") && isTemplateId(it.name.removeSuffix(".png"))
                                }?.forEach { it.delete() }
                            }
                        }
                    } finally {
                        archive.delete()
                        if (!committed) staged.deleteRecursively()
                    }
                    state.first { it.assetGeneration == generation || it.error != null }
                }
            }
            ImageCaptureService.clearPreview()
        } finally { importing = false }
    }

    private suspend fun readArchive(zip: ZipFile, staged: File): ImageConfig {
        val entries = zip.entries().asSequence().take(MAX_IMAGE_TEMPLATES + 3).toList()
        require(entries.size <= MAX_IMAGE_TEMPLATES + 2) { "图像配置 ZIP 条目过多" }
        val files = entries.filterNot { it.name == "templates/" && it.isDirectory }
        val byName = files.associateBy { it.name }
        require(files.size == byName.size && entries.count { it.name == "templates/" } <= 1) { "ZIP 条目重复" }
        val manifest = byName["config.json"] ?: error("ZIP 根目录缺少 config.json")
        require(manifest.size in 1..CONFIG_MAX_BYTES) { "config.json 过大或为空" }
        val raw = CheckedInputStream(zip.getInputStream(manifest), CRC32()).use { input ->
            val text = input.readConfigJson()
            require(input.checksum.value == manifest.crc) { "config.json 校验失败" }
            text
        }
        val root = parseConfigJson(raw)
        require(root.getString("format") == IMAGE_FORMAT) { "请选择图像识别导出的 ZIP" }
        val config = decodeRoot(root, importingFile = true)
        val expected = config.templates.associateBy { "templates/${it.id}.png" }
        require(byName.keys == expected.keys + "config.json") { "模板图片缺失，或 ZIP 包含多余文件；请检查文件名和目录" }
        var remaining = IMAGE_ARCHIVE_LIMIT - manifest.size
        for ((path, template) in expected) {
            val entry = byName.getValue(path)
            require(!entry.isDirectory && entry.size in 1..minOf(remaining, IMAGE_ENTRY_LIMIT)) { "${template.name}：图片过大或无效" }
            val target = File(staged, "${template.id}.png")
            CheckedInputStream(zip.getInputStream(entry), CRC32()).use { input ->
                val copied = FileOutputStream(target).use { output ->
                    input.copyConfigBytesTo(output, minOf(remaining, IMAGE_ENTRY_LIMIT)).also { output.fd.sync() }
                }
                require(copied == entry.size && input.checksum.value == entry.crc) { "${template.name}：图片校验失败" }
                remaining -= copied
            }
            validatePng(target, template.name)
        }
        return config
    }

    private fun validatePng(file: File, name: String) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        require(bounds.outMimeType == "image/png" && bounds.outWidth in 2..4096 && bounds.outHeight in 2..4096) {
            "$name：模板须为 2～4096 像素的 PNG"
        }
        val decoded = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = 4 })
        requireNotNull(decoded) { "$name：模板图片无法解码" }.recycle()
    }

    private suspend fun update(transform: (ImageConfig) -> ImageConfig) {
        store.edit { values -> values[key] = encode(transform(decode(values[key]))) }
    }

    private fun encode(config: ImageConfig) = JSONObject().apply {
        put("version", 5)
        put("selectedGroupId", config.selectedGroupId)
        put("groups", JSONArray().apply { config.groups.forEach { group -> put(JSONObject().apply {
            put("id", group.id); put("name", group.name); put("stopAfterMs", group.stopAfterMs)
            putEndAction(group.endAction)
            group.scanIntervalMs?.let { put("scanIntervalMs", it) }
        }) } })
        val o = config.options
        put("options", JSONObject().apply {
            put("captureMs", o.captureMs); put("recognitionMs", o.recognitionMs); put("search", o.search.json())
            put("color", o.color); put("multiScale", o.multiScale); put("continuous", o.continuous)
            put("background", o.background); put("logging", o.logging)
            put("captureMode", o.captureMode.name); put("computeBackend", o.computeBackend.name)
        })
        put("templates", JSONArray().apply { config.templates.forEach { t -> put(JSONObject().apply {
            put("id", t.id); put("name", t.name); put("enabled", t.enabled); put("threshold", t.threshold)
            put("groupId", t.groupId)
            put("search", t.search.json()); put("click", t.click.json()); put("point", t.pointMode.name)
            put("offsetX", t.offsetX); put("offsetY", t.offsetY)
            put("delay", t.delayMs.json()); put("interval", t.intervalMs.json()); put("press", t.pressMs.json())
            put("count", t.count.json()); put("cooldown", t.cooldownMs.json()); put("trigger", t.trigger.name)
            put("priority", t.priority); put("confirm", t.confirm)
        }) } })
    }.toString()

    private fun decode(raw: String?): ImageConfig {
        if (raw == null) return ImageConfig()
        return decodeRoot(JSONObject(raw))
    }

    private fun decodeRoot(root: JSONObject, importingFile: Boolean = false): ImageConfig {
        fun JSONObject.int(name: String) = if (importingFile) configInt(name) else getInt(name)
        val version = if (root.has("version")) root.int("version") else 1
        require(version in 1..5) { "不支持的图像配置版本：$version" }
        val groups = if (version == 1) ImageConfig().groups else root.getJSONArray("groups").let { array ->
            List(array.length()) { index ->
                val group = array.getJSONObject(index)
                ImageGroup(group.getString("id"), group.getString("name"),
                    if (importingFile) group.configLong("stopAfterMs") else group.getLong("stopAfterMs"),
                    if (version < 3) GroupEndAction.NONE else group.readEndAction(allowPrivileged = version >= 4),
                    scanIntervalMs = if (version >= 4 && group.has("scanIntervalMs")) group.int("scanIntervalMs") else null)
            }
        }
        val groupIds = groups.map { it.id }.toSet()
        val selectedId = if (version == 1) DEFAULT_IMAGE_GROUP_ID else root.getString("selectedGroupId")
        require(selectedId in groupIds && groupIds.size == groups.size && groupIds.none { it.isBlank() }) { "图像分组或选定组无效" }
        val o = root.getJSONObject("options")
        val captureMode = if (version >= 5 && o.has("captureMode")) CaptureMode.valueOf(o.getString("captureMode"))
        else CaptureMode.AUTO_FREQUENCY
        val computeBackend = if (version >= 5 && o.has("computeBackend")) ComputeBackend.valueOf(o.getString("computeBackend"))
        else ComputeBackend.AUTO
        val options = ImageOptions(o.int("captureMs"), o.int("recognitionMs"), o.box("search", importingFile),
            o.getBoolean("color"), o.getBoolean("multiScale"), o.getBoolean("continuous"), o.getBoolean("background"), o.getBoolean("logging"),
            captureMode = captureMode, computeBackend = computeBackend)
        val templates = root.getJSONArray("templates")
        require(templates.length() <= MAX_IMAGE_TEMPLATES)
        val items = List(templates.length()) { index ->
            val t = templates.getJSONObject(index)
            val id = t.opt("id") as? String
            require(id != null && isTemplateId(id)) { "第 ${index + 1} 个模板的 id 无效：$TEMPLATE_ID_HINT" }
            ImageTemplate(id, t.getString("name"), t.getBoolean("enabled"), t.getDouble("threshold"), t.box("search", importingFile),
                t.box("click", importingFile), PointMode.valueOf(t.getString("point")), t.int("offsetX"), t.int("offsetY"),
                t.range("delay", importingFile), t.range("interval", importingFile), t.range("press", importingFile),
                t.range("count", importingFile), t.range("cooldown", importingFile),
                ImageTrigger.valueOf(t.getString("trigger")), t.int("priority"), t.getBoolean("confirm"),
                if (version == 1) DEFAULT_IMAGE_GROUP_ID else t.getString("groupId").also {
                    require(it in groupIds) { "模板所属图像组不存在" }
                })
        }
        require(items.map { it.id.lowercase() }.toSet().size == items.size) { "模板编号重复（不区分大小写）" }
        return ImageConfig(options, items, groups, selectedId)
    }

    private fun RelativeBox.json() = JSONArray(listOf(left, top, right, bottom))
    private fun SampleRange.json() = JSONArray(listOf(min, max))
    private fun JSONObject.box(key: String, strict: Boolean) = getJSONArray(key).run {
        fun n(index: Int) = if (strict) configInt(index) else getInt(index)
        if (strict) require(length() == 4) { "$key 须包含 4 个整数" }
        RelativeBox(n(0), n(1), n(2), n(3))
    }
    private fun JSONObject.range(key: String, strict: Boolean) = getJSONArray(key).run {
        fun n(index: Int) = if (strict) configInt(index) else getInt(index)
        if (strict) require(length() == 2) { "$key 须包含 2 个整数" }
        SampleRange(n(0), n(1))
    }
}
