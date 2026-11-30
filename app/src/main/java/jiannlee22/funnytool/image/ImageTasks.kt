package jiannlee22.funnytool.image

internal data class ImageObservation(val frame: CaptureGeometry, val at: Long, val slice: MatchSlice)
internal enum class ImageTapResult { COMPLETED, BUSY, PREEMPTED, INVALID, FAILED, TIMEOUT }

/** Main-thread business state, independent of the timed scheduler. At most one batch per template. */
internal class ImageTasks(private val templates: List<ImageTemplate>, private val log: (String) -> Unit) {
    private data class TriggerState(var present: Boolean = false, var appeared: Boolean = false,
        var triggered: Boolean = false, var cooldownUntil: Long = 0)
    data class Batch(val template: ImageTemplate, val original: ImageMatch, val geometry: CaptureGeometry,
        var due: Long, var remaining: Int, var lastConflictDue: Long = -1, var press: Int? = null)
    private val states = templates.associate { it.id to TriggerState() }
    private val pending = linkedMapOf<String, Batch>()
    private data class Checked(val at: Long, val match: ImageMatch?)
    private var geometry: CaptureGeometry? = null
    private val latest = mutableMapOf<String, Checked>()
    var active: Batch? = null
        private set
    val count get() = pending.size
    private val order = compareByDescending<ImageTemplate> { it.priority }.thenBy { it.id }

    fun observe(value: ImageObservation, now: Long, armIds: Set<String>? = null) {
        if (geometry != null && geometry != value.frame) invalidate()
        geometry = value.frame
        for (template in templates.sortedWith(order)) {
            if (template.id !in value.slice.checked) continue
            val match = value.slice.matches[template.id]?.takeIf { it.score >= template.threshold }
            latest[template.id] = Checked(value.at, match)
            if (armIds != null && template.id !in armIds) continue
            val state = states.getValue(template.id)
            if (match == null) { state.present = false; state.appeared = false; continue }
            if (!state.present) state.appeared = true
            state.present = true
            val eligible = when (template.trigger) {
                ImageTrigger.APPEAR -> state.appeared
                ImageTrigger.ONCE -> !state.triggered
                ImageTrigger.REPEAT -> true
            }
            if (!eligible || now < state.cooldownUntil || template.id in pending) continue
            state.triggered = true
            state.appeared = false
            val delay = template.delayMs.sample()
            pending[template.id] = Batch(template, match, value.frame, now + delay, template.count.sample())
            log("${template.name} 匹配 ${"%.3f".format(match.score)} @${match.box}；延迟 ${delay} ms")
        }
    }

    fun confirmationIds(sampledAt: Long): List<String> = pending.values.asSequence()
        .filter { it !== active && it.template.confirm && sampledAt >= it.due && (latest[it.template.id]?.at ?: -1) < it.due }
        .sortedWith(compareBy<Batch> { it.due }.thenByDescending { it.template.priority })
        .map { it.template.id }.toList()

    fun next(now: Long, freshnessMs: Long, geometry: CaptureGeometry): Pair<Batch, ImageMatch>? {
        if (active != null) return null
        for (batch in pending.values.sortedWith(compareBy(order) { it.template })) {
            if (now < batch.due) continue
            val t = batch.template
            val observed = latest[t.id]
            if (geometry != batch.geometry) { finish(batch, now, "屏幕方向或尺寸已变化"); continue }
            if (now > batch.due + freshnessMs) { finish(batch, now, "等待确认或手势避让超时"); continue }
            val match = if (t.confirm) {
                if (observed == null || observed.at < batch.due || this.geometry != geometry) continue
                observed.match
            } else observed?.match ?: batch.original
            if (match == null) { finish(batch, now, "二次确认未找到目标"); continue }
            active = batch
            return batch to match
        }
        return null
    }

    fun result(batch: Batch, result: ImageTapResult, now: Long) {
        if (active === batch) active = null
        if (pending[batch.template.id] !== batch) return
        when (result) {
            ImageTapResult.BUSY -> Unit // Retry with latest geometry and match until the original expiry.
            ImageTapResult.PREEMPTED -> finish(batch, now, "串行任务优先，图像手势已中断")
            ImageTapResult.COMPLETED -> {
                batch.press = null
                if (--batch.remaining == 0) finish(batch, now)
                else batch.due = now + batch.template.intervalMs.sample()
            }
            else -> finish(batch, now, if (result == ImageTapResult.INVALID) "落点无效、遮挡或屏幕已锁定" else "系统手势失败")
        }
    }

    private fun finish(batch: Batch, now: Long, reason: String? = null) {
        pending.remove(batch.template.id)
        states.getValue(batch.template.id).cooldownUntil = now + batch.template.cooldownMs.sample()
        reason?.let { log("${batch.template.name} 已取消：$it") }
    }

    fun invalidate() {
        if (pending.isNotEmpty()) log("已取消 ${pending.size} 个待执行图像任务")
        pending.clear()
        active = null
        geometry = null
        latest.clear()
        states.values.forEach { it.present = false; it.appeared = false }
    }
}
