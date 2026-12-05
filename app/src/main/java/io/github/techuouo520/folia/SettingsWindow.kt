package io.github.techuouo520.folia

import android.os.Build
import android.view.HapticFeedbackConstants
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Slider
import androidx.activity.compose.BackHandler
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import io.github.techuouo520.folia.bridge.FoliaBridge
import io.github.techuouo520.folia.spatial.sceneInk
import java.util.Locale
import kotlin.math.roundToInt

/** Settings typography and spacing are independent of the spatial scene's small atlas labels. */
@Composable
internal fun SettingsContents(bridge: FoliaBridge, dark: Boolean, interactive: Boolean) {
    SettingsBody(bridge,dark,interactive)
}

@Composable
private fun SettingsBody(bridge: FoliaBridge,dark: Boolean,interactive: Boolean) {
    val activity = LocalContext.current as? android.app.Activity
    val app=FoliaApp.from(LocalContext.current)
    val engine=app.audioEffects
    val settings=engine.settings
    val prefs=settings.value
    var section by remember {mutableStateOf("sound")}
    val sections=remember {listOf("sound" to "声音","playback" to "播放","appearance" to "外观","advanced" to "高级","about" to "关于")}
    var menu by remember {mutableStateOf<String?>(null)}
    LaunchedEffect(interactive) {if(!interactive) menu=null}
    BackHandler(menu!=null){menu=null}
    var quality by remember {mutableStateOf(bridge.audioQuality())}
    val qualities=remember {listOf("standard" to "标准","high" to "高品质","ultra" to "超高品质","lossless" to "无损","hires" to "Hi-Res")}
    var downloadQuality by remember {mutableStateOf(DownloadPreferences.defaultQuality(app))}
    val downloadQualities=remember {DownloadPreferences.settingsQualityOptions}
    var language by remember {mutableStateOf(bridge.languagePreference())}
    val languages=remember {listOf("system" to "跟随系统","zh-CN" to "简体中文","zh-TW" to "繁體中文","en" to "English","in" to "Bahasa Indonesia","vi" to "Tiếng Việt")}
    val ink=sceneInk(dark)
    val accent=MaterialTheme.colorScheme.primary
    Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.spacedBy(12.dp),verticalAlignment=Alignment.Top) {
        Column(Modifier.width(72.dp),verticalArrangement=Arrangement.spacedBy(6.dp)) {
            sections.forEach {(id,label)->
                val active=section==id
                val source=remember(id) {MutableInteractionSource()}
                Box(Modifier.fillMaxWidth().height(44.dp)
                    .background(if(active) accent.copy(alpha=.13f) else Color.Transparent,RoundedCornerShape(14.dp))
                    .semantics {selected=active;contentDescription=label}
                    .clickable(interactionSource=source,indication=null,role=Role.Tab) {
                        if(section!=id) {section=id;menu=null}
                    }.padding(horizontal=4.dp),contentAlignment=Alignment.Center) {
                    WindowText(label,if(active) accent else ink.copy(alpha=.62f),14,
                        if(active) FontWeight.SemiBold else FontWeight.Medium,lineHeight=20,
                        maxLines=1,softWrap=false,overflow=TextOverflow.Ellipsis)
                }
            }
        }
        Column(Modifier.weight(1f)) {
            when(section) {
                "sound" -> WindowGroup(null,dark) {
                    SettingsToggle("低频增压","仅作用于内置扬声器",prefs.enabled,dark) {
                        settings.update(settings.value.copy(enabled=it))
                    }
                    SettingsToggle("智能强度","随系统音量自动调整",prefs.smart,dark) {
                        settings.update(settings.value.copy(smart=it))
                    }
                    SettingsAdjustment(
                        title="增强强度",display=if(prefs.smart) "自动" else String.format(Locale.ROOT,"%.1f",prefs.strength),
                        value=prefs.strength/30f,range=30f,enabled=!prefs.smart,dark=dark,
                        start="0",end="30",
                    ) {settings.update(settings.value.copy(strength=it*30f))}
                }
                "playback" -> Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    WindowGroup(null,dark) {
                        SettingsDropdown("在线播放音质",quality,qualities,dark,menu=="quality"&&interactive,
                            onOpen={menu="quality"},onDismiss={menu=null}) {id->
                            if(id!=quality) {bridge.setAudioQuality(id);quality=id}
                            menu=null
                        }
                        SettingsDropdown("默认下载音质",downloadQuality,downloadQualities,dark,menu=="dl_quality"&&interactive,
                            onOpen={menu="dl_quality"},onDismiss={menu=null}) {id->
                            if(id!=downloadQuality) {DownloadPreferences.setDefaultQuality(app,id);downloadQuality=id}
                            menu=null
                        }
                    }
                    DownloadManagerCard(bridge = bridge, dark = dark, active = interactive)
                }
                "appearance" -> WindowGroup(null,dark) {
                    SettingsUiScaleSlider(
                        value = app.displaySettings.uiScalePercent,
                        dark = dark,
                        onCommit = { pct ->
                            if (pct != app.displaySettings.uiScalePercent) {
                                app.displaySettings.setUiScale(pct)
                                activity?.recreate()
                            }
                        },
                    )
                    SettingsToggle("HDR",null,app.displaySettings.hdrEnabled,dark,app.displaySettings::setHdr)
                    SettingsToggle("播放条居中展开","展开时居中，收起为圆钮仍随握持贴边",app.displaySettings.centerMusicBarEnabled,dark,app.displaySettings::setCenterMusicBar)
                    SettingsToggle("点击空白处隐藏控制","歌词页轻点空白区域可手动隐藏或唤出控制栏",app.displaySettings.lyricsTapToHideEnabled,dark,app.displaySettings::setLyricsTapToHide)
                    SettingsToggle("歌词页自动隐藏控制","播放时无操作自动隐藏浮层（横屏莫奈保留封面卡）",app.displaySettings.lyricsAutoHideEnabled,dark,app.displaySettings::setLyricsAutoHide)
                    AnimatedVisibility(
                        visible = app.displaySettings.lyricsAutoHideEnabled,
                        enter = expandVertically(tween(130, easing = FastOutSlowInEasing)) + fadeIn(tween(110)),
                        exit = shrinkVertically(tween(110, easing = FastOutSlowInEasing)) + fadeOut(tween(80)),
                    ) {
                        SettingsDetentSlider(
                            title = "自动隐藏延时",
                            value = app.displaySettings.lyricsAutoHideSeconds.coerceIn(2, 10),
                            min = 2,
                            max = 10,
                            unit = "秒",
                            dark = dark,
                            onValueChange = app.displaySettings::setLyricsAutoHideDelay,
                        )
                    }
                    SettingsToggle(
                        "桌面悬浮歌词",
                        "切到后台或其他应用时悬浮显示歌词",
                        app.displaySettings.floatingLyricsEnabled,
                        dark,
                    ) { enabled ->
                        FloatingLyricsPermission.toggleFromUi(app, app.displaySettings, enabled)
                    }
                    AnimatedVisibility(
                        visible = app.displaySettings.floatingLyricsEnabled,
                        enter = expandVertically(tween(130, easing = FastOutSlowInEasing)) + fadeIn(tween(110)),
                        exit = shrinkVertically(tween(110, easing = FastOutSlowInEasing)) + fadeOut(tween(80)),
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SettingsToggle(
                                "悬浮歌词双行显示",
                                "同时展示翻译或下一句预览",
                                app.displaySettings.floatingLyricsTwoLines,
                                dark,
                                app.displaySettings::setFloatingLyricsTwoLinesMode,
                            )
                            SettingsToggle(
                                "悬浮时保持屏幕常亮",
                                "车机或桌面听歌时防止自动熄屏",
                                app.displaySettings.floatingLyricsKeepScreenOn,
                                dark,
                                app.displaySettings::setFloatingLyricsKeepScreen,
                            )
                            SettingsDetentSlider(
                                title = "悬浮歌词字号",
                                value = app.displaySettings.floatingLyricsFontSp.coerceIn(12, 60),
                                displayValue = app.displaySettings.floatingLyricsFontSp,
                                min = 12,
                                max = 60,
                                unit = "sp",
                                dark = dark,
                                onValueChange = app.displaySettings::setFloatingLyricsFontSize,
                            )
                            Column(
                                Modifier.fillMaxWidth().padding(vertical = 6.dp),
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                WindowText("悬浮歌词配色", ink, 14, FontWeight.Medium)
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                                    FloatingLyricsColors.presets.forEachIndexed { idx, (argb, name) ->
                                        val chosen = app.displaySettings.floatingLyricsColorIndex == idx
                                        val dotInteraction = remember(idx) { MutableInteractionSource() }
                                        Box(
                                            Modifier
                                                .size(24.dp)
                                                .background(Color(argb), androidx.compose.foundation.shape.CircleShape)
                                                .border(
                                                    width = if (chosen) 2.dp else 1.dp,
                                                    color = if (chosen) accent else ink.copy(alpha = 0.28f),
                                                    shape = androidx.compose.foundation.shape.CircleShape,
                                                )
                                                .semantics { contentDescription = name; selected = chosen }
                                                .clickable(interactionSource = dotInteraction, indication = null, role = Role.RadioButton) {
                                                    app.displaySettings.setFloatingLyricsColor(idx)
                                                },
                                        )
                                    }
                                }
                            }
                            if (app.displaySettings.floatingLyricsLocked) {
                                val unlockInteraction = remember { MutableInteractionSource() }
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    WindowText("悬浮歌词当前已锁定", ink.copy(alpha = 0.6f), 12, FontWeight.Normal)
                                    WindowText(
                                        "立即解锁",
                                        accent,
                                        12,
                                        FontWeight.SemiBold,
                                        modifier = Modifier
                                            .clickable(interactionSource = unlockInteraction, indication = null, role = Role.Button) {
                                                app.displaySettings.setFloatingLyricsLock(false)
                                            }
                                            .padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                            }
                        }
                    }
                    AppearanceChoices(app.displaySettings)
                    SettingsDropdown("界面语言",language,languages,dark,menu=="language"&&interactive,
                        onOpen={menu="language"},onDismiss={menu=null}) {id->
                        if(id!=language) {bridge.setLanguagePreference(id);language=id;engine.appearanceChanged()}
                        menu=null
                    }
                }
                "advanced" -> AdvancedSettingsSection(
                    updater = app.updateManager,
                    dark = dark,
                    interactive = interactive,
                )
                else -> AboutSettingsSection(
                    updater = app.updateManager,
                    dark = dark,
                    interactive = interactive,
                    channelMenuOpen = menu == "update_channel",
                    onOpenChannelMenu = { menu = "update_channel" },
                    onDismissChannelMenu = { menu = null },
                    sourceMenuOpen = menu == "update_source",
                    onOpenSourceMenu = { menu = "update_source" },
                    onDismissSourceMenu = { menu = null },
                )
            }
        }
    }
}

@Composable
internal fun WindowGroup(title: String?,dark: Boolean,content: @Composable ColumnScope.()->Unit) {
    val ink=sceneInk(dark)
    Column(Modifier.fillMaxWidth(),verticalArrangement=Arrangement.spacedBy(9.dp)) {
        if(!title.isNullOrEmpty()) BasicText(title,Modifier.padding(start=3.dp),style=TextStyle(
            color=ink.copy(alpha=.58f),fontSize=12.sp,lineHeight=18.sp,fontWeight=FontWeight.SemiBold,letterSpacing=1.sp))
        Column(Modifier.fillMaxWidth()
            .background(MaterialTheme.colorScheme.onSurface.copy(alpha=.045f),RoundedCornerShape(20.dp))
            .padding(horizontal=16.dp,vertical=8.dp),content=content)
    }
}

@Composable
private fun SettingsToggle(title: String,detail: String?,checked: Boolean,dark: Boolean,change: (Boolean)->Unit) {
    val ink=sceneInk(dark)
    Row(Modifier.fillMaxWidth().heightIn(min=64.dp),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f).padding(vertical=10.dp),verticalArrangement=Arrangement.spacedBy(3.dp)) {
            WindowText(title,ink,15,FontWeight.Medium,lineHeight=22)
            if(detail!=null) WindowText(detail,ink.copy(alpha=.55f),12,lineHeight=18)
        }
        Switch(checked=checked,onCheckedChange=change,modifier=Modifier.semantics {contentDescription=title})
    }
}

@Composable
internal fun SettingsDropdownRow(title: String,value: String,options: List<Pair<String,String>>,dark: Boolean,
    expanded: Boolean,onOpen: ()->Unit,onDismiss: ()->Unit,onSelect: (String)->Unit) {
    SettingsDropdown(title,value,options,dark,expanded,onOpen,onDismiss,onSelect)
}

@Composable
private fun SettingsDropdown(title: String,value: String,options: List<Pair<String,String>>,dark: Boolean,
    expanded: Boolean,onOpen: ()->Unit,onDismiss: ()->Unit,onSelect: (String)->Unit) {
    val ink=sceneInk(dark)
    val accent=MaterialTheme.colorScheme.primary
    val selected=options.firstOrNull {it.first==value}?.second?:value
    val interaction=remember {MutableInteractionSource()}
    val chevronRotation by animateFloatAsState(
        targetValue = if (expanded) 180f else 0f,
        animationSpec = tween(150, easing = FastOutSlowInEasing),
        label = "dropdownChevron",
    )
    Column(Modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth().heightIn(min=64.dp).semantics(mergeDescendants=true) {
            contentDescription="$title，当前$selected";stateDescription=if(expanded) "已展开" else "已收起"
        }.clickable(interactionSource=interaction,indication=null,role=Role.DropdownList) {
            if(expanded) onDismiss() else onOpen()
        },verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f).padding(vertical=10.dp),verticalArrangement=Arrangement.spacedBy(3.dp)) {
                WindowText(title,ink,15,FontWeight.Medium,lineHeight=22)
                WindowText(selected,ink.copy(alpha=.58f),13,lineHeight=19)
            }
            Canvas(Modifier.size(44.dp).graphicsLayer { rotationZ = chevronRotation }) {
                val cx=size.width/2;val cy=size.height/2
                drawLine(ink.copy(alpha=.6f),Offset(cx-4.dp.toPx(),cy-2.dp.toPx()),Offset(cx,cy+2.dp.toPx()),1.7.dp.toPx(),StrokeCap.Round)
                drawLine(ink.copy(alpha=.6f),Offset(cx,cy+2.dp.toPx()),Offset(cx+4.dp.toPx(),cy-2.dp.toPx()),1.7.dp.toPx(),StrokeCap.Round)
            }
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(120, easing = FastOutSlowInEasing)) + fadeIn(tween(100)),
            exit = shrinkVertically(tween(100, easing = FastOutSlowInEasing)) + fadeOut(tween(80)),
        ) {
            Column(Modifier.fillMaxWidth().padding(bottom=8.dp)) {
                options.forEach {(id,label)->
                    val source=remember(id){MutableInteractionSource()}
                    Row(Modifier.fillMaxWidth().heightIn(min=48.dp)
                        .background(if(id==value) accent.copy(alpha=.10f) else Color.Transparent,RoundedCornerShape(12.dp))
                        .semantics {this.selected=id==value}
                        .clickable(interactionSource=source,indication=null,role=Role.RadioButton){onSelect(id)}
                        .padding(horizontal=12.dp,vertical=10.dp),verticalAlignment=Alignment.CenterVertically) {
                        WindowText(label,if(id==value) accent else ink,14,if(id==value) FontWeight.SemiBold else FontWeight.Normal,lineHeight=21,modifier=Modifier.weight(1f))
                        if(id==value) Canvas(Modifier.size(18.dp)) {
                            drawLine(accent,Offset(size.width*.18f,size.height*.5f),Offset(size.width*.42f,size.height*.72f),1.8.dp.toPx(),StrokeCap.Round)
                            drawLine(accent,Offset(size.width*.42f,size.height*.72f),Offset(size.width*.84f,size.height*.25f),1.8.dp.toPx(),StrokeCap.Round)
                        }
                    }
                }
            }
        }
    }
}

/** Tactile segmented bar with per-step detent dots and haptic ticks on each crossed step. */
@Composable
private fun SettingsDetentSlider(
    title: String,
    value: Int,
    min: Int,
    max: Int,
    unit: String,
    dark: Boolean,
    displayValue: Int = value,
    onValueChange: (Int) -> Unit,
) {
    val ink = sceneInk(dark)
    val accent = MaterialTheme.colorScheme.primary
    val view = LocalView.current
    val span = (max - min).coerceAtLeast(1)
    var dragging by remember { mutableStateOf(false) }
    val currentValue by rememberUpdatedState(value.coerceIn(min, max))
    val currentChange by rememberUpdatedState(onValueChange)
    val fraction by animateFloatAsState(
        targetValue = (currentValue - min).toFloat() / span.toFloat(),
        animationSpec = spring(dampingRatio = 0.78f, stiffness = Spring.StiffnessMedium),
        label = "detentSliderPos",
    )
    val thumbScale by animateFloatAsState(
        targetValue = if (dragging) 1.18f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
        label = "detentThumbScale",
    )
    fun tickHaptic() {
        val code = if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK
            else HapticFeedbackConstants.CLOCK_TICK
        view.performHapticFeedback(code)
    }
    fun updateFromX(x: Float, width: Float, pad: Float) {
        val usable = (width - pad * 2f).coerceAtLeast(1f)
        val raw = ((x - pad) / usable).coerceIn(0f, 1f)
        val next = (min + (raw * span).roundToInt()).coerceIn(min, max)
        if (next != currentValue) {
            tickHaptic()
            currentChange(next)
        }
    }
    Column(Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 10.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            WindowText(title, ink, 14, FontWeight.Medium, lineHeight = 20)
            WindowText("$displayValue $unit", accent, 14, FontWeight.SemiBold, lineHeight = 20)
        }
        Spacer(Modifier.height(6.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(34.dp)
                .semantics { contentDescription = "$title，当前 $currentValue $unit" }
                .pointerInput(min, max) {
                    detectTapGestures { offset ->
                        updateFromX(offset.x, size.width.toFloat(), 12.dp.toPx())
                    }
                }
                .pointerInput(min, max) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            dragging = true
                            updateFromX(offset.x, size.width.toFloat(), 12.dp.toPx())
                        },
                        onDragEnd = { dragging = false },
                        onDragCancel = { dragging = false },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            updateFromX(change.position.x, size.width.toFloat(), 12.dp.toPx())
                        },
                    )
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val pad = 12.dp.toPx()
                val cy = size.height / 2f
                val trackW = (size.width - pad * 2f).coerceAtLeast(1f)
                val thumbX = pad + trackW * fraction
                val trackH = 6.dp.toPx()
                // Base track
                drawLine(
                    color = ink.copy(alpha = 0.14f),
                    start = Offset(pad, cy),
                    end = Offset(pad + trackW, cy),
                    strokeWidth = trackH,
                    cap = StrokeCap.Round,
                )
                // Active filled track
                drawLine(
                    color = accent.copy(alpha = 0.85f),
                    start = Offset(pad, cy),
                    end = Offset(thumbX, cy),
                    strokeWidth = trackH,
                    cap = StrokeCap.Round,
                )
                // Discrete per-step detent dots only for short discrete ranges
                if (span <= 16) {
                    val dotRadius = 2.dp.toPx()
                    for (step in 0..span) {
                        val f = step.toFloat() / span.toFloat()
                        val x = pad + trackW * f
                        val passed = x <= thumbX + 1f
                        drawCircle(
                            color = if (passed) Color.White.copy(alpha = 0.85f) else ink.copy(alpha = 0.36f),
                            radius = dotRadius,
                            center = Offset(x, cy),
                        )
                    }
                }
                // Tactile thumb
                val r = 9.5.dp.toPx() * thumbScale
                drawCircle(
                    color = Color.Black.copy(alpha = if (dark) 0.32f else 0.14f),
                    radius = r + 1.5.dp.toPx(),
                    center = Offset(thumbX, cy + 1.dp.toPx()),
                )
                drawCircle(
                    color = Color.White,
                    radius = r,
                    center = Offset(thumbX, cy),
                )
                drawCircle(
                    color = accent,
                    radius = r * 0.45f,
                    center = Offset(thumbX, cy),
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            WindowText("$min $unit", ink.copy(alpha = 0.48f), 11, lineHeight = 16)
            WindowText("$max $unit", ink.copy(alpha = 0.48f), 11, lineHeight = 16)
        }
    }
}

// Release-committed UI density scale slider (75%..160%) with capsule fill and vertical handle.
@Composable
private fun SettingsUiScaleSlider(
    value: Int,
    dark: Boolean,
    onCommit: (Int) -> Unit,
) {
    val minPct = 75
    val maxPct = 160
    val span = (maxPct - minPct).toFloat()
    val ink = sceneInk(dark)
    val accent = MaterialTheme.colorScheme.primary
    val view = LocalView.current
    var draft by remember(value) { mutableIntStateOf(value.coerceIn(minPct, maxPct)) }
    val currentCommit by rememberUpdatedState(onCommit)
    val fraction = ((draft - minPct) / span).coerceIn(0f, 1f)

    fun hapticTick() {
        val code = if (Build.VERSION.SDK_INT >= 34) HapticFeedbackConstants.SEGMENT_TICK
            else HapticFeedbackConstants.CLOCK_TICK
        view.performHapticFeedback(code)
    }

    fun percentFromX(x: Float, width: Float, pad: Float): Int {
        val usable = (width - pad * 2f).coerceAtLeast(1f)
        val raw = ((x - pad) / usable).coerceIn(0f, 1f)
        val pct = (minPct + (raw * span).roundToInt()).coerceIn(minPct, maxPct)
        // Soft snap to 100% within ±2% so finding default scale feels effortless.
        return if (kotlin.math.abs(pct - 100) <= 2) 100 else pct
    }

    Column(Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 10.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            WindowText("界面缩放", ink, 15, FontWeight.Medium, lineHeight = 22)
            val resetInteraction = remember { MutableInteractionSource() }
            WindowText(
                text = "$draft%",
                color = if (draft == 100) ink else accent,
                size = 20,
                weight = FontWeight.SemiBold,
                lineHeight = 26,
                modifier = Modifier
                    .semantics { contentDescription = "当前界面缩放 $draft%，轻点恢复 100%" }
                    .clickable(interactionSource = resetInteraction, indication = null, enabled = draft != 100, role = Role.Button) {
                        hapticTick()
                        draft = 100
                        currentCommit(100)
                    },
            )
        }
        Spacer(Modifier.height(8.dp))
        Box(
            Modifier
                .fillMaxWidth()
                .height(34.dp)
                .semantics { contentDescription = "界面缩放滑块，当前 $draft%" }
                .pointerInput(Unit) {
                    detectTapGestures { offset ->
                        val next = percentFromX(offset.x, size.width.toFloat(), 6.dp.toPx())
                        if (next != draft) {
                            hapticTick()
                            draft = next
                        }
                        currentCommit(next)
                    }
                }
                .pointerInput(Unit) {
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            val next = percentFromX(offset.x, size.width.toFloat(), 6.dp.toPx())
                            if (next != draft) {
                                hapticTick()
                                draft = next
                            }
                        },
                        onDragEnd = { currentCommit(draft) },
                        onDragCancel = { currentCommit(draft) },
                        onHorizontalDrag = { change, _ ->
                            change.consume()
                            val next = percentFromX(change.position.x, size.width.toFloat(), 6.dp.toPx())
                            if (next != draft) {
                                if (next == 100 || next / 5 != draft / 5) hapticTick()
                                draft = next
                            }
                        },
                    )
                },
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val pad = 6.dp.toPx()
                val cy = size.height / 2f
                val trackH = 12.dp.toPx()
                val trackW = (size.width - pad * 2f).coerceAtLeast(1f)
                val handleX = pad + trackW * fraction
                val fillEnd = (handleX - 4.dp.toPx()).coerceAtLeast(pad)
                // Base capsule track
                drawLine(
                    color = ink.copy(alpha = 0.12f),
                    start = Offset(pad, cy),
                    end = Offset(pad + trackW, cy),
                    strokeWidth = trackH,
                    cap = StrokeCap.Round,
                )
                // Active filled capsule
                if (fillEnd > pad) {
                    drawLine(
                        color = accent,
                        start = Offset(pad, cy),
                        end = Offset(fillEnd, cy),
                        strokeWidth = trackH,
                        cap = StrokeCap.Round,
                    )
                }
                // Subtle 100% reference tick
                val defaultX = pad + trackW * ((100 - minPct) / span)
                if (kotlin.math.abs(defaultX - handleX) > 6.dp.toPx()) {
                    drawCircle(
                        color = if (defaultX < fillEnd) Color.White.copy(alpha = 0.55f) else ink.copy(alpha = 0.28f),
                        radius = 2.dp.toPx(),
                        center = Offset(defaultX, cy),
                    )
                }
                // Vertical minimalist handle matching reference style
                drawLine(
                    color = accent,
                    start = Offset(handleX, cy - 12.dp.toPx()),
                    end = Offset(handleX, cy + 12.dp.toPx()),
                    strokeWidth = 2.4.dp.toPx(),
                    cap = StrokeCap.Round,
                )
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            WindowText("紧凑", ink.copy(alpha = 0.48f), 11, lineHeight = 16)
            WindowText("放大", ink.copy(alpha = 0.48f), 11, lineHeight = 16)
        }
        Spacer(Modifier.height(4.dp))
        WindowText("松开滑块后按新比例重新加载界面，轻点百分比可恢复 100%", ink.copy(alpha = 0.48f), 11, lineHeight = 16)
    }
}

@Composable
private fun SettingsAdjustment(title: String,display: String,value: Float,range: Float,enabled: Boolean,
    dark: Boolean,start: String,end: String,change: (Float)->Unit) {
    val ink=sceneInk(dark)
    val opacity=if(enabled) 1f else .42f
    Column(Modifier.fillMaxWidth().padding(top=13.dp,bottom=9.dp)) {
        Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.SpaceBetween) {
            WindowText(title,ink.copy(alpha=opacity),14,FontWeight.Medium,lineHeight=22,modifier=Modifier.weight(1f))
            WindowText(display,ink.copy(alpha=opacity),20,FontWeight.Medium,lineHeight=26)
        }
        Slider(value=value*range,onValueChange={change(it/range)},valueRange=0f..range,enabled=enabled,
            modifier=Modifier.fillMaxWidth().semantics {contentDescription=title})
        Row(Modifier.fillMaxWidth(),horizontalArrangement=Arrangement.SpaceBetween) {
            WindowText(start,ink.copy(alpha=.45f*opacity),11,lineHeight=16)
            WindowText(end,ink.copy(alpha=.45f*opacity),11,lineHeight=16)
        }
    }
}

@Composable
internal fun WindowText(text: String,color: Color,size: Int,weight: FontWeight=FontWeight.Normal,
    lineHeight: Int=size+6,modifier: Modifier=Modifier,
    maxLines: Int=Int.MAX_VALUE,softWrap: Boolean=true,overflow: TextOverflow=TextOverflow.Clip) {
    BasicText(text,modifier,style=TextStyle(color=color,fontFamily=FontFamily.Default,fontSize=size.sp,
        lineHeight=lineHeight.sp,fontWeight=weight,letterSpacing=0.sp,fontFeatureSettings="tnum"),
        maxLines=maxLines,softWrap=softWrap,overflow=overflow)
}
