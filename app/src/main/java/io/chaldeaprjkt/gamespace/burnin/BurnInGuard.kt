/*
 * Copyright (C) 2026 GameSpace BurnIn Guard contributors
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.chaldeaprjkt.gamespace.burnin

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Outline
import android.os.PowerManager
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextClock
import android.widget.TextView
import dagger.hilt.android.qualifiers.ApplicationContext
import io.chaldeaprjkt.gamespace.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Center of the OLED burn-in guard. Lives in the singleton graph for the whole
 * game session (owned by SessionService, reached from the game bar through the
 * ServiceViewEntryPoint) so no extra foreground service is needed.
 *
 * Mode 1 (Galaxy style): a full-screen black TYPE_APPLICATION_OVERLAY scrim
 * with a dim clock/battery(with charging mark)/lock ring parked dead-center —
 * the readout never moves while locked — the ring carrying the running game's
 * icon, and the screen kept awake.
 * Mode 2 (Xiaomi style): the same touch-swallowing window but transparent,
 * while the panel backlight is driven to 0 through root; when the node cannot
 * be written it transparently degrades into mode 1. A touch during mode 2
 * briefly brightens the panel to a dim preview level (clock/ring faintly
 * visible) and the panel goes dark again a few seconds later.
 *
 * Release paths: press-and-drag growth of the center ring (plain taps never
 * unlock), volume double-press / long press, the game bar tile toggle,
 * session end, or the watchdog timeout.
 */
@Singleton
class BurnInGuard @Inject constructor(
    @ApplicationContext private val context: Context,
    private val settings: BurnInSettings,
) {
    private val handler = Handler(Looper.getMainLooper())
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    // Every backlight write goes through this one thread so a preview level,
    // a re-blank and the final restore can never interleave and leave the
    // panel stuck at the wrong level.
    private val backlightExec = Executors.newSingleThreadExecutor()
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val backlight = BacklightController()
    private val clocks = ClockLimiter()
    private val refresh = RefreshRateLimiter()

    @Volatile
    private var guarded = false

    /**
     * uptimeMillis of the last release. The idle poll uses it to re-assert the
     * restore for a short window afterwards, in case a re-blank task written
     * while we were still guarded ran after the release restore on the single
     * backlight executor and left the panel dark with nobody owning it.
     */
    @Volatile
    private var releasedAt = 0L

    /** True while either mode is holding the panel. */
    val isActive: Boolean get() = guarded

    private var window: LockWindow? = null
    private var sessionActive = false
    private var idleJob: Job? = null

    /**
     * The game the session holds (set by SessionService); its launcher icon is
     * drawn inside the lock ring. Null until a session names a package.
     */
    @Volatile
    var sessionPackage: String? = null

    /**
     * Hook the game bar installs so its handle stays clickable while the
     * guard overlay (same window type, added later) is on screen: the guard
     * fires this after its window is shown and the bar re-adds itself on top.
     */
    @Volatile
    var onWindowShown: (() -> Unit)? = null

    @Volatile
    private var lastTouch = SystemClock.uptimeMillis()

    /**
     * The power key during the guard is unmistakable user intent to take the
     * screen back: release instead of letting the re-blank invariant fight the
     * framework's brightness re-apply after unlock.
     */
    private var screenOffReceiver: BroadcastReceiver? = null

    @Volatile
    private var releasingBySystemOff = false

    /**
     * Written while the guard holds anything (backlight, cpu caps, refresh
     * pins) and deleted on release. A force-stop or crash skips
     * [deactivateOnMain] entirely, and the fresh process has no in-memory
     * undo list — this marker is what tells it at next session start that
     * leftover dark panel / floor clocks / 60Hz pins are ours to recover.
     */
    private val stateMarker = java.io.File(context.filesDir, "burnin-guard-active")

    private val watchdog = Runnable {
        Log.i(TAG, "watchdog: releasing the guard after max lock time")
        deactivate()
    }

    // ---------------------------------------------------------------- session

    /** Called by SessionService once the game bar is up: arms the idle timer. */
    fun onSessionStarted() {
        sessionActive = true
        recoverOrphanedState()
        lastTouch = SystemClock.uptimeMillis()
        val watcherLive = watcher?.start() == true
        if (!watcherLive) {
            Log.i(TAG, "input monitor unavailable; idle clock falls back to dumpsys power")
        }
        idleJob?.cancel()
        idleJob = ioScope.launch {
            // Without the input monitor the only touch evidence left is the
            // power service clock; if even that dump is unreadable we have no
            // signal and must not auto-activate while someone is playing.
            var clockMisses = 0
            while (isActive) {
                delay(IDLE_POLL_MS)
                val minutes = settings.idleMinutes
                if (guarded) {
                    // The display stack can rewrite the brightness node behind
                    // our back (power key cycle, brightness re-apply). While we
                    // hold the guard outside a preview, node == 0 must hold.
                    // The re-check inside the task matters: a release that
                    // happened while this task sat queued has already written
                    // its restore on the same executor, and going dark again
                    // after it would strand the panel with the guard gone.
                    if (window?.shouldReblack() == true) {
                        backlightExec.execute { if (guarded) backlight.setLevel(0) }
                    }
                } else {
                    // Safety net for a dark panel nobody owns: a re-blank that
                    // wrote zero just before the release flipped guarded, or a
                    // vendor path that pushed 0 while the pipeline re-applied
                    // brightness around the release. With no guard left nothing
                    // else rewrites the node, so the panel looked dead until a
                    // full screen cycle; re-run the restore for a short window
                    // after every release (cheap no-op unless it reads 0).
                    val sinceRelease = SystemClock.uptimeMillis() - releasedAt
                    if (releasedAt != 0L && sinceRelease in 0..HEAL_WINDOW_MS && power.isInteractive) {
                        backlightExec.execute { backlight.restore() }
                    }
                    if (minutes > 0 && settings.mode > 0) {
                        if (!power.isInteractive) {
                            // The screen is already off (timeout fired first): the
                            // panel is doing its job, the fallback clock is gone
                            // from the dump too, and the guard must not arm a
                            // black-on-black state. Re-arm for the next wake.
                            lastTouch = SystemClock.uptimeMillis()
                            clockMisses = 0
                            continue
                        }
                        if (!watcherLive) {
                            val act = PowerActivityClock.lastUserActivityUptime()
                            if (act == null) {
                                clockMisses++
                                if (clockMisses >= 3) {
                                    Log.i(TAG, "idle clock unreadable while awake; auto-entry stays off")
                                    break
                                }
                                continue
                            }
                            if (act > lastTouch) lastTouch = act
                        }
                        if (SystemClock.uptimeMillis() - lastTouch >= minutes * 60_000L) {
                            activate(settings.mode)
                        }
                    }
                }
            }
        }
    }

    /** Called by SessionService on teardown: releases everything. */
    fun onSessionEnded() {
        sessionActive = false
        sessionPackage = null
        idleJob?.cancel()
        idleJob = null
        watcher?.stop()
        watcher = null
        deactivate()
    }

    /**
     * A force-stop or crash mid-guard skips the release path completely: the
     * panel node stays at 0, the frequency policies keep the guard floor, the
     * refresh pins keep 60, and the fresh process has no undo list for any of
     * it (measured on begonia: force-stop during mode 2 left the backlight at
     * 0 and both clusters pinned at their minimum). The marker file is the
     * only thing that survives, so recovery keys off it and runs at session
     * start — while not guarding, since guarding would own the state itself.
     * The dark-node case additionally needs the interactive check: a screen
     * that is simply asleep reads 0 too, and waking it is the framework's job.
     */
    private fun recoverOrphanedState() {
        if (guarded || !stateMarker.exists()) return
        Log.i(TAG, "orphaned guard state from a dead process: recovering")
        if (power.isInteractive) backlightExec.execute { backlight.restore() }
        ioScope.launch {
            clocks.recoverCaps()
            refresh.clearStaleLock()
        }
        runCatching { stateMarker.delete() }
    }

    // ------------------------------------------------------------- activation

    /** Tile entry point: on -> off, off -> configured mode (overlay by default). */
    fun toggle() {
        if (guarded) deactivate() else activate(settings.mode.takeIf { it > 0 } ?: MODE_OVERLAY)
    }

    fun activate(preferredMode: Int) {
        handler.post { activateOnMain(preferredMode) }
    }

    fun deactivate() {
        handler.post { deactivateOnMain() }
    }

    private fun activateOnMain(preferredMode: Int) {
        if (guarded || !sessionActive) return
        if (!power.isInteractive) {
            // The panel is already asleep (screen timeout fired first): the
            // guard would only capture brightness 0, and unlocking it would
            // "restore" a black screen. Re-arm the idle clock instead.
            lastTouch = SystemClock.uptimeMillis()
            Log.i(TAG, "screen already asleep; guard activation skipped")
            return
        }
        guarded = true
        val mode = preferredMode.coerceIn(MODE_OVERLAY, MODE_BACKLIGHT)
        runCatching { stateMarker.writeText(mode.toString()) }

        if (screenOffReceiver == null) {
            screenOffReceiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context?, intent: Intent?) {
                    if (guarded) {
                        Log.i(TAG, "screen switched off while guarding; releasing")
                        releasingBySystemOff = true
                        deactivate()
                    }
                }
            }
            context.registerReceiver(
                screenOffReceiver,
                IntentFilter(Intent.ACTION_SCREEN_OFF)
            )
        }

        val lockWindow = LockWindow(mode) { deactivate() }
        lockWindow.show()
        window = lockWindow

        if (mode == MODE_BACKLIGHT) {
            backlightExec.execute {
                if (backlight.turnOff()) {
                    handler.post {
                        // The window may already be gone (instant unlock): in
                        // that case the restore ran too, so put the panel back.
                        if (guarded) window?.confirmBacklight()
                        else backlight.restore()
                    }
                } else {
                    Log.w(TAG, "backlight node unusable, falling back to overlay mode")
                    handler.post { window?.switchToOverlayLook() }
                }
            }
        }
        ioScope.launch {
            clocks.limit(settings.cpuLimitPercent)
            if (settings.lockRefreshRate) {
                refresh.lock()
            }
        }
        // Opt-in safety only: 0 (default) holds the guard until released, so
        // an unattended lock is never interrupted by a forced re-light.
        val maxLock = settings.maxLockMinutes
        if (maxLock > 0) handler.postDelayed(watchdog, maxLock * 60_000L)
        Log.i(TAG, "burn-in guard active (mode=$mode)")
    }

    private fun deactivateOnMain() {
        handler.removeCallbacks(watchdog)
        screenOffReceiver?.let { runCatching { context.unregisterReceiver(it) } }
        screenOffReceiver = null
        if (!guarded) return
        guarded = false
        runCatching { stateMarker.delete() }
        window?.dismiss()
        window = null
        lastTouch = SystemClock.uptimeMillis()
        releasedAt = lastTouch
        backlightExec.execute { backlight.restore() }
        // If the release was triggered by the screen switching off (power key
        // during the guard), the user just asked for a dark screen: restoring
        // the node/clocks is right, but waking the panel back up would undo
        // their intent and re-black would fight the framework. Skip the
        // wake insurance entirely; the next wake lets the system pipeline
        // apply the restored brightness on its own.
        val byUserOff = releasingBySystemOff
        releasingBySystemOff = false
        ioScope.launch {
            clocks.restore()
            refresh.restore()
            if (!byUserOff) {
                // Our KEEP_SCREEN_ON window was the only thing holding the
                // system inactivity timer at bay; if its countdown expired
                // while we held the screen (the user came back minutes after
                // the auto-entry), removing the window lets the dim->sleep
                // chain run immediately and the screen dies seconds after the
                // release. userActivity() restarts that countdown from now.
                refreshSystemInactivity()
                // Make the system retake and re-assert panel control. If the
                // screen state machine ever went OFF/DOZE while we held the
                // node, this is the only thing that visibly brings the picture
                // back (a bare node write stays stale), and re-writing the
                // user's own brightness setting makes the display pipeline
                // push the node again even when everything reports "awake but
                // dark". Both are no-ops in the normal path.
                RootShell.exec("input keyevent 224") // KEYCODE_WAKEUP
                RootShell.settingsGet("system", "screen_brightness")?.let {
                    RootShell.exec("settings put system screen_brightness $it")
                }
            }
        }
        Log.i(TAG, "burn-in guard released${if (byUserOff) " (screen off)" else ""}")
    }

    /**
     * Restart the framework user-inactivity countdown through
     * PowerManager.userActivity (signature USER_ACTIVITY) so releasing the
     * guard cannot land inside an already-expired screen timeout: the guard's
     * KEEP_SCREEN_ON was the only thing holding that timer, and its removal
     * would otherwise run the dim->sleep chain seconds later. Hidden public
     * API, reached by reflection like the rest of the hidden surface here;
     * constants: USER_ACTIVITY_EVENT_OTHER = 1, USER_ACTIVITY_FLAG_NO_DELAY = 1.
     */
    private fun refreshSystemInactivity() {
        try {
            PowerManager::class.java
                .getMethod(
                    "userActivity",
                    Long::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType
                )
                .invoke(power, SystemClock.uptimeMillis(), 1, 1)
            Log.i(TAG, "system inactivity clock refreshed on release")
            return
        } catch (t: Throwable) {
            Log.i(TAG, "userActivity unavailable (${t.cause?.javaClass?.simpleName ?: t.javaClass.simpleName}); injecting a no-op key")
        }
        // USER_ACTIVITY is signature|privileged: until the updated privapp
        // whitelist reaches the device (reflash + reboot), refresh through the
        // input pipeline instead. KEYCODE_BOOKMARK (142) is consumed nowhere
        // (no dialog even) yet still counts as user activity — measured on
        // begonia: the system inactivity stamp moves, nothing else reacts.
        RootShell.exec("input keyevent 142")
    }

    // ------------------------------------------------------------ lock window

    /**
     * Full-screen focusable overlay: swallows every touch, keeps the screen on,
     * and owns the volume keys so the release gestures cannot leak into the
     * game. Built programmatically so the feature adds no layout resources.
     */
    private inner class LockWindow(
        private val mode: Int,
        private val onUnlock: () -> Unit,
    ) {
        private val density = context.resources.displayMetrics.density
        private fun dp(v: Int) = (v * density).toInt()

        private val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
        }
        private var scrim: View? = null
        private var batteryReceiver: BroadcastReceiver? = null
        private var added = false

        private var lastVolumePressAt = 0L

        /** Set once the mode 2 backlight-off is confirmed; enables the preview. */
        private var backlightOn = false
        private var previewLit = false
        private val previewOff = Runnable {
            if (!previewLit) return@Runnable
            previewLit = false
            // Same release race as the idle-loop re-blank: if the guard was
            // dropped while this task sat queued (dismiss cannot cancel a
            // task that is already on the executor), re-blanking after the
            // restore would strand the panel dark with no guard in place.
            if (backlightOn) backlightExec.execute { if (guarded) backlight.setLevel(0) }
        }

        fun confirmBacklight() {
            backlightOn = true
        }

        /** True while we own the dark panel and no preview is running. */
        fun shouldReblack(): Boolean = backlightOn && added && !previewLit

        /**
         * Any touch during mode 2 lights the panel at the dim preview level
         * (the clock/ring become faintly visible) and re-blanks it a few
         * seconds after the last touch. Touches never unlock anything.
         */
        private fun onScreenTouch() {
            if (!backlightOn) return
            if (!previewLit) {
                previewLit = true
                val level = backlight.previewLevel
                backlightExec.execute { backlight.setLevel(level) }
            }
            handler.removeCallbacks(previewOff)
            handler.postDelayed(previewOff, PREVIEW_MS)
        }

        @SuppressLint("ClickableViewAccessibility")
        fun show() {
            val root = object : FrameLayout(context) {
                override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                    if (event.keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                        event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                    ) {
                        handleVolumeKey(event)
                        return true
                    }
                    return super.dispatchKeyEvent(event)
                }

                override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> onScreenTouch()
                    }
                    return super.dispatchTouchEvent(ev)
                }
            }
            scrim = root
            root.isClickable = true
            // The unlock ring scales up to 2.5x its layout size on drag;
            // without this the parents clip the overhanging (bottom) half.
            root.clipChildren = false
            content.clipChildren = false
            root.setBackgroundColor(
                if (mode == MODE_BACKLIGHT) Color.TRANSPARENT else overlayColor()
            )

            val clock = TextClock(context).apply {
                setFormat24Hour("kk:mm")
                setFormat12Hour("kk:mm")
                setTextColor(Color.rgb(235, 235, 235))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 34f)
            }
            content.addView(clock, matchWrap())

            val battery = TextView(context).apply {
                setTextColor(Color.rgb(215, 215, 215))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
                gravity = Gravity.CENTER
                setPadding(0, dp(2), 0, dp(10))
            }
            content.addView(battery, matchWrap())
            content.addView(createRing(), matchWrap())

            root.addView(
                content,
                FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER,
                )
            )

            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                        or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT,
            ).apply {
                softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
            try {
                windowManager.addView(root, params)
                added = true
                root.isFocusableInTouchMode = true
                root.requestFocus()
                // Same window type as the game bar handle: we were added last,
                // so we are on top of it. Let the bar lift itself back above
                // us, or the tile could not turn the guard off again.
                onWindowShown?.invoke()
            } catch (e: Exception) {
                Log.e(TAG, "cannot add the overlay window", e)
                added = false
            }

            batteryReceiver = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, i: Intent?) {
                    val level = i?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                    val scale = i?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                    if (level >= 0) {
                        val pct = level * 100 / scale
                        val charging =
                            (i?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
                        battery.text = if (charging) "$pct% ⚡" else "$pct%"
                    }
                }
            }.also {
                context.registerReceiver(it, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }
        }

        fun dismiss() {
            handler.removeCallbacks(previewOff)
            previewLit = false
            batteryReceiver?.let { runCatching { context.unregisterReceiver(it) } }
            batteryReceiver = null
            if (added) runCatching { windowManager.removeView(scrim) }
            added = false
        }

        /** Mode 2 -> mode 1 fallback when the backlight write failed. */
        fun switchToOverlayLook() {
            scrim?.setBackgroundColor(overlayColor())
        }

        private fun overlayColor(): Int =
            Color.argb((settings.overlayOpacity.coerceIn(80, 100) * 255 / 100), 0, 0, 0)

        private fun matchWrap() = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { gravity = Gravity.CENTER_HORIZONTAL }

        /**
         * Center ring: pressing it and dragging grows it exactly by the drag
         * distance (1 px moved = 1 px larger ring). Once it reaches
         * [UNLOCK_SCALE] times its base size the lock releases right there,
         * mid-drag. A plain tap (no drag) never unlocks.
         */
        @SuppressLint("ClickableViewAccessibility")
        private fun createRing(): View {
            val ringSize = dp(88)
            val ring = FrameLayout(context)
            ring.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.argb(30, 255, 255, 255))
                // The ring is the unlock affordance: keep its outline clearly
                // readable (especially in the dim mode 2 preview) so the app
                // icon reads as content INSIDE the circle, not as the circle.
                setStroke(dp(4), Color.rgb(215, 215, 215))
            }
            ring.addView(
                ImageView(context).apply {
                    // The running game's launcher icon, so the ring reads as
                    // "the lock on this game"; gray guard mark as fallback.
                    // Clearly smaller than the ring (clipped to a disc) so it
                    // sits inside the circle instead of becoming the circle.
                    val gameIcon = try {
                        sessionPackage?.let { context.packageManager.getApplicationIcon(it) }
                    } catch (e: Exception) {
                        null
                    }
                    if (gameIcon != null) {
                        setImageDrawable(gameIcon)
                        clipToOutline = true
                        outlineProvider = object : ViewOutlineProvider() {
                            override fun getOutline(view: View, outline: Outline) {
                                outline.setOval(0, 0, view.width, view.height)
                            }
                        }
                    } else {
                        setImageResource(R.drawable.ic_burnin)
                        setColorFilter(Color.rgb(150, 150, 150))
                    }
                },
                FrameLayout.LayoutParams(dp(56), dp(56), Gravity.CENTER)
            )
            var dragging = false
            var startX = 0f
            var startY = 0f
            ring.setOnTouchListener { v, ev ->
                when (ev.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        dragging = true
                        startX = ev.rawX
                        startY = ev.rawY
                        true
                    }
                    MotionEvent.ACTION_MOVE -> if (dragging) {
                        val drag = Math.hypot(
                            (ev.rawX - startX).toDouble(),
                            (ev.rawY - startY).toDouble()
                        ).toFloat()
                        val scale = (1f + drag / ringSize).coerceAtMost(UNLOCK_SCALE)
                        v.scaleX = scale
                        v.scaleY = scale
                        if (scale >= UNLOCK_SCALE) {
                            dragging = false
                            v.scaleX = 1f
                            v.scaleY = 1f
                            onUnlock()
                        }
                        true
                    } else false
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                        v.animate().scaleX(1f).scaleY(1f).setDuration(150).start()
                        true
                    }
                    else -> false
                }
            }
            ring.layoutParams = LinearLayout.LayoutParams(ringSize, ringSize).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                // Sit the ring (and the app icon inside it) clearly below the
                // clock/battery readout.
                topMargin = dp(32)
            }
            return ring
        }

        private fun handleVolumeKey(event: KeyEvent) {
            val now = SystemClock.uptimeMillis()
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                    if (now - lastVolumePressAt <= DOUBLE_PRESS_MS) {
                        onUnlock()
                    } else {
                        lastVolumePressAt = now
                    }
                }
                KeyEvent.ACTION_UP -> if (event.eventTime - event.downTime >= LONG_PRESS_MS) {
                    onUnlock()
                }
            }
        }

    }

    private var watcher: IdleInputWatcher? = IdleInputWatcher(context) {
        lastTouch = SystemClock.uptimeMillis()
    }

    companion object {
        private const val TAG = "GameSpaceBurnIn"
        const val MODE_OVERLAY = 1
        const val MODE_BACKLIGHT = 2
        private const val IDLE_POLL_MS = 5_000L
        private const val DOUBLE_PRESS_MS = 500L
        private const val LONG_PRESS_MS = 800L
        /** How long the mode 2 touch preview keeps the panel dimly lit. */
        private const val PREVIEW_MS = 5_000L
        /** Post-release window in which the poll re-asserts a stray-dark panel. */
        private const val HEAL_WINDOW_MS = 30_000L
        /** Ring growth at which the drag-unlock fires (2.5x base size). */
        private const val UNLOCK_SCALE = 2.5f
    }
}
