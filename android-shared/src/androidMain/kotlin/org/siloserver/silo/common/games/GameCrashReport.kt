package org.siloserver.silo.common.games

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import java.io.File

/**
 * Silo+ Games: notices when a game closed by itself, and why. The game
 * process leaves a marker while it runs and writes Java crashes to a file;
 * on Android 11+ the system also tells us how the process ended (including
 * native crashes inside an emulator).
 */
object GameCrashReport {
    private fun marker(context: Context) = File(GameStore.root(context), "running.txt")
    private fun crashFile(context: Context) = File(GameStore.root(context), "crash.txt")

    fun armFor(context: Context, gameId: String) {
        val app = context.applicationContext
        marker(app).writeText("$gameId\n${System.currentTimeMillis()}\n${GameStore.abi()}")
        crashFile(app).delete()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            runCatching { crashFile(app).writeText("Thread ${thread.name}\n" + error.stackTraceToString().take(12_000)) }
            previous?.uncaughtException(thread, error)
        }
    }

    fun cleanExit(context: Context) {
        marker(context.applicationContext).delete()
    }

    /** What happened last time, if the game didn't close normally; then forgets it. */
    fun takeReport(context: Context): String? {
        val m = marker(context)
        if (!m.exists()) return null
        val lines = runCatching { m.readLines() }.getOrDefault(emptyList())
        m.delete()
        val game = lines.getOrNull(0)?.let { GameStore.game(it) }
        val since = lines.getOrNull(1)?.toLongOrNull() ?: 0L
        val sb = StringBuilder()
        sb.append("Game: ").append(game?.title ?: "?").append(" (").append(game?.system ?: "?").append(")\n")
        sb.append("Device: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL)
            .append(", Android ").append(Build.VERSION.RELEASE).append(", ").append(lines.getOrNull(2) ?: GameStore.abi()).append('\n')
        crashFile(context).takeIf { it.exists() }?.let {
            sb.append("\n").append(it.readText())
            it.delete()
        }
        if (Build.VERSION.SDK_INT >= 30) {
            runCatching {
                val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                am.getHistoricalProcessExitReasons(context.packageName, 0, 10)
                    .firstOrNull { it.processName.endsWith(":game") && it.timestamp >= since - 1000 }
                    ?.let { info ->
                        sb.append("\nExit: ").append(reason(info.reason)).append(" — ").append(info.description ?: "")
                        if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || info.reason == ApplicationExitInfo.REASON_CRASH) {
                            info.traceInputStream?.use { input ->
                                val text = input.bufferedReader().readLines().filter { l ->
                                    l.contains("signal") || l.contains("Abort message") || l.contains("#0") || l.trimStart().startsWith("#") || l.contains("Cause")
                                }.take(30).joinToString("\n")
                                if (text.isNotBlank()) sb.append("\n").append(text)
                            }
                        }
                    }
            }
        }
        return sb.toString()
    }

    @android.annotation.TargetApi(30)
    private fun reason(r: Int) = when (r) {
        ApplicationExitInfo.REASON_CRASH -> "crash"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "native crash"
        ApplicationExitInfo.REASON_ANR -> "not responding"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "out of memory"
        ApplicationExitInfo.REASON_SIGNALED -> "stopped by the system"
        ApplicationExitInfo.REASON_EXIT_SELF -> "closed itself"
        else -> "code $r"
    }
}
