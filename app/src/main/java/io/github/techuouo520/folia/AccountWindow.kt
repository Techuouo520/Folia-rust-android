// Account and music source switcher inside the top-left corner bubble.
package io.github.techuouo520.folia

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.techuouo520.folia.bridge.*
import io.github.techuouo520.folia.spatial.*
import kotlinx.coroutines.*

private data class AccountLogin(val provider: String, val attempt: Int, val snapshot: LoginSnapshot)

@Composable
internal fun AccountContents(
    bridge: FoliaBridge,
    session: SessionSnapshot,
    dark: Boolean,
    avatar: ImageBitmap?,
    active: Boolean,
    onDismiss: () -> Unit = {},
) {
    val app = FoliaApp.from(LocalContext.current)
    val isLocalMode = app.homeTab == "local"
    val ink = sceneInk(dark)
    val accent = MaterialTheme.colorScheme.primary
    val scope = rememberCoroutineScope()
    var provider by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var logoutPending by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    val loginFocus = remember { BringIntoViewRequester() }

    DisposableEffect(bridge, active) {
        if (!active) bridge.cancelLogin()
        onDispose { bridge.cancelLogin() }
    }

    val platforms by produceState<List<PlatformInfo>>(emptyList(), bridge) {
        try {
            value = withContext(Dispatchers.IO) { bridge.platforms() }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            error = e.message ?: "平台信息加载失败"
        }
    }

    val signedAccounts by produceState<List<AccountSummary>>(emptyList(), bridge, active, session.phase, session.provider) {
        if (!active) {
            value = withContext(Dispatchers.IO) { runCatching { bridge.signedInAccounts() }.getOrDefault(value) }
            return@produceState
        }
        while (isActive) {
            value = withContext(Dispatchers.IO) { runCatching { bridge.signedInAccounts() }.getOrDefault(value) }
            delay(500)
        }
    }

    val accountsByProvider = remember(signedAccounts) { signedAccounts.associateBy { it.provider } }

    LaunchedEffect(signedAccounts, logoutPending) {
        val pending = logoutPending
        if (pending != null && !accountsByProvider.containsKey(pending)) {
            logoutPending = null
        }
    }

    val loginResult by produceState<AccountLogin?>(null, provider, attempt, active) {
        if (!active) return@produceState
        value = null
        val selected = provider ?: return@produceState
        try {
            // Reset the native generation before reading, so changing platforms never shows the old QR.
            bridge.beginLogin(selected)
            while (isActive) {
                val snapshot = withContext(Dispatchers.IO) { bridge.loginSnapshot() }
                value = AccountLogin(selected, attempt, snapshot)
                if (snapshot.phase == LoginPhase.FAILED || snapshot.phase == LoginPhase.EXPIRED || snapshot.phase == LoginPhase.CONFIRMED) {
                    break
                }
                delay(400)
            }
        } catch (c: CancellationException) {
            throw c
        } catch (e: Exception) {
            value = AccountLogin(selected, attempt, LoginSnapshot(LoginPhase.FAILED, 0, byteArrayOf(), e.message ?: "登录失败"))
        }
    }

    val login = loginResult?.takeIf { it.provider == provider && it.attempt == attempt }?.snapshot

    LaunchedEffect(login?.phase, provider) {
        if (login?.phase == LoginPhase.CONFIRMED && provider != null) {
            provider = null
            app.selectHomeTab("playlists")
        }
    }

    LaunchedEffect(provider, attempt, login?.phase, active) {
        if (active && provider != null) {
            withFrameNanos { }
            loginFocus.bringIntoView()
        }
    }

    val currentPlatform = platforms.firstOrNull { it.id == session.provider }
    val orderedPlatforms = remember(platforms, accountsByProvider) {
        val signed = platforms.filter { accountsByProvider.containsKey(it.id) }
        val unsigned = platforms.filterNot { accountsByProvider.containsKey(it.id) }
        signed + unsigned
    }

    // Active source summary header.
    Column(
        Modifier.fillMaxWidth()
            .background(accountSurface(dark), RoundedCornerShape(20.dp))
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (isLocalMode) {
                LocalMusicAvatar(dark, accent)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    WindowText("本地音乐", ink, 20, FontWeight.SemiBold, lineHeight = 28, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    WindowText("当前正在浏览设备本地曲库", ink.copy(alpha = .58f), 13, lineHeight = 20, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                }
            } else if (session.phase == SessionPhase.SIGNED_IN) {
                AccountAvatar(avatar, dark)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                    WindowText(
                        session.nickname.ifBlank { "已登录账户" },
                        ink,
                        20,
                        FontWeight.SemiBold,
                        lineHeight = 28,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        currentPlatform?.let { PlatformMark(it, dark, 20.dp) }
                        WindowText(
                            currentPlatform?.name ?: session.provider,
                            ink.copy(alpha = .58f),
                            13,
                            lineHeight = 20,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
                AccountAvatar(null, dark)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    WindowText(
                        if (session.phase == SessionPhase.RESOLVING) "正在读取账户" else "未登录",
                        ink,
                        20,
                        FontWeight.SemiBold,
                        lineHeight = 28,
                    )
                    if (session.phase == SessionPhase.SIGNED_OUT) {
                        WindowText("选择本地音乐或登录在线平台", ink.copy(alpha = .58f), 13, lineHeight = 20)
                    }
                }
            }
        }
    }

    if (session.phase == SessionPhase.RESOLVING && !isLocalMode) {
        SceneLoading(dark)
    }

    // Unified source switcher: Local Music + all online platforms (switch without logging out).
    WindowGroup("曲库来源", dark) {
        val localInteraction = remember { MutableInteractionSource() }
        Row(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(if (isLocalMode) accent.copy(alpha = .11f) else Color.Transparent)
                .clickable(interactionSource = localInteraction, indication = null, role = Role.Button) {
                    error = null
                    provider = null
                    bridge.cancelLogin()
                    app.selectHomeTab("local")
                    onDismiss()
                }
                .padding(horizontal = 8.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            LocalMusicMark(dark, accent)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                WindowText(
                    "本地音乐",
                    if (isLocalMode) accent else ink,
                    15,
                    if (isLocalMode) FontWeight.SemiBold else FontWeight.Medium,
                    lineHeight = 22,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
                WindowText(
                    if (isLocalMode) "当前来源" else "设备本地音频文件",
                    ink.copy(alpha = .55f),
                    12,
                    lineHeight = 18,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (isLocalMode) {
                SourceCheckMark(accent)
            }
            AccountAction(SceneGlyph.Folder, "扫描本地音乐与目录管理", dark) {
                onDismiss()
                app.localScanSheetOpen = true
            }
        }

        if (platforms.isEmpty() && error == null) {
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { SceneLoading(dark) }
        }

        orderedPlatforms.forEach { p ->
            val account = accountsByProvider[p.id]
            val isSignedIn = account != null
            val isCurrent = !isLocalMode && session.phase == SessionPhase.SIGNED_IN && session.provider == p.id
            val isLoggingOut = logoutPending == p.id
            val rowInteraction = remember(p.id) { MutableInteractionSource() }
            Row(
                Modifier.fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (isCurrent) accent.copy(alpha = .11f) else Color.Transparent)
                    .clickable(interactionSource = rowInteraction, indication = null, enabled = !isLoggingOut, role = Role.Button) {
                        error = null
                        if (isSignedIn) {
                            provider = null
                            scope.launch {
                                val switched = withContext(Dispatchers.IO) { bridge.switchProvider(p.id) }
                                if (switched) {
                                    app.selectHomeTab("playlists")
                                    onDismiss()
                                } else {
                                    provider = p.id
                                    attempt++
                                }
                            }
                        } else {
                            provider = p.id
                            attempt++
                        }
                    }
                    .padding(horizontal = 8.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                PlatformMark(p, dark)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    WindowText(
                        p.name,
                        if (isCurrent) accent else ink,
                        15,
                        if (isCurrent) FontWeight.SemiBold else FontWeight.Medium,
                        lineHeight = 22,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val subtitle = when {
                        isLoggingOut -> "正在退出"
                        isSignedIn -> account.nickname.ifBlank { "已登录" }
                        provider == p.id -> "扫码登录"
                        else -> "未登录"
                    }
                    WindowText(
                        subtitle,
                        ink.copy(alpha = .55f),
                        12,
                        lineHeight = 18,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (isCurrent) {
                    SourceCheckMark(accent)
                }
                if (isSignedIn) {
                    AccountAction(SceneGlyph.Logout, "退出${p.name}", dark, enabled = !isLoggingOut) {
                        logoutPending = p.id
                        error = null
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) { bridge.beginLogoutProvider(p.id) }
                            } catch (c: CancellationException) {
                                throw c
                            } catch (e: Exception) {
                                logoutPending = null
                                error = e.message ?: "退出登录失败"
                            } finally {
                                PlaybackService.requestRefresh()
                            }
                        }
                    }
                } else {
                    AccountAction(
                        if (provider == p.id) SceneGlyph.Retry else SceneGlyph.Open,
                        if (provider == p.id) "刷新${p.name}登录码" else "登录${p.name}",
                        dark,
                    ) {
                        error = null
                        provider = p.id
                        attempt++
                    }
                }
            }
        }
    }

    if (provider != null) {
        val selected = platforms.firstOrNull { it.id == provider }
        Column(Modifier.fillMaxWidth().bringIntoViewRequester(loginFocus)) {
            WindowGroup(selected?.loginTitle ?: "扫码登录", dark) {
                val qr = login
                if (qr == null || qr.phase == LoginPhase.LOADING) {
                    Box(Modifier.fillMaxWidth().height(160.dp), contentAlignment = Alignment.Center) { SceneLoading(dark) }
                }
                if (qr != null && qr.width > 0 && qr.modules.size.toLong() == qr.width.toLong() * qr.width && qr.phase != LoginPhase.LOADING) {
                    Box(Modifier.fillMaxWidth().padding(vertical = 12.dp), contentAlignment = Alignment.Center) {
                        Canvas(
                            Modifier.widthIn(max = 232.dp)
                                .fillMaxWidth()
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Color.White)
                                .semantics { contentDescription = "${selected?.name ?: "平台"}登录二维码" },
                        ) {
                            // Integer module edges plus four quiet modules avoid blurred QR edges.
                            val pitch = (size.minDimension / (qr.width + 8)).toInt().coerceAtLeast(1).toFloat()
                            val inset = (size.minDimension - pitch * (qr.width + 8)) * .5f + pitch * 4
                            qr.modules.forEachIndexed { i, v ->
                                if (v.toInt() != 0) {
                                    drawRect(
                                        Color.Black,
                                        Offset(inset + i % qr.width * pitch, inset + i / qr.width * pitch),
                                        Size(pitch, pitch),
                                    )
                                }
                            }
                        }
                    }
                }
                val status = when (qr?.phase) {
                    LoginPhase.SCANNED -> "已扫码，请在平台 App 中确认"
                    LoginPhase.CONFIRMED -> "正在完成登录"
                    LoginPhase.EXPIRED -> "二维码已过期"
                    LoginPhase.FAILED -> qr.message.ifBlank { "二维码加载失败" }
                    LoginPhase.WAITING -> selected?.loginNote ?: "使用${selected?.name ?: "平台 App"}扫码"
                    else -> "正在获取二维码"
                }
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    WindowText(status, ink.copy(alpha = .65f), 12, lineHeight = 19, modifier = Modifier.weight(1f))
                    if (qr?.phase == LoginPhase.EXPIRED || qr?.phase == LoginPhase.FAILED) {
                        AccountAction(SceneGlyph.Retry, "刷新登录二维码", dark) { attempt++ }
                    }
                }
            }
        }
    }

    error?.let { WindowText(it, ink.copy(alpha = .7f), 12, lineHeight = 19) }
}

@Composable
private fun accountSurface(dark: Boolean) = MaterialTheme.colorScheme.onSurface.copy(alpha = .045f)

// Reuse the core project's platform artwork without tinting its brand colours.
@Composable
private fun PlatformMark(platform: PlatformInfo, dark: Boolean, side: Dp = 38.dp) {
    val resource = when (platform.id) {
        "netease" -> R.drawable.platform_netease
        "kugou" -> R.drawable.platform_kugou
        "qq" -> R.drawable.platform_qq
        "bodian" -> R.drawable.platform_bodian
        "qishui" -> R.drawable.platform_qishui
        else -> null
    }
    val shape = if (platform.id == "qq") CircleShape else RoundedCornerShape(side * .3f)
    Box(
        Modifier.size(side)
            .clip(shape)
            .background(Color(platform.color.toInt()).copy(alpha = .13f)),
        contentAlignment = Alignment.Center,
    ) {
        if (resource != null) {
            Image(
                painterResource(resource),
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Fit,
            )
        } else {
            WindowText(
                platform.letter,
                sceneInk(dark),
                (side.value * .45f).toInt(),
                FontWeight.SemiBold,
                lineHeight = (side.value * .63f).toInt(),
            )
        }
    }
}

@Composable
private fun LocalMusicMark(dark: Boolean, accent: Color, side: Dp = 38.dp) {
    Box(
        Modifier.size(side)
            .clip(RoundedCornerShape(side * .3f))
            .background(accent.copy(alpha = .14f)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(side * .54f)) {
            scale(size.width / 24f, size.height / 24f, Offset.Zero) {
                drawSceneGlyph(SceneGlyph.Music, accent)
            }
        }
    }
}

@Composable
private fun LocalMusicAvatar(dark: Boolean, accent: Color) {
    Box(
        Modifier.size(60.dp)
            .clip(CircleShape)
            .background(accent.copy(alpha = .14f)),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(26.dp)) {
            scale(size.width / 24f, size.height / 24f, Offset.Zero) {
                drawSceneGlyph(SceneGlyph.Music, accent)
            }
        }
    }
}

@Composable
private fun SourceCheckMark(accent: Color) {
    Canvas(Modifier.size(18.dp)) {
        scale(size.width / 24f, size.height / 24f, Offset.Zero) {
            drawSceneGlyph(SceneGlyph.Check, accent)
        }
    }
}

@Composable
private fun AccountAvatar(avatar: ImageBitmap?, dark: Boolean) {
    val ink = sceneInk(dark)
    Box(Modifier.size(60.dp).clip(CircleShape).background(accountSurface(dark)), contentAlignment = Alignment.Center) {
        if (avatar != null) {
            Image(avatar, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        } else {
            Canvas(Modifier.size(26.dp)) {
                scale(size.width / 24, size.height / 24, Offset.Zero) { drawSceneGlyph(SceneGlyph.User, ink.copy(alpha = .65f)) }
            }
        }
    }
}

@Composable
private fun AccountAction(glyph: SceneGlyph, label: String, dark: Boolean, enabled: Boolean = true, action: () -> Unit) {
    val interaction = remember { MutableInteractionSource() }
    val ink = sceneInk(dark).copy(alpha = if (enabled) .8f else .35f)
    Canvas(
        Modifier.size(40.dp)
            .semantics { contentDescription = label }
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, role = Role.Button, onClick = action),
    ) {
        val unit = 20.dp.toPx() / 24
        translate((size.width - unit * 24) / 2, (size.height - unit * 24) / 2) {
            scale(unit, unit, Offset.Zero) { drawSceneGlyph(glyph, ink) }
        }
    }
}
