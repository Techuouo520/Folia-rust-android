// Animated frosted dialog for renaming a local audio file on disk.
package io.github.techuouo520.folia

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import io.github.techuouo520.folia.bridge.FoliaBridge
import io.github.techuouo520.folia.bridge.LibraryTrack
import io.github.techuouo520.folia.spatial.SceneGlyph
import io.github.techuouo520.folia.spatial.drawSceneGlyph
import io.github.techuouo520.folia.spatial.sceneInk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
internal fun LocalRenameDialog(
    track: LibraryTrack?,
    bridge: FoliaBridge,
    frost: FrostBackdrop?,
    dark: Boolean,
    onDismiss: () -> Unit,
    onRenamed: () -> Unit,
) {
    // Keep the last active track alive during exit animation so the card scales out cleanly.
    var retained by remember { mutableStateOf(track) }
    if (track != null) retained = track
    val visible = track != null
    val activeTrack = retained ?: return

    val ink = sceneInk(dark)
    val accent = MaterialTheme.colorScheme.primary
    val scope = rememberCoroutineScope()
    val file = remember(activeTrack.path) { File(activeTrack.path) }
    val ext = remember(activeTrack.path) { file.extension }
    val initialStem = remember(activeTrack.path) { file.nameWithoutExtension }

    var input by remember(activeTrack.id, activeTrack.path) { mutableStateOf(initialStem) }
    var saving by remember(activeTrack.id, activeTrack.path) { mutableStateOf(false) }
    var error by remember(activeTrack.id, activeTrack.path) { mutableStateOf<String?>(null) }

    BackHandler(enabled = visible && !saving, onBack = onDismiss)

    Box(Modifier.fillMaxSize().zIndex(6f)) {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(220)),
            exit = fadeOut(tween(180)),
        ) {
            Box(
                Modifier.fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.34f))
                    .pointerInput(saving) { detectTapGestures { if (!saving) onDismiss() } },
            )
        }

        AnimatedVisibility(
            visible = visible,
            modifier = Modifier.align(Alignment.Center)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .imePadding()
                .padding(horizontal = 20.dp),
            enter = fadeIn(tween(200)) + scaleIn(
                initialScale = 0.88f,
                animationSpec = spring(dampingRatio = 0.78f, stiffness = 480f),
            ),
            exit = fadeOut(tween(150)) + scaleOut(
                targetScale = 0.90f,
                animationSpec = tween(150),
            ),
        ) {
            val surfaceBg = if (frost != null) {
                Modifier.frostedBackdrop(frost, dark)
            } else {
                Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)
            }
            val borderStroke = if (dark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.08f)

            Column(
                Modifier.widthIn(max = 380.dp)
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(26.dp))
                    .then(surfaceBg)
                    .border(1.dp, borderStroke, RoundedCornerShape(26.dp))
                    .pointerInput(Unit) { detectTapGestures { } }
                    .padding(horizontal = 20.dp, vertical = 18.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    WindowText(
                        "重命名本地歌曲",
                        ink,
                        19,
                        FontWeight.SemiBold,
                        lineHeight = 26,
                        modifier = Modifier.weight(1f),
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Box(
                        Modifier.size(34.dp)
                            .clip(CircleShape)
                            .background(ink.copy(alpha = 0.07f))
                            .semantics { contentDescription = "关闭重命名弹窗" }
                            .clickable(enabled = !saving, role = Role.Button, onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Canvas(Modifier.size(15.dp)) {
                            scale(size.width / 24f, size.height / 24f, Offset.Zero) {
                                drawSceneGlyph(SceneGlyph.Close, ink.copy(alpha = 0.78f))
                            }
                        }
                    }
                }

                val hint = if (ext.isNotEmpty()) {
                    "将保留 .$ext 扩展名，改名后自动按新歌名联网补全封面与歌词"
                } else {
                    "改名后将自动按新歌名联网补全封面与歌词"
                }
                WindowText(hint, ink.copy(alpha = 0.58f), 12, lineHeight = 18)

                Row(
                    Modifier.fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(ink.copy(alpha = 0.06f))
                        .border(1.dp, accent.copy(alpha = 0.35f), RoundedCornerShape(14.dp))
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BasicTextField(
                        value = input,
                        onValueChange = { input = it; error = null },
                        enabled = !saving,
                        singleLine = true,
                        cursorBrush = SolidColor(accent),
                        textStyle = TextStyle(
                            color = ink,
                            fontSize = 15.sp,
                            lineHeight = 21.sp,
                            fontWeight = FontWeight.Medium,
                        ),
                        modifier = Modifier.weight(1f),
                    )
                    if (input.isNotEmpty() && !saving) {
                        Box(
                            Modifier.size(22.dp)
                                .clip(CircleShape)
                                .background(ink.copy(alpha = 0.10f))
                                .clickable(role = Role.Button) { input = ""; error = null },
                            contentAlignment = Alignment.Center,
                        ) {
                            Canvas(Modifier.size(11.dp)) {
                                scale(size.width / 24f, size.height / 24f, Offset.Zero) {
                                    drawSceneGlyph(SceneGlyph.Close, ink.copy(alpha = 0.7f))
                                }
                            }
                        }
                    }
                }

                if (!error.isNullOrBlank()) {
                    WindowText(error!!, MaterialTheme.colorScheme.error, 12, lineHeight = 18)
                }

                Row(
                    Modifier.fillMaxWidth().padding(top = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier.weight(1f)
                            .clip(CircleShape)
                            .background(ink.copy(alpha = 0.08f))
                            .clickable(enabled = !saving, role = Role.Button, onClick = onDismiss)
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        WindowText("取消", ink.copy(alpha = 0.8f), 14, FontWeight.SemiBold, lineHeight = 20, maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
                    }
                    val trimmed = input.trim()
                    val canSave = !saving && trimmed.isNotEmpty() && !trimmed.contains('/') && !trimmed.contains('\\')
                    Box(
                        Modifier.weight(1f)
                            .clip(CircleShape)
                            .background(if (canSave) accent else accent.copy(alpha = 0.35f))
                            .clickable(enabled = canSave, role = Role.Button) {
                                saving = true
                                error = null
                                scope.launch {
                                    val failure = withContext(Dispatchers.IO) {
                                        runCatching {
                                            bridge.renameLocalTrack(activeTrack.id, trimmed)
                                        }.exceptionOrNull()?.message
                                    }
                                    saving = false
                                    if (failure == null) {
                                        onRenamed()
                                    } else {
                                        error = failure
                                    }
                                }
                            }
                            .padding(vertical = 11.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        WindowText(
                            if (saving) "保存中" else "保存",
                            Color.White,
                            14,
                            FontWeight.SemiBold,
                            lineHeight = 20,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}
