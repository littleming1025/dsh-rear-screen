package dev.dshrear.monitor

import android.animation.ValueAnimator
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.Gravity
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The rear-screen display: progress + live thinking tail, with
 * approval/question cards handled by touch. Designed for the Xiaomi 17 Pro
 * Max rear panel (976x596, camera strip on the left).
 */
class RearScreenActivity : AppCompatActivity() {

    companion object {
        /** True while this activity is the live task on the rear panel (display 1). The
         *  continuous-cover watchdog in MonitorService checks this: when false it re-posts
         *  the dashboard so the rear panel stays covered (and retries if the panel reset). */
        @Volatile var postedOnRear = false

        /** True while a launch/move is in flight, so the watchdog does not fire a duplicate
         *  launch. A duplicate relaunch of this singleTask activity yanks its task back to
         *  the main display (display 0) — the root cause of the dashboard flashing on the
         *  main screen and the phone becoming unusable. */
        @Volatile var launching = false

        /** The watchdog stays quiet until this epoch-ms. Set when the user exits (✕/back)
         *  so the official card page is reachable for a while before the cover resumes. */
        @Volatile var exitCooldownUntil = 0L

        /** Set when the user cleanly exits via the back gesture: the rear panel should stay
         *  on the official card page (wallpaper) and the watchdog must NOT re-post the
         *  dashboard. Cleared when the user taps "打开背屏界面" on the main panel, or when a
         *  new session is triggered. A double-tap wake (which does NOT set this) is restored
         *  by the watchdog re-asserting the live-but-covered card. */
        @Volatile var userExitedRear = false

        /** True while the dashboard is resumed (on screen). */
        @Volatile var isVisible = false

        /** How long after a manual exit the cover stays off before the watchdog resumes. */
        const val EXIT_COOLDOWN_MS = 3 * 60 * 1000L
    }

    private lateinit var titleView: TextView
    private lateinit var speedChip: TextView
    private lateinit var contextLen: TextView
    private lateinit var stepsScroll: ScrollView
    private lateinit var stepsContainer: LinearLayout
    private lateinit var pagerIndex: TextView
    private lateinit var ringView: StatusRingView
    private lateinit var engineToggle: TextView
    private lateinit var rootContent: LinearLayout

    // Timeline state: the step pinned to the top (focus view), and scroll-stick-to-bottom.
    private var pinnedStepId: String? = null
    private var pinnedStepRunning = false // pinned step was running → auto-collapse when it ends
    private var stickBottom = true
    // The pinned step's detail TextView, kept across live refreshes so updating its text
    // does NOT reset the scroll position (which used to flip stickBottom to false and break
    // both "follow the latest" and the auto-collapse-on-finish).
    private var pinnedDetailView: TextView? = null
    private var pinnedDetailStepId: String? = null
    private var lastTimelineSig: String? = null
    private var latestRunningAnimator: ValueAnimator? = null // pulse highlight on newest running step
    private var latestGlowView: TextView? = null // view the breathing glow is currently on
    private var latestGlowId: String? = null     // step id that glow belongs to
    private var collapseDiagDone = false // gate the auto-collapse decision log (avoid per-frame spam)
    private var pinnedWasLatest = false // pinned step was the newest step when pinned (supersede guard)

    // "Follow the latest" vs "user is reading". userLocked is set ONLY by the user's own
    // upward scroll — the scroll listener filters our own rebuild/scroll noise via inRebuild,
    // so growing content never looks like "the user scrolled up". While locked the timeline
    // freezes and the jump-to-latest button appears; tapping it (or scrolling back to the
    // bottom, or switching sessions) unlocks and resumes auto-follow.
    private var userLocked = false
    // True while a finger is down on the timeline: the gesture is unambiguously the user's,
    // so the scroll listener respects it even mid-rebuild and auto-follow stands down.
    private var userTouching = false
    // Scroll offset captured before a timeline rebuild; restored after layout while the
    // reader is locked so growing/refreshing content can't shove the view out of place.
    private var preservedScrollY = 0
    private var inRebuild = false // timeline is being rebuilt → ignore scroll-position noise
    private var followListener: ViewTreeObserver.OnGlobalLayoutListener? = null
    private lateinit var btnJumpLatest: ImageButton
    private var lastRenderedSessionId: String? = null

    private val prefs by lazy { Prefs(this) }

    private lateinit var approvalOverlay: FrameLayout
    private lateinit var approvalTool: TextView
    private lateinit var approvalDesc: TextView
    private lateinit var approvalScroll: ScrollView

    // Auto-loop the approval content when it is taller than the middle area: slow
    // scroll down, pause 1.2s at the bottom, jump to top, pause 1s, repeat.
    private val approvalHandler = Handler(Looper.getMainLooper())
    private var approvalScrollPhase = 0
    private val approvalAutoScroll: Runnable = object : Runnable {
        override fun run() {
            if (!::approvalScroll.isInitialized || !approvalScroll.isAttachedToWindow()) return
            if (approvalScroll.height == 0) { approvalHandler.postDelayed(this, 100); return }
            val child = approvalScroll.getChildAt(0) ?: return
            val maxScroll = child.height - approvalScroll.height
            if (maxScroll <= 0) return // content fits — nothing to loop
            if (approvalScrollPhase == 0) {
                if (approvalScroll.scrollY >= maxScroll) {
                    approvalScrollPhase = 1
                    approvalHandler.postDelayed(this, 1200) // pause at bottom
                } else {
                    approvalScroll.scrollBy(0, 2)
                    approvalHandler.postDelayed(this, 16)
                }
            } else {
                approvalScroll.scrollTo(0, 0) // loop back to top
                approvalScrollPhase = 0
                approvalHandler.postDelayed(this, 1000) // pause at top
            }
        }
    }

    private lateinit var questionOverlay: FrameLayout
    private lateinit var questionText: TextView
    private lateinit var questionOptions: LinearLayout
    private lateinit var pinnedHeader: TextView
    private var selectedQuestionOption: String? = null

    private lateinit var calibrationOverlay: FrameLayout
    private lateinit var calibrationView: CameraCalibrationView
    private var calibrating = false

    private var lastApprovalEventId: String? = null
    private var lastQuestionEventId: String? = null

    /** Direction of the last manual session page (+1 next / -1 prev), for the slide-in anim. */
    private var lastSwitchDir = 0

    /** Left/right fling on the card pages between sessions. */
    private val flingDetector by lazy {
        android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.2f && kotlin.math.abs(velocityX) > 180f) {
                    lastSwitchDir = if (dx < 0) 1 else -1
                    RearMonitor.switchSession(if (dx < 0) 1 else -1)
                    return true
                }
                return false
            }
        })
    }

    private val uiHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Single tap fires `action` once; holding the button repeats it every 80ms and
     *  stops when the finger lifts. Used by the calibration step ±buttons. */
    private fun autoRepeatButton(btn: Button, action: () -> Unit) {
        val repeater = object : Runnable {
            override fun run() {
                action()
                uiHandler.postDelayed(this, 80)
            }
        }
        btn.setOnClickListener { action() }
        btn.setOnLongClickListener {
            uiHandler.removeCallbacks(repeater)
            uiHandler.post(repeater)
            true
        }
        btn.setOnTouchListener { _, ev ->
            if (ev.actionMasked == android.view.MotionEvent.ACTION_UP ||
                ev.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                uiHandler.removeCallbacks(repeater)
            }
            false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_rear_screen)
        // Safety net: if we were created on the main display (setLaunchDisplayId refused,
        // or a relaunch yanked the task back), hide everything IMMEDIATELY so the dashboard
        // never flashes on the main screen. Content is only revealed once we are confirmed
        // on display 1; otherwise we finish. Preview mode intentionally stays on the main
        // display and is never hidden.
        if (!intent.getBooleanExtra("preview", false)) {
            launching = true
            if (!onRearDisplay()) {
                window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                findViewById<View>(android.R.id.content)?.visibility = View.INVISIBLE
            } else {
                postedOnRear = true
                // Created directly on the rear display (am start --display 1): no task move
                // is in flight, so clear the flag here. Otherwise `launching` stays true
                // forever and the watchdog silently stops re-asserting the cover — the
                // root cause of the card not returning after a double-tap wake.
                launching = false
            }
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        // Draw edge-to-edge over the camera cutout so the background fills the whole
        // panel; the dashboard avoids the calibrated lens circles instead of blanking
        // the entire left strip (see applyCameraAvoid).
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        // Edge-to-edge: the content frame must fill the whole panel. HyperOS insets the
        // content to a ~296px "safe area" on the left (the camera region) even with the
        // cutout mode above, which kept the calibration circles from ever reaching the
        // lenses. setDecorFitsSystemWindows(false) makes the content use the full width;
        // the dashboard still avoids the lenses itself via applyCameraAvoid.
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        // Back behaviour: "back" cleanly exits the dashboard (finish) so the rear panel
        // falls back to the official card page (wallpaper / Mijia / stock). The user can
        // reopen it any time from the main panel; auto-launch respects a manual exit.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Clean exit: finish so the rear panel falls back to the official card page
                // (wallpaper / Mijia / stock) AND stay there — set userExitedRear so the
                // watchdog does not re-post. It only resumes when the user taps
                // "打开背屏界面" or a new session is triggered.
                userExitedRear = true
                exitCooldownUntil = System.currentTimeMillis() + EXIT_COOLDOWN_MS
                finish()
            }
        })

        rootContent = findViewById(R.id.rootContent)
        titleView = findViewById(R.id.title)
        speedChip = findViewById(R.id.speedChip)
        contextLen = findViewById(R.id.contextLen)
        stepsScroll = findViewById(R.id.stepsScroll)
        stepsContainer = findViewById(R.id.stepsContainer)
        pagerIndex = findViewById(R.id.pagerIndex)
        ringView = findViewById(R.id.ringView)
        // Rings hug the calibrated lens circles so the status glow sits around the cutouts.
        ringView.circles = prefs.cameraCircles()
        engineToggle = findViewById(R.id.engineToggle)
        // Jump-to-latest button (visible only while the view is locked by an upward scroll).
        btnJumpLatest = findViewById(R.id.btnJumpLatest)
        btnJumpLatest.setOnClickListener { jumpToLatest() }
        // Timeline scroll: track whether the USER scrolled up to read (lock) or sits at the
        // bottom (follow). Our own rebuild/fullScroll moves are filtered via inRebuild, so
        // content growth is never misread as "the user scrolled up".
        stepsScroll.setOnScrollChangeListener { _, _, _, _, _ ->
            val c = stepsScroll.getChildAt(0)
            if (c != null) {
                val density = resources.displayMetrics.density
                val maxScroll = c.height - stepsScroll.height
                val d = maxScroll - stepsScroll.scrollY // how far above the bottom we are
                val atBottom = d <= (24 * density).toInt()
                stickBottom = atBottom
                // Hysteresis lock: engage past 24dp above the bottom (same sensitivity as
                // before), release only within 8dp of it. The 8–24dp dead-band stops
                // content-growth jitter from flickering the lock — each flicker used to let
                // auto-follow shove the view mid-read (the "被顶" bug). A finger-down still
                // overrides inRebuild so the gesture is never mistaken for rebuild noise.
                val newLock = if (userLocked) d > (8 * density).toInt() else d > (24 * density).toInt()
                if (!inRebuild || userTouching) {
                    if (newLock != userLocked) {
                        rearLog("背屏: 锁变 ${userLocked}→$newLock 离底=${d}px 触=$userTouching 重建=$inRebuild")
                    }
                    userLocked = newLock
                    btnJumpLatest.visibility = if (userLocked) View.VISIBLE else View.GONE
                }
            }
        }
        // Detect the user's finger on the timeline so their scroll is never mistaken for
        // rebuild noise (see the scroll listener). Returns false → ScrollView scrolls as normal.
        stepsScroll.setOnTouchListener { _, ev ->
            userTouching = ev.action == android.view.MotionEvent.ACTION_DOWN ||
                ev.action == android.view.MotionEvent.ACTION_MOVE
            false
        }
        updateEngineToggle()
        engineToggle.setOnClickListener {
            EngineSwitcher.toggle(lifecycleScope, this) { ok, msg ->
                toast(msg)
                updateEngineToggle()
                if (ok) {
                    // Pop the new 📱/🖥 icon and fade the timeline back in so the engine
                    // switch reads as a change, not a silent swap.
                    engineToggle.scaleX = 0.4f; engineToggle.scaleY = 0.4f
                    engineToggle.animate().scaleX(1f).scaleY(1f).setDuration(300)
                        .setInterpolator(android.view.animation.OvershootInterpolator(1.6f)).start()
                    stepsScroll.alpha = 0.25f
                    stepsScroll.animate().alpha(1f).setDuration(340).start()
                }
            }
        }
        approvalOverlay = findViewById(R.id.approvalOverlay)
        approvalTool = findViewById(R.id.approvalTool)
        approvalDesc = findViewById(R.id.approvalDesc)
        approvalScroll = findViewById(R.id.approvalScroll)
        questionOverlay = findViewById(R.id.questionOverlay)
        questionText = findViewById(R.id.questionText)
        questionOptions = findViewById(R.id.questionOptions)
        pinnedHeader = findViewById(R.id.pinnedHeader)
        pinnedHeader.setOnClickListener { unpinStep() }
        calibrationOverlay = findViewById(R.id.calibrationOverlay)
        calibrationView = findViewById(R.id.calibrationView)
        calibrationView.circles = prefs.cameraCircles() ?: calibrationView.circles
        findViewById<Button>(R.id.btnCalibSave).setOnClickListener { saveCalibration() }
        findViewById<Button>(R.id.btnCalibCancel).setOnClickListener { exitCalibration() }
        findViewById<Button>(R.id.btnCalibReset).setOnClickListener {
            calibrationView.circles = floatArrayOf(148f, 165f, 112f, 148f, 431f, 112f)
        }
        // Right-side control buttons: the camera cutout (left strip) can't be touched
        // and the edge-drag handles are too small to hit, so move + resize happen
        // through these buttons (index 0 = top lens, 1 = bottom lens).
        // Step granularity is user-adjustable (bottom step bar) and persisted in prefs.
        var nudgeStep = prefs.calibNudgeStep
        var resizeStep = prefs.calibResizeStep
        val stepMoveValue = findViewById<TextView>(R.id.stepMoveValue)
        val stepResizeValue = findViewById<TextView>(R.id.stepResizeValue)
        stepMoveValue.text = nudgeStep.toString()
        stepResizeValue.text = resizeStep.toString()
        autoRepeatButton(findViewById<Button>(R.id.btnStepMoveDown)) {
            nudgeStep = (nudgeStep - 1).coerceIn(1, 40)
            stepMoveValue.text = nudgeStep.toString(); prefs.calibNudgeStep = nudgeStep
        }
        autoRepeatButton(findViewById<Button>(R.id.btnStepMoveUp)) {
            nudgeStep = (nudgeStep + 1).coerceIn(1, 40)
            stepMoveValue.text = nudgeStep.toString(); prefs.calibNudgeStep = nudgeStep
        }
        autoRepeatButton(findViewById<Button>(R.id.btnStepResizeDown)) {
            resizeStep = (resizeStep - 1).coerceIn(1, 40)
            stepResizeValue.text = resizeStep.toString(); prefs.calibResizeStep = resizeStep
        }
        autoRepeatButton(findViewById<Button>(R.id.btnStepResizeUp)) {
            resizeStep = (resizeStep + 1).coerceIn(1, 40)
            stepResizeValue.text = resizeStep.toString(); prefs.calibResizeStep = resizeStep
        }
        findViewById<Button>(R.id.btnTopLeft).setOnClickListener { calibrationView.nudge(0, -nudgeStep, 0) }
        findViewById<Button>(R.id.btnTopRight).setOnClickListener { calibrationView.nudge(0, nudgeStep, 0) }
        findViewById<Button>(R.id.btnTopUp).setOnClickListener { calibrationView.nudge(0, 0, -nudgeStep) }
        findViewById<Button>(R.id.btnTopDown).setOnClickListener { calibrationView.nudge(0, 0, nudgeStep) }
        findViewById<Button>(R.id.btnTopSmaller).setOnClickListener { calibrationView.resize(0, -resizeStep.toFloat()) }
        findViewById<Button>(R.id.btnTopBigger).setOnClickListener { calibrationView.resize(0, resizeStep.toFloat()) }
        findViewById<Button>(R.id.btnBottomLeft).setOnClickListener { calibrationView.nudge(1, -nudgeStep, 0) }
        findViewById<Button>(R.id.btnBottomRight).setOnClickListener { calibrationView.nudge(1, nudgeStep, 0) }
        findViewById<Button>(R.id.btnBottomUp).setOnClickListener { calibrationView.nudge(1, 0, -nudgeStep) }
        findViewById<Button>(R.id.btnBottomDown).setOnClickListener { calibrationView.nudge(1, 0, nudgeStep) }
        findViewById<Button>(R.id.btnBottomSmaller).setOnClickListener { calibrationView.resize(1, -resizeStep.toFloat()) }
        findViewById<Button>(R.id.btnBottomBigger).setOnClickListener { calibrationView.resize(1, resizeStep.toFloat()) }

        // Position content clear of the camera lenses (calibrated circles when set,
        // else the conservative cutout-strip fallback).
        applyCameraAvoid()

        // Approve/reject/submit buttons drive the button→ring causality animation: on press
        // the button emits a ripple in its own colour; on release the figure-8 "catches" it
        // (incoming ripple + hit flash) then announces running with a blue ripple — and the
        // action fires. Colours match the buttons: 允许/提交 = brand blue, 拒绝/不回答 = red.
        val allowColor = getColor(R.color.ds_blue)
        val denyColor = getColor(R.color.red)
        wireActionButton(findViewById(R.id.btnApprove), allowColor) { RearMonitor.respondApproval(true) }
        wireActionButton(findViewById(R.id.btnReject), denyColor) { RearMonitor.respondApproval(false) }
        wireActionButton(findViewById(R.id.btnQuestionSubmit), allowColor) { submitQuestion() }
        wireActionButton(findViewById(R.id.btnQuestionReject), denyColor) { RearMonitor.rejectQuestion() }
        // Session paging is by swipe (flingDetector below); no on-screen ◀▶ or exit buttons.

        // Swipe left/right on the card to page between sessions.
        rootContent.setOnTouchListener { _, ev -> flingDetector.onTouchEvent(ev); true }

        // Preview mode (the main-panel "预览" button) stays on the default display;
        // the rear-screen button launches without the extra and moves itself to
        // display 1. Without this guard the preview would also jump away.
        rearLog("背屏: onCreate display=" + runCatching { display?.displayId?.toString() }.getOrNull() +
            " preview=" + intent.getBooleanExtra("preview", false) + " calibrate=" + intent.getBooleanExtra("calibrate", false))
        if (!intent.getBooleanExtra("preview", false) && !onRearDisplay()) moveToRearDisplayAsync()

        // Calibration mode: launched from the main panel's 校准 button. Show the
        // draggable lens circles on the rear panel instead of the dashboard.
        if (intent.getBooleanExtra("calibrate", false)) enterCalibration()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                RearMonitor.state.collect { render(it) }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isVisible = true
        if (onRearDisplay()) postedOnRear = true // keep the watchdog flag honest while we sit on the rear panel
        rearLog("背屏: onResume display=${display?.displayId} posted=$postedOnRear")
    }

    override fun onPause() {
        super.onPause()
        isVisible = false
        rearLog("背屏: onPause display=${display?.displayId}")
    }

    override fun onRestart() {
        super.onRestart()
        rearLog("背屏: onRestart display=${display?.displayId}")
    }

    override fun onStop() {
        super.onStop()
        rearLog("背屏: onStop display=${display?.displayId} posted=$postedOnRear")
    }

    override fun onDestroy() {
        // Clear the posted flags so the continuous-cover watchdog knows we are gone and can
        // re-post (and so a stale `true` never suppresses it). Leaving the rear panel via the
        // exit button sets exitCooldownUntil first, so the cover stays off for a while.
        postedOnRear = false
        launching = false
        latestRunningAnimator?.cancel()
        stopApprovalAutoScroll()
        super.onDestroy()
    }

    override fun onNewIntent(intent: android.content.Intent?) {
        super.onNewIntent(intent)
        rearLog("背屏: onNewIntent onRear=${onRearDisplay()} display=${display?.displayId}")
        // Re-triggered launch (button / watchdog / intent redelivery). If we are NOT on the
        // rear display — e.g. a relaunch yanked this singleTask back to the main display —
        // hide immediately so nothing flashes on the main screen, then retry the move.
        if (intent?.getBooleanExtra("preview", false) != true) {
            launching = true
            if (!onRearDisplay()) {
                window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
                findViewById<View>(android.R.id.content)?.visibility = View.INVISIBLE
                moveToRearDisplayAsync()
            } else {
                // Already on the rear display: no move in flight — clear the flag so the
                // watchdog is not blocked from re-asserting the cover later.
                launching = false
                postedOnRear = true // we ARE posted on the rear display — keep the flag honest so the watchdog stops re-posting
            }
        }
        if (intent?.getBooleanExtra("calibrate", false) == true) enterCalibration()
    }

    /**
     * Move this activity's own root task to the rear display (display 1).
     * HyperOS refuses `am start --display 1` for third-party apps, but the hidden
     * ATMS transaction `service call activity_task 50 <rootTaskId> <displayId>`
     * (moveRootTaskToDisplay) works — verified on Xiaomi 17 Pro Max / HyperOS 3.
     * A raw thread is used so the move is independent of activity lifecycle state.
     */
    /** True when this activity currently sits on the rear panel (display 1). */
    private fun onRearDisplay(): Boolean =
        android.os.Build.VERSION.SDK_INT >= 30 &&
            runCatching { display?.displayId == 1 }.getOrDefault(false)

    private fun moveToRearDisplayAsync() {
        // Fallback path (only when setLaunchDisplayId was refused and we are on the main
        // display). Content is already hidden by onCreate/onNewIntent; re-assert it here so
        // the dashboard never flashes on the main screen. Retry the move until we are
        // genuinely on display 1; reveal ONLY after landing. If the rear panel is unreachable
        // we FINISH instead of revealing on the main display (the old bug: it revealed on
        // the main screen, covering the phone and making it unusable).
        window.setBackgroundDrawable(android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT))
        findViewById<View>(android.R.id.content)?.visibility = View.INVISIBLE
        lifecycleScope.launch {
            var attempt = 0
            var lastOut = ""
            while (attempt < 12 && !onRearDisplay()) {
                attempt++
                lastOut = withContext(Dispatchers.IO) {
                    val rootId = Root.findRootTaskId("RearScreenActivity")
                    if (rootId == null) {
                        "no-task"
                    } else {
                        val r = Root.moveRootTaskToDisplay(rootId, 1)
                        val o = r?.output ?: ""
                        val ok = r != null && r.code == 0 && !o.contains("Exception", ignoreCase = true)
                        rearLog("背屏: moveRootTask($rootId→display1) try=$attempt ok=$ok")
                        if (ok) "ok" else o
                    }
                }
                delay(400)
            }
            if (onRearDisplay()) {
                findViewById<View>(android.R.id.content)?.visibility = View.VISIBLE
                window.setBackgroundDrawable(null)
                postedOnRear = true
                launching = false
                applyCameraAvoid() // re-apply the lens-avoid region now that we sit on display 1
                toast("背屏看板已就位；若背屏没亮，翻转手机点亮即可")
                rearLog("背屏: 已就位 display1")
            } else {
                // Never reveal on the main display — drop the activity instead.
                postedOnRear = false
                launching = false
                rearLog("背屏: 投放失败（12 次尝试后仍在主屏），退出 activity 避免遮挡主屏 last=$lastOut")
                finish()
            }
        }
    }

    /** Move this task back to the main display (display 0) so the user keeps a usable
     *  copy there; invoked by the back button while on the rear panel. */
    private fun recoverToMainDisplay() {
        Thread {
            val rootId = Root.findRootTaskId("RearScreenActivity")
            if (rootId == null) {
                rearLog("背屏: 收回主屏失败（未找到任务）")
                return@Thread
            }
            val r = Root.moveRootTaskToDisplay(rootId, 0)
            val ok = r != null && r.code == 0 && !(r.output ?: "").contains("Exception", ignoreCase = true)
            rearLog("背屏: 返回 → 收回主屏 display0 ok=$ok")
            runOnUiThread {
                toast(if (ok) "已收回主屏" else "收回失败，请在主屏重新打开")
            }
        }.start()
    }

    /**
     * Position the dashboard clear of the camera lenses. When the user has
     * calibrated (two lens circles saved in prefs), content starts just right of
     * the rightmost lens so every pixel around the lenses is usable; otherwise fall
     * back to the conservative cutout strip (real display cutout, else configured dp).
     */
    private fun applyCameraAvoid() {
        val density = resources.displayMetrics.density
        val circles = prefs.cameraCircles()
        val leftPx = if (circles != null) {
            val maxRight = Math.max(circles[0] + circles[2], circles[3] + circles[5])
            (maxRight + 8 * density).toInt()
        } else {
            var cut = -1
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                cut = runCatching {
                    windowManager.currentWindowMetrics.windowInsets
                        .getInsets(android.view.WindowInsets.Type.displayCutout()).left
                }.getOrDefault(-1)
            }
            if (cut > 0) cut else (prefs.cameraInsetDp * density).toInt()
        }
        rootContent.setPadding(leftPx, rootContent.paddingTop, rootContent.paddingRight, rootContent.paddingBottom)
        // Keep approval/question cards in the usable right region, clear of the camera.
        setOverlayInset(approvalOverlay, leftPx)
        setOverlayInset(questionOverlay, leftPx)
    }

    /** Shift an overlay so it occupies only the region right of the camera cutout. */
    private fun setOverlayInset(overlay: FrameLayout, marginStart: Int) {
        val lp = overlay.layoutParams as FrameLayout.LayoutParams
        if (lp.marginStart != marginStart) {
            lp.marginStart = marginStart
            overlay.layoutParams = lp
        }
    }

    /** Show the lens-calibration overlay on the rear panel (from the 校准 button). */
    private fun enterCalibration() {
        calibrating = true
        calibrationView.circles = prefs.cameraCircles() ?: calibrationView.circles
        rootContent.visibility = View.GONE
        approvalOverlay.visibility = View.GONE
        questionOverlay.visibility = View.GONE
        calibrationOverlay.visibility = View.VISIBLE
        calibrationView.post {
            val content = findViewById<View>(android.R.id.content)
            val root = calibrationOverlay.parent as? View
            rearLog("背屏: 校准 display=" + display?.displayId +
                " contentW=" + content?.width + " rootW=" + root?.width +
                " overlayW=" + calibrationOverlay.width + " overlayX=" + calibrationOverlay.x +
                " viewW=" + calibrationView.width + " viewX=" + calibrationView.x)
        }
        toast("把圆圈对齐到摄像头镜头，点「保存」")
    }

    /** Save the calibrated lens circles + return to the dashboard. */
    private fun saveCalibration() {
        prefs.saveCameraCircles(calibrationView.circles)
        rearLog("背屏: 已保存镜头校准 circles=" + calibrationView.circles.joinToString(",") { it.toInt().toString() })
        exitCalibration()
    }

    /** Leave calibration mode and show the dashboard with the new avoid region. */
    private fun exitCalibration() {
        calibrating = false
        calibrationOverlay.visibility = View.GONE
        rootContent.visibility = View.VISIBLE
        applyCameraAvoid()
    }

    private fun rearLog(msg: String) {
        if (!prefs.verboseLogs) return
        android.util.Log.i("dsh-rear", msg)
        runCatching {
            val f = java.io.File(getExternalFilesDir(null), "discover.log")
            f.appendText("[${java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())}] $msg\n")
        }
    }

    private fun toast(msg: String) =
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show()

    /** Reflect the currently-monitored engine on the 📱/🖥 toggle. */
    private fun updateEngineToggle() {
        engineToggle.text = EngineSwitcher.currentIcon(prefs)
    }

    private fun render(s: RearUiState) {
        if (calibrating) {
            // Dashboard is hidden during calibration; keep approval/question cards
            // from popping over the calibration overlay.
            approvalOverlay.visibility = View.GONE
            questionOverlay.visibility = View.GONE
            return
        }
        // Pager swipe / auto-follow switched sessions: clear the reading lock so the NEW
        // session's latest shows and auto-follow resumes (the "jump to latest on switch"
        // behavior), and force a timeline rebuild in case the two sessions share a signature.
        if (lastRenderedSessionId != null && lastRenderedSessionId != s.selectedSessionId) {
            userLocked = false
            btnJumpLatest.visibility = View.GONE
            lastTimelineSig = null
            animateSessionSwitch(lastSwitchDir)
        }
        lastRenderedSessionId = s.selectedSessionId
        val newTitle = s.title ?: "DSH 会话"
        if (titleView.text.toString() != newTitle) titleView.text = newTitle
        updateEngineToggle()

        // Auto-collapse: if the pinned step was running and has now finished (terminal status,
        // vanished, or superseded by newer steps), drop the pin so the view returns to the
        // timeline — BUT only while the user is still at the bottom following the live detail.
        // If they scrolled up to read earlier content, leave it open so the view doesn't jump.
        val pid = pinnedStepId
        if (pid != null && pinnedStepRunning) {
            val st = s.steps.lastOrNull { it.id == pid }
            val isLast = s.steps.lastOrNull()?.id == pid
            // Superseded: pinned was the newest step but newer steps exist now (the agent moved
            // on), even if this step's status was never marked done. Gated on pinnedWasLatest so
            // pinning an older step never auto-collapses it.
            val superseded = pinnedWasLatest && st != null && !isLast
            val finished = st == null || st.status != StepStatus.PENDING || superseded
            // Read the LIVE scroll position instead of the stickBottom field, which can lag
            // behind content growth (a detail refresh used to flip it false and block collapse).
            val atBottom = runCatching {
                val c = stepsScroll.getChildAt(0)
                c != null && stepsScroll.scrollY + stepsScroll.height >=
                    c.height - (24 * resources.displayMetrics.density).toInt()
            }.getOrNull() ?: stickBottom
            if (finished && !collapseDiagDone) {
                collapseDiagDone = true
                rearLog("背屏: 折叠判定 pid=$pid 状态=${st?.status} 顶替=$superseded stickBottom字段=$stickBottom 实时在底=$atBottom")
            }
            if (finished && atBottom) {
                pinnedStepId = null
                pinnedStepRunning = false
                rearLog("背屏: ✅ 步骤结束自动折叠 pid=$pid")
            }
        }

        // Pager position over the displayable sessions (most recent first).
        val sessions = RearMonitor.displaySessions()
        val idx = sessions.indexOfFirst { it.sessionId == s.selectedSessionId }
        pagerIndex.text = if (sessions.isEmpty()) "" else "${idx + 1}/${sessions.size}"

        // Row 2 left: context length + token speed. The rings around the lenses carry
        // the state colour (blue=working, amber=needs attention, green=done, gray=off).
        contextLen.text = s.contextTokens?.let { "上下文 ${formatTokens(it)}" } ?: ""
        speedChip.text = s.tokenSpeed?.let { "⚡ ${Math.round(it)} tok/s" } ?: ""

        // Camera-cutout status rings hugging the lenses. The state shown is the SELECTED
        // session's own running flag (per-session, from session/list + status events), so the
        // rings change when the user pages between sessions — not a single global activity flag.
        val needsAttention = s.approval != null || s.question != null
        val selRunning = s.sessions.firstOrNull { it.sessionId == s.selectedSessionId }?.running
            ?: s.running
        ringView.mode = when {
            !s.connected -> StatusRingView.Mode.OFF
            needsAttention -> StatusRingView.Mode.NEEDS
            selRunning -> StatusRingView.Mode.WORKING
            else -> StatusRingView.Mode.DONE
        }

        // Timeline: assistant text + action steps, chronological, newest at bottom.
        // Rebuild only when the content signature changes (live text/steps update it).
        val sig = buildString {
            append(s.texts.size).append('/').append(s.steps.size).append('/')
            append(s.texts.lastOrNull()?.text?.length ?: 0).append('/')
            append(s.steps.lastOrNull()?.id ?: "").append('/')
            append(s.steps.lastOrNull()?.status ?: "")
            // The pinned step's detail refreshes live while it is open (e.g. thinking
            // keeps growing). Collapsed rows show only the title, so their detail
            // changes must NOT rebuild the timeline.
            append('/').append(pinnedStepId ?: "")
            if (pinnedStepId != null) {
                append('/').append(s.steps.lastOrNull { it.id == pinnedStepId }?.detail?.length ?: -1)
            }
        }
        if (sig != lastTimelineSig) {
            lastTimelineSig = sig
            rebuildTimeline(s.texts, s.steps)
        }

        // Approval card
        val approval = s.approval
        if (approval == null) {
            approvalOverlay.visibility = View.GONE
            lastApprovalEventId = null
            stopApprovalAutoScroll()
        } else {
            approvalOverlay.visibility = View.VISIBLE
            if (lastApprovalEventId != approval.eventId) {
                lastApprovalEventId = approval.eventId
                approvalTool.text = "🔧 ${approval.toolName}"
                approvalDesc.text = approval.describe()
                startApprovalAutoScroll()
            }
        }

        // Question card
        val question = s.question
        if (question == null || question.questions.isEmpty()) {
            questionOverlay.visibility = View.GONE
            lastQuestionEventId = null
            selectedQuestionOption = null
        } else {
            questionOverlay.visibility = View.VISIBLE
            if (lastQuestionEventId != question.eventId) {
                lastQuestionEventId = question.eventId
                selectedQuestionOption = null
                val q = question.questions.first()
                questionText.text = buildString {
                    append(q.question)
                    if (q.detail != null) append("\n\n").append(q.detail.take(400))
                }
                renderQuestionOptions(q.options)
            }
        }
    }

    private fun formatTokens(n: Long): String =
        if (n >= 1000) String.format(java.util.Locale.US, "%.1fk", n / 1000.0) else n.toString()

    /** Start the approval content auto-loop (only actually scrolls when it overflows). */
    private fun startApprovalAutoScroll() {
        stopApprovalAutoScroll()
        approvalScrollPhase = 0
        if (::approvalScroll.isInitialized) approvalScroll.scrollTo(0, 0)
        approvalHandler.postDelayed(approvalAutoScroll, 800) // let the user start reading
    }

    private fun stopApprovalAutoScroll() {
        approvalHandler.removeCallbacks(approvalAutoScroll)
        if (::approvalScroll.isInitialized) approvalScroll.scrollTo(0, 0)
    }

    /** Pin a step to the top of the timeline (focus view) so its detail can be read
     *  live and collapsed with one tap on the fixed header. */
    private fun pinStep(id: String) {
        pinnedStepId = id
        collapseDiagDone = false
        val s = RearMonitor.state.value
        pinnedStepRunning = s.steps.lastOrNull { it.id == id }?.status == StepStatus.PENDING
        pinnedWasLatest = s.steps.lastOrNull()?.id == id
        rearLog("背屏: pinStep id=$id running=$pinnedStepRunning 最新=${pinnedWasLatest} 共${s.steps.size}步")
        rebuildTimeline(s.texts, s.steps)
    }

    /** Collapse the pinned step and restore the normal timeline. */
    private fun unpinStep() {
        rearLog("背屏: unpinStep(手动点标题收起) pid=$pinnedStepId")
        pinnedStepId = null
        pinnedStepRunning = false
        pinnedWasLatest = false
        collapseDiagDone = false
        // Collapsing the focus view means "done reading this step" — go back to the LIVE
        // timeline at the newest content. Without this, a reading lock left over from
        // scrolling the detail (plus a small/zero preservedScrollY from that detail) would
        // dump the reader at the OLDEST end of the whole session history after the rebuild.
        userLocked = false
        btnJumpLatest.visibility = View.GONE
        val s = RearMonitor.state.value
        rebuildTimeline(s.texts, s.steps)
    }

    private fun statusColor(status: StepStatus): Int = when (status) {
        StepStatus.OK -> getColor(R.color.ok_green)
        StepStatus.FAIL -> getColor(R.color.red)
        StepStatus.PENDING -> getColor(R.color.ds_blue)
    }

    /** Render question options as selectable rows; tap selects, 提交 submits. No custom
     *  text on the rear panel — free-form answers stay on the main screen. Options use
     *  MarqueeTextView so long labels scroll instead of truncating. */
    private fun renderQuestionOptions(options: List<QuestionOption>) {
        questionOptions.removeAllViews()
        val density = resources.displayMetrics.density
        val padH = (10 * density).toInt()
        val padV = (8 * density).toInt()
        for (opt in options.take(5)) {
            val selected = opt.label == selectedQuestionOption
            val item = MarqueeTextView(this).apply {
                text = (if (selected) "✓ " else "") + opt.label
                textSize = 13f
                setTextColor(getColor(R.color.text))
                alpha = if (selected) 1.0f else 0.6f
                setBackgroundResource(R.drawable.bg_option)
                setPadding(padH, padV, padH, padV)
                isClickable = true
                setOnClickListener {
                    selectedQuestionOption = opt.label
                    val q = RearMonitor.state.value.question?.questions?.firstOrNull()
                    if (q != null) renderQuestionOptions(q.options)
                }
            }
            val lp = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            lp.topMargin = (6 * density).toInt()
            questionOptions.addView(item, lp)
        }
    }

    /** Wire an action button: press (ACTION_DOWN) emits a ripple in [color] from the button;
     *  release (click) fires the figure-8 causality pulse + [onAction]. The touch listener
     *  returns false so the button keeps its normal press/click behaviour. */
    private fun wireActionButton(button: Button, color: Int, onAction: () -> Unit) {
        button.setOnTouchListener { v, ev ->
            if (ev.action == android.view.MotionEvent.ACTION_DOWN) {
                val b = IntArray(2); v.getLocationOnScreen(b)
                val r = IntArray(2); ringView.getLocationOnScreen(r)
                ringView.emitButtonRipple(
                    (b[0] + v.width / 2f) - r[0],
                    (b[1] + v.height / 2f) - r[1],
                    color,
                )
            }
            false
        }
        button.setOnClickListener {
            ringView.buttonPulse(color)
            onAction()
        }
    }

    /** Submit the selected question option. */
    private fun submitQuestion() {
        val sel = selectedQuestionOption
        if (sel == null) { toast("请先选择一个选项"); return }
        RearMonitor.answerQuestion(listOf(sel))
        selectedQuestionOption = null
    }

    /**
     * Render the session timeline. Two modes:
     *  - Normal: assistant text blocks + action steps merged chronologically (newest at
     *    bottom); tapping a step pins it (focus view).
     *  - Pinned: the step's header is fixed at the top of the card (tap to collapse) and
     *    the scrolling area below shows just that step's live-refreshing detail.
     */
    private fun rebuildTimeline(texts: List<TextBlock>, steps: List<StepItem>) {
        // Capture the follow intent BEFORE touching the views. The rebuild clears and re-adds
        // the timeline; whether the scroll ends up "at the bottom" depends on the new content
        // height, so reading the live position afterwards is unreliable. userLocked is the
        // user's real intent (set only by their own scroll — the listener filters our rebuild
        // noise via inRebuild), so it's the right thing to branch on.
        val shouldFollow = !userLocked
        inRebuild = true
        preservedScrollY = stepsScroll.scrollY // remember the reader's spot across the rebuild
        rearLog("背屏: 重建 follow=$shouldFollow 锁=$userLocked 触=$userTouching 存Y=$preservedScrollY 现Y=${stepsScroll.scrollY}")
        val density = resources.displayMetrics.density
        val padV = (3 * density).toInt()
        val padH = (5 * density).toInt()
        val fmt = java.text.SimpleDateFormat("HH:mm", java.util.Locale.US)

        val latestRunningId = steps.lastOrNull { it.status == StepStatus.PENDING }?.id
        // Only stop the pulse when no step is running anymore. Keeping the animator alive
        // across rebuilds of the SAME view makes the breathing glow smooth — blindly
        // restarting it on every rebuild made the expanded (pinned) step's glow stutter
        // (detail refreshes ~400ms) while the collapsed row's stayed smooth.
        if (latestRunningId == null) {
            latestRunningAnimator?.cancel()
            latestRunningAnimator = null
            latestGlowView = null
            latestGlowId = null
        }

        val pinnedId = pinnedStepId
        val pinnedStep = if (pinnedId != null) steps.lastOrNull { it.id == pinnedId } else null
        if (pinnedId != null && pinnedStep == null) pinnedStepId = null // trimmed/switched

        if (pinnedStep != null) {
            pinnedHeader.visibility = View.VISIBLE
            val timeStr = if (pinnedStep.time > 0) fmt.format(java.util.Date(pinnedStep.time)) else "--:--"
            val isLatestPinned = pinnedStep.id == latestRunningId
            val head = "▾ ${pinnedStep.icon} ${pinnedStep.title}  $timeStr"
            val baseColor = statusColor(pinnedStep.status)
            pinnedHeader.text = head
            pinnedHeader.setTextColor(baseColor)
            pinnedHeader.setTypeface(pinnedHeader.typeface, android.graphics.Typeface.BOLD)
            if (isLatestPinned) {
                // Same "latest progress" glow as the collapsed row, so the marker stays
                // consistent whether the step is folded (timeline row) or open (header).
                startLatestGlow(pinnedHeader, baseColor, pinnedStep.id)
            } else {
                // Pinned step is no longer the newest running one — stop the glow so it
                // doesn't keep pulsing on a stale header.
                latestRunningAnimator?.cancel()
                latestRunningAnimator = null
                latestGlowView = null
                latestGlowId = null
            }
            val sameStep = pinnedDetailStepId == pinnedStep.id && pinnedDetailView != null
            if (!sameStep) {
                // Newly opened step: the user explicitly pinned it to read/follow THIS step,
                // so clear any reading lock and follow its live detail.
                userLocked = false
                btnJumpLatest.visibility = View.GONE
                stepsContainer.removeAllViews()
                val tv = TextView(this).apply {
                    text = pinnedStep.detail
                    textSize = 12f
                    setTextColor(getColor(R.color.dim))
                    setPadding(0, padH, 0, padH)
                }
                stepsContainer.addView(tv)
                pinnedDetailView = tv
                pinnedDetailStepId = pinnedStep.id
                // Follow the detail's growth once it is laid out (scheduleFollowLatest keeps
                // inRebuild set until then, so the layout pass isn't read as a user scroll).
                scheduleFollowLatest(true)
            } else {
                // Live refresh of the same step: change text only, keep the scroll put.
                pinnedDetailView!!.text = pinnedStep.detail
                // "Reading freeze": follow the detail's growth ONLY while the reader hasn't
                // locked the view. The text keeps updating underneath either way — tap the
                // jump button (or scroll back to the bottom) to resume following.
                scheduleFollowLatest(!userLocked)
            }
            return
        }

        // Normal timeline.
        pinnedHeader.visibility = View.GONE
        stepsContainer.removeAllViews()
        pinnedDetailView = null
        pinnedDetailStepId = null
        val entries = ArrayList<Pair<Long, Any>>(texts.size + steps.size)
        for (t in texts) entries.add(t.time to t)
        for (st in steps) entries.add(st.time to st)
        entries.sortBy { it.first }
        for ((_, item) in entries) {
            when (item) {
                is TextBlock -> {
                    val tv = TextView(this).apply {
                        text = item.text
                        textSize = 13f
                        setTextColor(getColor(R.color.text))
                        setPadding(0, padH, 0, padH)
                    }
                    stepsContainer.addView(tv)
                }
                is StepItem -> {
                    val isLatestRunning = item.id == latestRunningId
                    val timeStr = if (item.time > 0) fmt.format(java.util.Date(item.time)) else "--:--"
                    val arrow = if (isLatestRunning) "▶ " else "▸ "
                    val head = "$arrow${item.icon} ${item.title}  $timeStr"
                    val baseColor = statusColor(item.status)
                    val row = TextView(this).apply {
                        text = head
                        textSize = 12.5f
                        maxLines = 1
                        ellipsize = android.text.TextUtils.TruncateAt.END
                        setPadding(0, padV, 0, padV)
                        isClickable = true
                        setTextColor(baseColor)
                        if (isLatestRunning) setTypeface(typeface, android.graphics.Typeface.BOLD)
                        setOnClickListener { pinStep(item.id) }
                    }
                    stepsContainer.addView(row)
                    if (isLatestRunning) {
                        // Breathing glow so the newest running step reads as "active".
                        startLatestGlow(row, baseColor, item.id)
                    }
                }
            }
        }
        // Follow the latest only if the user hasn't locked the view (scrolled up to read).
        scheduleFollowLatest(shouldFollow)
    }

    /**
     * Follow-the-latest scheduling. Deciding "am I at the bottom?" AFTER a rebuild is
     * unreliable (content has grown, the position read is stale), so the intent is captured
     * up front and the actual scroll runs in a one-shot [ViewTreeObserver.OnGlobalLayoutListener]
     * — i.e. after the layout pass has finalized the new content height and before the frame is
     * drawn, so the user never sees a flash of stale content. [inRebuild] stays set until then,
     * so the layout-induced scroll changes aren't mistaken for a user scroll.
     */
    private fun scheduleFollowLatest(follow: Boolean) {
        followListener?.let {
            runCatching { stepsScroll.viewTreeObserver.removeOnGlobalLayoutListener(it) }
        }
        followListener = null
        if (!follow) {
            // Locked: the rebuild clears and re-adds the timeline, which can clamp scrollY
            // (a ScrollView collapses its content during removeAllViews). Restore the captured
            // offset once the new content is laid out so the reading position truly freezes.
            // The restore runs while inRebuild is still set so the scroll listener ignores it.
            val target = preservedScrollY
            val restore = object : ViewTreeObserver.OnGlobalLayoutListener {
                override fun onGlobalLayout() {
                    runCatching { stepsScroll.viewTreeObserver.removeOnGlobalLayoutListener(this) }
                    if (followListener === this) followListener = null
                    if (userLocked && target > 0) {
                        rearLog("背屏: ↩︎ 恢复位置→$target (锁=$userLocked 现Y=${stepsScroll.scrollY})")
                        stepsScroll.scrollY = target
                    }
                    inRebuild = false
                }
            }
            followListener = restore
            stepsScroll.viewTreeObserver.addOnGlobalLayoutListener(restore)
            return
        }
        val listener = object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                runCatching { stepsScroll.viewTreeObserver.removeOnGlobalLayoutListener(this) }
                if (followListener === this) followListener = null
                inRebuild = false
                // Re-check the lock: the user may have grabbed the scroll while we rebuilt.
                // Also stand down while a finger is down — never shove the view mid-gesture.
                if (!userLocked && !userTouching) {
                    rearLog("背屏: ⤓ 跟随滚到底 (锁=$userLocked)")
                    stepsScroll.fullScroll(View.FOCUS_DOWN)
                }
            }
        }
        followListener = listener
        stepsScroll.viewTreeObserver.addOnGlobalLayoutListener(listener)
    }

    /** Jump-to-latest button: unlock, hide the button, and scroll to the newest content. */
    private fun jumpToLatest() {
        userLocked = false
        btnJumpLatest.visibility = View.GONE
        stepsScroll.post { stepsScroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** Slide + fade the header and timeline in from the swipe direction when the session changes,
     *  so paging between sessions reads as a movement instead of an instant swap. */
    private fun animateSessionSwitch(dir: Int) {
        val from = (if (dir >= 0) 1 else -1) * 36f
        val dec = android.view.animation.DecelerateInterpolator()
        titleView.translationX = from; titleView.alpha = 0.25f
        stepsScroll.translationX = from; stepsScroll.alpha = 0.25f
        titleView.animate().translationX(0f).alpha(1f).setDuration(240).setInterpolator(dec).start()
        stepsScroll.animate().translationX(0f).alpha(1f).setDuration(240).setInterpolator(dec).start()
    }

    /**
     * "Latest running" glow: the row/header breathes in brightness AND shifts toward a
     * bright accent, so the newest active step reads as clearly "alive". Used for both the
     * collapsed timeline row and the open (pinned) header so the marker is consistent.
     */
    private fun startLatestGlow(view: TextView, baseColor: Int, id: String) {
        // Same view + same step already breathing: let the pulse keep running instead of
        // resetting it. Resetting on every rebuild is what made the expanded step's glow
        // stutter while the collapsed row's stayed smooth.
        if (latestRunningAnimator?.isRunning == true && latestGlowView === view && latestGlowId == id) {
            return
        }
        latestRunningAnimator?.cancel()
        latestGlowView = view
        latestGlowId = id
        val bright = lerpColor(baseColor, 0xFFFFFFFF.toInt(), 0.5f)
        latestRunningAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1050
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener {
                val v = it.animatedValue as Float
                view.alpha = 0.68f + 0.32f * v
                view.setTextColor(lerpColor(baseColor, bright, v))
            }
            start()
        }
    }

    private fun lerpColor(a: Int, b: Int, t: Float): Int {
        val ar = (a shr 16) and 0xFF; val ag = (a shr 8) and 0xFF; val ab = a and 0xFF
        val br = (b shr 16) and 0xFF; val bg = (b shr 8) and 0xFF; val bb = b and 0xFF
        val rr = (ar + (br - ar) * t).toInt().coerceIn(0, 255)
        val rg = (ag + (bg - ag) * t).toInt().coerceIn(0, 255)
        val rb = (ab + (bb - ab) * t).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (rr shl 16) or (rg shl 8) or rb
    }
}
