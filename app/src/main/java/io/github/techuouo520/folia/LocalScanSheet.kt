// Frosted local music scanner sheet: full/custom folder scan, magic-byte probing, duration filter, and live progress.
package io.github.techuouo520.folia

import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.techuouo520.folia.bridge.FoliaBridge
import io.github.techuouo520.folia.bridge.ScanPhase
import io.github.techuouo520.folia.bridge.ScanSnapshot
import io.github.techuouo520.folia.spatial.SceneGlyph
import io.github.techuouo520.folia.spatial.drawSceneGlyph
import io.github.techuouo520.folia.spatial.sceneInk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun LocalScanSheet(
    bridge: FoliaBridge,
    frost: FrostBackdrop?,
    dark: Boolean,
    onDismiss: () -> Unit,
) {
    val ink = sceneInk(dark)
    val accent = MaterialTheme.colorScheme.primary
    val scope = rememberCoroutineScope()
    var scanAll by remember { mutableStateOf(true) }
    var minDurationSecs by remember { mutableIntStateOf(30) }
    var magicScan by remember { mutableStateOf(true) }
    var folders by remember { mutableStateOf<List<String>>(emptyList()) }
    var notice by remember { mutableStateOf<String?>(null) }

    val scan by produceState(
        initialValue = ScanSnapshot(ScanPhase.IDLE, 0, 0, 0, 0, 0, 0, "", "", 0, 0, ""),
        bridge,
    ) {
        while (isActive) {
            val next = withContext(Dispatchers.IO) { runCatching { bridge.scanSnapshot() }.getOrDefault(value) }
            value = next
            delay(if (next.phase == ScanPhase.RUNNING) 120L else 450L)
        }
    }

    LaunchedEffect(bridge) {
        folders = withContext(Dispatchers.IO) { runCatching { bridge.musicFolders() }.getOrDefault(emptyList()) }
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        val resolved = resolveTreeUriToPath(uri)
        if (resolved == null) {
            notice = "无法解析所选目录路径，请选择内部存储或 SD 卡中的文件夹"
            return@rememberLauncherForActivityResult
        }
        notice = null
        scope.launch {
            val err = withContext(Dispatchers.IO) {
                runCatching {
                    bridge.addMusicFolder(resolved)
                    folders = bridge.musicFolders()
                }.exceptionOrNull()?.message
            }
            if (err != null) notice = err
        }
    }

    BackHandler(onBack = onDismiss)

    val running = scan.phase == ScanPhase.RUNNING
    val surfaceBg = if (frost != null) {
        Modifier.frostedBackdrop(frost, dark)
    } else {
        Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)
    }
    val borderStroke = if (dark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.08f)

    Box(
        Modifier.fillMaxSize()
            .background(Color.Black.copy(alpha = 0.34f))
            .pointerInput(Unit) { detectTapGestures { onDismiss() } }
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 16.dp, vertical = 20.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.widthIn(max = 420.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(28.dp))
                .then(surfaceBg)
                .border(1.dp, borderStroke, RoundedCornerShape(28.dp))
                .pointerInput(Unit) { detectTapGestures { } }
                .padding(horizontal = 20.dp, vertical = 18.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                WindowText(
                    "本地音乐扫描",
                    ink,
                    22,
                    FontWeight.SemiBold,
                    lineHeight = 28,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    Modifier.size(36.dp)
                        .clip(CircleShape)
                        .background(ink.copy(alpha = 0.07f))
                        .semantics { contentDescription = "关闭扫描面板" }
                        .clickable(role = Role.Button, onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(Modifier.size(16.dp)) {
                        scale(size.width / 24f, size.height / 24f, Offset.Zero) {
                            drawSceneGlyph(SceneGlyph.Close, ink.copy(alpha = 0.78f))
                        }
                    }
                }
            }

            Column(
                Modifier.weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (scan.phase != ScanPhase.IDLE) {
                    ScanProgressCard(scan, dark, ink, accent)
                }

                WindowGroup("扫描范围", dark) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        ModeChip("全部扫描", selected = scanAll, enabled = !running, ink = ink, accent = accent, modifier = Modifier.weight(1f)) {
                            scanAll = true
                        }
                        ModeChip("指定目录", selected = !scanAll, enabled = !running, ink = ink, accent = accent, modifier = Modifier.weight(1f)) {
                            scanAll = false
                        }
                    }
                    if (scanAll) {
                        WindowText(
                            "遍历内部存储下所有可访问目录（含子目录），自动跳过隐藏目录与系统缓存",
                            ink.copy(alpha = 0.58f),
                            12,
                            lineHeight = 18,
                            modifier = Modifier.padding(top = 2.dp, bottom = 6.dp),
                        )
                    } else {
                        Column(
                            Modifier.fillMaxWidth().padding(vertical = 4.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            if (folders.isEmpty()) {
                                WindowText(
                                    "尚未添加目录，开始扫描时将默认扫描 内部存储/Music",
                                    ink.copy(alpha = 0.55f),
                                    12,
                                    lineHeight = 18,
                                    modifier = Modifier.padding(vertical = 4.dp),
                                )
                            } else {
                                folders.forEach { path ->
                                    Row(
                                        Modifier.fillMaxWidth()
                                            .clip(RoundedCornerShape(12.dp))
                                            .background(ink.copy(alpha = 0.05f))
                                            .padding(horizontal = 12.dp, vertical = 8.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    ) {
                                        Canvas(Modifier.size(16.dp)) {
                                            scale(size.width / 24f, size.height / 24f, Offset.Zero) {
                                                drawSceneGlyph(SceneGlyph.Folder, accent)
                                            }
                                        }
                                        WindowText(
                                            prettyStoragePath(path),
                                            ink,
                                            13,
                                            FontWeight.Medium,
                                            lineHeight = 18,
                                            modifier = Modifier.weight(1f),
                                            maxLines = 1,
                                            softWrap = false,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Box(
                                            Modifier.size(28.dp)
                                                .clip(CircleShape)
                                                .clickable(enabled = !running, role = Role.Button) {
                                                    scope.launch {
                                                        val err = withContext(Dispatchers.IO) {
                                                            runCatching {
                                                                bridge.removeMusicFolder(path)
                                                                folders = bridge.musicFolders()
                                                            }.exceptionOrNull()?.message
                                                        }
                                                        if (err != null) notice = err
                                                    }
                                                },
                                            contentAlignment = Alignment.Center,
                                        ) {
                                            Canvas(Modifier.size(13.dp)) {
                                                scale(size.width / 24f, size.height / 24f, Offset.Zero) {
                                                    drawSceneGlyph(SceneGlyph.Close, ink.copy(alpha = if (running) 0.25f else 0.6f))
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            FlowRow(
                                modifier = Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                ScanPill(
                                    label = "添加目录",
                                    textColor = accent,
                                    bgColor = accent.copy(alpha = 0.13f),
                                    enabled = !running,
                                ) {
                                    folderPicker.launch(null)
                                }
                            }
                        }
                    }
                }

                WindowGroup("筛选规则", dark) {
                    Column(
                        Modifier.fillMaxWidth().padding(vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        WindowText("过滤过短音频", ink, 14, FontWeight.Medium, lineHeight = 20)
                        FlowRow(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            listOf(0 to "不限", 15 to "15 秒", 30 to "30 秒", 60 to "60 秒").forEach { (secs, label) ->
                                val selected = minDurationSecs == secs
                                ScanPill(
                                    label = label,
                                    textColor = if (selected) Color.White else ink.copy(alpha = 0.78f),
                                    bgColor = if (selected) accent else ink.copy(alpha = 0.08f),
                                    enabled = !running,
                                ) {
                                    minDurationSecs = secs
                                }
                            }
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 58.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Column(Modifier.weight(1f).padding(vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            WindowText("16 进制文件头识别", ink, 14, FontWeight.Medium, lineHeight = 20)
                            WindowText("不依赖后缀名，识别无后缀或改后缀的真音频", ink.copy(alpha = 0.55f), 12, lineHeight = 17)
                        }
                        Switch(
                            checked = magicScan,
                            onCheckedChange = { if (!running) magicScan = it },
                            enabled = !running,
                        )
                    }
                }

                if (!notice.isNullOrBlank()) {
                    WindowText(notice!!, MaterialTheme.colorScheme.error, 12, lineHeight = 18)
                }
            }

            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (running) {
                    ScanPrimaryButton(
                        label = "取消扫描",
                        textColor = ink.copy(alpha = 0.85f),
                        bgColor = ink.copy(alpha = 0.10f),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        bridge.cancelScan()
                    }
                } else {
                    ScanPrimaryButton(
                        label = if (scanAll) "开始全部扫描" else "扫描指定目录",
                        textColor = Color.White,
                        bgColor = accent,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        notice = null
                        scope.launch {
                            val err = withContext(Dispatchers.IO) {
                                runCatching {
                                    bridge.startScanWith(scanAll, minDurationSecs, magicScan)
                                }.exceptionOrNull()?.message
                            }
                            if (err != null) notice = err
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScanProgressCard(scan: ScanSnapshot, dark: Boolean, ink: Color, accent: Color) {
    val readingStage = scan.stage == "reading" && scan.readingTotal > 0
    val ratio = if (readingStage) (scan.reading.toFloat() / scan.readingTotal.toFloat()).coerceIn(0f, 1f) else 0f
    val pct = (ratio * 100f).toInt().coerceIn(0, 100)

    WindowGroup(null, dark) {
        Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (scan.phase) {
                ScanPhase.RUNNING -> {
                    val title = if (readingStage) {
                        "正在解析标签与过滤时长 · $pct%"
                    } else {
                        "正在遍历目录并匹配音频特征…"
                    }
                    WindowText(title, accent, 14, FontWeight.SemiBold, lineHeight = 20, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    if (readingStage) {
                        LinearProgressIndicator(
                            progress = { ratio },
                            modifier = Modifier.fillMaxWidth().height(5.dp).clip(CircleShape),
                            color = accent,
                            trackColor = ink.copy(alpha = 0.10f),
                        )
                    } else {
                        LinearProgressIndicator(
                            modifier = Modifier.fillMaxWidth().height(5.dp).clip(CircleShape),
                            color = accent,
                            trackColor = ink.copy(alpha = 0.10f),
                        )
                    }
                    val metrics = buildString {
                        append("已扫描 ${scan.dirsScanned} 个目录 · 匹配 ${scan.seen} 个音频")
                        if (readingStage) {
                            append(" · 解析 ${scan.reading}/${scan.readingTotal}")
                        }
                        if (scan.filteredShort > 0) {
                            append(" · 已过滤过短 ${scan.filteredShort}")
                        }
                    }
                    WindowText(metrics, ink.copy(alpha = 0.72f), 12, lineHeight = 18)
                    if (scan.currentFile.isNotBlank()) {
                        WindowText(
                            prettyStoragePath(scan.currentFile),
                            ink.copy(alpha = 0.48f),
                            11,
                            lineHeight = 16,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                ScanPhase.DONE -> {
                    val headline = if (scan.stage == "cancelled") {
                        "已取消扫描"
                    } else {
                        "扫描完成 · 共收录 ${scan.total} 首歌曲"
                    }
                    WindowText(headline, accent, 14, FontWeight.SemiBold, lineHeight = 20)
                    LinearProgressIndicator(
                        progress = { 1f },
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(CircleShape),
                        color = accent,
                        trackColor = ink.copy(alpha = 0.10f),
                    )
                    val summary = if (scan.stage == "cancelled") {
                        "已遍历 ${scan.dirsScanned} 个目录"
                    } else {
                        "遍历 ${scan.dirsScanned} 个目录 · 新增/更新 ${scan.updated} 首 · 过滤过短 ${scan.filteredShort} 个"
                    }
                    WindowText(summary, ink.copy(alpha = 0.68f), 12, lineHeight = 18)
                }
                ScanPhase.FAILED -> {
                    WindowText(scan.error.ifBlank { "扫描失败" }, MaterialTheme.colorScheme.error, 13, FontWeight.Medium, lineHeight = 19)
                }
                ScanPhase.IDLE -> Unit
            }
        }
    }
}

@Composable
private fun ModeChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    ink: Color,
    accent: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    Box(
        modifier
            .clip(RoundedCornerShape(14.dp))
            .background(if (selected) accent.copy(alpha = 0.14f) else ink.copy(alpha = 0.05f))
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        WindowText(
            label,
            if (selected) accent else ink.copy(alpha = 0.72f),
            14,
            if (selected) FontWeight.SemiBold else FontWeight.Medium,
            lineHeight = 20,
            maxLines = 1,
            softWrap = false,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun ScanPill(label: String, textColor: Color, bgColor: Color, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.clip(CircleShape)
            .background(bgColor)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        WindowText(label, textColor, 12, FontWeight.SemiBold, lineHeight = 17, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ScanPrimaryButton(
    label: String,
    textColor: Color,
    bgColor: Color,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .clip(CircleShape)
            .background(bgColor)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        WindowText(label, textColor, 14, FontWeight.SemiBold, lineHeight = 20, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
    }
}

private fun prettyStoragePath(raw: String): String {
    val prefix = "/storage/emulated/0"
    return when {
        raw == prefix -> "内部存储"
        raw.startsWith("$prefix/") -> "内部存储/${raw.removePrefix("$prefix/")}"
        else -> raw
    }
}

// Convert a SAF tree URI returned by OpenDocumentTree into a direct filesystem path for MANAGE_EXTERNAL_STORAGE.
private fun resolveTreeUriToPath(uri: Uri): String? {
    val docId = runCatching { DocumentsContract.getTreeDocumentId(uri) }.getOrNull() ?: return null
    val parts = docId.split(":", limit = 2)
    if (parts.isEmpty()) return null
    val volume = parts[0]
    val relative = parts.getOrNull(1)?.trim('/') ?: ""
    if (volume.equals("primary", ignoreCase = true)) {
        val base = Environment.getExternalStorageDirectory().absolutePath.trimEnd('/')
        return if (relative.isEmpty()) base else "$base/$relative"
    }
    if (volume.isNotBlank() && !volume.contains('/')) {
        return if (relative.isEmpty()) "/storage/$volume" else "/storage/$volume/$relative"
    }
    return null
}
