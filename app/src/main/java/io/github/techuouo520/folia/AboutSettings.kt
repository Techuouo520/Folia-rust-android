// Settings -> Advanced -> About section: signed remote updater controls and project credits.
package io.github.techuouo520.folia

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import io.github.techuouo520.folia.bridge.UpdatePhase
import io.github.techuouo520.folia.bridge.UpdateSnapshot
import io.github.techuouo520.folia.bridge.UpdateSource
import io.github.techuouo520.folia.spatial.sceneInk
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import java.util.Locale

private const val FOLIA_HOMEPAGE_URL = "https://folia-rust.techuouo.com/"
private const val FOLIA_UPSTREAM_URL = "https://github.com/chthollyphile/folia-major"
private const val FOLIA_DESKTOP_URL = "https://github.com/Techuouo520/Folia-rust"
private const val FOLIA_ANDROID_URL = "https://github.com/Techuouo520/Folia-rust-android"

@Composable
internal fun AboutSettingsSection(
    updater: UpdateManager,
    dark: Boolean,
    interactive: Boolean,
    sourceMenuOpen: Boolean,
    onOpenSourceMenu: () -> Unit,
    onDismissSourceMenu: () -> Unit,
) {
    val context = LocalContext.current
    val ink = sceneInk(dark)
    val accent = MaterialTheme.colorScheme.primary
    var snapshot by remember { mutableStateOf(updater.snapshot()) }

    LaunchedEffect(interactive) {
        while (isActive) {
            snapshot = updater.snapshot()
            val delayMs = when (snapshot.phase) {
                UpdatePhase.DOWNLOADING -> 120L
                UpdatePhase.CHECKING -> 180L
                else -> 600L
            }
            delay(delayMs)
        }
    }

    val skipped = updater.isSkippedForCurrentView(snapshot)
    val effectivePhase = if (skipped) UpdatePhase.UP_TO_DATE else snapshot.phase
    val sourceId = if (updater.source == UpdateSource.GITHUB) "github" else "official"
    val sourceOptions = remember { listOf("official" to "官方服务器", "github" to "GitHub Releases") }

    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        WindowGroup(null, dark) {
            Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                WindowText("Folia-rust v${updater.currentVersion}", ink, 16, FontWeight.SemiBold, lineHeight = 22)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    InfoBadge(updater.platformTargetLabel, accent, accent.copy(alpha = 0.13f))
                    InfoBadge("AGPL-3.0-only", ink.copy(alpha = 0.72f), ink.copy(alpha = 0.08f))
                }

                UpdateStatusBlock(
                    snapshot = snapshot,
                    phase = effectivePhase,
                    installNotice = updater.installNotice,
                    ink = ink,
                    accent = accent,
                )

                Row(
                    Modifier.fillMaxWidth().padding(top = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    when (effectivePhase) {
                        UpdatePhase.CHECKING -> {
                            ActionPill("检查中", ink.copy(alpha = 0.45f), ink.copy(alpha = 0.06f), enabled = false) {}
                        }
                        UpdatePhase.DOWNLOADING -> {
                            ActionPill("下载中", ink.copy(alpha = 0.45f), ink.copy(alpha = 0.06f), enabled = false) {}
                        }
                        UpdatePhase.AVAILABLE -> {
                            ActionPill("下载更新", Color.White, accent, enabled = interactive) {
                                updater.downloadNow()
                            }
                            ActionPill("跳过此版本", ink.copy(alpha = 0.78f), ink.copy(alpha = 0.08f), enabled = interactive) {
                                updater.skipVersion(snapshot.version)
                            }
                        }
                        UpdatePhase.READY -> {
                            ActionPill("立即安装", Color.White, accent, enabled = interactive) {
                                updater.installApk(context, snapshot.apkPath)
                            }
                            ActionPill("重新检查", ink.copy(alpha = 0.78f), ink.copy(alpha = 0.08f), enabled = interactive) {
                                updater.checkNow(manual = true)
                            }
                        }
                        UpdatePhase.IDLE, UpdatePhase.UP_TO_DATE, UpdatePhase.ERROR -> {
                            ActionPill("检查更新", Color.White, accent, enabled = interactive) {
                                updater.checkNow(manual = true)
                            }
                            if (effectivePhase == UpdatePhase.ERROR && snapshot.url.isNotEmpty()) {
                                ActionPill("重试下载", ink.copy(alpha = 0.78f), ink.copy(alpha = 0.08f), enabled = interactive) {
                                    updater.downloadNow()
                                }
                            }
                        }
                    }
                }
            }
        }

        WindowGroup("更新选项", dark) {
            SettingsDropdownRow(
                title = "更新源",
                value = sourceId,
                options = sourceOptions,
                dark = dark,
                expanded = sourceMenuOpen && interactive,
                onOpen = onOpenSourceMenu,
                onDismiss = onDismissSourceMenu,
            ) { id ->
                updater.setUpdateSource(if (id == "github") UpdateSource.GITHUB else UpdateSource.OFFICIAL)
                onDismissSourceMenu()
            }
            AboutToggleRow(
                title = "启动时自动检查更新",
                detail = "每 24 小时在后台静默检查一次",
                checked = updater.autoCheckEnabled,
                dark = dark,
                onCheckedChange = updater::setAutoCheck,
            )
        }

        WindowGroup("项目信息与开源致谢", dark) {
            CreditRow("作者", "Techuouo520", ink)
            CreditRow("UI 设计", "Huber_HaYu", ink)
            CreditRow("参考项目", "Folia (chthollyphile)", ink) { updater.openExternalUrl(context, FOLIA_UPSTREAM_URL) }
            CreditRow("桌面端", "Folia-rust", ink) { updater.openExternalUrl(context, FOLIA_DESKTOP_URL) }
            CreditRow("安卓端", "Folia-rust-android", ink) { updater.openExternalUrl(context, FOLIA_ANDROID_URL) }
            CreditRow("开源协议", "AGPL-3.0-only", ink)
            CreditRow("项目主页", FOLIA_HOMEPAGE_URL, ink, accent) { updater.openExternalUrl(context, FOLIA_HOMEPAGE_URL) }
        }
    }
}

@Composable
private fun UpdateStatusBlock(
    snapshot: UpdateSnapshot,
    phase: UpdatePhase,
    installNotice: String?,
    ink: Color,
    accent: Color,
) {
    val errorColor = MaterialTheme.colorScheme.error
    when (phase) {
        UpdatePhase.IDLE -> Unit
        UpdatePhase.CHECKING -> {
            WindowText("正在检查更新", ink.copy(alpha = 0.68f), 13, lineHeight = 19)
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                color = accent,
                trackColor = ink.copy(alpha = 0.10f),
            )
        }
        UpdatePhase.UP_TO_DATE -> {
            WindowText("当前已是最新版本", ink.copy(alpha = 0.68f), 13, lineHeight = 19)
        }
        UpdatePhase.AVAILABLE -> {
            WindowText("发现新版本 v${snapshot.version}", accent, 13, FontWeight.SemiBold, lineHeight = 19)
            if (snapshot.notes.isNotBlank()) {
                WindowText(snapshot.notes, ink.copy(alpha = 0.72f), 12, lineHeight = 18)
            }
        }
        UpdatePhase.DOWNLOADING -> {
            val total = snapshot.totalBytes.toLong()
            val done = snapshot.downloadedBytes.toLong()
            val ratio = if (total > 0L) (done.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
            val pct = (ratio * 100f).toInt().coerceIn(0, 100)
            val speedMb = snapshot.speedBps.toDouble() / (1024.0 * 1024.0)
            val progressText = if (total > 0L) {
                String.format(Locale.ROOT, "%s / %s · %.2f MB/s · %d%%", formatBytes(done), formatBytes(total), speedMb, pct)
            } else {
                String.format(Locale.ROOT, "%s · %.2f MB/s", formatBytes(done), speedMb)
            }
            WindowText("正在下载 v${snapshot.version}", accent, 13, FontWeight.SemiBold, lineHeight = 19)
            if (total > 0L) {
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
            WindowText(progressText, ink.copy(alpha = 0.65f), 12, lineHeight = 18)
        }
        UpdatePhase.READY -> {
            WindowText("v${snapshot.version} 已下载并完成校验，可立即安装", accent, 13, FontWeight.SemiBold, lineHeight = 19)
            if (snapshot.notes.isNotBlank()) {
                WindowText(snapshot.notes, ink.copy(alpha = 0.72f), 12, lineHeight = 18)
            }
        }
        UpdatePhase.ERROR -> {
            WindowText(snapshot.error.ifBlank { "检查更新失败" }, errorColor, 12, lineHeight = 18)
        }
    }
    if (!installNotice.isNullOrBlank()) {
        WindowText(installNotice, errorColor, 12, lineHeight = 18)
    }
}

@Composable
private fun InfoBadge(text: String, textColor: Color, bgColor: Color) {
    Box(
        Modifier.clip(CircleShape)
            .background(bgColor)
            .padding(horizontal = 9.dp, vertical = 3.dp),
    ) {
        WindowText(text, textColor, 11, FontWeight.Medium, lineHeight = 16)
    }
}

@Composable
private fun ActionPill(label: String, textColor: Color, bgColor: Color, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.clip(CircleShape)
            .background(bgColor)
            .clickable(enabled = enabled, role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        WindowText(label, textColor, 13, FontWeight.SemiBold, lineHeight = 18)
    }
}

@Composable
private fun AboutToggleRow(
    title: String,
    detail: String,
    checked: Boolean,
    dark: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    val ink = sceneInk(dark)
    Row(
        Modifier.fillMaxWidth().heightIn(min = 60.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f).padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            WindowText(title, ink, 15, FontWeight.Medium, lineHeight = 22)
            WindowText(detail, ink.copy(alpha = 0.55f), 12, lineHeight = 18)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange, modifier = Modifier.semantics { contentDescription = title })
    }
}

@Composable
private fun CreditRow(label: String, value: String, ink: Color, valueColor: Color = ink.copy(alpha = 0.72f), onClick: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth()
            .heightIn(min = 42.dp)
            .clip(RoundedCornerShape(10.dp))
            .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
            .padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        WindowText(label, ink.copy(alpha = 0.58f), 13, FontWeight.Medium, lineHeight = 18, modifier = Modifier.width(64.dp))
        WindowText(value, valueColor, 13, FontWeight.Normal, lineHeight = 18, modifier = Modifier.weight(1f))
    }
}

private fun formatBytes(bytes: Long): String {
    val mb = bytes.toDouble() / (1024.0 * 1024.0)
    return if (mb >= 0.1) String.format(Locale.ROOT, "%.1f MB", mb)
    else String.format(Locale.ROOT, "%.0f KB", bytes.toDouble() / 1024.0)
}
