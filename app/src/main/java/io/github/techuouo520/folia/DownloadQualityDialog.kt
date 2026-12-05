// Animated frosted dialog for choosing online track download quality and managing remembered defaults.
package io.github.techuouo520.folia

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import io.github.techuouo520.folia.bridge.FoliaBridge
import io.github.techuouo520.folia.bridge.LibraryTrack
import io.github.techuouo520.folia.spatial.sceneInk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal object DownloadPreferences {
    private const val PREFS = "folia_downloads"
    private const val KEY_DEFAULT_QUALITY = "default_quality"

    val qualityOptions = listOf(
        "standard" to "标准 128k",
        "high" to "高品质 320k",
        "lossless" to "无损 FLAC",
        "hires" to "Hi-Res",
    )

    val settingsQualityOptions = listOf("" to "每次询问") + qualityOptions

    fun defaultQuality(context: Context): String {
        return context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY_DEFAULT_QUALITY, "")
            .orEmpty()
    }

    fun setDefaultQuality(context: Context, quality: String) {
        context.applicationContext
            .getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_DEFAULT_QUALITY, quality)
            .apply()
    }

    fun qualityLabel(id: String): String = qualityOptions.firstOrNull { it.first == id }?.second ?: "高品质 320k"
}

internal fun requestOnlineTrackDownload(
    context: Context,
    bridge: FoliaBridge,
    track: LibraryTrack,
) {
    if (track.provider.isBlank() || track.onlineId.isBlank()) return
    val app = FoliaApp.from(context)
    val remembered = DownloadPreferences.defaultQuality(context)
    if (remembered.isNotBlank()) {
        app.downloadVersion++
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            val result = runCatching { bridge.downloadOnlineTrack(track, remembered) }
            withContext(Dispatchers.Main) {
                app.downloadVersion++
                result.onSuccess {
                    Toast.makeText(
                        context.applicationContext,
                        "已加入下载：${track.title}（${DownloadPreferences.qualityLabel(remembered)}）",
                        Toast.LENGTH_SHORT,
                    ).show()
                }.onFailure { err ->
                    Toast.makeText(
                        context.applicationContext,
                        "下载失败：${err.message ?: "请稍后重试"}",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    } else {
        app.downloadingTrack = track
    }
}

@Composable
internal fun DownloadQualityDialog(
    track: LibraryTrack?,
    bridge: FoliaBridge,
    frost: FrostBackdrop?,
    dark: Boolean,
    onDismiss: () -> Unit,
    onStarted: () -> Unit,
) {
    var retained by remember { mutableStateOf(track) }
    if (track != null) retained = track
    val visible = track != null
    val activeTrack = retained ?: return

    val context = LocalContext.current
    val ink = sceneInk(dark)
    val accent = MaterialTheme.colorScheme.primary
    val scope = rememberCoroutineScope()

    val initialQuality = remember(activeTrack.onlineId) {
        val current = runCatching { bridge.audioQuality() }.getOrDefault("high")
        if (DownloadPreferences.qualityOptions.any { it.first == current }) current else "high"
    }
    var selected by remember(activeTrack.onlineId) { mutableStateOf(initialQuality) }
    var rememberDefault by remember(activeTrack.onlineId) { mutableStateOf(false) }
    var submitting by remember(activeTrack.onlineId) { mutableStateOf(false) }
    var error by remember(activeTrack.onlineId) { mutableStateOf<String?>(null) }

    BackHandler(enabled = visible && !submitting, onBack = onDismiss)

    Box(Modifier.fillMaxSize().zIndex(6f)) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(170)),
            exit = fadeOut(tween(150)),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = if (dark) 0.50f else 0.28f))
                    .pointerInput(submitting) {
                        detectTapGestures { if (!submitting) onDismiss() }
                    },
            )
        }
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(160)) + scaleIn(spring(dampingRatio = 0.86f, stiffness = 460f), initialScale = 0.92f),
            exit = fadeOut(tween(130)) + scaleOut(tween(130), targetScale = 0.94f),
            modifier = Modifier.align(Alignment.Center),
        ) {
            val shape = RoundedCornerShape(24.dp)
            val cardSurface = if (dark) Color(0xEB1A1C22) else Color(0xF5FFFFFF)
            val cardBorder = if (dark) Color(0x2BFFFFFF) else Color(0x16000000)
            val rowBg = if (dark) Color(0x14FFFFFF) else Color(0x0B000000)

            Column(
                Modifier
                    .padding(horizontal = 24.dp)
                    .widthIn(max = 360.dp)
                    .fillMaxWidth()
                    .clip(shape)
                    .background(cardSurface, shape)
                    .border(0.75.dp, cardBorder, shape)
                    .pointerInput(Unit) { detectTapGestures { } }
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    WindowText("下载歌曲", ink, 17, FontWeight.SemiBold, lineHeight = 22)
                    val sub = if (activeTrack.artist.isNotBlank()) "${activeTrack.title} · ${activeTrack.artist}" else activeTrack.title
                    WindowText(sub, ink.copy(alpha = 0.62f), 13, FontWeight.Normal, lineHeight = 18, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }

                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    DownloadPreferences.qualityOptions.forEach { (id, label) ->
                        val active = selected == id
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (active) accent.copy(alpha = if (dark) 0.22f else 0.13f) else rowBg)
                                .border(
                                    width = if (active) 1.dp else 0.dp,
                                    color = if (active) accent.copy(alpha = 0.55f) else Color.Transparent,
                                    shape = RoundedCornerShape(14.dp),
                                )
                                .clickable(enabled = !submitting, role = Role.RadioButton) { selected = id }
                                .padding(horizontal = 14.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            WindowText(label, if (active) accent else ink, 14, if (active) FontWeight.SemiBold else FontWeight.Medium)
                            Box(
                                Modifier
                                    .size(16.dp)
                                    .clip(CircleShape)
                                    .border(1.5.dp, if (active) accent else ink.copy(alpha = 0.30f), CircleShape),
                                contentAlignment = Alignment.Center,
                            ) {
                                if (active) {
                                    Box(Modifier.size(8.dp).clip(CircleShape).background(accent))
                                }
                            }
                        }
                    }
                }

                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .clickable(enabled = !submitting, role = Role.Checkbox) { rememberDefault = !rememberDefault }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    WindowText("记住为默认下载音质", ink.copy(alpha = 0.76f), 13, FontWeight.Normal)
                    WindowText(if (rememberDefault) "已开启" else "仅本次", if (rememberDefault) accent else ink.copy(alpha = 0.45f), 12, FontWeight.Medium)
                }

                if (error != null) {
                    WindowText(error.orEmpty(), Color(0xFFEF4444), 12, FontWeight.Normal, lineHeight = 16)
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(42.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(rowBg)
                            .clickable(enabled = !submitting, role = Role.Button, onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        WindowText("取消", ink.copy(alpha = 0.78f), 14, FontWeight.Medium)
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .height(42.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(accent)
                            .clickable(enabled = !submitting, role = Role.Button) {
                                submitting = true
                                error = null
                                if (rememberDefault) {
                                    DownloadPreferences.setDefaultQuality(context, selected)
                                }
                                scope.launch {
                                    val res = withContext(Dispatchers.IO) {
                                        runCatching { bridge.downloadOnlineTrack(activeTrack, selected) }
                                    }
                                    submitting = false
                                    res.onSuccess {
                                        Toast.makeText(
                                            context.applicationContext,
                                            "已加入下载：${activeTrack.title}",
                                            Toast.LENGTH_SHORT,
                                        ).show()
                                        onStarted()
                                    }.onFailure { err ->
                                        error = err.message ?: "无法开始下载"
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        WindowText(if (submitting) "提交中…" else "开始下载", Color.White, 14, FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
internal fun DownloadManagerCard(
    bridge: FoliaBridge,
    dark: Boolean,
    active: Boolean,
) {
    val context = LocalContext.current
    val app = remember(context) { FoliaApp.from(context) }
    val ink = sceneInk(dark)
    val accent = MaterialTheme.colorScheme.primary
    val scope = rememberCoroutineScope()
    val saveDir = remember(bridge) { runCatching { bridge.downloadDirectory() }.getOrDefault("Music/Folia") }
    var tasks by remember { mutableStateOf(emptyList<io.github.techuouo520.folia.bridge.DownloadTask>()) }

    LaunchedEffect(active, app.downloadVersion) {
        if (!active) return@LaunchedEffect
        while (true) {
            tasks = withContext(Dispatchers.IO) { runCatching { bridge.downloadTasks() }.getOrDefault(emptyList()) }
            val busy = tasks.any {
                it.phase == io.github.techuouo520.folia.bridge.DownloadPhase.QUEUED ||
                    it.phase == io.github.techuouo520.folia.bridge.DownloadPhase.DOWNLOADING
            }
            if (!busy) break
            kotlinx.coroutines.delay(700L)
        }
    }

    WindowGroup("下载管理", dark) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 2.dp, vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                WindowText(
                    "目录：${saveDir.removePrefix("/storage/emulated/0/")}",
                    ink.copy(alpha = 0.52f),
                    11,
                    FontWeight.Normal,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (tasks.any {
                        it.phase == io.github.techuouo520.folia.bridge.DownloadPhase.COMPLETED ||
                            it.phase == io.github.techuouo520.folia.bridge.DownloadPhase.FAILED ||
                            it.phase == io.github.techuouo520.folia.bridge.DownloadPhase.CANCELLED
                    }
                ) {
                    WindowText(
                        "清除记录",
                        accent,
                        12,
                        FontWeight.Medium,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable(role = Role.Button) {
                                scope.launch(Dispatchers.IO) {
                                    bridge.clearFinishedDownloads()
                                    val updated = bridge.downloadTasks()
                                    withContext(Dispatchers.Main) { tasks = updated }
                                }
                            }
                            .padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            if (tasks.isEmpty()) {
                WindowText("长按在线歌曲封面或在播放队列中点击下载图标即可离线保存", ink.copy(alpha = 0.48f), 12, FontWeight.Normal, lineHeight = 17)
            } else {
                tasks.take(12).forEach { task ->
                    val statusLabel = when (task.phase) {
                        io.github.techuouo520.folia.bridge.DownloadPhase.QUEUED -> "等待中"
                        io.github.techuouo520.folia.bridge.DownloadPhase.DOWNLOADING -> "下载中…"
                        io.github.techuouo520.folia.bridge.DownloadPhase.COMPLETED -> "已入本地库"
                        io.github.techuouo520.folia.bridge.DownloadPhase.FAILED -> "失败"
                        io.github.techuouo520.folia.bridge.DownloadPhase.CANCELLED -> "已取消"
                    }
                    val statusColor = when (task.phase) {
                        io.github.techuouo520.folia.bridge.DownloadPhase.COMPLETED -> Color(0xFF10B981)
                        io.github.techuouo520.folia.bridge.DownloadPhase.FAILED -> Color(0xFFEF4444)
                        io.github.techuouo520.folia.bridge.DownloadPhase.DOWNLOADING -> accent
                        else -> ink.copy(alpha = 0.55f)
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (dark) Color(0x12FFFFFF) else Color(0x09000000))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            WindowText(task.title, ink, 13, FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            val sub = if (task.error.isNotBlank()) task.error else "${task.artist.ifBlank { task.provider }} · ${DownloadPreferences.qualityLabel(task.quality)}"
                            WindowText(sub, ink.copy(alpha = 0.55f), 11, FontWeight.Normal, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        WindowText(statusLabel, statusColor, 11, FontWeight.SemiBold)
                        when (task.phase) {
                            io.github.techuouo520.folia.bridge.DownloadPhase.QUEUED,
                            io.github.techuouo520.folia.bridge.DownloadPhase.DOWNLOADING -> {
                                WindowText(
                                    "取消",
                                    ink.copy(alpha = 0.65f),
                                    11,
                                    FontWeight.Medium,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable(role = Role.Button) {
                                            scope.launch(Dispatchers.IO) {
                                                bridge.cancelDownload(task.id)
                                                val updated = bridge.downloadTasks()
                                                withContext(Dispatchers.Main) { tasks = updated }
                                            }
                                        }
                                        .padding(horizontal = 5.dp, vertical = 2.dp),
                                )
                            }
                            io.github.techuouo520.folia.bridge.DownloadPhase.FAILED,
                            io.github.techuouo520.folia.bridge.DownloadPhase.CANCELLED -> {
                                WindowText(
                                    "重试",
                                    accent,
                                    11,
                                    FontWeight.Medium,
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable(role = Role.Button) {
                                            scope.launch(Dispatchers.IO) {
                                                runCatching { bridge.retryDownload(task.id) }
                                                val updated = bridge.downloadTasks()
                                                withContext(Dispatchers.Main) {
                                                    tasks = updated
                                                    app.downloadVersion++
                                                }
                                            }
                                        }
                                        .padding(horizontal = 5.dp, vertical = 2.dp),
                                )
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }
    }
}
