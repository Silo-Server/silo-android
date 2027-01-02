package org.siloserver.silo.tv.startup

import android.content.Context
import android.os.Build
import android.util.Log
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.profileinstaller.ProfileInstaller
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.siloserver.silo.tv.BuildConfig
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Compiles Silo with its Baseline Profile after a sideload.
 *
 * Android compiles an app at install only from a `.dm` file next to the APK.
 * Google Play sends one, but Downloader, a file manager and `adb install` don't.
 * Those installs start with nothing compiled, even though `dumpsys package
 * dexopt` can say `speed-profile`. ProfileInstaller only saves the profile for
 * the system's idle maintenance, so scrolling would stutter until that runs.
 *
 * Android 9 to 11 let an app ask for its own package to be compiled. Android 12
 * limits that to the shell, so newer devices still wait for idle maintenance.
 *
 * Runs once per install or update, when Silo leaves the screen: the running
 * process can't pick up the new code, so compiling sooner would only compete
 * with the UI. The next cold start uses it.
 */
internal class BaselineProfileCompiler(private val context: Context) : DefaultLifecycleObserver {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val attempted = AtomicBoolean(false)

    fun register() {
        // ART never compiles a debuggable app from a profile.
        if (BuildConfig.DEBUG) return
        if (Build.VERSION.SDK_INT !in Build.VERSION_CODES.P..Build.VERSION_CODES.R) return
        ProcessLifecycleOwner.get().lifecycle.addObserver(this)
    }

    override fun onStop(owner: LifecycleOwner) {
        if (!attempted.compareAndSet(false, true)) return
        scope.launch {
            // Class name only, like the other startup guards.
            runCatching { compileOncePerInstall() }
                .onFailure { Log.w(TAG, "Compile request failed: ${it::class.simpleName}") }
        }
    }

    private fun compileOncePerInstall() {
        val installedAt = context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime
        val prefs = context.getSharedPreferences("silo_baseline_profile", Context.MODE_PRIVATE)
        if (prefs.getLong(KEY_COMPILED_INSTALL, 0L) == installedAt) return
        if (!saveProfile()) return

        // No `-f`: when Play already compiled this profile there is nothing to do.
        val process = ProcessBuilder(
            "/system/bin/cmd", "package", "compile", "-m", "speed-profile", context.packageName,
        ).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val compiled = process.waitFor() == 0 && output.trim() == "Success"
        Log.i(TAG, if (compiled) "Compiled with the Baseline Profile" else "Compile request refused")
        if (compiled) prefs.edit().putLong(KEY_COMPILED_INSTALL, installedAt).apply()
    }

    /** Saves the packaged profile now, in case Silo closed before ProfileInstaller's own delayed pass. */
    private fun saveProfile(): Boolean {
        var saved = false
        ProfileInstaller.writeProfile(
            context,
            Executor(Runnable::run),
            object : ProfileInstaller.DiagnosticsCallback {
                override fun onDiagnosticReceived(code: Int, data: Any?) = Unit

                override fun onResultReceived(code: Int, data: Any?) {
                    saved = code == ProfileInstaller.RESULT_INSTALL_SUCCESS ||
                        code == ProfileInstaller.RESULT_ALREADY_INSTALLED
                }
            },
        )
        return saved
    }

    private companion object {
        const val TAG = "BaselineProfileCompiler"
        const val KEY_COMPILED_INSTALL = "compiled_install"
    }
}
