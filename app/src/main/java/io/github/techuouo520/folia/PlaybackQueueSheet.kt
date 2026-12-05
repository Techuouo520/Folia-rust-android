// Frosted playback queue sheet anchored directly above the expanded MusicBar.
package io.github.techuouo520.folia

import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import io.github.techuouo520.folia.bridge.FoliaBridge
import io.github.techuouo520.folia.bridge.LibraryTrack
import io.github.techuouo520.folia.bridge.PlaybackSnapshot
import io.github.techuouo520.folia.bridge.RepeatMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

/** Frosted queue sheet growing upward from the expanded MusicBar. */
@Composable
internal fun PlaybackQueueOverlay(
    open: Boolean,
    bridge: FoliaBridge,
    playback: PlaybackSnapshot,
    frost: FrostBackdrop,
    leftDp: Float,
    bottomDp: Float,
    widthDp: Float,
    maxHeightDp: Float,
    onDismiss: () -> Unit,
    onPlayIndex: (Int) -> Unit,
    onRemoveIndex: (Int) -> Unit,
    onCycleRepeat: () -> Unit,
) {
    // Reuse the exact Rust MotionKernel.bubble physics (DropSway, stretch, bounce, blur) as MusicBar/Settings.
    val motion = remember { CornerMotion(bottomOrigin = true, initiallyOpen = false, anchorShare = 0.5f) }
    var frame by remember { mutableIntStateOf(0) }
    var visible by remember { mutableStateOf(open) }
    LaunchedEffect(open) {
        if (open) visible = true
        var last = withFrameNanos { it }
        do {
            val moving = withFrameNanos { now ->
                val dt = ((now - last) / 1e9f).coerceIn(0f, 0.05f)
                last = now
                val active = motion.step(open, dt, false)
                frame++
                active
            }
        } while (moving)
        frame++
        if (!open) visible = false
    }
    if (!visible && !open) return
    val dark = LocalFoliaDark.current
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    val tracks by produceState<List<LibraryTrack>>(emptyList(), open, bridge, playback.queueGeneration, playback.queueLength) {
        if (!open) return@produceState
        value = withContext(Dispatchers.IO) { runCatching { bridge.queue() }.getOrDefault(emptyList()) }
    }

    LaunchedEffect(open, tracks.size) {
        if (open && playback.queueIndex in tracks.indices) {
            listState.scrollToItem((playback.queueIndex - 2).coerceAtLeast(0))
        }
    }

    if (open) BackHandler { onDismiss() }

    frame
    val p = motion.progress
    val sheetHeight = maxHeightDp.coerceIn(180f, 380f)
    motion.bounds(widthDp, sheetHeight, right = false, liveHeight = true)
    val r = motion.rect()
    val radius = motion.radius()
    val bubbleAlpha = if (open) 1f else (p * 5f).coerceIn(0f, 1f)
    val contentPose = motion.content(widthDp * 0.5f, sheetHeight * 0.5f)

    Box(Modifier.fillMaxSize()) {
        Box(
            Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = 0.18f * p))
                .then(if (open) Modifier.pointerInput(Unit) { detectTapGestures { onDismiss() } } else Modifier),
        )
        Box(
            Modifier.absoluteOffset {
                IntOffset(leftDp.dp.roundToPx(), (bottomDp - sheetHeight).dp.roundToPx())
            }.requiredWidth(widthDp.dp).requiredHeight(sheetHeight.dp)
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
                    .frostedBackdrop(frost, dark)
                    .pointerInput(Unit) { detectTapGestures { } },
            ) {
                Column(
                    Modifier.requiredWidth(widthDp.dp)
                        .requiredHeight(sheetHeight.dp)
                        .graphicsLayer {
                            translationX = contentPose.x.dp.toPx() - r.left.dp.toPx()
                            translationY = contentPose.y.dp.toPx() - r.top.dp.toPx()
                            scaleX = contentPose.scale
                            scaleY = contentPose.scale
                            alpha = contentPose.alpha
                        }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "播放队列 · ${tracks.size}",
                            color = colors.onSurface,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                            maxLines = 1,
                        )
                        RepeatModePill(
                            mode = playback.repeatMode,
                            onClick = onCycleRepeat,
                        )
                        if (playback.queueIndex in tracks.indices) {
                            Box(
                                Modifier.clip(CircleShape)
                                    .background(colors.onSurface.copy(alpha = 0.08f))
                                    .clickable(role = Role.Button, onClickLabel = "定位当前") {
                                        scope.launch {
                                            listState.animateScrollToItem((playback.queueIndex - 1).coerceAtLeast(0))
                                        }
                                    }
                                    .padding(horizontal = 10.dp, vertical = 5.dp),
                            ) {
                                Text(
                                    "定位",
                                    color = colors.primary,
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }
                        Box(
                            Modifier.size(28.dp)
                                .clip(CircleShape)
                                .clickable(role = Role.Button, onClickLabel = "关闭队列", onClick = onDismiss),
                            contentAlignment = Alignment.Center,
                        ) {
                            CloseGlyph(colors.onSurfaceVariant, Modifier.size(12.dp))
                        }
                    }

                    if (tracks.isEmpty()) {
                        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text("播放队列为空", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium)
                        }
                    } else {
                        LazyColumn(
                            state = listState,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            itemsIndexed(tracks, key = { idx, t -> "${t.provider}:${t.onlineId}:${t.id}:$idx" }) { index, track ->
                                val current = index == playback.queueIndex
                                Row(
                                    Modifier.fillMaxWidth()
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(if (current) colors.primary.copy(alpha = 0.14f) else Color.Transparent)
                                        .clickable { onPlayIndex(index) }
                                        .padding(horizontal = 10.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                ) {
                                    Box(Modifier.width(22.dp), contentAlignment = Alignment.Center) {
                                        if (current) {
                                            Box(Modifier.size(8.dp).clip(CircleShape).background(colors.primary))
                                        } else {
                                            Text(
                                                "${index + 1}",
                                                color = colors.onSurfaceVariant.copy(alpha = 0.7f),
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                        }
                                    }
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            track.title,
                                            color = if (current) colors.primary else colors.onSurface,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        if (track.artist.isNotBlank()) {
                                            Text(
                                                track.artist,
                                                color = colors.onSurfaceVariant,
                                                style = MaterialTheme.typography.bodySmall,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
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
                                                val ink = colors.onSurfaceVariant.copy(alpha = 0.78f)
                                                val stroke = 1.6.dp.toPx()
                                                val cx = size.width * 0.5f
                                                drawLine(ink, Offset(cx, size.height * 0.12f), Offset(cx, size.height * 0.68f), stroke, StrokeCap.Round)
                                                drawLine(ink, Offset(cx - size.width * 0.24f, size.height * 0.46f), Offset(cx, size.height * 0.70f), stroke, StrokeCap.Round)
                                                drawLine(ink, Offset(cx + size.width * 0.24f, size.height * 0.46f), Offset(cx, size.height * 0.70f), stroke, StrokeCap.Round)
                                                drawLine(ink, Offset(size.width * 0.16f, size.height * 0.88f), Offset(size.width * 0.84f, size.height * 0.88f), stroke, StrokeCap.Round)
                                            }
                                        }
                                    }
                                    Box(
                                        Modifier.size(28.dp)
                                            .clip(CircleShape)
                                            .clickable(role = Role.Button, onClickLabel = "移除") { onRemoveIndex(index) },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        CloseGlyph(colors.onSurfaceVariant.copy(alpha = 0.75f), Modifier.size(11.dp))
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

// Animated pill for cycling Off / All / One / Shuffle playback modes with zero-latency optimistic UI.
@Composable
internal fun RepeatModePill(
    mode: RepeatMode,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var displayMode by remember { mutableStateOf(mode) }
    var optimisticAt by remember { mutableLongStateOf(0L) }
    LaunchedEffect(mode) {
        val elapsed = android.os.SystemClock.uptimeMillis() - optimisticAt
        if (elapsed > 450L || mode == displayMode) {
            displayMode = mode
        }
    }
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (pressed) 0.93f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 620f),
        label = "repeatPressScale",
    )
    val highlighted = displayMode != RepeatMode.OFF
    val bgColor by animateColorAsState(
        targetValue = if (highlighted) colors.primary.copy(alpha = 0.14f) else colors.onSurface.copy(alpha = 0.08f),
        animationSpec = tween(200),
        label = "repeatBg",
    )
    val textColor by animateColorAsState(
        targetValue = if (highlighted) colors.primary else colors.onSurfaceVariant,
        animationSpec = tween(200),
        label = "repeatText",
    )
    Box(
        modifier
            .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
            .clip(CircleShape)
            .background(bgColor)
            .clickable(
                interactionSource = interaction,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClickLabel = "切换播放模式",
            ) {
                optimisticAt = android.os.SystemClock.uptimeMillis()
                displayMode = when (displayMode) {
                    RepeatMode.OFF -> RepeatMode.ALL
                    RepeatMode.ALL -> RepeatMode.ONE
                    RepeatMode.ONE -> RepeatMode.SHUFFLE
                    RepeatMode.SHUFFLE -> RepeatMode.OFF
                }
                onClick()
            }
            .padding(horizontal = 11.dp, vertical = 5.dp),
        contentAlignment = Alignment.Center,
    ) {
        AnimatedContent(
            targetState = displayMode,
            contentAlignment = Alignment.Center,
            transitionSpec = {
                (slideInVertically(tween(180)) { it / 2 } + fadeIn(tween(180)))
                    .togetherWith(slideOutVertically(tween(140)) { -it / 2 } + fadeOut(tween(140)))
                    .using(
                        SizeTransform(clip = true) { _, _ ->
                            spring(dampingRatio = 0.84f, stiffness = 460f)
                        },
                    )
            },
            label = "repeatLabel",
        ) { target ->
            val label = when (target) {
                RepeatMode.OFF -> "顺序"
                RepeatMode.ALL -> "列表循环"
                RepeatMode.ONE -> "单曲循环"
                RepeatMode.SHUFFLE -> "随机播放"
            }
            Text(
                label,
                color = textColor,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = if (target != RepeatMode.OFF) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                softWrap = false,
            )
        }
    }
}

@Composable
internal fun QueueGlyph(color: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.minDimension * 0.12f
        val x0 = size.width * 0.16f
        val x1 = size.width * 0.84f
        drawLine(color, Offset(x0, size.height * 0.28f), Offset(x1, size.height * 0.28f), w, StrokeCap.Round)
        drawLine(color, Offset(x0, size.height * 0.52f), Offset(x1, size.height * 0.52f), w, StrokeCap.Round)
        drawLine(color, Offset(x0, size.height * 0.76f), Offset(size.width * 0.62f, size.height * 0.76f), w, StrokeCap.Round)
    }
}
