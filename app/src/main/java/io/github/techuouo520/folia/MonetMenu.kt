package io.github.techuouo520.folia

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.AbsoluteAlignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.sp
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.github.techuouo520.folia.bridge.MonetOptions
import io.github.techuouo520.folia.bridge.NebbiaOptions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.roundToInt

/** Shared reactive lyrics style so MusicBarBubble and lyrics views stay in sync. */
internal object LyricsStyleStore {
    private var loaded = false
    var style by mutableStateOf("monet")
        private set

    fun ensureLoaded(context: Context): String {
        if (!loaded) {
            loaded = true
            val saved = context.applicationContext
                .getSharedPreferences("monet_lyrics", Context.MODE_PRIVATE)
                .getString("lyricsStyle", "monet")
            style = if (saved == "nebbia") "nebbia" else "monet"
        }
        return style
    }

    fun set(context: Context, next: String) {
        val normalized = if (next == "nebbia") "nebbia" else "monet"
        loaded = true
        if (style == normalized) return
        style = normalized
        context.applicationContext
            .getSharedPreferences("monet_lyrics", Context.MODE_PRIVATE)
            .edit().putString("lyricsStyle", normalized).apply()
    }
}

internal class MonetPreferences(context: Context) {
    private val appContext = context.applicationContext
    private val store = appContext.getSharedPreferences("monet_lyrics", Context.MODE_PRIVATE)
    private val folder = File(appContext.filesDir, "monet_portraits")
    val defaults = MonetOptions(fontScale = 1.2f, keywordColoring = true, showDescription = true,
        squarePortrait = true, showHanger = true, showSpectrum = true, lineSpectrum = false,
        useCustom = false, portraitPath = "", portraitOffset = 0f)
    val nebbiaDefaults = NebbiaOptions(fontScale = 1.0f, strokeWidth = 0.09f, writeSpeed = 1.0f,
        mist = 0.75f, refog = 4.0f, busSpeed = 1.0f, neon = 1.0f, rainHit = 1.0f, fingerWipe = false)
    val style: String get() = LyricsStyleStore.ensureLoaded(appContext)
    var nebbia by mutableStateOf(readNebbia())
        private set
    var value by mutableStateOf(defaults.copy(
        fontScale = store.getFloat("fontScale", defaults.fontScale),
        keywordColoring = store.getBoolean("keywords", true),
        showDescription = store.getBoolean("description", true),
        squarePortrait = store.getBoolean("square", true),
        showHanger = store.getBoolean("hanger", true),
        showSpectrum = store.getBoolean("spectrum", true),
        lineSpectrum = store.getBoolean("line", false),
        useCustom = store.getBoolean("custom", false),
        portraitPath = store.getString("path", "").orEmpty(),
        portraitOffset = store.getFloat("offset", 0f)))
        private set

    private fun readNebbia(): NebbiaOptions = nebbiaDefaults.copy(
        fontScale = store.getFloat("nebbiaFontScale", nebbiaDefaults.fontScale),
        strokeWidth = store.getFloat("nebbiaStrokeWidth", nebbiaDefaults.strokeWidth),
        writeSpeed = store.getFloat("nebbiaWriteSpeed", nebbiaDefaults.writeSpeed),
        mist = store.getFloat("nebbiaMist", nebbiaDefaults.mist),
        refog = store.getFloat("nebbiaRefog", nebbiaDefaults.refog),
        busSpeed = store.getFloat("nebbiaBusSpeed", nebbiaDefaults.busSpeed),
        neon = store.getFloat("nebbiaNeon", nebbiaDefaults.neon),
        rainHit = store.getFloat("nebbiaRainHit", nebbiaDefaults.rainHit),
        fingerWipe = store.getBoolean("nebbiaFingerWipe", nebbiaDefaults.fingerWipe))

    fun updateStyle(next: String) {
        LyricsStyleStore.set(appContext, next)
    }

    fun updateNebbia(next: NebbiaOptions) {
        if (next == nebbia) return
        nebbia = next
        store.edit()
            .putFloat("nebbiaFontScale", next.fontScale)
            .putFloat("nebbiaStrokeWidth", next.strokeWidth)
            .putFloat("nebbiaWriteSpeed", next.writeSpeed)
            .putFloat("nebbiaMist", next.mist)
            .putFloat("nebbiaRefog", next.refog)
            .putFloat("nebbiaBusSpeed", next.busSpeed)
            .putFloat("nebbiaNeon", next.neon)
            .putFloat("nebbiaRainHit", next.rainHit)
            .putBoolean("nebbiaFingerWipe", next.fingerWipe)
            .apply()
    }

    fun update(next: MonetOptions) {
        if (next == value) return
        val previous = value.portraitPath
        value = next
        store.edit().putFloat("fontScale", next.fontScale).putBoolean("keywords", next.keywordColoring)
            .putBoolean("description", next.showDescription).putBoolean("square", next.squarePortrait)
            .putBoolean("hanger", next.showHanger).putBoolean("spectrum", next.showSpectrum)
            .putBoolean("line", next.lineSpectrum).putBoolean("custom", next.useCustom)
            .putString("path", next.portraitPath).putFloat("offset", next.portraitOffset).apply()
        if (previous != next.portraitPath && previous.isNotEmpty()) {
            File(previous).takeIf { it.parentFile == folder }?.delete()
        }
    }

    suspend fun importPortrait(context: Context, uri: Uri) {
        var pending: File? = null
        try {
            val path = withContext(Dispatchers.IO) {
                val resolver = context.contentResolver
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Invalid image")
                val options = BitmapFactory.Options()
                while (maxOf(bounds.outWidth, bounds.outHeight) / options.inSampleSize.coerceAtLeast(1) > 1536) {
                    options.inSampleSize = options.inSampleSize.coerceAtLeast(1) * 2
                }
                val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
                    ?: throw IOException("Cannot decode portrait")
                try {
                    folder.mkdirs()
                    val file = File.createTempFile("portrait-", ".png", folder)
                    pending = file
                    file.outputStream().use { if (!bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) throw IOException("Cannot save portrait") }
                    file.absolutePath
                } finally { bitmap.recycle() }
            }
            update(value.copy(portraitPath = path, useCustom = true))
            pending = null
        } finally { pending?.delete() }
    }
}

@Composable
internal fun BoxScope.MonetMenu(settings: MonetPreferences, dark: Boolean, frost: FrostBackdrop) {
    val options = settings.value
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var open by remember { mutableStateOf(false) }
    var pressed by remember { mutableStateOf(false) }
    var importing by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) scope.launch {
            importing = true
            error = null
            try { settings.importPortrait(context, uri) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { error = "无法读取这张图片，请重新选择。" }
            finally { importing = false }
        }
    }
    val motion = remember { CornerMotion(bottomOrigin = true) }
    val frame = remember { mutableIntStateOf(0) }
    var geometry by remember { mutableIntStateOf(0) }
    val moving by remember { derivedStateOf { frame.intValue; !motion.docked } }
    val dockWidth = 48.dp
    val dockHeight = 48.dp
    SideEffect { motion.dockBounds(CornerRect(0f, 0f, dockWidth.value, dockHeight.value)) }
    LaunchedEffect(open, pressed, geometry, dockWidth) {
        var last = System.nanoTime()
        do {
            val again = withFrameNanos { now ->
                val active = motion.step(open, (now - last) / 1e9f, pressed)
                last = now
                frame.intValue++
                active
            }
        } while (again)
    }
    val navigation = LocalCornerNavigation.current
    SideEffect { navigation?.lyricsMenuOpen = open }
    DisposableEffect(navigation) { onDispose { navigation?.lyricsMenuOpen = false } }
    PinMusicBarSide(open || moving || pressed)
    BackHandler(open) { open = false }
    if (open) Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures { open = false } })
    val ink = if (dark) Color(0xFFF4F4F5) else Color(0xFF1C1917)
    val viewport = LocalLyricsViewport.current
    val landscape = viewport.landscape
    val clearance = LocalPlayerClearance.current
    var anchor by remember { mutableStateOf(Rect.Zero) }
    val panel = clearance?.panel ?: Rect.Zero
    val density = LocalDensity.current
    val overlaps = !landscape && !anchor.isEmpty && !panel.isEmpty &&
        panel.left < anchor.left + with(density) { dockWidth.toPx() } && panel.right > anchor.left
    val footerBottom = rustTravel(if (landscape) 0f else
        (MusicBarDockBottom + CORNER_BUTTON_DIAMETER.dp).value, 14.0,
        (MusicBarDockBottom + CORNER_BUTTON_DIAMETER.dp).value)
    val lift = rustTravel(if (overlaps) (anchor.bottom - panel.top).coerceAtLeast(0f) else 0f, 19.0)
    val inset = rustTravel(if (overlaps) with(density) { (MusicBarPanelSide - MusicBarDockSide).toPx() } else 0f, 19.0)
    val topClearance = viewport.top + CORNER_BUTTON_DIAMETER + 18f
    val bottomClearance = viewport.bottom + footerBottom.floatValue + 16f + (lift.floatValue / density.density)
    val maxMenuHeight = (viewport.height - topClearance - bottomClearance).coerceAtLeast(180f).dp
    Box(Modifier.align(AbsoluteAlignment.BottomLeft)
        .windowInsetsPadding(WindowInsets.safeDrawing)
        .absolutePadding(left = MusicBarDockSide, right = 16.dp,
            bottom = footerBottom.floatValue.dp)
        .onGloballyPositioned { anchor = it.boundsInRoot() }) {
        CornerBubble(modifier = Modifier.absoluteOffset { IntOffset(inset.floatValue.roundToInt(), -lift.floatValue.roundToInt()) }
            .padding(bottom = 12.dp)
            .heightIn(max = maxMenuHeight)
            .then(if (landscape) Modifier.widthIn(max = 320.dp) else Modifier),
            attachedToPlayer = true, motion = motion, frame = frame, active = open || moving, right = false, frost = frost, dark = dark,
            avatar = null, label = "歌词设置", title = "歌词设置", dockWidth = dockWidth, dockHeight = dockHeight,
            artworkPlaceholder = {
                Box(
                    Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center,
                ) {
                    Image(
                        painterResource(R.drawable.lyrics_settings),
                        contentDescription = null,
                        modifier = Modifier.size(21.dp),
                        colorFilter = ColorFilter.tint(ink),
                    )
                }
            }, onPressed = { pressed = it }, onGeometryChanged = { Snapshot.withoutReadObservation { geometry++ } },
            onClick = { open = !open }) {
            // A glass bubble has no Material Surface to supply its content colour.
            CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                val isNebbia = settings.style == "nebbia"
                val nebbia = settings.nebbia
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    LyricsStylePicker(isNebbia = isNebbia) {
                        settings.updateStyle(if (it) "nebbia" else "monet")
                    }
                    val app = FoliaApp.from(LocalContext.current)
                    LyricsCardGroup("桌面歌词") {
                        MonetSwitch("桌面悬浮歌词", app.displaySettings.floatingLyricsEnabled) { enabled ->
                            FloatingLyricsPermission.toggleFromUi(app, app.displaySettings, enabled)
                        }
                    }
                    if (isNebbia) {
                        LyricsCardGroup("手写与雾气") {
                            LyricsSlider("歌词字号", "${(nebbia.fontScale * 100).roundToInt()}%",
                                nebbia.fontScale, 0.7f..1.4f) {
                                settings.updateNebbia(nebbia.copy(fontScale = (it * 20).roundToInt() / 20f))
                            }
                            LyricsDivider()
                            LyricsSlider("笔触粗细", "${(nebbia.strokeWidth * 100).roundToInt()}",
                                nebbia.strokeWidth, 0.04f..0.16f) {
                                settings.updateNebbia(nebbia.copy(strokeWidth = (it * 200).roundToInt() / 200f))
                            }
                            LyricsDivider()
                            LyricsSlider("书写速度", "${"%.1fx".format(java.util.Locale.US, nebbia.writeSpeed)}",
                                nebbia.writeSpeed, 0.4f..2.2f) {
                                settings.updateNebbia(nebbia.copy(writeSpeed = (it * 10).roundToInt() / 10f))
                            }
                            LyricsDivider()
                            LyricsSlider("雾气浓度", "${(nebbia.mist * 100).roundToInt()}%",
                                nebbia.mist, 0.25f..1.0f) {
                                settings.updateNebbia(nebbia.copy(mist = (it * 20).roundToInt() / 20f))
                            }
                            LyricsDivider()
                            LyricsSlider("重雾时长", "${"%.1fs".format(java.util.Locale.US, nebbia.refog)}",
                                nebbia.refog, 1.0f..10.0f) {
                                settings.updateNebbia(nebbia.copy(refog = (it * 2).roundToInt() / 2f))
                            }
                            LyricsDivider()
                            MonetSwitch("手指擦除", nebbia.fingerWipe) {
                                settings.updateNebbia(nebbia.copy(fingerWipe = it))
                            }
                        }
                        LyricsCardGroup("雨夜窗景") {
                            LyricsSlider("车速", "${"%.1fx".format(java.util.Locale.US, nebbia.busSpeed)}",
                                nebbia.busSpeed, 0.0f..2.5f) {
                                settings.updateNebbia(nebbia.copy(busSpeed = (it * 10).roundToInt() / 10f))
                            }
                            LyricsDivider()
                            LyricsSlider("霓虹亮度", "${(nebbia.neon * 100).roundToInt()}%",
                                nebbia.neon, 0.0f..2.0f) {
                                settings.updateNebbia(nebbia.copy(neon = (it * 10).roundToInt() / 10f))
                            }
                            LyricsDivider()
                            LyricsSlider("雨滴密度", "${(nebbia.rainHit * 100).roundToInt()}%",
                                nebbia.rainHit, 0.0f..2.5f) {
                                settings.updateNebbia(nebbia.copy(rainHit = (it * 10).roundToInt() / 10f))
                            }
                        }
                        LyricsFooterActions(
                            resetEnabled = true,
                            onReset = { settings.updateNebbia(settings.nebbiaDefaults) },
                            onDone = { open = false },
                        )
                    } else {
                        LyricsCardGroup("排版与频谱") {
                            LyricsSlider("歌词字号", "${(options.fontScale * 100).roundToInt()}%",
                                options.fontScale, .7f..1.5f) {
                                settings.update(options.copy(fontScale = (it * 20).roundToInt() / 20f))
                            }
                            LyricsDivider()
                            MonetSwitch("关键词着色", options.keywordColoring) {
                                settings.update(options.copy(keywordColoring = it))
                            }
                            LyricsDivider()
                            MonetSwitch("显示音频频谱", options.showSpectrum) {
                                settings.update(options.copy(showSpectrum = it))
                            }
                            AnimatedVisibility(
                                visible = options.showSpectrum,
                                enter = expandVertically(tween(120, easing = FastOutSlowInEasing)) + fadeIn(tween(100)),
                                exit = shrinkVertically(tween(100, easing = FastOutSlowInEasing)) + fadeOut(tween(80)),
                            ) {
                                Column {
                                    LyricsDivider()
                                    LyricsSegmentedRow("频谱样式", "柱状", "曲线", options.lineSpectrum) {
                                        settings.update(options.copy(lineSpectrum = it))
                                    }
                                }
                            }
                        }
                        LyricsCardGroup("宽屏肖像") {
                            MonetSwitch("显示肖像拖动柄", options.showHanger) {
                                settings.update(options.copy(showHanger = it))
                            }
                            LyricsDivider()
                            LyricsSegmentedRow("肖像比例", "方形", "长方形", !options.squarePortrait) {
                                settings.update(options.copy(squarePortrait = !it))
                            }
                            if (options.portraitPath.isNotEmpty()) {
                                LyricsDivider()
                                LyricsSegmentedRow("肖像来源", "封面", "自选", options.useCustom) {
                                    settings.update(options.copy(useCustom = it))
                                }
                            }
                            LyricsDivider()
                            Row(
                                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                LyricsPillButton(
                                    label = if (importing) "正在读取…" else "选择肖像图片",
                                    primary = false,
                                    enabled = !importing,
                                    modifier = Modifier.weight(1f),
                                    onClick = { picker.launch("image/*") },
                                )
                                if (options.portraitPath.isNotEmpty()) {
                                    LyricsPillButton(
                                        label = "清除图片",
                                        primary = false,
                                        enabled = !importing,
                                        onClick = { settings.update(options.copy(portraitPath = "", useCustom = false)) },
                                    )
                                }
                            }
                            error?.let {
                                Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp,
                                    modifier = Modifier.padding(bottom = 6.dp))
                            }
                        }
                        LyricsFooterActions(
                            resetEnabled = !importing,
                            onReset = { settings.update(settings.defaults) },
                            onDone = { open = false },
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun LyricsStylePicker(isNebbia: Boolean, onSelectNebbia: (Boolean) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("歌词样式", fontSize = 13.sp, fontWeight = FontWeight.Medium,
            color = LocalContentColor.current.copy(alpha = 0.72f))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            StylePreviewCard(
                title = "莫奈",
                subtitle = "Monet",
                selected = !isNebbia,
                nebbia = false,
                modifier = Modifier.weight(1f),
                onClick = { onSelectNebbia(false) },
            )
            StylePreviewCard(
                title = "雾笺",
                subtitle = "Nebbia",
                selected = isNebbia,
                nebbia = true,
                modifier = Modifier.weight(1f),
                onClick = { onSelectNebbia(true) },
            )
        }
    }
}

@Composable
private fun StylePreviewCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    nebbia: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val accent = MaterialTheme.colorScheme.primary
    val borderColor by animateColorAsState(
        if (selected) accent else LocalContentColor.current.copy(alpha = 0.14f),
        label = "styleBorder",
    )
    val scale by animateFloatAsState(
        if (selected) 1f else 0.97f,
        spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
        label = "styleScale",
    )
    val shape = RoundedCornerShape(16.dp)
    val bgBrush = if (nebbia) {
        Brush.linearGradient(listOf(Color(0xFF101829), Color(0xFF1E293B), Color(0xFF282436)))
    } else {
        Brush.linearGradient(listOf(Color(0xFFFBF9F5), Color(0xFFF1ECE2)))
    }
    val textPrimary = if (nebbia) Color(0xFFF4F6FA) else Color(0xFF1C1917)
    val textSecondary = if (nebbia) Color(0xFFA8B5CC) else Color(0xFF78716C)
    Box(
        modifier = modifier
            .height(66.dp)
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(shape)
            .background(bgBrush)
            .border(BorderStroke(if (selected) 2.dp else 1.dp, borderColor), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
    ) {
        Canvas(Modifier.matchParentSize()) {
            if (nebbia) {
                // Soft warm streetlight bokeh + diagonal raindrop hints on night glass.
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(Color(0x66FFB35C), Color.Transparent),
                        center = Offset(size.width * 0.84f, size.height * 0.30f),
                        radius = size.height * 0.72f,
                    ),
                    radius = size.height * 0.72f,
                    center = Offset(size.width * 0.84f, size.height * 0.30f),
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        listOf(Color(0x445FA8FF), Color.Transparent),
                        center = Offset(size.width * 0.72f, size.height * 0.78f),
                        radius = size.height * 0.55f,
                    ),
                    radius = size.height * 0.55f,
                    center = Offset(size.width * 0.72f, size.height * 0.78f),
                )
            } else {
                // Subtle editorial layout lines on warm paper.
                drawRoundRect(
                    color = Color(0x181C1917),
                    topLeft = Offset(size.width * 0.70f, size.height * 0.16f),
                    size = Size(size.width * 0.24f, size.height * 0.66f),
                    cornerRadius = CornerRadius(6.dp.toPx(), 6.dp.toPx()),
                )
            }
        }
        Column(Modifier.align(Alignment.CenterStart), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = textPrimary)
            Text(subtitle, fontSize = 11.sp, color = textSecondary)
        }
        if (selected) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .size(8.dp)
                    .clip(CircleShape)
                    .background(if (nebbia) Color(0xFFFFC078) else accent),
            )
        }
    }
}

@Composable
private fun LyricsCardGroup(title: String, content: @Composable ColumnScope.() -> Unit) {
    val ink = LocalContentColor.current
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            title,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            letterSpacing = 0.8.sp,
            color = ink.copy(alpha = 0.54f),
            modifier = Modifier.padding(start = 4.dp),
        )
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(ink.copy(alpha = 0.05f))
                .padding(horizontal = 14.dp, vertical = 4.dp),
            content = content,
        )
    }
}

@Composable
private fun LyricsDivider() {
    Box(Modifier.fillMaxWidth().height(0.5.dp).background(LocalContentColor.current.copy(alpha = 0.08f)))
}

@Composable
private fun LyricsSlider(
    label: String,
    valueText: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    change: (Float) -> Unit,
) {
    val ink = LocalContentColor.current
    val accent = MaterialTheme.colorScheme.primary
    val span = (range.endInclusive - range.start).coerceAtLeast(1e-4f)
    val fraction = ((value - range.start) / span).coerceIn(0f, 1f)
    var dragging by remember { mutableStateOf(false) }
    val currentChange by rememberUpdatedState(change)
    val thumbScale by animateFloatAsState(
        targetValue = if (dragging) 1.18f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
        label = "lyricsSliderThumb",
    )
    fun updateFromX(x: Float, width: Float, pad: Float) {
        val usable = (width - pad * 2f).coerceAtLeast(1f)
        val raw = ((x - pad) / usable).coerceIn(0f, 1f)
        currentChange(range.start + raw * span)
    }
    Column(Modifier.fillMaxWidth().padding(top = 10.dp, bottom = 6.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium)
            Text(valueText, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = accent)
        }
        Box(
            Modifier
                .fillMaxWidth()
                .height(32.dp)
                .pointerInput(range) {
                    detectTapGestures { offset -> updateFromX(offset.x, size.width.toFloat(), 10.dp.toPx()) }
                }
                .pointerInput(range) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            dragging = true
                            updateFromX(offset.x, size.width.toFloat(), 10.dp.toPx())
                        },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                        onHorizontalDrag = { pointer, _ ->
                            pointer.consume()
                            updateFromX(pointer.position.x, size.width.toFloat(), 10.dp.toPx())
                        },
                    )
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val pad = 10.dp.toPx()
                val cy = size.height / 2f
                val trackW = (size.width - pad * 2f).coerceAtLeast(1f)
                val thumbX = pad + trackW * fraction
                val trackH = 5.5.dp.toPx()
                drawLine(ink.copy(alpha = 0.14f), Offset(pad, cy), Offset(pad + trackW, cy), trackH, StrokeCap.Round)
                drawLine(accent.copy(alpha = 0.88f), Offset(pad, cy), Offset(thumbX, cy), trackH, StrokeCap.Round)
                val r = 8.5.dp.toPx() * thumbScale
                drawCircle(Color.Black.copy(alpha = 0.16f), r + 1.2.dp.toPx(), Offset(thumbX, cy + 1.dp.toPx()))
                drawCircle(Color.White, r, Offset(thumbX, cy))
                drawCircle(accent, r * 0.44f, Offset(thumbX, cy))
            }
        }
    }
}

@Composable
private fun MonetSwitch(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .toggleable(checked, role = Role.Switch, onValueChange = change)
            .padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun LyricsSegmentedRow(label: String, first: String, second: String, secondSelected: Boolean, change: (Boolean) -> Unit) {
    val ink = LocalContentColor.current
    val accent = MaterialTheme.colorScheme.primary
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, fontSize = 14.sp, fontWeight = FontWeight.Medium)
        Row(
            Modifier
                .clip(RoundedCornerShape(12.dp))
                .background(ink.copy(alpha = 0.08f))
                .padding(3.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            listOf(first to false, second to true).forEach { (text, isSecond) ->
                val active = secondSelected == isSecond
                val bg by animateColorAsState(
                    if (active) accent else Color.Transparent,
                    tween(140, easing = FastOutSlowInEasing),
                    label = "segBg",
                )
                val fg by animateColorAsState(
                    if (active) MaterialTheme.colorScheme.onPrimary else ink.copy(alpha = 0.72f),
                    tween(140, easing = FastOutSlowInEasing),
                    label = "segFg",
                )
                val src = remember(text) { MutableInteractionSource() }
                Box(
                    Modifier
                        .clip(RoundedCornerShape(9.dp))
                        .background(bg)
                        .clickable(interactionSource = src, indication = null) { change(isSecond) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(text, fontSize = 12.sp, fontWeight = if (active) FontWeight.SemiBold else FontWeight.Medium, color = fg)
                }
            }
        }
    }
}

@Composable
private fun LyricsFooterActions(resetEnabled: Boolean, onReset: () -> Unit, onDone: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        LyricsPillButton("恢复默认", primary = false, enabled = resetEnabled, modifier = Modifier.weight(1f), onClick = onReset)
        LyricsPillButton("完成", primary = true, enabled = true, modifier = Modifier.weight(1f), onClick = onDone)
    }
}

@Composable
private fun LyricsPillButton(
    label: String,
    primary: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val ink = LocalContentColor.current
    val bg = if (primary) MaterialTheme.colorScheme.primary else ink.copy(alpha = 0.08f)
    val fg = if (primary) MaterialTheme.colorScheme.onPrimary else ink.copy(alpha = 0.85f)
    Box(
        modifier = modifier
            .height(40.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(if (enabled) bg else bg.copy(alpha = 0.4f))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = if (enabled) fg else fg.copy(alpha = 0.45f))
    }
}
