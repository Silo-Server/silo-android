package org.siloserver.silo.common.games

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.hardware.input.InputManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import com.swordfish.libretrodroid.GLRetroView
import com.swordfish.libretrodroid.GLRetroViewData
import com.swordfish.libretrodroid.ShaderConfig
import com.swordfish.libretrodroid.ViewportAlignment
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Silo+ Games: plays one game full screen with a libretro emulator.
 *
 * Controls: a Bluetooth gamepad, the on-screen controller on touch screens,
 * or the TV remote (arrows, OK = A). Back (or ☰ on screen) opens the menu:
 * save and load states, fast-forward, screen filter, reset, quit. In-game
 * saves (SRAM) are kept automatically, and leaving a game saves where you
 * were so Continue picks up from there.
 */
class GamePlayerActivity : Activity(), LifecycleOwner {

    private val registry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle get() = registry

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val ui = Handler(Looper.getMainLooper())

    private lateinit var game: GameStore.Game
    private lateinit var system: GameSystem
    private lateinit var root: FrameLayout
    private lateinit var retro: GLRetroView
    private var pad: TouchPadView? = null
    private lateinit var toastView: TextView

    /** True once the game has drawn a frame: saving before that would crash the core. */
    @Volatile private var running = false
    private var fastForward = false
    private var startedAt = 0L
    private var menuOpen = false

    private val prefs by lazy { getSharedPreferences("silo_plus_games", Context.MODE_PRIVATE) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Games run in their own process (":game"), so an emulator crash
        // can't take Silo+ down. Note what's running and catch Java crashes,
        // so the Games screen can say what happened.
        GameCrashReport.armFor(this, intent.getStringExtra(EXTRA_GAME).orEmpty())
        GameStore.reload(this)
        val g = intent.getStringExtra(EXTRA_GAME)?.let { GameStore.game(it) }
        val s = g?.let { GameSystems.byId(it.system) }
        if (g == null || s == null || !GameStore.isInstalled(this, s)) {
            Toast.makeText(this, "That game or its emulator isn't installed", Toast.LENGTH_LONG).show()
            finish()
            return
        }
        game = g
        system = s
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        hideSystemBars()

        root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val sram = GameStore.sramFile(this, game).takeIf { it.length() > 0 }?.readBytes()
        val data = GLRetroViewData(this).apply {
            coreFilePath = GameStore.coreFile(this@GamePlayerActivity, system).absolutePath
            gameFilePath = game.path
            systemDirectory = GameStore.systemDir(this@GamePlayerActivity).absolutePath
            savesDirectory = GameStore.savesDir(this@GamePlayerActivity).absolutePath
            variables = system.variables()
            saveRAMState = sram
            shader = shaderFor(prefs.getString("shader", "sharp") ?: "sharp")
            viewportAlignment = if (isPortrait()) ViewportAlignment.TOP else ViewportAlignment.CENTER
            preferLowLatencyAudio = true
            rumbleEventsEnabled = false
        }
        retro = GLRetroView(this, data)
        registry.addObserver(retro)
        root.addView(retro, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))

        toastView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 15f
            setPadding(36, 18, 36, 18)
            background = android.graphics.drawable.GradientDrawable().apply {
                setColor(Color.argb(210, 20, 18, 44))
                cornerRadius = 40f
            }
            visibility = View.GONE
        }
        root.addView(toastView, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL).apply { topMargin = 40 })
        setContentView(root)
        updatePad()
        (getSystemService(Context.INPUT_SERVICE) as InputManager).registerInputDeviceListener(deviceListener, ui)

        registry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        if (Build.VERSION.SDK_INT >= 33) {
            // Android 13+: Back comes here instead of onBackPressed.
            onBackInvokedDispatcher.registerOnBackInvokedCallback(android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT) { openMenu() }
        }

        scope.launch {
            retro.getGLRetroErrors().collect { code ->
                val msg = when (code) {
                    GLRetroView.ERROR_LOAD_LIBRARY -> "The ${system.coreLabel} emulator couldn't start on this device."
                    GLRetroView.ERROR_LOAD_GAME -> "${system.coreLabel} couldn't open this game. It may be the wrong file type or need a BIOS."
                    GLRetroView.ERROR_GL_NOT_COMPATIBLE -> "This device's graphics can't run ${system.short} games."
                    else -> null
                }
                if (msg != null) {
                    running = false
                    AlertDialog.Builder(this@GamePlayerActivity).setTitle(game.title).setMessage(msg)
                        .setPositiveButton("OK") { _, _ -> finish() }.setCancelable(false).show()
                }
            }
        }
        scope.launch {
            retro.getGLRetroEvents().first { it is GLRetroView.GLRetroEvents.FrameRendered }
            running = true
            startedAt = System.currentTimeMillis()
            // Pick up where you left off.
            if (intent.getBooleanExtra(EXTRA_CONTINUE, true)) {
                val auto = GameStore.stateFile(this@GamePlayerActivity, game, GameStore.AUTO_SLOT)
                if (auto.length() > 0) {
                    val bytes = withContext(Dispatchers.IO) { auto.readBytes() }
                    if (runCatching { retro.unserializeState(bytes) }.getOrDefault(false)) flash("Continued from where you left off")
                }
            }
            if (pad == null && !hasGamepad()) flash(if (isTv()) "Arrows to move · OK is A · Back for the menu" else "Back for the menu")
        }
    }

    override fun onStart() {
        super.onStart()
        if (::retro.isInitialized) registry.handleLifecycleEvent(Lifecycle.Event.ON_START)
    }

    override fun onResume() {
        super.onResume()
        if (::retro.isInitialized) {
            if (!menuOpen) registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
            hideSystemBars()
        }
    }

    override fun onPause() {
        if (::retro.isInitialized) {
            // Save, then pause. With the menu open the emulator is already
            // paused, so save straight from this thread.
            persist(useEmulationThread = !menuOpen)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        }
        super.onPause()
    }

    override fun onStop() {
        if (::retro.isInitialized) registry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        super.onStop()
    }

    override fun onDestroy() {
        if (isFinishing) GameCrashReport.cleanExit(this)
        if (::retro.isInitialized) {
            (getSystemService(Context.INPUT_SERVICE) as InputManager).unregisterInputDeviceListener(deviceListener)
            registry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            if (startedAt > 0) GameStore.markPlayed(this, game.id, (System.currentTimeMillis() - startedAt) / 1000)
        }
        scope.cancel()
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
        // The emulator's native state lives in this process: end it with the game.
        if (isFinishing) android.os.Process.killProcess(android.os.Process.myPid())
    }

    /** Keeps the game's own saves and the Continue point. */
    private fun persist(useEmulationThread: Boolean) {
        if (!running) return
        runCatching {
            val sram = retro.serializeSRAM(useEmulationThread)
            if (sram.isNotEmpty()) GameStore.sramFile(this, game).writeBytes(sram)
        }
        runCatching {
            val st = retro.serializeState(useEmulationThread)
            if (st.isNotEmpty()) GameStore.stateFile(this, game, GameStore.AUTO_SLOT).writeBytes(st)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // Portrait keeps the game at the top, above the on-screen controller.
        if (::retro.isInitialized) retro.viewportAlignment = if (isPortrait()) ViewportAlignment.TOP else ViewportAlignment.CENTER
    }

    // ---------- input ----------

    private fun isTv() = packageManager.hasSystemFeature("android.software.leanback")
    private fun isPortrait() = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    private fun hasGamepad(): Boolean = InputDevice.getDeviceIds().any { id ->
        val d = InputDevice.getDevice(id) ?: return@any false
        !d.isVirtual && (d.sources and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
            d.sources and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK)
    }

    private val deviceListener = object : InputManager.InputDeviceListener {
        override fun onInputDeviceAdded(deviceId: Int) = updatePad()
        override fun onInputDeviceRemoved(deviceId: Int) = updatePad()
        override fun onInputDeviceChanged(deviceId: Int) = Unit
    }

    /** Shows the on-screen controller on touch screens without a gamepad (or when switched on). */
    private fun updatePad() {
        val touch = packageManager.hasSystemFeature("android.hardware.touchscreen") && !isTv()
        val mode = prefs.getString("pad", "auto")
        val want = when (mode) {
            "on" -> touch
            "off" -> false
            else -> touch && !hasGamepad()
        }
        if (want && pad == null) {
            pad = TouchPadView(this, system.pad).apply {
                onKey = { key, action -> retro.sendKeyEvent(action, key) }
                onAxis = { source, x, y -> retro.sendMotionEvent(source, x, y) }
                onMenu = { openMenu() }
            }
            root.addView(pad, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            toastView.bringToFront()
        } else if (!want && pad != null) {
            root.removeView(pad)
            pad = null
        }
    }

    private fun isGamepadEvent(event: KeyEvent): Boolean {
        val src = event.source
        return src and InputDevice.SOURCE_GAMEPAD == InputDevice.SOURCE_GAMEPAD ||
            src and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK ||
            KeyEvent.isGamepadButton(event.keyCode)
    }

    /** Android gamepads label the bottom button A; RetroPad calls it B (and X/Y likewise). */
    private fun retroKey(keyCode: Int): Int = when (keyCode) {
        KeyEvent.KEYCODE_BUTTON_A -> KeyEvent.KEYCODE_BUTTON_B
        KeyEvent.KEYCODE_BUTTON_B -> KeyEvent.KEYCODE_BUTTON_A
        KeyEvent.KEYCODE_BUTTON_X -> KeyEvent.KEYCODE_BUTTON_Y
        KeyEvent.KEYCODE_BUTTON_Y -> KeyEvent.KEYCODE_BUTTON_X
        else -> keyCode
    }

    private var selectDown = false

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (!::retro.isInitialized || menuOpen) return super.dispatchKeyEvent(event)
        val code = event.keyCode
        val port = ((event.device?.controllerNumber ?: 1) - 1).coerceAtLeast(0)
        // Volume and the like stay with Android.
        if (code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_MUTE) {
            return super.dispatchKeyEvent(event)
        }
        // The menu: Back, the gamepad's home/guide button, or Select + Start.
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_BUTTON_MODE || code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_UP) openMenu()
            return true
        }
        if (code == KeyEvent.KEYCODE_BUTTON_SELECT) selectDown = event.action == KeyEvent.ACTION_DOWN
        if (code == KeyEvent.KEYCODE_BUTTON_START && selectDown && event.action == KeyEvent.ACTION_DOWN) {
            retro.sendKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BUTTON_SELECT, port)
            openMenu()
            return true
        }
        if (event.repeatCount > 0) return true
        if (isGamepadEvent(event) && code !in REMOTE_KEYS) {
            retro.sendKeyEvent(event.action, retroKey(code), port)
            return true
        }
        // TV remote or keyboard: arrows move, OK/Enter is A, Play/Pause is Start.
        val mapped = when (code) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> code
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> KeyEvent.KEYCODE_BUTTON_A
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_MEDIA_PLAY -> KeyEvent.KEYCODE_BUTTON_START
            KeyEvent.KEYCODE_MEDIA_REWIND -> KeyEvent.KEYCODE_BUTTON_B
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> KeyEvent.KEYCODE_BUTTON_SELECT
            KeyEvent.KEYCODE_X -> KeyEvent.KEYCODE_BUTTON_A
            KeyEvent.KEYCODE_Z -> KeyEvent.KEYCODE_BUTTON_B
            KeyEvent.KEYCODE_S -> KeyEvent.KEYCODE_BUTTON_X
            KeyEvent.KEYCODE_A -> KeyEvent.KEYCODE_BUTTON_Y
            KeyEvent.KEYCODE_Q -> KeyEvent.KEYCODE_BUTTON_L1
            KeyEvent.KEYCODE_W -> KeyEvent.KEYCODE_BUTTON_R1
            KeyEvent.KEYCODE_SPACE -> KeyEvent.KEYCODE_BUTTON_START
            KeyEvent.KEYCODE_SHIFT_RIGHT, KeyEvent.KEYCODE_TAB -> KeyEvent.KEYCODE_BUTTON_SELECT
            else -> null
        }
        if (mapped != null) {
            retro.sendKeyEvent(event.action, mapped, port)
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (!::retro.isInitialized || menuOpen) return super.dispatchGenericMotionEvent(event)
        if (event.source and InputDevice.SOURCE_JOYSTICK == InputDevice.SOURCE_JOYSTICK && event.action == MotionEvent.ACTION_MOVE) {
            val port = ((event.device?.controllerNumber ?: 1) - 1).coerceAtLeast(0)
            retro.sendMotionEvent(GLRetroView.MOTION_SOURCE_DPAD, event.getAxisValue(MotionEvent.AXIS_HAT_X), event.getAxisValue(MotionEvent.AXIS_HAT_Y), port)
            retro.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, event.getAxisValue(MotionEvent.AXIS_X), event.getAxisValue(MotionEvent.AXIS_Y), port)
            retro.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, event.getAxisValue(MotionEvent.AXIS_Z), event.getAxisValue(MotionEvent.AXIS_RZ), port)
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    @Deprecated("Back opens the game menu")
    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        openMenu()
    }

    // ---------- menu ----------

    private fun openMenu() {
        if (menuOpen || isFinishing) return
        menuOpen = true
        retro.audioEnabled = false
        registry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        val items = listOf(
            "▶  Resume",
            "💾  Save state…",
            "📂  Load state…",
            (if (fastForward) "⏩  Fast-forward: on" else "⏩  Fast-forward: off"),
            "🖥  Screen: " + shaderLabel(prefs.getString("shader", "sharp") ?: "sharp"),
            "🎮  On-screen controls: " + when (prefs.getString("pad", "auto")) { "on" -> "always"; "off" -> "off"; else -> "automatic" },
            "↺  Restart game",
            "✕  Quit (saves where you are)",
        )
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(game.title)
            .setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> closeMenu()
                    1 -> slotPicker(save = true)
                    2 -> slotPicker(save = false)
                    3 -> {
                        fastForward = !fastForward
                        retro.frameSpeed = if (fastForward) 3 else 1
                        closeMenu()
                        flash(if (fastForward) "Fast-forward on (3×)" else "Normal speed")
                    }
                    4 -> shaderPicker()
                    5 -> {
                        val next = when (prefs.getString("pad", "auto")) { "auto" -> "on"; "on" -> "off"; else -> "auto" }
                        prefs.edit().putString("pad", next).apply()
                        updatePad()
                        closeMenu()
                    }
                    6 -> {
                        closeMenu()
                        retro.reset()
                    }
                    7 -> quit()
                }
            }
            .setOnCancelListener { closeMenu() }
            .show()
    }

    private fun closeMenu() {
        if (!menuOpen) return
        menuOpen = false
        registry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
        retro.audioEnabled = true
        hideSystemBars()
    }

    private fun slotPicker(save: Boolean) {
        val labels = (1..4).map { slot ->
            val f = GameStore.stateFile(this, game, slot)
            "Slot $slot  ·  " + if (f.length() > 0) android.text.format.DateUtils.getRelativeTimeSpanString(f.lastModified()) else "empty"
        }
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (save) "Save state" else "Load state")
            .setItems(labels.toTypedArray()) { _, which ->
                val slot = which + 1
                val f = GameStore.stateFile(this, game, slot)
                closeMenu()
                if (save) {
                    val bytes = runCatching { retro.serializeState() }.getOrNull()
                    if (bytes != null && bytes.isNotEmpty()) {
                        f.writeBytes(bytes)
                        flash("Saved to slot $slot")
                    } else {
                        flash("Couldn't save")
                    }
                } else if (f.length() > 0) {
                    val ok = runCatching { retro.unserializeState(f.readBytes()) }.getOrDefault(false)
                    flash(if (ok) "Loaded slot $slot" else "Couldn't load slot $slot")
                } else {
                    flash("Slot $slot is empty")
                }
            }
            .setOnCancelListener { closeMenu() }
            .show()
    }

    private fun shaderLabel(id: String) = when (id) {
        "smooth" -> "smooth"
        "crt" -> "CRT TV"
        "lcd" -> "handheld LCD"
        else -> "sharp pixels"
    }

    private fun shaderFor(id: String): ShaderConfig = when (id) {
        "smooth" -> ShaderConfig.Default
        "crt" -> ShaderConfig.CRT
        "lcd" -> ShaderConfig.LCD
        else -> ShaderConfig.Sharp
    }

    private fun shaderPicker() {
        val ids = listOf("sharp", "smooth", "crt", "lcd")
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle("Screen")
            .setItems(ids.map { shaderLabel(it).replaceFirstChar { c -> c.uppercase() } }.toTypedArray()) { _, which ->
                prefs.edit().putString("shader", ids[which]).apply()
                retro.shader = shaderFor(ids[which])
                closeMenu()
            }
            .setOnCancelListener { closeMenu() }
            .show()
    }

    private fun quit() {
        menuOpen = false
        // The emulator is paused for the menu: save straight from this thread.
        if (running) {
            runCatching {
                val sram = retro.serializeSRAM(false)
                if (sram.isNotEmpty()) GameStore.sramFile(this, game).writeBytes(sram)
            }
            runCatching {
                val st = retro.serializeState(false)
                if (st.isNotEmpty()) GameStore.stateFile(this, game, GameStore.AUTO_SLOT).writeBytes(st)
            }
            running = false
        }
        finish()
    }

    private fun flash(text: String) {
        toastView.text = text
        toastView.visibility = View.VISIBLE
        toastView.bringToFront()
        ui.removeCallbacks(hideToast)
        ui.postDelayed(hideToast, 2600)
    }

    private val hideToast = Runnable { toastView.visibility = View.GONE }

    @SuppressLint("WrongConstant")
    @Suppress("DEPRECATION")
    private fun hideSystemBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.systemBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            window.decorView.systemUiVisibility = (View.SYSTEM_UI_FLAG_FULLSCREEN or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY or View.SYSTEM_UI_FLAG_LAYOUT_STABLE)
        }
    }

    companion object {
        private const val EXTRA_GAME = "org.siloserver.silo.games.GAME"
        private const val EXTRA_CONTINUE = "org.siloserver.silo.games.CONTINUE"

        private val REMOTE_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER,
        )

        fun start(context: Context, gameId: String, continueGame: Boolean = true) {
            context.startActivity(
                Intent(context, GamePlayerActivity::class.java)
                    .putExtra(EXTRA_GAME, gameId)
                    .putExtra(EXTRA_CONTINUE, continueGame),
            )
        }
    }
}
