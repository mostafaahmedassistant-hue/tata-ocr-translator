package com.arslan.textgrab

// Floating mode added 2026-12-17 (personal fork of TextGrab, MIT — see LICENSE).
// A draggable bubble floats over other apps; tapping it captures the current
// screen through the existing accessibility CaptureService, runs the existing
// on-device OCR + translation pipeline, and shows the translated lines in
// place in a full-screen overlay. Tap ✕ (or the bubble) to dismiss; long-press
// the bubble to stop the service. No new network use: OCR/translation stay
// on-device with the default engine.

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.ContextThemeWrapper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlin.math.abs
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeout
import java.io.File

class FloatingService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var wm: WindowManager
    private var bubble: FrameLayout? = null
    private var bubbleLabel: TextView? = null
    private var bubbleParams: WindowManager.LayoutParams? = null
    private var panel: View? = null
    private var panelParams: WindowManager.LayoutParams? = null
    private var panelMinimized = false
    private var panelAspect = 1f // captured image height/width
    private var headerTitle: View? = null
    private var headerBtns: List<View> = emptyList()
    private var work: Job? = null
    @Volatile private var stage = "idle"
    @Volatile private var workStartedAt = 0L
    private fun setStage(name: String) {
        stage = name
        log("stage=$name elapsed=${System.currentTimeMillis()-workStartedAt}ms")
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notification(),
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notification())
        }
        showBubble()
    }

    override fun onDestroy() {
        work?.cancel()
        scope.cancel()
        removePanel()
        bubble?.let { runCatching { wm.removeView(it) } }
        bubble = null; bubbleLabel = null
        super.onDestroy()
    }

    private fun notification(): Notification {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Floating translate", NotificationManager.IMPORTANCE_LOW))
        val stop = PendingIntent.getService(this, 1,
            Intent(this, FloatingService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_search)
            .setContentTitle("TextGrab floating")
            .setContentText("Tap the bubble to translate the screen. Long-press it to stop.")
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .setOngoing(true)
            .build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> stopSelf()
            ACTION_TEST -> { log("ACTION_TEST received"); onBubbleTap() }
            else -> { log("service start v$VERSION"); Toast.makeText(this, "Floating v$VERSION bubble on", Toast.LENGTH_SHORT).show() }
        }
        return START_STICKY
    }

    private fun overlayParams(w: Int, h: Int, focusable: Boolean) =
        WindowManager.LayoutParams(w, h,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                if (focusable) 0 else WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT)

    private fun removeBubble() {
        log("close-badge: remove bubble")
        work?.cancel(); work = null; removePanel()
        bubble?.let { runCatching { wm.removeView(it) } }
        bubble = null; bubbleLabel = null
        Toast.makeText(this,
            "Bubble removed \u2014 Start bubble in Tata floating to bring it back",
            Toast.LENGTH_LONG).show()
        stopSelf()
    }

    private fun showBubble() {
        if (bubble != null) return
        val size = dp(64)
        val view = TextView(this).apply {
            text = "文A"
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            isClickable = true
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xE61B6AC9.toInt())
                setStroke(dp(2), Color.WHITE)
            }
            elevation = dp(6).toFloat()
        }
        // Small \u2715 badge on the bubble corner removes the bubble itself
        // (stops service); normal tap/drag on the bubble never hits it.
        val badge = TextView(this).apply {
            text = "\u2715"; textSize = 13f; setTextColor(Color.WHITE)
            gravity = Gravity.CENTER; isClickable = true
            contentDescription = "Remove bubble"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(0xE6C62828.toInt())
                setStroke(dp(2), Color.WHITE)
            }
            elevation = dp(8).toFloat()
            setOnClickListener { removeBubble() }
        }
        val container = FrameLayout(this).apply {
            addView(view, FrameLayout.LayoutParams(size, size,
                Gravity.BOTTOM or Gravity.START))
            addView(badge, FrameLayout.LayoutParams(dp(30), dp(30),
                Gravity.TOP or Gravity.END))
        }
        val params = overlayParams(dp(78), dp(78), focusable = false).apply {
            gravity = Gravity.TOP or Gravity.LEFT // absolute: START=RIGHT in RTL inverts drag
            x = resources.displayMetrics.widthPixels - dp(90); y = dp(180)
        }
        var downX = 0f; var downY = 0f; var startX = 0; var startY = 0
        var downAt = 0L
        view.setOnTouchListener { v, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = e.rawX; downY = e.rawY
                    startX = params.x; startY = params.y
                    downAt = e.eventTime
                    // Immediate proof the touch arrived (v2 gave none).
                    v.alpha = 0.55f
                    log("DOWN v$VERSION")
                    Toast.makeText(this, "v$VERSION tap…", Toast.LENGTH_SHORT).show()
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (e.rawX - downX).toInt(); val dy = (e.rawY - downY).toInt()
                    if (abs(dx) + abs(dy) > dp(20)) {
                        params.x = startX + dx; params.y = startY + dy
                        runCatching { wm.updateViewLayout(container, params) }
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.alpha = 1f
                    val dist = abs(e.rawX - downX) + abs(e.rawY - downY)
                    val held = e.eventTime - downAt
                    log("UP dist=${dist.toInt()}px held=${held}ms")
                    when {
                        // Tap decided by distance at UP only — no latch that
                        // a mid-press drift can trip (suspected v2 failure).
                        dist <= dp(48) && held > 700 -> removeBubble()
                        dist <= dp(48) -> onBubbleTap()
                        else -> log("drag end, no tap")
                    }
                    true
                }
                MotionEvent.ACTION_CANCEL -> { v.alpha = 1f; log("CANCEL"); true }
                else -> false
            }
        }
        bubble = container; bubbleLabel = view; bubbleParams = params
        wm.addView(container, params)
        log("bubble shown v$VERSION")
    }

    private fun feedback(msg: String) {
        log(msg)
        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
        bubbleLabel?.text = "…"
    }
    private fun log(msg: String) {
        runCatching { File(filesDir, "floating-errors.txt").appendText("${System.currentTimeMillis()} $msg\n") }
    }
    private fun onBubbleTap() {
        val active = work?.isActive == true
        val age = System.currentTimeMillis() - workStartedAt
        if (active) { // tap while working = stop now, no auto-retry; next tap starts fresh
            log("manual-stop stage=$stage age=${age}ms")
            work?.cancel(); work = null; removePanel()
            bubble?.visibility = View.VISIBLE; bubbleLabel?.text = "文A"
            feedback("Stopped"); bubbleLabel?.text = "文A"; return
        } else if (panel != null && panelMinimized) {
            panel?.visibility = View.VISIBLE; panelMinimized = false
            log("panel restored"); bubbleLabel?.text="文A"; return
        } else if (panel != null) {
            panel?.visibility = View.GONE; panelMinimized = true
            log("panel minimized"); feedback("Minimized — tap bubble to restore, ✕ on panel to remove")
            bubbleLabel?.text="文A"; return
        }
        val capture = CaptureService.instance.value
        if (capture == null) { feedback("Capture service not connected: enable TextGrab screen capture in Accessibility"); bubbleLabel?.text="文A"; return }
        workStartedAt = System.currentTimeMillis()
        lateinit var job: Job
        job = scope.launch {
            try {
                withTimeout(60000) {
                    setStage("capture"); feedback("Capturing screen…")
                    bubble?.visibility = View.INVISIBLE
                    delay(150)
                    val bitmap = try { capture.capture() } catch (e: Exception) {
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        log("capture exception ${e.javaClass.simpleName}: ${e.localizedMessage}"); null
                    }
                    bubble?.visibility = View.VISIBLE
                    if (bitmap == null) { feedback("Capture failed. Try again."); return@withTimeout }
                    setStage("panel")
                    val ocrView = showPanel(bitmap)
                    setStage("ocr"); feedback("Reading text…")
                    val ocrStart = System.currentTimeMillis()
                    val reading = OcrEngine.read(bitmap)
                    var result = reading.result
                    log("ocr words=${result.words.size} lines=${result.lineBoxes.size} conf=${reading.meanConfidence} ocrMs=${System.currentTimeMillis()-ocrStart}")
                    ocrView.setContent(bitmap, result, reading.codes)
                    setStage("ocr-refine")
                    val refineStart = System.currentTimeMillis()
                    // trusted Latin result: skip Arabic/Cyrillic script refine entirely
                    val refined = if (reading.meanConfidence >= 0.9f && !result.isEmpty) {
                        log("refine skipped trusted conf=${reading.meanConfidence}"); null
                    } else OcrEngine.refine(bitmap, reading)
                    log("refineMs=${System.currentTimeMillis()-refineStart}")
                    refined?.let {
                        result = it; ocrView.setContent(bitmap, it, reading.codes)
                        log("refined words=${result.words.size}")
                    }
                    if (result.isEmpty) { feedback("No text found on screen"); return@withTimeout }
                    val target = Translator.defaultTarget(this@FloatingService)
                    setStage("translate target=$target")
                    val translateStart = System.currentTimeMillis()
                    val outcome = Translator.translate(this@FloatingService, result, target, null, {
                        setStage("model-download/prepare target=$target")
                    }, { reason ->
                        log("engine fallback to ML Kit: $reason")
                        feedback("Gemini failed, using ML Kit: $reason")
                    }) { partial -> ocrView.translations = partial }
                    log("translate done sources=${outcome.sources} target=$target lines=${result.lineBoxes.size} translateMs=${System.currentTimeMillis()-translateStart}")
                    if (outcome.sources.isEmpty()) {
                        feedback(getString(R.string.already_in_language, Translator.displayName(target)))
                    } else {
                        feedback("Translated to ${Translator.displayName(target)}" +
                            (outcome.quotaMessage?.let { "\n" + it } ?: ""))
                        ocrView.translationBlocks = outcome.blocks
                        ocrView.translations = outcome.lines
                    }
                    setStage("done")
                }
            } catch (e: TimeoutCancellationException) {
                log("TIMEOUT stage=$stage after ${System.currentTimeMillis()-workStartedAt}ms")
                removePanel(); feedback("Timed out at $stage (60s). Tap to retry.")
            } catch (e: kotlinx.coroutines.CancellationException) {
                log("work cancelled stage=$stage"); throw e
            } catch (e: Exception) {
                log("pipeline exception stage=$stage ${e.javaClass.simpleName}: ${e.localizedMessage}")
                feedback("Error at $stage: ${e.javaClass.simpleName}: ${e.localizedMessage}")
            } finally {
                bubble?.visibility = View.VISIBLE; bubbleLabel?.text = "文A"
                if (work === job) { work = null; stage = "idle" }
                log("work cleared stage=$stage")
            }
        }
        work = job
    }

    private fun panelPrefs() = getSharedPreferences("float_panel", Context.MODE_PRIVATE)
    private fun savePanelGeometry() {
        val p = panelParams ?: return
        panelPrefs().edit().putInt("x", p.x).putInt("y", p.y)
            .putInt("w", p.width).putInt("h", p.height).apply()
        log("panel geometry x=${p.x} y=${p.y} w=${p.width} h=${p.height}")
    }
    private fun clampPanel() {
        val p = panelParams ?: return
        val dm = resources.displayMetrics
        // No letterbox: panel height always matches the captured image
        // aspect at the current width (header + image), capped so the
        // original stays visible beside/above it.
        val maxH = (dm.heightPixels * 0.72f).toInt()
        p.width = p.width.coerceIn(dp(140), dm.widthPixels) // v14: shrink much smaller
        p.height = dp(48) + (p.width * panelAspect).toInt()
        if (p.height > maxH) {
            p.height = maxH
            p.width = ((p.height - dp(48)) / panelAspect).toInt()
        }
        // Small panels: hide title, keep 4 buttons tappable (30dp each).
        headerTitle?.visibility = if (p.width < dp(210)) View.GONE else View.VISIBLE
        headerBtns.forEach { b -> b.layoutParams = (b.layoutParams as LinearLayout.LayoutParams).apply {
            width = if (p.width < dp(260)) dp(30) else dp(44) } }
        p.x = p.x.coerceIn(0, maxOf(0, dm.widthPixels - p.width))
        p.y = p.y.coerceIn(0, maxOf(0, dm.heightPixels - p.height))
    }
    private fun applyPanel() {
        clampPanel()
        panel?.let { v -> panelParams?.let { p -> runCatching { wm.updateViewLayout(v, p) } } }
    }

    private fun showPanel(bitmap: android.graphics.Bitmap): SelectableOcrView {
        removePanel()
        panelMinimized = false
        panelAspect = bitmap.height.toFloat() / bitmap.width.coerceAtLeast(1)
        val themed = ContextThemeWrapper(this, R.style.Theme_TextGrab)
        val ocrView = SelectableOcrView(themed)
        fun headerBtn(label: String, desc: String, action: () -> Unit) = TextView(themed).apply {
            text = label; textSize = 16f; setTextColor(Color.WHITE)
            gravity = Gravity.CENTER; isClickable = true; contentDescription = desc
            setOnClickListener { action() }
        }
        val title = TextView(themed).apply {
            text = "⠿ Tata"; textSize = 13f; setTextColor(Color.WHITE)
            gravity = Gravity.CENTER_VERTICAL
            isSingleLine = true; maxLines = 1
            ellipsize = null; includeFontPadding = false
        }
        // Whole blue bar drags the panel: intercept any touch on the bar
        // once it moves past threshold (even starting on a button), which
        // cancels the button click; a still tap falls through to buttons.
        var hdX = 0f; var hdY = 0f; var hsX = 0; var hsY = 0; var hDrag = false
        val header = object : LinearLayout(themed) {
            override fun onInterceptTouchEvent(e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        hdX = e.rawX; hdY = e.rawY; hDrag = false
                        hsX = panelParams?.x ?: 0; hsY = panelParams?.y ?: 0
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!hDrag && kotlin.math.hypot(e.rawX - hdX, e.rawY - hdY) > dp(14)) {
                            hDrag = true
                            log("panel header drag start x=$hsX y=$hsY")
                            return true
                        }
                    }
                }
                return hDrag
            }
            override fun onTouchEvent(e: MotionEvent): Boolean {
                when (e.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        hdX = e.rawX; hdY = e.rawY; hDrag = false
                        hsX = panelParams?.x ?: 0; hsY = panelParams?.y ?: 0
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        if (!hDrag && kotlin.math.hypot(e.rawX - hdX, e.rawY - hdY) > dp(14)) {
                            hDrag = true
                            log("panel header drag start x=$hsX y=$hsY")
                        }
                        if (hDrag) {
                            panelParams?.let {
                                it.x = hsX + (e.rawX - hdX).toInt()
                                it.y = hsY + (e.rawY - hdY).toInt()
                            }
                            applyPanel()
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        if (hDrag) {
                            log("panel header drag end x=${panelParams?.x} y=${panelParams?.y}")
                            savePanelGeometry()
                        }
                        hDrag = false
                        return true
                    }
                }
                return super.onTouchEvent(e)
            }
        }.apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(0xFF1B6AC9.toInt())
            setPadding(dp(6), 0, dp(2), 0)
            addView(title, LinearLayout.LayoutParams(-2, -1))
            addView(View(themed), LinearLayout.LayoutParams(0, -1, 1f))
            addView(headerBtn("−", "Shrink panel") {
                panelParams?.let { it.width = if (it.width > dp(260)) (it.width * 0.83f).toInt() else it.width - dp(24) }
                applyPanel(); savePanelGeometry()
            }, LinearLayout.LayoutParams(dp(30), -1))
            addView(headerBtn("+", "Enlarge panel") {
                panelParams?.let { it.width = (it.width * 1.2f).toInt() }
                applyPanel(); savePanelGeometry()
            }, LinearLayout.LayoutParams(dp(30), -1))
            addView(headerBtn("▁", "Minimize panel") {
                panel?.visibility = View.GONE; panelMinimized = true
                log("panel minimized"); feedback("Minimized — tap bubble to restore")
                bubbleLabel?.text = "文A"
            }, LinearLayout.LayoutParams(dp(30), -1))
            addView(headerBtn("✕", "Remove panel") {
                log("panel close stage=$stage")
                work?.cancel(); work = null; removePanel()
                bubble?.visibility = View.VISIBLE; bubbleLabel?.text = "文A"
            }, LinearLayout.LayoutParams(dp(30), -1))
        }
        headerTitle = title
        headerBtns = (0 until header.childCount).map { header.getChildAt(it) }.filter { it is TextView && it !== title }
        val resize = TextView(themed).apply {
            text = "⤡"; textSize = 20f; setTextColor(Color.WHITE)
            gravity = Gravity.CENTER; contentDescription = "Resize panel"
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL; setColor(0xCC1B6AC9.toInt())
                setStroke(dp(2), Color.WHITE) }
        }
        var rX = 0f; var rY = 0f; var rW = 0; var rH = 0
        resize.setOnTouchListener { _, e ->
            when (e.actionMasked) {
                MotionEvent.ACTION_DOWN -> { rX = e.rawX; rY = e.rawY
                    rW = panelParams?.width ?: 0; rH = panelParams?.height ?: 0; true }
                MotionEvent.ACTION_MOVE -> {
                    panelParams?.let { it.width = rW + (e.rawX - rX).toInt() }
                    applyPanel(); true }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> { savePanelGeometry(); true }
                else -> false
            }
        }
        val body = FrameLayout(themed).apply {
            setBackgroundColor(Color.TRANSPARENT)
            addView(ocrView, FrameLayout.LayoutParams(-1, -1))
            addView(resize, FrameLayout.LayoutParams(dp(48), dp(48),
                Gravity.BOTTOM or Gravity.END).apply {
                bottomMargin = dp(6); marginEnd = dp(6) })
        }
        val root = LinearLayout(themed).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                setColor(Color.TRANSPARENT); cornerRadius = dp(14).toFloat()
                setStroke(dp(2), 0xFF1B6AC9.toInt()) }
            clipToOutline = true
            elevation = dp(10).toFloat()
            addView(header, LinearLayout.LayoutParams(-1, dp(48)))
            addView(body, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        // Floating window sized to the panel only: touches outside it pass
        // through to the app underneath (NOT_TOUCH_MODAL + not focusable).
        val dm = resources.displayMetrics
        val prefs = panelPrefs()
        val defH = (dm.heightPixels * 0.55f).toInt()
        // Width that fits the image aspect inside defH: no black bars.
        val defW = ((defH - dp(48)) / panelAspect).toInt()
            .coerceIn(dp(140), (dm.widthPixels * 0.94f).toInt())
        val params = WindowManager.LayoutParams(
            prefs.getInt("w", defW), prefs.getInt("h", defH),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.LEFT // absolute: START=RIGHT in RTL inverts drag, pinning panel left
            // Default: lower part of the screen, original visible above it.
            x = prefs.getInt("x", (dm.widthPixels - width) / 2)
            y = prefs.getInt("y", dm.heightPixels - height - dp(24))
        }
        panel = root; panelParams = params
        clampPanel()
        wm.addView(root, params)
        log("panel floating window no-letterbox aspect=$panelAspect  x=${params.x} y=${params.y} w=${params.width} h=${params.height}")
        // Keep the bubble above the panel.
        bubble?.let { b -> bubbleParams?.let { p ->
            runCatching { wm.removeView(b); wm.addView(b, p) } } }
        ocrView.setImage(bitmap)
        return ocrView
    }

    private fun removePanel() {
        panel?.let { runCatching { wm.removeView(it) } }
        panel = null; panelParams = null; panelMinimized = false; headerTitle = null; headerBtns = emptyList()
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    companion object {
        private const val CHANNEL = "floating"
        private const val NOTIF_ID = 77
        const val ACTION_STOP = "com.arslan.textgrab.FLOAT_STOP"
        const val ACTION_TEST = "com.arslan.textgrab.FLOAT_TEST"
        const val VERSION = "3.4-float14"

        fun canDraw(context: Context) = Settings.canDrawOverlays(context)

        fun start(context: Context) {
            val intent = Intent(context, FloatingService::class.java)
            if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(intent)
            else context.startService(intent)
        }
    }
}
