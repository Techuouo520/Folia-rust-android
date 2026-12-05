package io.github.techuouo520.folia

import android.content.Context
import android.graphics.SurfaceTexture
import android.os.Handler
import android.os.HandlerThread
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.ViewConfiguration
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay
import io.github.techuouo520.folia.bridge.MonetTickerLine
import io.github.techuouo520.folia.bridge.MonetOptions
import io.github.techuouo520.folia.bridge.NebbiaOptions
import java.util.concurrent.atomic.AtomicBoolean
import android.os.SystemClock
import android.view.Choreographer
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import io.github.techuouo520.folia.bridge.FoliaBridge
import io.github.techuouo520.folia.bridge.PlaybackSnapshot
import io.github.techuouo520.folia.bridge.TransportState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.math.abs

private val nebbiaStrokesInstalled = AtomicBoolean(false)

@Composable
internal fun MonetLyrics(bridge: FoliaBridge, playback: PlaybackSnapshot, dark: Boolean,
    selected: Boolean, radio: Boolean = false, active: Boolean = true,
    controlsVisible: Boolean = true, onStatus: (Int) -> Unit = {}) {
    val identity = playback.artSource()?.owner
    val radioOwner by produceState<ArtworkOwner?>(null, bridge, radio, identity, playback.queueGeneration) {
        value = null
        if (radio && identity != null) {
            val matches = withContext(Dispatchers.IO) {
                runCatching { bridge.personalFm().any { it.artOwner() == identity } }.getOrDefault(false)
            }
            if (matches) value = identity
        }
    }
    var admitted by remember { mutableStateOf(false) }
    val show = admitted || selected || (radio && identity != null && radioOwner == identity)
    LaunchedEffect(show) { if (show) admitted = true }
    val source = identity.takeIf { show }
    // A palette update is not a new lyric request. Keep the prepared page visible
    // while the existing renderer/ticker repaint their colors in place.
    var status by remember(source) { mutableIntStateOf(0) }
    val viewport = LocalLyricsViewport.current
    val context = LocalContext.current
    val settings = remember(context) { MonetPreferences(context) }
    val isNebbia = settings.style == "nebbia"
    val effectiveDark = dark || isNebbia
    val ground = if (isNebbia) Color(0xFF0A0D14) else if (dark) Color(0xFF09090B) else Color(0xFFF9F7F3)
    LaunchedEffect(isNebbia) {
        if (isNebbia && nebbiaStrokesInstalled.compareAndSet(false, true)) {
            withContext(Dispatchers.IO) {
                runCatching {
                    context.assets.open("nebbia/nebbia-strokes.bin.gz").use { it.readBytes() }
                }.onSuccess { bytes ->
                    bridge.installNebbiaStrokes(bytes)
                }.onFailure {
                    nebbiaStrokesInstalled.set(false)
                }
            }
        }
    }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var started by remember(lifecycle) { mutableStateOf(lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_START) started = true
            if (event == Lifecycle.Event.ON_STOP) started = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val rendering = active && started && !LocalPlayerCoversPage.current
    val navigation = LocalCornerNavigation.current
    val displaySettings = remember(context) { FoliaApp.from(context).displaySettings }
    val tapToHideEnabled = displaySettings.lyricsTapToHideEnabled
    val autoHideEnabled = displaySettings.lyricsAutoHideEnabled
    val autoHideSeconds = displaySettings.lyricsAutoHideSeconds
    val playing = playback.state == TransportState.PLAYING && !playback.loading
    val supportsImmersive = isNebbia || !viewport.landscape
    // Auto-hide chrome in Nebbia (all orientations) and portrait Monet; landscape Monet keeps its cover card.
    LaunchedEffect(
        supportsImmersive, autoHideEnabled, autoHideSeconds, controlsVisible, rendering, playing,
        navigation?.nebbiaChromeHidden, navigation?.nebbiaInteraction,
        navigation?.modalOpen, navigation?.queueOpen, navigation?.lyricsMenuOpen,
    ) {
        val nav = navigation ?: return@LaunchedEffect
        if (!supportsImmersive || !controlsVisible || !rendering) {
            nav.nebbiaChromeHidden = false
            return@LaunchedEffect
        }
        if (autoHideEnabled && playing && !nav.nebbiaChromeHidden && !nav.modalOpen && !nav.queueOpen && !nav.lyricsMenuOpen) {
            delay(autoHideSeconds * 1000L)
            nav.nebbiaChromeHidden = true
        }
    }
    DisposableEffect(navigation) { onDispose { navigation?.nebbiaChromeHidden = false } }
    val chromeHidden = supportsImmersive && navigation?.nebbiaChromeHidden == true && navigation.lyricsMenuOpen != true
    val chromeAlpha by animateFloatAsState(
        targetValue = if (chromeHidden) 0f else 1f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "nebbiaChromeAlpha",
    )
    var posterView by remember { mutableStateOf<MonetPosterView?>(null) }
    val frost = rememberFrostBackdrop()
    Box(Modifier.fillMaxSize().background(ground)) {
        // The settings surface stays outside its source throughout expansion and reversal.
        Box(Modifier.fillMaxSize().frostSource(frost)) {
            AndroidView(factory = { MonetPosterView(it, bridge).also { view -> posterView = view } }, modifier = Modifier.fillMaxSize(),
                onRelease = { if (posterView === it) posterView = null; it.release() }, update = {
                    it.poster.onFramePresented = frost::sourceFramePresented
                    it.poster.onPortraitOffset = { x -> settings.update(settings.value.copy(portraitOffset = x)) }
                    it.poster.onBackgroundTap = {
                        if (supportsImmersive && controlsVisible) {
                            navigation?.let { nav ->
                                if (nav.nebbiaChromeHidden) {
                                    nav.nebbiaChromeHidden = false
                                    nav.bumpNebbiaInteraction()
                                } else if (tapToHideEnabled) {
                                    nav.nebbiaChromeHidden = true
                                    nav.bumpNebbiaInteraction()
                                }
                            }
                        }
                    }
                    it.report = { result -> status = result; onStatus(result) }
                    it.update(source, playback, dark, settings.style, settings.value, settings.nebbia, rendering, viewport)
                })
            // Nebbia handles taps across the whole glass; portrait Monet handles blank-area taps inside MonetPosterView so lyrics stay scrollable when chrome is hidden.
            if (controlsVisible && isNebbia && (tapToHideEnabled || chromeHidden)) {
                Box(Modifier.fillMaxSize().pointerInput(navigation, isNebbia, tapToHideEnabled) {
                    detectTapGestures {
                        navigation?.let { nav ->
                            if (nav.nebbiaChromeHidden) {
                                nav.nebbiaChromeHidden = false
                                nav.bumpNebbiaInteraction()
                            } else if (isNebbia && tapToHideEnabled) {
                                nav.nebbiaChromeHidden = true
                                nav.bumpNebbiaInteraction()
                            }
                        }
                    }
                })
            }
            if (source == null || status != 1) {
                val background = if (source != null && status == 2) Color.Transparent else ground
                Box(Modifier.fillMaxSize().background(background), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(when {
                            source == null -> bridge.t("ui.noTrack")
                            status == 2 -> bridge.t("ui.noLyricsAvailable")
                            status == 3 -> bridge.t("playlist.loadFailed").replace("{{error}}", bridge.t("ui.visualizer"))
                            status == 5 -> bridge.t("playlist.loadFailed").replace("{{error}}", bridge.t("localMusic.lyrics"))
                            else -> bridge.t("home.loading")
                        }, color = if (effectiveDark) Color(0xFFB8B8BD) else Color(0xFF625C56), fontSize = 15.sp)
                        if (source != null && (status == 3 || status == 5)) {
                            TextButton(onClick = { posterView?.retryLyrics() }) { Text(bridge.t("search.retry")) }
                        }
                    }
                }
            }
            if (controlsVisible && rendering && source != null && (status == 1 || status == 2) && chromeAlpha > 0.01f) {
                Box(Modifier.fillMaxSize().graphicsLayer { alpha = chromeAlpha }) {
                    SponsorFooter(bridge)
                }
            }
        }
        if (controlsVisible && chromeAlpha > 0.01f) {
            Box(Modifier.fillMaxSize().graphicsLayer { alpha = chromeAlpha }) {
                MonetMenu(settings, effectiveDark, frost)
            }
        }
    }
}

/** Surface lifecycle and input stay ordered on one worker. Compose can interrupt the
 * camera at any time without waiting for GPU creation or a pending present. */
internal class MonetView(context: Context, private val bridge: FoliaBridge) :
    TextureView(context), TextureView.SurfaceTextureListener {
    private data class Scene(val song: ArtworkOwner?, val dark: Boolean, val playing: Boolean, val style: String, val options: MonetOptions, val nebbia: NebbiaOptions, val active: Boolean, val viewport: LyricsViewport)
    private var requested: Scene? = null
    private var songGeneration = 0L
    private var serial = 0
    // A surface resize and the Compose viewport arrive independently. A rejected
    // geometry packet must be retried even if Rust's numeric bounds stay unchanged.
    private var layoutSerial = 0
    private var workerLayoutSerial = 0
    private var railDirty = true
    private var disposed = false
    private val thread = HandlerThread("Folia Monet").apply { start() }
    private val worker = Handler(thread.looper)
    private val density = resources.displayMetrics.density
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    var onRail: (List<Float>?, List<MonetTickerLine>?) -> Unit = { _, _ -> }
    var onPortraitOffset: (Float) -> Unit = {}
    var onFramePresented: () -> Unit = {}
    var onBackgroundTap: () -> Unit = {}
    var onPortraitVerticalTouch: ((MotionEvent) -> Boolean)? = null
    var report: (Int) -> Unit = {}

    // Everything below belongs to this surface's Looper, including its vsync registration.
    private val clock by lazy { Choreographer.getInstance() }
    private var ready = false
    private var tickerReady = false
    private var visible = false
    private var scene: Scene? = null
    private var workerSongGeneration = 0L
    private var selected: ArtworkOwner? = null
    private var appliedStyle: String? = null
    private var applied: MonetOptions? = null
    private var appliedNebbia: NebbiaOptions? = null
    private var surfaceId = 0
    private var surfaceWidth = 0
    private var surfaceHeight = 0
    private var lastStatus = -1
    private var queued = false
    private var delayed = false
    private var interactiveUntil = 0L
    private val vsync = Choreographer.FrameCallback { render() }

    private var startX = 0f
    private var startY = 0f
    private var lastY = 0f
    private var scrolling = false
    private var dragging = false
    private var moved = false
    private var forwardingToTicker = false

    private external fun attach(surface: Surface, width: Int, height: Int): Boolean
    private external fun detach()
    private external fun pointer(kind: Int, x: Float, y: Float, delta: Float)

    private external fun drawFrame(width: Int, height: Int, density: Float, dark: Boolean, left: Float, top: Float, right: Float, bottom: Float): Int

    init { surfaceTextureListener = this }

    fun update(owner: ArtworkOwner?, dark: Boolean, playing: Boolean, style: String, options: MonetOptions, nebbia: NebbiaOptions, active: Boolean, viewport: LyricsViewport) {
        val next = Scene(owner, dark, playing, style, options, nebbia, active, viewport)
        if (requested == next || disposed) return
        if (requested?.song != owner) songGeneration++
        val generation = songGeneration
        val layoutChanged = requested?.viewport != viewport || requested?.options != options || requested?.song != owner || requested?.style != style
        val revision = if (layoutChanged) ++layoutSerial else layoutSerial
        requested = next
        worker.post {
            workerSongGeneration = generation
            workerLayoutSerial = revision
            railDirty = railDirty || layoutChanged
            if (scene?.song != owner) selected = null
            if (scene?.song != owner || scene?.dark != dark || scene?.style != style) lastStatus = -1
            scene = next
            wake()
        }
    }

    override fun onVisibilityAggregated(isVisible: Boolean) {
        super.onVisibilityAggregated(isVisible)
        if (!disposed) worker.post { visible = isVisible; wake() }
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        attachSurface(texture, width, height, false)
    }

    private fun attachSurface(texture: SurfaceTexture, width: Int, height: Int, retryLyrics: Boolean) {
        if (disposed) return
        val id = ++serial
        val revision = ++layoutSerial
        val surface = Surface(texture)
        val shown = isShown && windowVisibility == VISIBLE
        worker.post {
            surfaceId = id
            workerLayoutSerial = revision
            railDirty = true
            selected = null
            appliedStyle = null
            applied = null
            appliedNebbia = null
            lastStatus = -1
            surfaceWidth = width
            surfaceHeight = height
            visible = shown
            ready = try {
                stopSurface()
                if (retryLyrics) {
                    scene?.song?.let { bridge.retryMonetLyrics(it.id, it.provider, it.song) }
                }
                if (attach(surface, width, height)) {
                    bridge.installMonetMaskFilter(MonetGlyphBlur())
                    true
                } else false
            } catch (error: Exception) {
                android.util.Log.e("FoliaMonet", "Could not prepare lyrics surface", error)
                false
            } finally { surface.release() }
            if (ready) wake() else post { if (serial == id && !disposed) report(3) }
        }
    }

    fun retryLyrics() {
        val texture = surfaceTexture ?: return
        attachSurface(texture, width, height, true)
    }

    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) {
        val revision = ++layoutSerial
        worker.post {
            surfaceWidth = width; surfaceHeight = height
            workerLayoutSerial = revision; railDirty = true; wake()
        }
    }

    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) { onFramePresented() }

    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        ++serial
        if (!worker.post { stopSurface(); texture.release() }) texture.release()
        return false
    }

    private fun stopSurface() {
        if (queued) clock.removeFrameCallback(vsync)
        queued = false
        ready = false
        detach()
    }

    private fun wake() {
        if (queued && !delayed && ready && visible && scene?.song != null && scene?.active == true) return
        if (queued) clock.removeFrameCallback(vsync)
        queued = false
        schedule(0)
    }

    private fun schedule(delay: Long) {
        if (!ready || !visible || scene?.active != true || scene?.song == null || surfaceWidth <= 0 || surfaceHeight <= 0 || queued) return
        queued = true
        delayed = delay > 0
        clock.postFrameCallbackDelayed(vsync, delay)
    }

    fun setTickerReady(ready: Boolean) {
        worker.post {
            if (tickerReady != ready) {
                tickerReady = ready
                wake()
            }
        }
    }

    private fun render() {
        queued = false
        val current = scene ?: return
        val owner = current.song ?: return
        val id = surfaceId
        val generation = workerSongGeneration
        val revision = workerLayoutSerial
        val drawnWidth = surfaceWidth
        val drawnHeight = surfaceHeight
        val result = try {
            if (selected != owner) {
                bridge.selectMonet(owner.id, owner.provider, owner.song)
                selected = owner
            }
            if (appliedStyle != current.style) {
                bridge.setLyricsStyle(current.style)
                appliedStyle = current.style
            }
            if (applied != current.options) {
                bridge.configureMonet(current.options)
                applied = current.options
            }
            if (appliedNebbia != current.nebbia) {
                bridge.configureNebbia(current.nebbia)
                appliedNebbia = current.nebbia
            }
            drawFrame(surfaceWidth, surfaceHeight, density, current.dark, current.viewport.left,
                current.viewport.top, current.viewport.right, current.viewport.bottom)
        } catch (e: Exception) {
            android.util.Log.e("FoliaMonet", "Could not draw lyrics", e)
            3
        }
        val status = result and 15
        val lines = if (result and 16 != 0) bridge.monetTickerLines() else null
        val bounds = if (result and 32 != 0 || railDirty)
            bridge.monetTickerBounds().takeIf { it.size == 6 } else null
        if (bounds != null) railDirty = false
        val staticFrame = (result and 64) != 0
        val offset = result ushr 8
        if ((status != 4 && status != lastStatus) || offset != 0 || bounds != null || lines != null) {
            if (status != 4) lastStatus = status
            post {
                if (id == serial && generation == songGeneration && !disposed && requested?.song == owner) {
                    val geometryCurrent = revision == layoutSerial && width == drawnWidth && height == drawnHeight &&
                        requested?.viewport == current.viewport && current.viewport.landscape == (drawnWidth > drawnHeight)
                    if (bounds != null || lines != null) onRail(bounds.takeIf { geometryCurrent }, lines)
                    if (bounds != null && !geometryCurrent) worker.post {
                        // The previous packet was not applied. Do not depend on Rust's
                        // change bit being raised a second time for the same final bounds.
                        railDirty = true
                        wake()
                    }
                    if (status != 4 && requested?.dark == current.dark && requested?.style == current.style) report(status)
                    if (offset != 0) onPortraitOffset((1 - offset).toFloat())
                }
            }
        }
        val nebbiaMode = current.style == "nebbia"
        val effectiveTickerReady = nebbiaMode || tickerReady
        val settled = staticFrame && !current.playing && SystemClock.uptimeMillis() > interactiveUntil &&
            status != 0 && status != 3 && status != 5 && effectiveTickerReady
        if (!settled) {
            schedule(when {
                status == 3 || status == 5 -> 1000L
                status == 0 -> 80L
                status == 1 && !effectiveTickerReady -> 80L
                !current.playing && SystemClock.uptimeMillis() > interactiveUntil -> 80L
                else -> 0L
            })
        }
    }

    fun seek(ms: Long) {
        val song = requested?.song ?: return
        worker.post { if (scene?.song == song) bridge.seek(ms / 1000.0) }
    }

    private fun send(kind: Int, x: Float, y: Float, dy: Float = 0f) {
        worker.post {
            if (ready) {
                pointer(kind, x / density, y / density, dy / density)
                interactiveUntil = SystemClock.uptimeMillis() + 3200
                wake()
            }
        }
    }
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (requested?.style == "nebbia") return false
        val x = event.x
        val y = event.y
        if (forwardingToTicker) {
            onPortraitVerticalTouch?.invoke(event)
            if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                forwardingToTicker = false
                scrolling = false
                dragging = false
                moved = false
            }
            return true
        }
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> { startX=x; startY=y; lastY=y; scrolling=false; dragging=false; moved=false; forwardingToTicker=false }
            MotionEvent.ACTION_MOVE -> {
                val dx = x - startX
                val dy = y - startY
                if (!moved && kotlin.math.hypot(dx.toDouble(), dy.toDouble()) > slop) moved = true
                if (!scrolling && !dragging) {
                    if (abs(dy) > slop && abs(dy) >= abs(dx)) {
                        val forward = onPortraitVerticalTouch
                        if (forward != null) {
                            val down = MotionEvent.obtain(
                                event.downTime, event.eventTime, MotionEvent.ACTION_DOWN,
                                startX, startY, event.metaState,
                            )
                            val accepted = forward(down)
                            down.recycle()
                            if (accepted) {
                                forwardingToTicker = true
                                scrolling = true
                                forward(event)
                                lastY = y
                                return true
                            }
                        }
                        scrolling = true
                    } else if (abs(dx) > slop) {
                        dragging = true
                        send(0, startX, startY)
                    }
                }
                if (scrolling) send(3,x,y,y-lastY) else if (dragging) send(2,x,y)
                lastY=y
            }
            MotionEvent.ACTION_UP -> if (!scrolling) {
                if (!dragging && !moved) {
                    send(0,x,y)
                    onBackgroundTap()
                }
                if (dragging || !moved) send(1,x,y)
                performClick()
            }
            MotionEvent.ACTION_CANCEL -> if (dragging) send(1,x,y)
        }
        return true
    }
    override fun performClick(): Boolean { super.performClick(); return true }
    fun release() {
        disposed = true
        onFramePresented = {}
        ++serial
        worker.post { stopSurface(); thread.quitSafely() }
    }
}
