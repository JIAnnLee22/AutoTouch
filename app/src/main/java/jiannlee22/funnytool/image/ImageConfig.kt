package jiannlee22.funnytool.image

import java.util.UUID
import jiannlee22.funnytool.GroupEndAction
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.random.Random

internal data class PixelBox(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width get() = right - left
    val height get() = bottom - top
    val centerX get() = (left + right) / 2f
    val centerY get() = (top + bottom) / 2f
    fun intersect(other: PixelBox): PixelBox? = PixelBox(maxOf(left, other.left), maxOf(top, other.top),
        minOf(right, other.right), minOf(bottom, other.bottom)).takeIf { it.width > 0 && it.height > 0 }
    fun union(other: PixelBox): PixelBox = PixelBox(minOf(left, other.left), minOf(top, other.top),
        maxOf(right, other.right), maxOf(bottom, other.bottom))
    fun contains(x: Float, y: Float) = x >= left && x < right && y >= top && y < bottom
}

/** Normalized edges, in units of 1/1000, so regions survive display resizing. */
internal data class RelativeBox(val left: Int = 0, val top: Int = 0, val right: Int = 1000, val bottom: Int = 1000) {
    init { require(left in 0 until right && top in 0 until bottom && right <= 1000 && bottom <= 1000) { "区域需满足 0 ≤ 左/上 < 右/下 ≤ 1000" } }
    fun map(box: PixelBox) = PixelBox(
        box.left + floor(left * box.width / 1000.0).toInt(), box.top + floor(top * box.height / 1000.0).toInt(),
        box.left + ceil(right * box.width / 1000.0).toInt(), box.top + ceil(bottom * box.height / 1000.0).toInt(),
    )
}

internal data class SampleRange(val min: Int, val max: Int = min) {
    fun requireWithin(low: Int, high: Int) { require(min in low..max && max <= high) { "范围须在 $low～$high 内且最小值不大于最大值" } }
    fun sample(random: Random = Random.Default) = random.nextInt(min, max + 1)
}

internal enum class ImageTrigger(val title: String) { APPEAR("出现时触发"), REPEAT("持续存在重复触发"), ONCE("仅触发一次") }
internal enum class PointMode(val title: String) {
    CENTER("中心点"), RANDOM("图案内随机"), NEAR("中心附近随机"), AREA("指定区域内随机"), OFFSET("固定偏移")
}

internal data class ImageTemplate(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "新模板",
    val enabled: Boolean = true,
    val threshold: Double = 0.90,
    val search: RelativeBox = RelativeBox(),
    val click: RelativeBox = RelativeBox(),
    val pointMode: PointMode = PointMode.CENTER,
    val offsetX: Int = 0,
    val offsetY: Int = 0,
    val delayMs: SampleRange = SampleRange(0),
    val intervalMs: SampleRange = SampleRange(200),
    val pressMs: SampleRange = SampleRange(50),
    val count: SampleRange = SampleRange(1),
    val cooldownMs: SampleRange = SampleRange(1000),
    val trigger: ImageTrigger = ImageTrigger.APPEAR,
    val priority: Int = 0,
    val confirm: Boolean = true,
    val groupId: String = DEFAULT_IMAGE_GROUP_ID,
) {
    init {
        require(name.isNotBlank() && name.length <= 80) { "名称须为 1～80 个字符" }
        require(threshold in 0.0..1.0) { "匹配阈值须在 0～1 之间" }
        require(offsetX in -500..500 && offsetY in -500..500) { "中心偏移量须在 -500～500 之间" }
        require(priority in -1000..1000) { "优先级须在 -1000～1000 之间" }
        delayMs.requireWithin(0, 600_000)
        intervalMs.requireWithin(0, 60_000)
        pressMs.requireWithin(1, 200)
        count.requireWithin(1, 100)
        cooldownMs.requireWithin(0, 600_000)
    }

    fun point(box: PixelBox, safe: PixelBox, random: Random = Random.Default): Pair<Float, Float>? {
        var allowed = click.map(box).intersect(safe) ?: return null
        return when (pointMode) {
            PointMode.CENTER, PointMode.OFFSET -> {
                val x = box.centerX + if (pointMode == PointMode.OFFSET) box.width * offsetX / 1000f else 0f
                val y = box.centerY + if (pointMode == PointMode.OFFSET) box.height * offsetY / 1000f else 0f
                if (allowed.contains(x, y)) x to y else null
            }
            else -> {
                if (pointMode == PointMode.NEAR) {
                    allowed = allowed.intersect(RelativeBox(400, 400, 600, 600).map(box)) ?: return null
                }
                random.nextInt(allowed.left, allowed.right).toFloat() to random.nextInt(allowed.top, allowed.bottom).toFloat()
            }
        }
    }
}

internal enum class CaptureMode(val title: String) {
    AUTO_FREQUENCY("自动（按频率择优+回退）"),
    PERFORMANCE_FIRST("性能优先（自动回退）"),
    MEDIA_PROJECTION("仅 MediaProjection 录屏"),
    ACCESSIBILITY("仅无障碍截图（API 30+）"),
    SHIZUKU("仅 Shizuku 截屏"),
}

internal enum class ComputeBackend(val title: String) {
    AUTO("自动（优先 GPU，不支持回退 CPU）"),
    GPU("GPU 加速（OpenGL ES 3.1）"),
    CPU("CPU 深度优化"),
}

internal data class ImageOptions(
    val captureMs: Int = 200,
    val recognitionMs: Int = 500,
    val search: RelativeBox = RelativeBox(),
    val color: Boolean = false,
    val multiScale: Boolean = false,
    val continuous: Boolean = true,
    val background: Boolean = true,
    val logging: Boolean = true,
    val captureMode: CaptureMode = CaptureMode.AUTO_FREQUENCY,
    val computeBackend: ComputeBackend = ComputeBackend.AUTO,
) {
    init {
        require(captureMs in 100..5000 && recognitionMs in 200..10_000) { "截图间隔 100～5000 ms；识别间隔 200～10000 ms" }
    }
}

internal const val MAX_IMAGE_TEMPLATES = 32
internal const val DEFAULT_IMAGE_GROUP_ID = "default"
internal val IMAGE_SCAN_INTERVAL_MS = 200..10_000

internal data class ImageGroup(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "默认组",
    val stopAfterMs: Long = 0,
    val endAction: GroupEndAction = GroupEndAction.NONE,
    val scanIntervalMs: Int? = null,
) {
    init {
        require(name.isNotBlank() && name.length <= 80) { "组名须为 1～80 个字符" }
        require(stopAfterMs >= 0) { "结束倒计时须为非负整数 ms" }
        require(scanIntervalMs == null || scanIntervalMs in IMAGE_SCAN_INTERVAL_MS) { "扫描间隔须为 200～10000 ms" }
    }
}

internal data class ImageConfig(
    val options: ImageOptions = ImageOptions(),
    val templates: List<ImageTemplate> = emptyList(),
    val groups: List<ImageGroup> = listOf(ImageGroup(id = DEFAULT_IMAGE_GROUP_ID)),
    val selectedGroupId: String = DEFAULT_IMAGE_GROUP_ID,
) {
    val selectedGroup get() = groups.first { it.id == selectedGroupId }
    val selectedTemplates get() = templates.filter { it.groupId == selectedGroupId }
}
