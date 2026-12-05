// Lightweight native desktop floating lyrics overlay: free 2D drag, independent glass pill, double-tap unlock.
package io.github.techuouo520.folia

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Bitmap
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
import kotlin.math.ceil
import kotlin.math.exp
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
    private var controlsShownAtMs = 0L
    private var lastSnapshot: PlaybackSnapshot? = null
    private var snapshotUptimeMs = 0L
    private var trackKey = ""
    private var lines: List<MonetTickerLine> = emptyList()
    private var lastPlayingUptimeMs = 0L
    private var tickScheduled = false
    private var vsyncScheduled = false
    private var lastFrameNanos = 0L
    private var anchorCenterX = 0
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

    private val vsyncFrameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            vsyncScheduled = false
            if (!attached) return
            val snap = lastSnapshot ?: return
            val playing = snap.state == TransportState.PLAYING && !snap.loading
            val dt = if (lastFrameNanos == 0L) 1f / 60f
                else ((frameTimeNanos - lastFrameNanos) / 1e9f).coerceIn(0.001f, 0.05f)
            lastFrameNanos = frameTimeNanos
            val now = SystemClock.uptimeMillis()
            if (playing) {
                lastPlayingUptimeMs = now
                val posMs = (snap.positionSeconds * 1000.0).roundToInt().toLong() + (now - snapshotUptimeMs)
                lyricView?.renderAt(posMs, lines, snap.title, snap.artist, dt)
                vsyncScheduled = true
                Choreographer.getInstance().postFrameCallback(this)
            } else {
                val posMs = (snap.positionSeconds * 1000.0).roundToInt().toLong()
                lyricView?.renderAt(posMs, lines, snap.title, snap.artist, dt)
                lastFrameNanos = 0L
                if (!tickScheduled) {
                    tickScheduled = true
                    main.postDelayed(idleCheckRunnable, 500L)
                }
            }
        }
    }

    private val idleCheckRunnable = object : Runnable {
        override fun run() {
            tickScheduled = false
            if (!attached) return
            val snap = lastSnapshot ?: return
            val playing = snap.state == TransportState.PLAYING && !snap.loading
            if (playing) {
                ensureFrameLoop(true)
                return
            }
            val now = SystemClock.uptimeMillis()
            if (now - lastPlayingUptimeMs >= PAUSE_HIDE_MS && !controlsVisible) {
                detach()
            } else {
                tickScheduled = true
                main.postDelayed(this, 500L)
            }
        }
    }

    private fun ensureFrameLoop(playing: Boolean) {
        if (playing) {
            main.removeCallbacks(idleCheckRunnable)
            tickScheduled = false
            if (!vsyncScheduled) {
                vsyncScheduled = true
                lastFrameNanos = 0L
                Choreographer.getInstance().postFrameCallback(vsyncFrameCallback)
            }
        } else if (!vsyncScheduled && !tickScheduled) {
            tickScheduled = true
            main.postDelayed(idleCheckRunnable, 500L)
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
        syncKeepScreenOnFlag(settings.floatingLyricsKeepScreenOn)
        lyricView?.applyAppearance()
        pillView?.applyTheme(isDarkMode())
        pillView?.updatePlaybackIcon(playing)
        val posMs = if (playing) {
            (snap.positionSeconds * 1000.0).roundToInt().toLong() + (SystemClock.uptimeMillis() - snapshotUptimeMs)
        } else {
            (snap.positionSeconds * 1000.0).roundToInt().toLong()
        }
        lyricView?.renderAt(posMs, lines, snap.title, snap.artist, 1f / 60f)
        ensureFrameLoop(playing)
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

    private fun syncKeepScreenOnFlag(keepOn: Boolean) {
        val p = lyricParams ?: return
        val v = lyricView ?: return
        if (!attached) return
        val hadFlag = (p.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        if (hadFlag == keepOn) return
        p.flags = if (keepOn) {
            p.flags or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        } else {
            p.flags and WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON.inv()
        }
        runCatching { windowManager.updateViewLayout(v, p) }
    }

    private fun attach() {
        if (attached) return
        val dm = app.resources.displayMetrics
        val savedCx = app.displaySettings.floatingLyricsCenterX(isLandscape())
        val savedY = app.displaySettings.floatingLyricsY(isLandscape())
        anchorCenterX = if (savedCx >= 0) savedCx.coerceIn(0, dm.widthPixels) else dm.widthPixels / 2
        val initialY = if (savedY >= 0) savedY else (dm.heightPixels * 0.14f).roundToInt()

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
                val p = lyricParams ?: return@FloatingLyricsCanvasView
                val screenW = app.resources.displayMetrics.widthPixels
                val screenH = app.resources.displayMetrics.heightPixels
                val maxX = (screenW - p.width.coerceAtLeast(80)).coerceAtLeast(0)
                val maxY = (screenH - p.height.coerceAtLeast(60)).coerceAtLeast(0)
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
                anchorCenterX = (p.x + p.width / 2).coerceIn(0, app.resources.displayMetrics.widthPixels)
                app.displaySettings.saveFloatingLyricsPos(isLandscape(), anchorCenterX, p.y)
            },
            onSizeNeeded = { desiredW, desiredH ->
                val p = lyricParams ?: return@FloatingLyricsCanvasView
                val v = lyricView ?: return@FloatingLyricsCanvasView
                if (!attached) return@FloatingLyricsCanvasView
                val screenW = app.resources.displayMetrics.widthPixels
                val screenH = app.resources.displayMetrics.heightPixels
                // Update x and width atomically so the lyrics stay pinned to anchorCenterX across line changes.
                val newX = (anchorCenterX - desiredW / 2).coerceIn(0, (screenW - desiredW).coerceAtLeast(0))
                val newY = p.y.coerceIn(0, (screenH - desiredH).coerceAtLeast(0))
                if (p.width != desiredW || p.height != desiredH || p.x != newX || p.y != newY) {
                    p.width = desiredW
                    p.height = desiredH
                    p.x = newX
                    p.y = newY
                    runCatching { windowManager.updateViewLayout(v, p) }
                }
            },
        )

        val (initW, initH) = view.measureDesiredSize()
        val initialX = (anchorCenterX - initW / 2).coerceIn(0, (dm.widthPixels - initW).coerceAtLeast(0))
        val keepFlag = if (app.displaySettings.floatingLyricsKeepScreenOn) WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON else 0
        val lp = WindowManager.LayoutParams(
            initW,
            initH,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or keepFlag,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = initialX
            y = initialY
        }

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
                scope.launch(Dispatchers.IO) { runCatching { app.bridge.previous() }; PlaybackService.requestRefresh() }
            },
            onPlayPause = {
                rescheduleHideControls()
                val playingNow = lastSnapshot?.state == TransportState.PLAYING
                scope.launch(Dispatchers.IO) {
                    runCatching { if (playingNow) app.bridge.pause() else app.bridge.play() }
                    PlaybackService.requestRefresh()
                }
            },
            onNext = {
                rescheduleHideControls()
                scope.launch(Dispatchers.IO) { runCatching { app.bridge.next() }; PlaybackService.requestRefresh() }
            },
            onFontDelta = { delta ->
                rescheduleHideControls()
                app.displaySettings.setFloatingLyricsFontSize(app.displaySettings.floatingLyricsFontSp + delta)
            },
            onLock = {
                hideControlsPill()
                app.displaySettings.setFloatingLyricsLock(true)
                Toast.makeText(app, "已锁定，连续双击歌词即可解锁", Toast.LENGTH_SHORT).show()
            },
            onClose = { closeFromOverlay() },
            onOutsideTouch = {
                // Ignore the opening tap on the lyrics itself, dismiss immediately on any other tap outside.
                if (controlsVisible && SystemClock.uptimeMillis() - controlsShownAtMs > 120L) {
                    hideControlsPill()
                }
            },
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
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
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
        controlsShownAtMs = SystemClock.uptimeMillis()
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
        main.removeCallbacks(idleCheckRunnable)
        if (vsyncScheduled) {
            Choreographer.getInstance().removeFrameCallback(vsyncFrameCallback)
            vsyncScheduled = false
        }
        lastFrameNanos = 0L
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
            lyricView?.recycleBitmaps()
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
    onFontDelta: (Int) -> Unit,
    onLock: () -> Unit,
    onClose: () -> Unit,
    private val onOutsideTouch: () -> Unit,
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
        addView(repeatableFontBtn("A-", -1, onFontDelta))
        addView(repeatableFontBtn("A+", 1, onFontDelta))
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

    // Supports single tap (±1sp) and press-and-hold rapid scaling (±2..3sp) for car head units and tablets.
    private fun repeatableFontBtn(label: String, sign: Int, onDelta: (Int) -> Unit): TextView = TextView(context).apply {
        text = label
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        gravity = Gravity.CENTER
        layoutParams = LayoutParams((34 * density).roundToInt(), (36 * density).roundToInt())
        var repeating = false
        var ticks = 0
        val repeatTask = object : Runnable {
            override fun run() {
                repeating = true
                ticks += 1
                val step = if (ticks >= 10) 3 else 2
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                onDelta(sign * step)
                postDelayed(this, 65L)
            }
        }
        setOnTouchListener { v, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    v.alpha = 0.52f
                    repeating = false
                    ticks = 0
                    v.postDelayed(repeatTask, 320L)
                    true
                }
                MotionEvent.ACTION_UP -> {
                    v.alpha = 1f
                    v.removeCallbacks(repeatTask)
                    if (!repeating) {
                        v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onDelta(sign)
                    }
                    repeating = false
                    true
                }
                MotionEvent.ACTION_CANCEL -> {
                    v.alpha = 1f
                    v.removeCallbacks(repeatTask)
                    repeating = false
                    true
                }
                else -> false
            }
        }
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

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_OUTSIDE) {
            onOutsideTouch()
            return false
        }
        return super.onTouchEvent(event)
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
    private val onSizeNeeded: (Int, Int) -> Unit,
) : View(context) {
    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val mainBasePaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val mainFillPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val subPaint = TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG)
    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val clipRect = RectF()

    private var primaryText = ""
    private var secondaryText = ""
    private var progress = 1f
    private var mainTextW = 0f
    private var subTextW = 0f
    private var mainScrollX = 0f
    private var subScrollX = 0f
    private var mainBaseBmp: Bitmap? = null
    private var mainFillBmp: Bitmap? = null
    private var subBmp: Bitmap? = null
    private var bmpPadX = 0f
    private var bmpPadTop = 0f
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

        bmpPadX = ceil(6f * density)
        bmpPadTop = ceil(4f * density)
        rebuildPrimaryBitmaps()
        rebuildSecondaryBitmap()

        if (dragging) {
            pendingLayoutAfterDrag = true
        } else {
            val (w, h) = measureDesiredSize()
            onSizeNeeded(w, h)
            requestLayout()
        }
        invalidate()
    }

    fun recycleBitmaps() {
        mainBaseBmp?.recycle(); mainBaseBmp = null
        mainFillBmp?.recycle(); mainFillBmp = null
        subBmp?.recycle(); subBmp = null
    }

    private fun bakeLineBitmap(text: String, paint: TextPaint): Pair<Bitmap?, Float> {
        if (text.isEmpty()) return null to 0f
        val textW = paint.measureText(text)
        val padX = bmpPadX
        val padTop = bmpPadTop
        val padBottom = ceil(7f * density)
        val lineH = paint.descent() - paint.ascent()
        val bw = ceil(textW + padX * 2f).toInt().coerceIn(1, 8192)
        val bh = ceil(lineH + padTop + padBottom).toInt().coerceIn(1, 1024)
        val bmp = Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawText(text, padX, padTop - paint.ascent(), paint)
        return bmp to textW
    }

    private fun rebuildPrimaryBitmaps() {
        mainBaseBmp?.recycle(); mainBaseBmp = null
        mainFillBmp?.recycle(); mainFillBmp = null
        val (base, w) = bakeLineBitmap(primaryText, mainBasePaint)
        val (fill, _) = bakeLineBitmap(primaryText, mainFillPaint)
        mainBaseBmp = base
        mainFillBmp = fill
        mainTextW = w
    }

    private fun rebuildSecondaryBitmap() {
        subBmp?.recycle(); subBmp = null
        if (!settings.floatingLyricsTwoLines || secondaryText.isEmpty()) {
            subTextW = 0f
            return
        }
        val (sub, w) = bakeLineBitmap(secondaryText, subPaint)
        subBmp = sub
        subTextW = w
    }

    fun renderAt(positionMs: Long, lines: List<MonetTickerLine>, title: String, artist: String, dt: Float) {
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
            if (isInterludeDots(cur.text)) {
                // During dot-only interludes, keep the upcoming lyric at full primary size instead of shrinking it to secondary.
                val upcomingIdx = ((activeIdx + 1) until lines.size).firstOrNull { !isInterludeDots(lines[it].text) }
                if (upcomingIdx != null) {
                    val up = lines[upcomingIdx]
                    nextPrimary = up.text.trim()
                    nextProgress = 0f
                    if (settings.floatingLyricsTwoLines) {
                        val tr = up.translation?.trim().orEmpty()
                        nextSecondary = if (tr.isNotEmpty()) {
                            tr
                        } else {
                            ((upcomingIdx + 1) until lines.size)
                                .firstOrNull { !isInterludeDots(lines[it].text) }
                                ?.let { lines[it].text.trim() }
                                .orEmpty()
                        }
                    }
                } else {
                    val prevIdx = (activeIdx - 1 downTo 0).firstOrNull { !isInterludeDots(lines[it].text) }
                    nextPrimary = if (prevIdx != null) lines[prevIdx].text.trim() else title
                    nextProgress = 1f
                    nextSecondary = if (settings.floatingLyricsTwoLines && prevIdx == null) artist else ""
                }
            } else {
                nextPrimary = cur.text.trim()
                nextProgress = computeWordProgress(cur, positionMs)
                if (settings.floatingLyricsTwoLines) {
                    val tr = cur.translation?.trim().orEmpty()
                    nextSecondary = if (tr.isNotEmpty()) {
                        tr
                    } else {
                        ((activeIdx + 1) until lines.size)
                            .firstOrNull { !isInterludeDots(lines[it].text) }
                            ?.let { lines[it].text.trim() }
                            .orEmpty()
                    }
                }
            }
        }

        val primaryChanged = nextPrimary != primaryText
        val secondaryChanged = nextSecondary != secondaryText
        val textChanged = primaryChanged || secondaryChanged
        if (primaryChanged) {
            primaryText = nextPrimary
            mainScrollX = 0f
            rebuildPrimaryBitmaps()
        }
        if (secondaryChanged) {
            secondaryText = nextSecondary
            subScrollX = 0f
            rebuildSecondaryBitmap()
        }

        // Advance subpixel horizontal scroll smoothly at display VSync rate.
        val padX = 6f * density
        val maxW = (width - padX * 2f).coerceAtLeast(1f)
        val damp = 1f - exp(-10f * dt)
        var scrollMoved = false
        if (mainTextW > maxW) {
            val overflow = mainTextW - maxW
            val target = (mainTextW * nextProgress - maxW * 0.45f).coerceIn(0f, overflow)
            val nextScroll = mainScrollX + (target - mainScrollX) * damp
            if (abs(nextScroll - mainScrollX) > 0.05f) {
                mainScrollX = nextScroll
                scrollMoved = true
            } else if (abs(target - mainScrollX) > 0.01f) {
                mainScrollX = target
                scrollMoved = true
            }
        } else if (mainScrollX != 0f) {
            mainScrollX = 0f
            scrollMoved = true
        }
        if (settings.floatingLyricsTwoLines && subTextW > maxW) {
            val subOverflow = subTextW - maxW
            val subFrac = ((nextProgress - 0.12f) / 0.76f).coerceIn(0f, 1f)
            val target = subOverflow * subFrac
            val nextScroll = subScrollX + (target - subScrollX) * damp
            if (abs(nextScroll - subScrollX) > 0.05f) {
                subScrollX = nextScroll
                scrollMoved = true
            } else if (abs(target - subScrollX) > 0.01f) {
                subScrollX = target
                scrollMoved = true
            }
        } else if (subScrollX != 0f) {
            subScrollX = 0f
            scrollMoved = true
        }

        val progressMoved = abs(nextProgress - progress) > 0.0005f
        if (textChanged || progressMoved || scrollMoved) {
            progress = nextProgress
            if (textChanged) {
                // Defer window resize until drag finishes so WindowManager never stalls mid-drag.
                if (dragging) {
                    pendingLayoutAfterDrag = true
                } else {
                    val (w, h) = measureDesiredSize()
                    onSizeNeeded(w, h)
                    requestLayout()
                }
            }
            invalidate()
        }
    }

    private fun isInterludeDots(text: String): Boolean {
        val t = text.trim()
        if (t.isEmpty()) return true
        return t.all { it == '·' || it == '.' || it == '•' || it == '…' || it == '・' || it.isWhitespace() }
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
                val (w, h) = measureDesiredSize()
                onSizeNeeded(w, h)
                requestLayout()
            }
        } else if (wasTapAllowed) {
            onTapToggleControls()
        }
    }

    fun measureDesiredSize(): Pair<Int, Int> {
        val screenMax = (resources.displayMetrics.widthPixels - 24f * density).roundToInt().coerceAtLeast(120)
        val mainW = mainFillPaint.measureText(primaryText)
        val subW = if (settings.floatingLyricsTwoLines && secondaryText.isNotEmpty()) subPaint.measureText(secondaryText) else 0f
        val desiredW = (maxOf(mainW, subW) + 20f * density).roundToInt().coerceIn((96f * density).roundToInt(), screenMax)
        val mainH = mainFillPaint.fontSpacing
        val subH = if (settings.floatingLyricsTwoLines) subPaint.fontSpacing + 4f * density else 0f
        val totalH = (mainH + subH + 10f * density).roundToInt()
        return desiredW to totalH
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        // Keep window surface dimensions frozen during active drag so lyric line changes never resize the touch surface mid-gesture.
        if (dragging && lockedWidthDuringDrag > 0 && lockedHeightDuringDrag > 0) {
            setMeasuredDimension(lockedWidthDuringDrag, lockedHeightDuringDrag)
            return
        }
        if (MeasureSpec.getMode(widthMeasureSpec) == MeasureSpec.EXACTLY &&
            MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.EXACTLY
        ) {
            setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), MeasureSpec.getSize(heightMeasureSpec))
            return
        }
        val (desiredW, totalH) = measureDesiredSize()
        setMeasuredDimension(desiredW, totalH)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val padX = 6f * density
        val maxW = (width - padX * 2f).coerceAtLeast(1f)
        val cx = width * 0.5f

        val baseBmp = mainBaseBmp
        val fillBmp = mainFillBmp
        val mainLeft = if (mainTextW <= maxW) cx - mainTextW * 0.5f else padX - mainScrollX
        val mainTop = 4f * density - bmpPadTop

        canvas.save()
        canvas.clipRect(padX, 0f, width - padX, height.toFloat())
        if (baseBmp != null) {
            canvas.drawBitmap(baseBmp, mainLeft - bmpPadX, mainTop, bmpPaint)
        }
        if (fillBmp != null && progress > 0.001f) {
            canvas.save()
            clipRect.set(mainLeft - bmpPadX, 0f, mainLeft + mainTextW * progress, mainTop + fillBmp.height.toFloat())
            canvas.clipRect(clipRect)
            canvas.drawBitmap(fillBmp, mainLeft - bmpPadX, mainTop, bmpPaint)
            canvas.restore()
        }

        val sBmp = subBmp
        if (settings.floatingLyricsTwoLines && sBmp != null) {
            val subLeft = if (subTextW <= maxW) cx - subTextW * 0.5f else padX - subScrollX
            val subTop = 4f * density + (mainFillPaint.descent() - mainFillPaint.ascent()) + 4f * density - bmpPadTop
            canvas.drawBitmap(sBmp, subLeft - bmpPadX, subTop, bmpPaint)
        }
        canvas.restore()
    }
}
