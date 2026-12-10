package jiannlee22.funnytool

import android.content.Context
import android.os.Binder
import android.os.ParcelFileDescriptor
import java.util.concurrent.TimeUnit
import kotlin.system.exitProcess

/** Loaded by Shizuku as shell/root, not registered as an Android component. */
class GroupEndActionUserService(context: Context) : IGroupEndActions.Stub() {
    private val appUid = context.applicationInfo.uid

    override fun forceStop(packageName: String, allUsers: Boolean): String {
        requireAppCaller()
        require(validForceStopPackage(packageName) && packageName != BuildConfig.APPLICATION_ID) { "应用包名无效" }
        return runCommand(listOf("/system/bin/am", "force-stop", "--user", if (allUsers) "all" else "current", packageName))
    }

    override fun reboot(): String {
        requireAppCaller()
        return runCommand(listOf("/system/bin/svc", "power", "reboot"))
    }

    override fun captureScreen(writeEnd: ParcelFileDescriptor, raw: Boolean): String {
        requireAppCaller()
        val args = if (raw) listOf("/system/bin/screencap") else listOf("/system/bin/screencap", "-p")
        val process = ProcessBuilder(args).start()
        return try {
            ParcelFileDescriptor.AutoCloseOutputStream(writeEnd).use { output ->
                process.inputStream.use { input -> input.copyTo(output, 64 * 1024) }
                output.flush()
            }
            if (!process.waitFor(5000, TimeUnit.MILLISECONDS)) return "Shizuku 截屏超时"
            val err = process.errorStream.bufferedReader().use { it.readText() }.trim()
            err.take(300).ifEmpty { if (process.exitValue() != 0) "截屏退出码 ${process.exitValue()}" else "" }
        } finally {
            process.destroy()
            runCatching { writeEnd.close() }
        }
    }

    private fun requireAppCaller() {
        check(Binder.getCallingUid() == appUid) { "调用方不受信任" }
    }

    private fun runCommand(args: List<String>): String {
        val process = ProcessBuilder(args).redirectErrorStream(true).start()
        try {
            if (!process.waitFor(7000, TimeUnit.MILLISECONDS)) return "等待系统响应超时，无法确认结果"
            // Some Android commands print errors but still exit with code zero.
            val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
            return output.take(300).ifEmpty { if (process.exitValue() != 0) "系统退出码 ${process.exitValue()}" else "" }
        } finally { process.destroy() }
    }

    override fun destroy() {
        check(Binder.getCallingUid() in setOf(0, 2000)) { "只有 Shizuku 可销毁服务" }
        exitProcess(0)
    }
}
