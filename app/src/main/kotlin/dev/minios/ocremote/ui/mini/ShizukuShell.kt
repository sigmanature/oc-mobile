package dev.minios.ocremote.ui.mini

import android.content.Context
import android.content.pm.PackageManager
import android.os.ParcelFileDescriptor
import dev.minios.ocremote.logging.AppLogger as Log
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper

sealed interface ShizukuCommandResult {
    data class Success(val exitCode: Int, val stdout: String, val stderr: String) : ShizukuCommandResult
    data object NotRunning : ShizukuCommandResult
    data object NoPermission : ShizukuCommandResult
    data class Failure(val error: Throwable) : ShizukuCommandResult
}

enum class ShizukuStatus {
    NotInstalled,
    NotRunning,
    NoPermission,
    Ready,
}

private const val SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"

object ShizukuShell {
    fun status(context: Context): ShizukuStatus {
        val installed = runCatching {
            context.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        }.isSuccess
        if (!installed) return ShizukuStatus.NotInstalled
        if (!isRunning()) return ShizukuStatus.NotRunning
        if (!hasPermission()) return ShizukuStatus.NoPermission
        return ShizukuStatus.Ready
    }

    fun isRunning(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun hasPermission(): Boolean {
        if (!isRunning()) return false
        return runCatching {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
    }

    fun requestPermission(requestCode: Int = 4242) {
        runCatching { Shizuku.requestPermission(requestCode) }
            .onFailure { Log.w("MiniWindow", "Shizuku permission request failed", it) }
    }

    fun openShizukuApp(context: Context) {
        val intent = context.packageManager
            .getLaunchIntentForPackage(SHIZUKU_PACKAGE)
            ?.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { intent?.let(context::startActivity) }
    }

    fun openShizukuDownload(context: Context) {
        val intent = android.content.Intent(
            android.content.Intent.ACTION_VIEW,
            android.net.Uri.parse("https://shizuku.rikka.app/"),
        ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun runCommand(command: String): ShizukuCommandResult {
        if (!isRunning()) return ShizukuCommandResult.NotRunning
        if (!hasPermission()) return ShizukuCommandResult.NoPermission
        val binder = Shizuku.getBinder() ?: return ShizukuCommandResult.NotRunning

        return runCatching {
            val service = IShizukuService.Stub.asInterface(ShizukuBinderWrapper(binder))
            val remote = service.newProcess(arrayOf("sh", "-c", command), null, null)
            try {
                val stdout = ParcelFileDescriptor.AutoCloseInputStream(remote.inputStream)
                    .bufferedReader()
                    .use { it.readText() }
                val stderr = ParcelFileDescriptor.AutoCloseInputStream(remote.errorStream)
                    .bufferedReader()
                    .use { it.readText() }
                val exitCode = remote.waitFor()
                ShizukuCommandResult.Success(exitCode, stdout, stderr)
            } finally {
                runCatching { remote.destroy() }
            }
        }.getOrElse { ShizukuCommandResult.Failure(it) }
    }
}
