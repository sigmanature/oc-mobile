package dev.minios.ocremote.ui.mini

import android.content.Context
import android.graphics.Rect
import dev.minios.ocremote.MainActivity
import dev.minios.ocremote.logging.AppLogger as Log
import dev.minios.ocremote.service.OpenCodeConnectionService

sealed interface SmallWindowLaunchResult {
    data class Success(val taskId: String?) : SmallWindowLaunchResult
    data object NotRunning : SmallWindowLaunchResult
    data object NoPermission : SmallWindowLaunchResult
    data class Failed(val message: String) : SmallWindowLaunchResult
}

internal fun defaultFreeformBounds(context: Context): Rect {
    val area = realDisplayWorkArea(context)
    return Rect(
        area.left + (area.width() * 0.08f).toInt(),
        area.top + (area.height() * 0.10f).toInt(),
        area.left + (area.width() * 0.92f).toInt(),
        area.top + (area.height() * 0.72f).toInt(),
    )
}

/**
 * Starts MainActivity in Android's freeform window through Shizuku's shell
 * identity, then resizes the new task. This replaces the blocked hidden-API
 * reflection path; without Shizuku it returns a typed failure for the caller to
 * fall back from.
 */
object SystemSmallWindowLauncher {
    private val safeId = Regex("[A-Za-z0-9_-]+")

    fun launch(context: Context, serverId: String, sessionId: String): SmallWindowLaunchResult {
        if (!ShizukuShell.isRunning()) return SmallWindowLaunchResult.NotRunning
        if (!ShizukuShell.hasPermission()) return SmallWindowLaunchResult.NoPermission
        if (!safeId.matches(serverId) || !safeId.matches(sessionId)) {
            return SmallWindowLaunchResult.Failed("invalid session id")
        }

        val bounds = defaultFreeformBounds(context)
        val left = bounds.left
        val top = bounds.top
        val right = bounds.right
        val bottom = bounds.bottom
        val packageName = context.packageName
        val component = MainActivity::class.java.name
        val packagePattern = packageName.replace(".", "\\.")
        val command = """
            existing=${'$'}(dumpsys activity activities | grep -m1 -E 'Task\{[^}]*#[0-9]+ .*$packagePattern.*mode=freeform' | sed -E 's/.*#([0-9]+).*/\1/')
            if [ -n "${'$'}existing" ]; then
              am start --windowingMode 5 -f 0x34000000 \
                -n $packageName/$component \
                -a ${OpenCodeConnectionService.ACTION_OPEN_SESSION} \
                --es server_id $serverId --es sessionId $sessionId --es server_url x
              tid="${'$'}existing"
            else
              am start --windowingMode 5 -f 0x18000000 \
                -n $packageName/$component \
                -a ${OpenCodeConnectionService.ACTION_OPEN_SESSION} \
                --es server_id $serverId --es sessionId $sessionId --es server_url x
              sleep 2
              tid=${'$'}(dumpsys activity activities | grep -m1 -E 'Task\{[^}]*#[0-9]+ .*$packagePattern.*mode=freeform' | sed -E 's/.*#([0-9]+).*/\1/')
            fi
            [ -n "${'$'}tid" ] && cmd activity task resize "${'$'}tid" $left $top $right $bottom
            echo "TASK_ID=${'$'}tid"
        """.trimIndent()

        return when (val result = ShizukuShell.runCommand(command)) {
            is ShizukuCommandResult.Success -> {
                Log.i("MiniWindow", "Shizuku small-window exit=${result.exitCode} out=${result.stdout.take(200)} err=${result.stderr.take(200)}")
                val failedOutput = result.stdout.contains("Exception") || result.stderr.contains("Exception") ||
                    result.stdout.contains("Error") || result.stderr.contains("Error")
                if (result.exitCode == 0 && !failedOutput) {
                    val taskId = Regex("TASK_ID=(\\d+)")
                        .find(result.stdout)
                        ?.groupValues
                        ?.getOrNull(1)
                    SmallWindowLaunchResult.Success(taskId)
                } else {
                    SmallWindowLaunchResult.Failed(
                        result.stderr.ifBlank { result.stdout }.ifBlank { "exit ${result.exitCode}" },
                    )
                }
            }
            ShizukuCommandResult.NotRunning -> SmallWindowLaunchResult.NotRunning
            ShizukuCommandResult.NoPermission -> SmallWindowLaunchResult.NoPermission
            is ShizukuCommandResult.Failure -> SmallWindowLaunchResult.Failed(
                result.error.message ?: result.error.javaClass.simpleName,
            )
        }
    }
}
