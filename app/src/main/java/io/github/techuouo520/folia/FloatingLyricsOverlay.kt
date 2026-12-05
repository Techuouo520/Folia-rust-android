// Lightweight native desktop floating lyrics overlay: free 2D drag, independent glass pill, double-tap unlock.
package io.github.techuouo520.folia

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Choreographer
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import io.github.techuouo520.folia.bridge.MonetTickerLine
import io.github.techuouo520.folia.bridge.PlaybackSnapshot
import io.github.techuouo520.folia.bridge.TransportState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

internal object FloatingLyricsColors {
    val presets = listOf(
        0xFFFFFFFF.toInt() to "极简白",
        0xFFFFD88A.toInt() to "暖金",
        0xFF8BD8FF.toInt() to "冰蓝",
        0xFFFFB5CE.toInt() to "浅樱",
        0xFF1C1917.toInt() to "墨黑",
    )

    fun activeColor(index: Int): Int = presets.getOrElse(index) { presets[0] }.first
}

internal object FloatingLyricsPermission {
    const val ACTION_UNLOCK = "io.github.techuouo520.folia.ACTION_UNLOCK_FLOATING_LYRICS"
    const val ACTION_CLOSE = "io.github.techuouo520.folia.ACTION_CLOSE_FLOATING_LYRICS"

    fun canDraw(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun request(context: Context) {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:${context.packageName}"),
        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { context.startActivity(intent) }
    }

    fun toggleFromUi(context: Context, settings: DisplaySettings, target: Boolean): Boolean {
        if (target && !canDraw(context)) {
            Toast.makeText(context.applicationContext, "请先开启「显示在其他应用上层」权限", Toast.LENGTH_LONG).show()
            request(context)
            return false
        }
        settings.setFloatingLyrics(target)
        if (target) {
            Toast.makeText(context.applicationContext, "已开启桌面悬浮歌词，切到后台自动显示", Toast.LENGTH_SHORT).show()
        }
        return true
    }
}

internal class FloatingLyricsController(private val app: FoliaApp) {
    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val windowManager = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val notificationManager = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private var lyricView: FloatingLyricsCanvasView? = null
    private var lyricParams: WindowManager.LayoutParams? = null
    private var pillView: FloatingControlsPillView? = null
    private var pillParams: WindowManager.LayoutParams? = null
    private var attached = false
    private var pillAttached = false
    private var controlsVisible = false
    private var lastSnapshot: PlaybackSnapshot? = null
    private var snapshotUptimeMs = 0L
    private var trackKey = ""
    private var lines: List<MonetTickerLine> = emptyList()
    private var lastPlayingUptimeMs = 0L
    private var tickScheduled = false
    private var dragStartWinX = 0
    private var dragStartWinY = 0
    private var pendingDragX = 0
    private var pendingDragY = 0
    private var dragFrameScheduled = false

    private val hideControlsRunnable = Runnable { hideControlsPill() }

    private val dragFrameCallback = Choreographer.FrameCallback {
        dragFrameScheduled = false
        val p = lyricParams ?: return@FrameCallback
        val v = lyricView ?: return@FrameCallback
        if (!attached) return@FrameCallback
        if (p.x != pendingDragX || p.y != pendingDragY) {
            p.x = pendingDragX
            p.y = pendingDragY
            runCatching { windowManager.updateViewLayout(v, p) }
        }
    }

    private val tickRunnable = object : Runnable {
        override fun run() {
            tickScheduled = false
            if (!attached) return
            val snap = lastSnapshot ?: return
            val playing = snap.state == TransportState.PLAYING && !snap.loading
            val now = SystemClock.uptimeMillis()
            if (playing) {
                lastPlayingUptimeMs = now
                val posMs = (snap.positionSeconds * 1000.0).roundToInt().toLong() + (now - snapshotUptimeMs)
                lyricView?.renderAt(posMs, lines, snap.title, snap.artist)
                tickScheduled = true
                main.postDelayed(this, 33L)
            } else {
                val posMs = (snap.positionSeconds * 1000.0).roundToInt().toLong()
                lyricView?.renderAt(posMs, lines, snap.title, snap.artist)
                if (now - lastPlayingUptimeMs >= PAUSE_HIDE_MS && !controlsVisible) {
                    detach()
                } else {
                    tickScheduled = true
                    main.postDelayed(this, 500L)
                }
            }
        }
    }

    fun onSnapshot(snapshot: PlaybackSnapshot) {
        val now = SystemClock.uptimeMillis()
        lastSnapshot = snapshot
        snapshotUptimeMs = now
        val playing = snapshot.state == TransportState.PLAYING && !snapshot.loading
        if (playing) lastPlayingUptimeMs = now

        val nextKey = "${snapshot.provider}:${snapshot.onlineId}:${snapshot.trackId}:${snapshot.title}"
        if (nextKey != trackKey) {
            trackKey = nextKey
            lines = emptyList()
            fetchLyrics(nextKey)
        } else if (lines.isEmpty() && snapshot.trackId != 0L) {
            fetchLyrics(nextKey)
        }
        sync()
    }

    fun sync() {
        val settings = app.displaySettings
        val snap = lastSnapshot
        val playing = snap != null && snap.state == TransportState.PLAYING && !snap.loading
        val recentlyPlayed = SystemClock.uptimeMillis() - lastPlayingUptimeMs < PAUSE_HIDE_MS
        val shouldShow = settings.floatingLyricsEnabled &&
            FloatingLyricsPermission.canDraw(app) &&
            !app.inForeground &&
            snap != null &&
            snap.title.isNotBlank() &&
            (playing || recentlyPlayed || controlsVisible)

        if (!shouldShow) {
            detach()
            updateLockNotification(false)
            return
        }

        if (!attached) {
            attach()
        }
        if (settings.floatingLyricsLocked && controlsVisible) {
            hideControlsPill()
        }
        lyricView?.applyAppearance()
        pillView?.applyTheme(isDarkMode())
        pillView?.updatePlaybackIcon(playing)
        val posMs = if (playing) {
            (snap.positionSeconds * 1000.0).roundToInt().toLong() + (SystemClock.uptimeMillis() - snapshotUptimeMs)
        } else {
            (snap.positionSeconds * 1000.0).roundToInt().toLong()
        }
        lyricView?.renderAt(posMs, lines, snap.title, snap.artist)
        if (!tickScheduled) {
            tickScheduled = true
            main.post(tickRunnable)
        }
        updateLockNotification(settings.floatingLyricsLocked)
    }

    fun unlockFromNotification() {
        app.displaySettings.setFloatingLyricsLock(false)
        sync()
        showControlsPill()
        Toast.makeText(app, "桌面歌词已解锁", Toast.LENGTH_SHORT).show()
    }

    fun closeFromOverlay() {
        app.displaySettings.setFloatingLyrics(false)
        app.displaySettings.setFloatingLyricsLock(false)
        detach()
        updateLockNotification(false)
    }

    fun release() {
        main.removeCallbacksAndMessages(null)
        scope.cancel()
        detach()
        updateLockNotification(false)
    }

    private fun fetchLyrics(key: String) {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching { app.bridge.currentLyricsLines() }.getOrDefault(emptyList())
            }
            if (trackKey == key && loaded.isNotEmpty()) {
                lines = loaded
                if (attached) sync()
            }
        }
    }

    private fun isLandscape(): Boolean =
        app.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

    private fun isDarkMode(): Boolean {
        val sysDark = (app.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        return app.displaySettings.dark(sysDark)
    }

    private fun attach() {
        if (attached) return
        val dm = app.resources.displayMetrics
        val savedX = app.displaySettings.floatingLyricsX(isLandscape())
        val savedY = app.displaySettings.floatingLyricsY(isLandscape())
        val initialX = if (savedX >= 0) savedX else (dm.widthPixels * 0.12f).roundToInt()
        val initialY = if (savedY >= 0) savedY else (dm.heightPixels * 0.14f).roundToInt()

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = initialY
        }

        val view = FloatingLyricsCanvasView(
            context = app,
            settings = app.displaySettings,
            onTapToggleControls = {
                if (!app.displaySettings.floatingLyricsLocked) {
                    if (controlsVisible) hideControlsPill() else showControlsPill()
                }
            },
            onDoubleTapUnlock = {
                if (app.displaySettings.floatingLyricsLocked) {
                    lyricView?.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    app.displaySettings.setFloatingLyricsLock(false)
                    showControlsPill()
                    Toast.makeText(app, "桌面歌词已解锁", Toast.LENGTH_SHORT).show()
                }
            },
            onDragStart = {
                // Hide pill smoothly during drag so moving the lyrics feels weightless.
                if (controlsVisible) hideControlsPill()
                val p = lyricParams ?: return@FloatingLyricsCanvasView
                dragStartWinX = p.x
                dragStartWinY = p.y
                pendingDragX = p.x
                pendingDragY = p.y
            },
            onDragToOffset = { totalDx, totalDy ->
                val v = lyricView ?: return@FloatingLyricsCanvasView
                val screenW = app.resources.displayMetrics.widthPixels
                val screenH = app.resources.displayMetrics.heightPixels
                val maxX = (screenW - v.width.coerceAtLeast(80)).coerceAtLeast(0)
                val maxY = (screenH - v.height.coerceAtLeast(60)).coerceAtLeast(0)
                pendingDragX = (dragStartWinX + totalDx).coerceIn(0, maxX)
                pendingDragY = (dragStartWinY + totalDy).coerceIn(0, maxY)
                // Coalesce high-rate touch moves to one WindowManager relayout per vsync frame.
                if (!dragFrameScheduled) {
                    dragFrameScheduled = true
                    Choreographer.getInstance().postFrameCallback(dragFrameCallback)
                }
            },
            onDragEnd = {
                if (dragFrameScheduled) {
                    Choreographer.getInstance().removeFrameCallback(dragFrameCallback)
                    dragFrameScheduled = false
                }
                val p = lyricParams ?: return@FloatingLyricsCanvasView
                val v = lyricView ?: return@FloatingLyricsCanvasView
                if (p.x != pendingDragX || p.y != pendingDragY) {
                    p.x = pendingDragX
                    p.y = pendingDragY
                    runCatching { windowManager.updateViewLayout(v, p) }
                }
                app.displaySettings.saveFloatingLyricsPos(isLandscape(), p.x, p.y)
            },
        )

        runCatching {
            windowManager.addView(view, lp)
            lyricView = view
            lyricParams = lp
            attached = true
        }
    }

    private fun showControlsPill() {
        if (!attached) return
        val lp = lyricParams ?: return
        val lv = lyricView ?: return
        val density = app.resources.displayMetrics.density
        val screenW = app.resources.displayMetrics.widthPixels
        val pillEstH = (42 * density).roundToInt()
        val gap = (8 * density).roundToInt()
        // Anchor above lyrics unless near the top edge, in which case anchor below.
        val aboveY = lp.y - pillEstH - gap
        val targetY = if (aboveY >= (24 * density).roundToInt()) aboveY else (lp.y + lv.height + gap)
        val centerX = lp.x + lv.width / 2

        val pill = pillView ?: FloatingControlsPillView(
            context = app,
            onPrev = {
                rescheduleHideControls()
                scope.launch(Dispatchers.IO) { runCatching { app.bridge.previous() } }
            },
            onPlayPause = {
                rescheduleHideControls()
                val playingNow = lastSnapshot?.state == TransportState.PLAYING
                scope.launch(Dispatchers.IO) {
                    runCatching { if (playingNow) app.bridge.pause() else app.bridge.play() }
                }
            },
            onNext = {
                rescheduleHideControls()
                scope.launch(Dispatchers.IO) { runCatching { app.bridge.next() } }
            },
            onSmaller = {
                rescheduleHideControls()
                app.displaySettings.setFloatingLyricsFontSize(app.displaySettings.floatingLyricsFontSp - 1)
            },
            onLarger = {
                rescheduleHideControls()
                app.displaySettings.setFloatingLyricsFontSize(app.displaySettings.floatingLyricsFontSp + 1)
            },
            onLock = {
                hideControlsPill()
                app.displaySettings.setFloatingLyricsLock(true)
                Toast.makeText(app, "已锁定，连续双击歌词即可解锁", Toast.LENGTH_SHORT).show()
            },
            onClose = { closeFromOverlay() },
        ).also { pillView = it }

        pill.applyTheme(isDarkMode())
        pill.updatePlaybackIcon(lastSnapshot?.state == TransportState.PLAYING)
        pill.measure(
            View.MeasureSpec.makeMeasureSpec(screenW, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(pillEstH * 2, View.MeasureSpec.AT_MOST),
        )
        val pillW = pill.measuredWidth.coerceAtLeast((200 * density).roundToInt())
        val margin = (12 * density).roundToInt()
        val targetX = (centerX - pillW / 2).coerceIn(margin, (screenW - pillW - margin).coerceAtLeast(margin))

        if (!pillAttached) {
            val plp = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                x = targetX
                y = targetY
            }
            runCatching {
                windowManager.addView(pill, plp)
                pillParams = plp
                pillAttached = true
            }
        } else {
            pillParams?.let { plp ->
                plp.x = targetX
                plp.y = targetY
                runCatching { windowManager.updateViewLayout(pill, plp) }
            }
        }
        controlsVisible = true
        pill.animateShow(fromBelow = aboveY >= (24 * density).roundToInt())
        rescheduleHideControls()
    }

    private fun hideControlsPill() {
        main.removeCallbacks(hideControlsRunnable)
        controlsVisible = false
        val pill = pillView ?: return
        if (!pillAttached) return
        pill.animateHide {
            if (!controlsVisible && pillAttached) {
                runCatching { windowManager.removeViewImmediate(pill) }
                pillAttached = false
            }
        }
    }

    private fun detach() {
        main.removeCallbacks(hideControlsRunnable)
        main.removeCallbacks(tickRunnable)
        if (dragFrameScheduled) {
            Choreographer.getInstance().removeFrameCallback(dragFrameCallback)
            dragFrameScheduled = false
        }
        tickScheduled = false
        controlsVisible = false
        if (pillAttached) {
            pillView?.let { runCatching { windowManager.removeViewImmediate(it) } }
            pillAttached = false
        }
        pillView = null
        pillParams = null
        if (attached) {
            lyricView?.let { runCatching { windowManager.removeViewImmediate(it) } }
        }
        lyricView = null
        lyricParams = null
        attached = false
    }

    private fun rescheduleHideControls() {
        main.removeCallbacks(hideControlsRunnable)
        main.postDelayed(hideControlsRunnable, 3500L)
    }

    private fun updateLockNotification(show: Boolean) {
        if (!show) {
            notificationManager.cancel(LOCK_NOTIFICATION_ID)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                LOCK_CHANNEL_ID,
                "桌面悬浮歌词",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                setShowBadge(false)
                setSound(null, null)
            }
            notificationManager.createNotificationChannel(ch)
        }
        val unlockIntent = PendingIntent.getBroadcast(
            app,
            101,
            Intent(FloatingLyricsPermission.ACTION_UNLOCK).setPackage(app.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val closeIntent = PendingIntent.getBroadcast(
            app,
            102,
            Intent(FloatingLyricsPermission.ACTION_CLOSE).setPackage(app.packageName),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notif = NotificationCompat.Builder(app, LOCK_CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle("桌面歌词已锁定")
            .setContentText("连续双击歌词或点击此处解锁")
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(unlockIntent)
            .addAction(0, "解锁", unlockIntent)
            .addAction(0, "关闭", closeIntent)
            .build()
        runCatching { notificationManager.notify(LOCK_NOTIFICATION_ID, notif) }
    }

    companion object {
        private const val PAUSE_HIDE_MS = 12_000L
        private const val LOCK_CHANNEL_ID = "folia_floating_lyrics"
        private const val LOCK_NOTIFICATION_ID = 4209
    }
}

private enum class PillIconKind { PREV, PLAY, PAUSE, NEXT, LOCK, CLOSE }

private class PillIconButton(
    context: Context,
    initialKind: PillIconKind,
    onClick: () -> Unit,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val path = Path()
    private val rect = RectF()
    var kind: PillIconKind = initialKind
        set(value) {
            if (field != value) {
                field = value
                invalidate()
            }
        }

    init {
        isClickable = true
        isFocusable = false
        val w = (38 * density).roundToInt()
        val h = (36 * density).roundToInt()
        layoutParams = LinearLayout.LayoutParams(w, h)
        setOnClickListener { onClick() }
    }

    fun setTint(color: Int) {
        fillPaint.color = color
        strokePaint.color = color
        invalidate()
    }

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        alpha = if (pressed) 0.52f else 1f
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cx = width * 0.5f
        val cy = height * 0.5f
        val r = 7.2f * density
        strokePaint.strokeWidth = 1.75f * density
        when (kind) {
            PillIconKind.PREV -> {
                // Vertical bar on left + left-pointing triangle
                val barW = 2.0f * density
                rect.set(cx - r, cy - r * 0.78f, cx - r + barW, cy + r * 0.78f)
                canvas.drawRoundRect(rect, barW * 0.5f, barW * 0.5f, fillPaint)
                path.reset()
                path.moveTo(cx - r + barW + 1.4f * density, cy)
                path.lineTo(cx + r * 0.92f, cy - r * 0.80f)
                path.lineTo(cx + r * 0.92f, cy + r * 0.80f)
                path.close()
                canvas.drawPath(path, fillPaint)
            }
            PillIconKind.NEXT -> {
                // Right-pointing triangle + vertical bar on right
                val barW = 2.0f * density
                path.reset()
                path.moveTo(cx + r - barW - 1.4f * density, cy)
                path.lineTo(cx - r * 0.92f, cy - r * 0.80f)
                path.lineTo(cx - r * 0.92f, cy + r * 0.80f)
                path.close()
                canvas.drawPath(path, fillPaint)
                rect.set(cx + r - barW, cy - r * 0.78f, cx + r, cy + r * 0.78f)
                canvas.drawRoundRect(rect, barW * 0.5f, barW * 0.5f, fillPaint)
            }
            PillIconKind.PLAY -> {
                path.reset()
                path.moveTo(cx - r * 0.55f, cy - r * 0.86f)
                path.lineTo(cx + r * 0.88f, cy)
                path.lineTo(cx - r * 0.55f, cy + r * 0.86f)
                path.close()
                canvas.drawPath(path, fillPaint)
            }
            PillIconKind.PAUSE -> {
                val barW = 2.8f * density
                val gap = 2.4f * density
                rect.set(cx - gap - barW, cy - r * 0.78f, cx - gap, cy + r * 0.78f)
                canvas.drawRoundRect(rect, barW * 0.45f, barW * 0.45f, fillPaint)
                rect.set(cx + gap, cy - r * 0.78f, cx + gap + barW, cy + r * 0.78f)
                canvas.drawRoundRect(rect, barW * 0.45f, barW * 0.45f, fillPaint)
            }
            PillIconKind.LOCK -> {
                // Padlock body + shackle arc
                val bw = r * 1.38f
                val bh = r * 0.98f
                rect.set(cx - bw * 0.5f, cy - bh * 0.12f, cx + bw * 0.5f, cy + bh * 0.88f)
                canvas.drawRoundRect(rect, 2.2f * density, 2.2f * density, strokePaint)
                val sw = r * 0.82f
                rect.set(cx - sw * 0.5f, cy - r * 0.88f, cx + sw * 0.5f, cy + r * 0.02f)
                canvas.drawArc(rect, 180f, 180f, false, strokePaint)
            }
            PillIconKind.CLOSE -> {
                val d = r * 0.68f
                canvas.drawLine(cx - d, cy - d, cx + d, cy + d, strokePaint)
                canvas.drawLine(cx + d, cy - d, cx - d, cy + d, strokePaint)
            }
        }
    }
}

private class FloatingControlsPillView(
    context: Context,
    onPrev: () -> Unit,
    onPlayPause: () -> Unit,
    onNext: () -> Unit,
    onSmaller: () -> Unit,
    onLarger: () -> Unit,
    onLock: () -> Unit,
    onClose: () -> Unit,
) : LinearLayout(context) {
    private val density = resources.displayMetrics.density
    private val pillBg = GradientDrawable().apply { cornerRadius = 999f * density }
    private val playBtn: PillIconButton
    private val iconButtons = mutableListOf<PillIconButton>()
    private val textButtons = mutableListOf<TextView>()
    private val dividers = mutableListOf<View>()
    private var lastDark: Boolean? = null

    init {
        orientation = HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        background = pillBg
        elevation = 6f * density
        val hPad = (7 * density).roundToInt()
        val vPad = (2 * density).roundToInt()
        setPadding(hPad, vPad, hPad, vPad)

        addView(iconBtn(PillIconKind.PREV, onPrev))
        playBtn = iconBtn(PillIconKind.PAUSE, onPlayPause)
        addView(playBtn)
        addView(iconBtn(PillIconKind.NEXT, onNext))
        addView(divider())
        addView(textBtn("A-", onSmaller))
        addView(textBtn("A+", onLarger))
        addView(divider())
        addView(iconBtn(PillIconKind.LOCK, onLock))
        addView(iconBtn(PillIconKind.CLOSE, onClose))
        applyTheme(false)
    }

    private fun divider(): View = View(context).apply {
        layoutParams = LayoutParams((0.75f * density).roundToInt().coerceAtLeast(1), (15 * density).roundToInt()).apply {
            marginStart = (2 * density).roundToInt()
            marginEnd = (2 * density).roundToInt()
        }
        dividers += this
    }

    private fun iconBtn(kind: PillIconKind, action: () -> Unit): PillIconButton =
        PillIconButton(context, kind, action).also { iconButtons += it }

    private fun textBtn(label: String, action: () -> Unit): TextView = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        layoutParams = LayoutParams((34 * density).roundToInt(), (36 * density).roundToInt())
        setOnClickListener { action() }
        textButtons += this
    }

    fun applyTheme(dark: Boolean) {
        if (lastDark == dark) return
        lastDark = dark
        val bgColor = if (dark) 0xE61C1B1A.toInt() else 0xE6F7F5F0.toInt()
        val strokeColor = if (dark) 0x2EFFFFFF else 0x24000000
        val divColor = if (dark) 0x28FFFFFF else 0x22000000
        val fgColor = if (dark) 0xF2F5F2EE.toInt() else 0xE61C1917.toInt()
        pillBg.setColor(bgColor)
        pillBg.setStroke((0.75f * density).roundToInt().coerceAtLeast(1), strokeColor)
        dividers.forEach { it.setBackgroundColor(divColor) }
        iconButtons.forEach { it.setTint(fgColor) }
        textButtons.forEach { it.setTextColor(fgColor) }
        invalidate()
    }

    fun updatePlaybackIcon(playing: Boolean) {
        playBtn.kind = if (playing) PillIconKind.PAUSE else PillIconKind.PLAY
    }

    fun animateShow(fromBelow: Boolean) {
        animate().cancel()
        alpha = 0f
        scaleX = 0.94f
        scaleY = 0.94f
        translationY = if (fromBelow) 6f * density else -6f * density
        animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .translationY(0f)
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator(1.6f))
            .withEndAction(null)
            .start()
    }

    fun animateHide(onEnd: () -> Unit) {
        animate().cancel()
        animate()
            .alpha(0f)
            .scaleX(0.95f)
            .scaleY(0.95f)
            .setDuration(140L)
            .withEndAction(onEnd)
            .start()
    }
}

private class FloatingLyricsCanvasView(
    context: Context,
    private val settings: DisplaySettings,
    private val onTapToggleControls: () -> Unit,
    private val onDoubleTapUnlock: () -> Unit,
    private val onDragStart: () -> Unit,
    private val onDragToOffset: (Int, Int) -> Unit,
    private val onDragEnd: () -> Unit,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val mainBasePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val mainFillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val clipRect = RectF()

    private var primaryText = ""
    private var secondaryText = ""
    private var progress = 1f
    private var lastAppearanceKey: Triple<Int, Int, Boolean>? = null
    private var pendingLayoutAfterDrag = false

    private var activePointerId = MotionEvent.INVALID_POINTER_ID
    private var downRawX = 0f
    private var downRawY = 0f
    private var dragging = false
    private var lockedWidthDuringDrag = 0
    private var lockedHeightDuringDrag = 0
    private var lastLockedTapMs = 0L

    init {
        mainBasePaint.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        mainFillPaint.typeface = Typeface.create("sans-serif-medium", Typeface.BOLD)
        subPaint.typeface = Typeface.create("sans-serif", Typeface.NORMAL)
        applyAppearance()
    }

    fun applyAppearance() {
        val key = Triple(settings.floatingLyricsFontSp, settings.floatingLyricsColorIndex, settings.floatingLyricsTwoLines)
        if (lastAppearanceKey == key) return
        lastAppearanceKey = key
        val sp = settings.floatingLyricsFontSp.toFloat()
        val mainPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, sp, resources.displayMetrics)
        val subPx = mainPx * 0.76f
        val activeColor = FloatingLyricsColors.activeColor(settings.floatingLyricsColorIndex)
        val isDarkText = settings.floatingLyricsColorIndex == 4
        val shadowColor = if (isDarkText) 0xCCFFFFFF.toInt() else 0xD0000000.toInt()
        val baseColor = if (isDarkText) 0x8C1C1917.toInt() else 0xA8FFFFFF.toInt()
        val subColor = if (isDarkText) 0xBF1C1917.toInt() else 0xD6F4F4F5.toInt()

        mainBasePaint.textSize = mainPx
        mainBasePaint.color = baseColor
        mainBasePaint.setShadowLayer(4f * density, 0f, 1.2f * density, shadowColor)

        mainFillPaint.textSize = mainPx
        mainFillPaint.color = activeColor
        mainFillPaint.setShadowLayer(4.5f * density, 0f, 1.2f * density, shadowColor)

        subPaint.textSize = subPx
        subPaint.color = subColor
        subPaint.setShadowLayer(3.5f * density, 0f, 1f * density, shadowColor)

        if (dragging) {
            pendingLayoutAfterDrag = true
        } else {
            requestLayout()
        }
        invalidate()
    }

    fun renderAt(positionMs: Long, lines: List<MonetTickerLine>, title: String, artist: String) {
        var nextPrimary = ""
        var nextSecondary = ""
        var nextProgress = 1f

        if (lines.isEmpty()) {
            nextPrimary = title
            nextSecondary = if (settings.floatingLyricsTwoLines) artist else ""
        } else {
            var activeIdx = 0
            for (i in lines.indices) {
                if (lines[i].startMs <= positionMs) activeIdx = i else break
            }
            val cur = lines[activeIdx]
            nextPrimary = cur.text.trim()
            nextProgress = computeWordProgress(cur, positionMs)
            if (settings.floatingLyricsTwoLines) {
                val tr = cur.translation?.trim().orEmpty()
                nextSecondary = if (tr.isNotEmpty()) {
                    tr
                } else {
                    lines.getOrNull(activeIdx + 1)?.text?.trim().orEmpty()
                }
            }
        }

        val textChanged = nextPrimary != primaryText || nextSecondary != secondaryText
        if (textChanged || abs(nextProgress - progress) > 0.008f) {
            primaryText = nextPrimary
            secondaryText = nextSecondary
            progress = nextProgress
            if (textChanged) {
                // Defer window resize until drag finishes so WindowManager never stalls mid-drag.
                if (dragging) pendingLayoutAfterDrag = true else requestLayout()
            }
            invalidate()
        }
    }

    private fun computeWordProgress(line: MonetTickerLine, posMs: Long): Float {
        val text = line.text
        if (text.isEmpty()) return 1f
        val times = line.wordTimes
        val ends = line.wordEnds
        if (times.isEmpty() || times.size != ends.size) {
            val dur = (line.endMs - line.startMs).coerceAtLeast(1L)
            return ((posMs - line.startMs).toFloat() / dur.toFloat()).coerceIn(0f, 1f)
        }
        val totalChars = text.length.coerceAtLeast(1)
        if (posMs <= times.first()) return 0f
        if (posMs >= line.endMs) return 1f
        for (i in times.indices) {
            val wStart = times[i]
            val wEnd = if (i + 1 < times.size) times[i + 1] else line.endMs
            if (posMs < wEnd || i == times.lastIndex) {
                val prevChars = if (i == 0) 0 else ends[i - 1]
                val curChars = ends[i].coerceAtLeast(prevChars)
                val frac = ((posMs - wStart).toFloat() / (wEnd - wStart).coerceAtLeast(1L).toFloat()).coerceIn(0f, 1f)
                val interpolated = prevChars + (curChars - prevChars) * frac
                return (interpolated / totalChars.toFloat()).coerceIn(0f, 1f)
            }
        }
        return 1f
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (settings.floatingLyricsLocked) {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = ev.rawX
                    downRawY = ev.rawY
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (hypot((ev.rawX - downRawX).toDouble(), (ev.rawY - downRawY).toDouble()) <= slop) {
                        val now = SystemClock.uptimeMillis()
                        if (now - lastLockedTapMs <= 340L) {
                            lastLockedTapMs = 0L
                            onDoubleTapUnlock()
                        } else {
                            lastLockedTapMs = now
                        }
                    }
                    return true
                }
            }
            return true
        }
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                activePointerId = ev.getPointerId(0)
                downRawX = ev.rawX
                downRawY = ev.rawY
                dragging = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val idx = ev.findPointerIndex(activePointerId)
                if (idx < 0) return true
                val rawX = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ev.getRawX(idx) else ev.rawX
                val rawY = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) ev.getRawY(idx) else ev.rawY
                val totalDx = rawX - downRawX
                val totalDy = rawY - downRawY
                if (!dragging && hypot(totalDx.toDouble(), totalDy.toDouble()) > slop) {
                    dragging = true
                    lockedWidthDuringDrag = width
                    lockedHeightDuringDrag = height
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    onDragStart()
                    downRawX = rawX
                    downRawY = rawY
                    return true
                }
                if (dragging) {
                    onDragToOffset(totalDx.roundToInt(), totalDy.roundToInt())
                }
                return true
            }
            MotionEvent.ACTION_POINTER_UP -> {
                val idx = ev.actionIndex
                if (ev.getPointerId(idx) == activePointerId) {
                    finishDrag(wasTapAllowed = false)
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                finishDrag(wasTapAllowed = true)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                finishDrag(wasTapAllowed = false)
                return true
            }
        }
        return super.onTouchEvent(ev)
    }

    private fun finishDrag(wasTapAllowed: Boolean) {
        val wasDragging = dragging
        dragging = false
        lockedWidthDuringDrag = 0
        lockedHeightDuringDrag = 0
        activePointerId = MotionEvent.INVALID_POINTER_ID
        if (wasDragging) {
            onDragEnd()
            if (pendingLayoutAfterDrag) {
                pendingLayoutAfterDrag = false
                requestLayout()
            }
        } else if (wasTapAllowed) {
            onTapToggleControls()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Keep window surface dimensions frozen during active drag so lyric line changes never resize the touch surface mid-gesture.
        if (dragging && lockedWidthDuringDrag > 0 && lockedHeightDuringDrag > 0) {
            setMeasuredDimension(lockedWidthDuringDrag, lockedHeightDuringDrag)
            return
        }
        val screenMax = (resources.displayMetrics.widthPixels - 24f * density).roundToInt().coerceAtLeast(120)
        val mainW = mainFillPaint.measureText(primaryText)
        val subW = if (settings.floatingLyricsTwoLines && secondaryText.isNotEmpty()) subPaint.measureText(secondaryText) else 0f
        val desiredW = (maxOf(mainW, subW) + 20f * density).roundToInt().coerceIn((96f * density).roundToInt(), screenMax)
        val mainH = mainFillPaint.fontSpacing
        val subH = if (settings.floatingLyricsTwoLines) subPaint.fontSpacing + 4f * density else 0f
        val totalH = (mainH + subH + 10f * density).roundToInt()
        setMeasuredDimension(desiredW, totalH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val maxW = (width - 12f * density).coerceAtLeast(1f)
        val cx = width * 0.5f

        val mainEllipsized = TextUtils.ellipsize(primaryText, mainFillPaint, maxW, TextUtils.TruncateAt.END).toString()
        val mainW = mainFillPaint.measureText(mainEllipsized)
        val mainLeft = cx - mainW * 0.5f
        val mainBaseline = 4f * density - mainFillPaint.ascent()

        canvas.drawText(mainEllipsized, mainLeft, mainBaseline, mainBasePaint)
        if (progress > 0.001f) {
            canvas.save()
            clipRect.set(mainLeft, 0f, mainLeft + mainW * progress, mainBaseline + mainFillPaint.descent() + 6f * density)
            canvas.clipRect(clipRect)
            canvas.drawText(mainEllipsized, mainLeft, mainBaseline, mainFillPaint)
            canvas.restore()
        }

        if (settings.floatingLyricsTwoLines && secondaryText.isNotEmpty()) {
            val subEllipsized = TextUtils.ellipsize(secondaryText, subPaint, maxW, TextUtils.TruncateAt.END).toString()
            val subW = subPaint.measureText(subEllipsized)
            val subBaseline = mainBaseline + mainFillPaint.descent() + 4f * density - subPaint.ascent()
            canvas.drawText(subEllipsized, cx - subW * 0.5f, subBaseline, subPaint)
        }
    }
}
