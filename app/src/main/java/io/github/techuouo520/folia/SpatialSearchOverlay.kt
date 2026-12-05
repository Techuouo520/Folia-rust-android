// Frosted search sheet for jumping to a spatial card or playing online search results.
package io.github.techuouo520.folia

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.techuouo520.folia.bridge.FoliaBridge
import io.github.techuouo520.folia.bridge.LibraryTrack
import io.github.techuouo520.folia.bridge.SearchSnapshot
import io.github.techuouo520.folia.spatial.SpatialItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private enum class SearchScope { CURRENT, ONLINE }

private data class IndexedSpatialItem(val index: Int, val item: SpatialItem)

/** One continuous frosted glass surface: rests as the top-center home search pill and morphs open/closed via CornerMotion. */
@Composable
internal fun SpatialSearchBubble(
    open: Boolean,
    showRestingPill: Boolean,
    bridge: FoliaBridge,
    items: List<SpatialItem>,
    playingKey: String?,
    scopeTitle: String,
    dark: Boolean,
    backdrop: FrostBackdrop,
    onOpenHome: () -> Unit,
    onDismiss: () -> Unit,
    onProgress: (Float) -> Unit = {},
    onJumpToIndex: (Int) -> Unit,
    onActivateItem: (SpatialItem) -> Unit,
    onPlayOnline: (List<LibraryTrack>, Int) -> Unit,
) {
    // Reuse the exact Rust MotionKernel.bubble physics (DropSway, stretch, bounce, blur) as Settings.
    val motion = remember {
        CornerMotion(bottomOrigin = false, initiallyOpen = false, anchorShare = 0.5f).apply {
            dockBounds(CornerRect(CORNER_BUTTON_RADIUS - 76f, 0f, CORNER_BUTTON_RADIUS + 76f, 40f))
        }
    }
    var frame by remember { mutableIntStateOf(0) }
    var active by remember { mutableStateOf(open) }
    val latestOnProgress = rememberUpdatedState(onProgress)
    LaunchedEffect(open) {
        if (open) active = true
        var last = withFrameNanos { it }
        do {
            val moving = withFrameNanos { now ->
                val dt = ((now - last) / 1e9f).coerceIn(0f, 0.05f)
                last = now
                val running = motion.step(open, dt, false)
                frame++
                latestOnProgress.value(motion.progress)
                running
            }
        } while (moving)
        frame++
        latestOnProgress.value(motion.progress)
        if (!open) active = false
    }
    DisposableEffect(Unit) { onDispose { latestOnProgress.value(0f) } }
    if (!showRestingPill && !active && !open) return
    val colors = MaterialTheme.colorScheme
    val keyboard = LocalSoftwareKeyboardController.current
    var query by remember { mutableStateOf("") }
    var scope by remember { mutableStateOf(SearchScope.CURRENT) }
    var onlineSnapshot by remember { mutableStateOf(SearchSnapshot(false, "", "", emptyList(), false, 0)) }
    val trimmed = query.trim()

    if (open) BackHandler { keyboard?.hide(); onDismiss() }
    LaunchedEffect(open) {
        if (open) {
            query = ""
            scope = SearchScope.CURRENT
        } else {
            keyboard?.hide()
        }
    }

    LaunchedEffect(open, scope, trimmed) {
        if (!open || scope != SearchScope.ONLINE || trimmed.isEmpty()) return@LaunchedEffect
        delay(320)
        withContext(Dispatchers.IO) { bridge.beginSearch(trimmed, 0) }
        while (isActive) {
            onlineSnapshot = withContext(Dispatchers.IO) { bridge.searchSnapshot() }
            if (!onlineSnapshot.loading) break
            delay(180)
        }
    }

    val matched = remember(items, trimmed) {
        if (trimmed.isEmpty()) {
            items.take(40).mapIndexed { index, item -> IndexedSpatialItem(index, item) }
        } else {
            items.mapIndexedNotNull { index, item ->
                if (item.name.contains(trimmed, ignoreCase = true) ||
                    item.singer.contains(trimmed, ignoreCase = true)
                ) IndexedSpatialItem(index, item) else null
            }
        }
    }

    frame
    val p = motion.progress
    val morphing = active || open || p > 0.001f
    BoxWithConstraints(
        Modifier.fillMaxSize()
            .then(
                if (morphing) {
                    Modifier.background(Color.Black.copy(alpha = 0.18f * p))
                        .then(if (open) Modifier.pointerInput(Unit) { detectTapGestures { keyboard?.hide(); onDismiss() } } else Modifier)
                } else Modifier
            )
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
            .imePadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        val targetW = (maxWidth.value - 20f).coerceIn(152f, 440f)
        val targetH = (maxHeight.value - 20f).coerceIn(220f, 420f)
        motion.bounds(targetW, targetH, right = false, liveHeight = true)
        val r = motion.rect()
        val radius = motion.radius()
        val bubbleAlpha = if (showRestingPill || open) 1f else (p * 6f).coerceIn(0f, 1f)
        val iconFade = if (showRestingPill) motion.iconAlpha() else 0f
        val iconScale = motion.iconScale()
        val contentPose = motion.content(targetW * 0.5f, targetH * 0.5f)
        val showBody = active || open

        Box(
            Modifier.padding(top = 9.dp)
                .requiredWidth(targetW.dp)
                .requiredHeight(if (morphing) targetH.dp else 40.dp)
                .graphicsLayer {
                    val blurPx = (motion.blur * 16.dp.toPx()).coerceAtLeast(0f)
                    val q = if (blurPx < 0.75f) 0f else (blurPx * 2f).roundToInt() * 0.5f
                    renderEffect = if (Build.VERSION.SDK_INT >= 31 && q > 0f) BlurEffect(q, q, TileMode.Decal) else null
                    alpha = bubbleAlpha
                },
        ) {
            Box(
                Modifier.offset(r.left.dp, r.top.dp)
                    .size(r.width.coerceAtLeast(1f).dp, r.height.coerceAtLeast(1f).dp)
                    .clip(RoundedCornerShape(radius.dp))
                    .frostedBackdrop(backdrop, dark)
                    .then(
                        if (!open && showRestingPill) {
                            // Intercept in Initial pass so fading-out BasicTextField/list never swallows a mid-collapse tap.
                            Modifier.pointerInput(onOpenHome) {
                                awaitEachGesture {
                                    awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial).consume()
                                    onOpenHome()
                                }
                            }
                        } else {
                            Modifier.pointerInput(Unit) { detectTapGestures { } }
                        }
                    ),
            ) {
                if (iconFade > 0.01f) {
                    Row(
                        Modifier.fillMaxSize()
                            .graphicsLayer {
                                alpha = iconFade
                                scaleX = iconScale
                                scaleY = iconScale
                            }
                            .padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.Center,
                    ) {
                        SearchGlyph(colors.onSurfaceVariant, Modifier.size(15.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            "搜索歌曲或歌单",
                            color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 1,
                        )
                    }
                }
                if (showBody) {
                    Column(
                        Modifier.requiredWidth(targetW.dp)
                            .requiredHeight(targetH.dp)
                            .graphicsLayer {
                                translationX = contentPose.x.dp.toPx() - r.left.dp.toPx()
                                translationY = contentPose.y.dp.toPx() - r.top.dp.toPx()
                                scaleX = contentPose.scale
                                scaleY = contentPose.scale
                                alpha = contentPose.alpha
                            }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    Modifier.weight(1f)
                        .height(42.dp)
                        .clip(CircleShape)
                        .background(colors.onSurface.copy(alpha = 0.08f))
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SearchGlyph(colors.onSurfaceVariant, Modifier.size(16.dp))
                    Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
                        if (query.isEmpty()) {
                            Text(
                                if (scope == SearchScope.CURRENT) "在「$scopeTitle」中搜索定位" else "全网搜索歌曲或歌手",
                                color = colors.onSurfaceVariant.copy(alpha = 0.72f),
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        BasicTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodyMedium.copy(color = colors.onSurface),
                            cursorBrush = SolidColor(colors.primary),
                            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                            keyboardActions = KeyboardActions(onSearch = {
                                if (scope == SearchScope.CURRENT && matched.isNotEmpty()) {
                                    keyboard?.hide()
                                    onDismiss()
                                    onJumpToIndex(matched.first().index)
                                } else {
                                    keyboard?.hide()
                                }
                            }),
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    if (query.isNotEmpty()) {
                        Box(
                            Modifier.size(24.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.Button, onClickLabel = "清空") { query = "" },
                            contentAlignment = Alignment.Center,
                        ) {
                            CloseGlyph(colors.onSurfaceVariant, Modifier.size(12.dp))
                        }
                    }
                }
                Box(
                    Modifier.height(36.dp)
                        .clip(CircleShape)
                        .clickable(role = Role.Button) { keyboard?.hide(); onDismiss() }
                        .padding(horizontal = 10.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("取消", color = colors.primary, style = MaterialTheme.typography.labelLarge)
                }
            }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ScopeChip(
                    label = "$scopeTitle (${items.size})",
                    selected = scope == SearchScope.CURRENT,
                    onClick = { scope = SearchScope.CURRENT },
                )
                ScopeChip(
                    label = "全网搜索",
                    selected = scope == SearchScope.ONLINE,
                    onClick = { scope = SearchScope.ONLINE },
                )
            }

            if (scope == SearchScope.CURRENT) {
                if (matched.isEmpty()) {
                    Text(
                        "当前列表未找到「$trimmed」",
                        color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 12.dp, horizontal = 4.dp),
                    )
                } else {
                    LazyColumn(
                        Modifier.fillMaxWidth().heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        items(matched, key = { it.item.key }) { hit ->
                            val isPlaying = hit.item.key == playingKey
                            Row(
                                Modifier.fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(if (isPlaying) colors.primary.copy(alpha = 0.12f) else Color.Transparent)
                                    .clickable {
                                        keyboard?.hide()
                                        onDismiss()
                                        onJumpToIndex(hit.index)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        hit.item.name,
                                        color = if (isPlaying) colors.primary else colors.onSurface,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontWeight = if (isPlaying) FontWeight.SemiBold else FontWeight.Medium,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    if (hit.item.singer.isNotBlank()) {
                                        Text(
                                            hit.item.singer,
                                            color = colors.onSurfaceVariant,
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                Box(
                                    Modifier.size(32.dp)
                                        .clip(CircleShape)
                                        .background(colors.onSurface.copy(alpha = 0.08f))
                                        .clickable(
                                            role = Role.Button,
                                            onClickLabel = if (hit.item.collection) "打开" else "播放",
                                        ) {
                                            keyboard?.hide()
                                            onDismiss()
                                            if (!hit.item.collection) onJumpToIndex(hit.index)
                                            onActivateItem(hit.item)
                                        },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (hit.item.collection) ChevronRightGlyph(colors.onSurface, Modifier.size(14.dp))
                                    else PlayTriangleGlyph(colors.onSurface, Modifier.size(13.dp))
                                }
                            }
                        }
                    }
                }
            } else {
                if (trimmed.isEmpty()) {
                    Text(
                        "输入关键词搜索全网歌曲",
                        color = colors.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(vertical = 12.dp, horizontal = 4.dp),
                    )
                } else {
                    if (onlineSnapshot.loading) {
                        LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape))
                    }
                    if (onlineSnapshot.error.isNotEmpty()) {
                        Text(onlineSnapshot.error, color = colors.error, style = MaterialTheme.typography.bodySmall)
                    } else if (!onlineSnapshot.loading && onlineSnapshot.tracks.isEmpty()) {
                        Text(
                            "未找到相关歌曲",
                            color = colors.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(vertical = 12.dp, horizontal = 4.dp),
                        )
                    } else {
                        LazyColumn(
                            Modifier.fillMaxWidth().heightIn(max = 320.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            itemsIndexed(onlineSnapshot.tracks, key = { idx, t -> "${t.provider}:${t.onlineId}:${t.id}:$idx" }) { index, track ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .clickable {
                                            keyboard?.hide()
                                            onDismiss()
                                            onPlayOnline(onlineSnapshot.tracks, index)
                                        }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            track.title,
                                            color = colors.onSurface,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            track.artist.ifBlank { bridge.t("player.unknownArtist") },
                                            color = colors.onSurfaceVariant,
                                            style = MaterialTheme.typography.bodySmall,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (track.provider.isNotBlank() && track.onlineId.isNotBlank()) {
                                        val ctx = androidx.compose.ui.platform.LocalContext.current
                                        Box(
                                            Modifier.size(28.dp)
                                                .clip(CircleShape)
                                                .clickable(role = Role.Button, onClickLabel = "下载") {
                                                    requestOnlineTrackDownload(ctx, bridge, track)
                                                },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            androidx.compose.foundation.Canvas(Modifier.size(13.dp)) {
                                                val ink = colors.onSurfaceVariant.copy(alpha = 0.80f)
                                                val stroke = 1.6.dp.toPx()
                                                val cx = size.width * 0.5f
                                                drawLine(ink, Offset(cx, size.height * 0.12f), Offset(cx, size.height * 0.68f), stroke, StrokeCap.Round)
                                                drawLine(ink, Offset(cx - size.width * 0.24f, size.height * 0.46f), Offset(cx, size.height * 0.70f), stroke, StrokeCap.Round)
                                                drawLine(ink, Offset(cx + size.width * 0.24f, size.height * 0.46f), Offset(cx, size.height * 0.70f), stroke, StrokeCap.Round)
                                                drawLine(ink, Offset(size.width * 0.16f, size.height * 0.88f), Offset(size.width * 0.84f, size.height * 0.88f), stroke, StrokeCap.Round)
                                            }
                                        }
                                    }
                                    PlayTriangleGlyph(colors.onSurfaceVariant, Modifier.size(13.dp))
                                }
                            }
                        }
                    }
                }
            }
            }
            }
            }
        }
    }
}

@Composable
private fun ScopeChip(label: String, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier.clip(CircleShape)
            .background(if (selected) colors.primaryContainer else colors.onSurface.copy(alpha = 0.06f))
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        Text(
            label,
            color = if (selected) colors.onPrimaryContainer else colors.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            maxLines = 1,
        )
    }
}

@Composable
internal fun SearchGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val stroke = Stroke(width = size.minDimension * 0.13f, cap = StrokeCap.Round)
        val r = size.minDimension * 0.34f
        val c = Offset(size.width * 0.43f, size.height * 0.43f)
        drawCircle(color, r, c, style = stroke)
        drawLine(
            color,
            Offset(c.x + r * 0.72f, c.y + r * 0.72f),
            Offset(size.width * 0.88f, size.height * 0.88f),
            strokeWidth = stroke.width,
            cap = StrokeCap.Round,
        )
    }
}

@Composable
internal fun CloseGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.minDimension * 0.15f
        val p = size.minDimension * 0.18f
        drawLine(color, Offset(p, p), Offset(size.width - p, size.height - p), w, StrokeCap.Round)
        drawLine(color, Offset(size.width - p, p), Offset(p, size.height - p), w, StrokeCap.Round)
    }
}

@Composable
private fun PlayTriangleGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val path = androidx.compose.ui.graphics.Path().apply {
            moveTo(size.width * 0.24f, size.height * 0.14f)
            lineTo(size.width * 0.86f, size.height * 0.50f)
            lineTo(size.width * 0.24f, size.height * 0.86f)
            close()
        }
        drawPath(path, color)
    }
}

@Composable
private fun ChevronRightGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.minDimension * 0.15f
        drawLine(color, Offset(size.width * 0.36f, size.height * 0.22f), Offset(size.width * 0.68f, size.height * 0.50f), w, StrokeCap.Round)
        drawLine(color, Offset(size.width * 0.68f, size.height * 0.50f), Offset(size.width * 0.36f, size.height * 0.78f), w, StrokeCap.Round)
    }
}
