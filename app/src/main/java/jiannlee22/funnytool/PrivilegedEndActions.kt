package jiannlee22.funnytool

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import kotlin.coroutines.resume

internal enum class ShizukuAccess(val label: String) {
    OFFLINE("Shizuku 未连接，请先启动 Shizuku"),
    OUTDATED("请更新至 Shizuku 13 或更新版本"),
    UNAUTHORIZED("尚未授权 FunnyTool 使用 Shizuku"),
    GRANTED("Shizuku 已授权"),
}

internal fun shizukuAccess(): ShizukuAccess = runCatching {
    when {
        !Shizuku.pingBinder() -> ShizukuAccess.OFFLINE
        Shizuku.isPreV11() || Shizuku.getVersion() < 13 -> ShizukuAccess.OUTDATED
        Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> ShizukuAccess.UNAUTHORIZED
        else -> ShizukuAccess.GRANTED
    }
}.getOrDefault(ShizukuAccess.OFFLINE)

/** Owned by the process: the image service stops itself before its end action. Main-thread only. */
internal object PrivilegedEndActions {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var pending: Job? = null

    fun cancelPending() { pending?.cancel() }

    fun perform(context: Context, action: GroupEndAction, report: (String) -> Unit) {
        fun failure(reason: String) = "结束动作「${action.title}」未确认：$reason"
        val problem = action.error()
        val access = shizukuAccess()
        when {
            problem != null -> return report(failure(problem))
            access != ShizukuAccess.GRANTED -> return report(failure(access.label))
            pending?.isCompleted == false -> return report(failure("另一个结束动作正在执行"))
        }
        pending = scope.launch {
            val args = Shizuku.UserServiceArgs(ComponentName(context.packageName, GroupEndActionUserService::class.java.name))
                .processNameSuffix("end_actions").daemon(false).version(1)
            var connection: ServiceConnection? = null
            val result = try {
                val service = withTimeoutOrNull(5000L) {
                    suspendCancellableCoroutine<IGroupEndActions?> { continuation ->
                        val client = object : ServiceConnection {
                            override fun onServiceConnected(name: ComponentName, binder: IBinder) {
                                if (continuation.isActive) continuation.resume(IGroupEndActions.Stub.asInterface(binder))
                            }
                            override fun onServiceDisconnected(name: ComponentName) {
                                if (continuation.isActive) continuation.resume(null)
                            }
                        }
                        connection = client
                        Shizuku.bindUserService(args, client)
                    }
                } ?: error("无法连接 Shizuku 执行服务")
                val output = withContext(Dispatchers.IO) {
                    when (action.type) {
                        EndActionType.FORCE_STOP -> service.forceStop(action.packageName, action.allUsers)
                        EndActionType.REBOOT -> service.reboot()
                        else -> error("不支持的系统结束动作")
                    }
                }
                if (output.isBlank()) "已请求${action.title}" else failure(output)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                failure(error.message?.take(300)?.takeIf { it.isNotBlank() } ?: "Shizuku 或系统连接已断开")
            } finally {
                connection?.let { runCatching { Shizuku.unbindUserService(args, it, true) } }
            }
            report(result)
        }
    }
}
