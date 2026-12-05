package io.github.techuouo520.folia

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.*
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.*
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.IntOffset
import io.github.techuouo520.folia.bridge.*
import io.github.techuouo520.folia.spatial.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlin.math.*

@Composable
internal fun AppCornerWindows(bridge: FoliaBridge,playerInFront: Boolean,player: @Composable ()->Unit,modifier: Modifier = Modifier,content: @Composable ()->Unit) {
    val app = FoliaApp.from(LocalContext.current)
    app.appearanceVersion
    val isLocalMode = app.homeTab == "local"
    val frost=rememberFrostBackdrop();val dark=LocalFoliaDark.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val session by produceState(SessionSnapshot(SessionPhase.RESOLVING,"","","",""),bridge,lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while(isActive){value=withContext(Dispatchers.IO){runCatching {bridge.sessionSnapshot()}.getOrDefault(value)};delay(600)}
        }
    }
    val avatar by produceState<ImageBitmap?>(null,session.provider,session.userId,session.avatarUrl) {
        value=null
        if(session.avatarUrl.isNotBlank())withContext(Dispatchers.IO) {
            val key="account:${session.provider}:${session.userId}:${session.avatarUrl}"
            bridge.requestCovers(listOf(CoverAsk(key,"",session.avatarUrl,128,128)))
            while(isActive){when(val found=bridge.coverLookup(key)){
                is CoverLookup.Ready->{value=decodeCover(found.bytes,128);break}
                is CoverLookup.Missing->break
                is CoverLookup.Pending->delay(80)
            }}
        }
    }
    val navigation=remember {CornerNavigation()}
    val viewport = LocalLyricsViewport.current
    // Keep absolute anchors alive across viewport changes; the attached gear reads
    // the very same card pose as MusicBar, so it cannot lag behind a second animator.
    val leftAnchor=rustTravel(viewport.left+10f,14.0,viewport.left+10f)
    val rightAnchor=rustTravel(viewport.width-viewport.right-10f,14.0,viewport.width-viewport.right-10f)
    val topAnchor=rustTravel(viewport.top+4f,14.0,viewport.top+4f)
    var backPressed by remember {mutableStateOf(false)}
    var playAllPressed by remember {mutableStateOf(false)}
    val turn = remember { floatArrayOf(0f,0f,0f,1f,90f) }
    val dockMotion=remember {CornerMotion().apply {bounds(CORNER_BUTTON_DIAMETER,CORNER_BUTTON_DIAMETER*2,false)}}
    val rightDockMotion=remember {CornerMotion().apply {bounds(CORNER_BUTTON_DIAMETER,CORNER_BUTTON_DIAMETER*2,false)}}
    var owner by remember {mutableStateOf<String?>(null)}
    var requested by remember {mutableStateOf<String?>(null)}
    var accountPressed by remember {mutableStateOf(false)}
    var settingsPressed by remember {mutableStateOf(false)}
    var layoutSignal by remember {mutableIntStateOf(0)}
    val frame=remember {mutableIntStateOf(0)}
    val accountMotion=remember {CornerMotion()}
    val settingsMotion=remember {CornerMotion()}
    LaunchedEffect(Unit) {
        snapshotFlow {listOf(requested,accountPressed,settingsPressed,backPressed,playAllPressed,navigation.expanded,navigation.playAllExpanded,navigation.lyricsRequested,layoutSignal)}.collectLatest {
            if(owner==null && requested!=null) owner=requested
            var last=withFrameNanos{it}
            do {
                var moving=false
                withFrameNanos {now->
                    val dt=(now-last)/1e9f;last=now
                    val dockMoving=dockMotion.step(navigation.expanded,dt)
                    val rightDockMoving=rightDockMotion.step(navigation.playAllExpanded,dt)
                    val turning = MotionKernel.backDock(turn,navigation.lyricsRequested,dt)
                    val dock = dockMotion.rect()
                    val reach = (dock.height-CORNER_BUTTON_DIAMETER).coerceAtLeast(0f)
                    accountMotion.dockBounds(dock.copy(right=dock.right+reach*turn[2],
                        bottom=dock.top+CORNER_BUTTON_DIAMETER+reach*turn[3]))
                    if (navigation.cardFusion <= 0f) settingsMotion.dockBounds(rightDockMotion.rect())
                    val a=accountMotion.step(owner=="account"&&requested==owner,dt,accountPressed||backPressed)
                    val s=settingsMotion.step(owner=="settings"&&requested==owner,dt,settingsPressed||playAllPressed)
                    moving=a||s||dockMoving||rightDockMoving||turning
                    if(owner!=null && requested!=owner && (if(owner=="account") accountMotion else settingsMotion).docked) {
                        owner=requested
                        moving=moving||owner!=null
                    }
                    frame.intValue++
                }
            }while(moving)
        }
    }
    LaunchedEffect(playerInFront) { if(playerInFront) requested=null }
    LaunchedEffect(navigation.searchOpen) { if (navigation.searchOpen) requested = null }
    LaunchedEffect(requested) { if (requested != null) navigation.closeSearch() }
    SideEffect {navigation.modalOpen=(owner!=null && !playerInFront) || navigation.searchOpen}
    PinMusicBarSide(owner != null || requested != null || settingsPressed || navigation.searchOpen)
    BackHandler(owner!=null && !playerInFront){requested=null}
    CompositionLocalProvider(LocalCornerNavigation provides navigation) {
      Box(Modifier.fillMaxSize()) {
        Box(modifier.fillMaxSize().frostSource(frost)) {
            content()
        }
        if(owner!=null) Canvas(Modifier.fillMaxSize().zIndex(1f).pointerInput(Unit){detectTapGestures{requested=null}}) {
            frame.intValue
            drawRect(Color.Black.copy(alpha=.18f*max(accountMotion.progress,settingsMotion.progress)))
        }
        listOf("account","settings").forEach {name->
            key(name) {
                val right=name=="settings"
                // Separate root siblings: the modal scrim covers both idle buttons; the active
                // window remains above the scrim, its sibling button, the player and the scene.
                val f=navigation.cardFusion.coerceIn(0f,1f)
                val panelWidth=(viewport.width-viewport.left-viewport.right-20f).coerceIn(50f,420f)
                val card=navigation.playerCard
                val buttonSize=CORNER_BUTTON_DIAMETER+(LandscapeCardButtonSize.value-CORNER_BUTTON_DIAMETER)*f
                // Size/material use the card's existing Rust fusion channel, including
                // mid-flight reversals. The expanded settings sheet remains full opacity.
                if(right && f > 0f) SideEffect {
                    settingsMotion.dockBounds(CornerRect(CORNER_BUTTON_DIAMETER-buttonSize,0f,
                        CORNER_BUTTON_DIAMETER,buttonSize))
                }
                val end=rightAnchor.floatValue*(1f-f)+(card.right-LandscapeCardButtonInset.value)*f
                val y=topAnchor.floatValue*(1f-f)+(card.top+LandscapeCardButtonInset.value)*f
                val hiddenAccount=!right && owner!="account"
                val nebbiaHidden = navigation.nebbiaChromeHidden && navigation.lyricsRequested &&
                    f <= 0.01f && owner == null && requested == null && !navigation.searchOpen
                val nebbiaAlpha by animateFloatAsState(
                    targetValue = if (nebbiaHidden) 0f else 1f,
                    animationSpec = spring(dampingRatio = Spring.DampingRatioNoBouncy, stiffness = Spring.StiffnessMediumLow),
                    label = "cornerNebbiaAlpha",
                )
                val inputHidden=(hiddenAccount && f>.01f) || nebbiaHidden
                Box(Modifier.fillMaxSize()
                    .then(if(playerInFront || inputHidden) Modifier.clearAndSetSemantics {} else Modifier)
                    .zIndex(if(owner==name) 2f else if(right && f>0f) .5f else 0f)) {
                    CornerBubble(
                        modifier=Modifier.absoluteOffset {
                            val x=if(right) end-panelWidth else leftAnchor.floatValue
                            IntOffset(x.dp.roundToPx(),(if(right) y else topAnchor.floatValue).dp.roundToPx())
                        }.wrapContentSize(Alignment.TopStart,unbounded=true).requiredWidth(panelWidth.dp)
                            .heightIn(max=(viewport.height-viewport.bottom-(if(right) y else topAnchor.floatValue)-10f).coerceAtLeast(50f).dp)
                            .graphicsLayer {
                                val baseAlpha = if(hiddenAccount) 1f-f else 1f
                                alpha = baseAlpha * nebbiaAlpha
                                if(hiddenAccount) { scaleX=1f-.12f*f; scaleY=scaleX }
                            },
                        motion=if(right) settingsMotion else accountMotion,frame=frame,
                        active=owner==name,right=right,frost=frost,dark=dark, dockEnabled=!inputHidden,
                        dockWidth=(if(right) buttonSize else CORNER_BUTTON_DIAMETER).dp,
                        dockHeight=(if(right) buttonSize else CORNER_BUTTON_DIAMETER).dp,
                        dockGlyphSize=if(right) 21.dp else null,
                        dockGlyph=if(isLocalMode) SceneGlyph.Music else SceneGlyph.User,
                        dockGlassAlpha=if(right) 1f+(LandscapeCardGlassAlpha-1f)*f else 1f,
                        dockFrost=if(right && f>0f) navigation.cardFrost else null,
                        dockFrostWeight=if(right) f else 0f,
                        dockMotion=if(right) rightDockMotion else dockMotion, backTurn=if(right) null else turn,
                        secondaryGlyph=if(right) SceneGlyph.Play else SceneGlyph.Back,
                        secondaryLabel=if(right) bridge.t("playlist.playAll") else null,
                        secondaryEnabled=if(right) navigation.playAllExpanded&&owner==null&&f<=0f else !inputHidden&&navigation.expanded&&owner==null,
                        onSecondaryPressed={if(right) playAllPressed=it else backPressed=it},
                        onSecondary=if(right) navigation::playAll else navigation::back,
                        avatar=if(right || isLocalMode) null else avatar,
                        label=if(right) "设置" else if(isLocalMode) "本地音乐" else "用户账户",
                        title=if(right) "设置" else "账户",
                        onPressed={if(right) settingsPressed=it else accountPressed=it},
                        onGeometryChanged={Snapshot.withoutReadObservation {layoutSignal++}},
                        onClick={if(!inputHidden) requested=if(requested==name) null else name},
                    ) {
                        if(right) SettingsContents(bridge,dark,requested==owner)
                        else AccountContents(bridge,session,dark,avatar,requested==owner,onDismiss={requested=null})
                    }
                }
            }
        }
        // The moving card physically occludes the corners. Only its uncovered surroundings
        // swallow new touches during travel. At rest the corner sheets can cover the mini bar.
        Box(Modifier.fillMaxSize().zIndex(if(playerInFront || navigation.queueOpen) 3f else 0f)) {
            if(playerInFront) Box(Modifier.fillMaxSize().pointerInput(Unit) {
                awaitPointerEventScope { while(true) awaitPointerEvent().changes.forEach { it.consume() } }
            })
            player()
        }
        // One unified search bubble: rests as the top-center home pill at zIndex 0,
        // and elevates above all corner capsules while morphing open or closed.
        val searchSession = if (navigation.searchOpen) navigation.searchSession else (navigation.searchSession ?: navigation.homeSearchSession)
        val showHomePill = navigation.homeSearchSession != null && !navigation.expanded && !navigation.lyricsRequested
        if (searchSession != null && (showHomePill || navigation.searchOpen || navigation.searchProgress > 0.001f)) {
            val activeSearch = if (navigation.searchOpen) (navigation.searchSession ?: searchSession) else searchSession
            val searchElevated = navigation.searchOpen || navigation.searchProgress > 0.001f
            Box(Modifier.fillMaxSize().zIndex(if (searchElevated) 4f else 0f)) {
                SpatialSearchBubble(
                    open = navigation.searchOpen,
                    showRestingPill = showHomePill,
                    bridge = bridge,
                    items = activeSearch.items,
                    playingKey = activeSearch.playingKey,
                    scopeTitle = activeSearch.scopeTitle,
                    dark = dark,
                    backdrop = frost,
                    onOpenHome = {
                        navigation.homeSearchSession?.let { navigation.openSearch(it) }
                    },
                    onDismiss = { navigation.closeSearch() },
                    onProgress = { navigation.searchProgress = it },
                    onJumpToIndex = activeSearch.onJumpToIndex,
                    onActivateItem = activeSearch.onActivateItem,
                    onPlayOnline = activeSearch.onPlayOnline,
                )
            }
        }
        if (app.localScanSheetOpen) {
            Box(Modifier.fillMaxSize().zIndex(5f)) {
                LocalScanSheet(
                    bridge = bridge,
                    frost = frost,
                    dark = dark,
                    onDismiss = { app.localScanSheetOpen = false },
                )
            }
        }
        LocalRenameDialog(
            track = app.renamingTrack,
            bridge = bridge,
            frost = frost,
            dark = dark,
            onDismiss = { app.renamingTrack = null },
            onRenamed = {
                app.renamingTrack = null
                app.libraryRevision++
            },
        )
        DownloadQualityDialog(
            track = app.downloadingTrack,
            bridge = bridge,
            frost = frost,
            dark = dark,
            onDismiss = { app.downloadingTrack = null },
            onStarted = {
                app.downloadingTrack = null
                app.downloadVersion++
            },
        )
        LaunchedEffect(app.downloadVersion) {
            var completedCount = -1
            while (true) {
                val list = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    runCatching { bridge.downloadTasks() }.getOrDefault(emptyList())
                }
                val done = list.count { it.phase == io.github.techuouo520.folia.bridge.DownloadPhase.COMPLETED }
                if (completedCount >= 0 && done > completedCount) {
                    app.libraryRevision++
                }
                completedCount = done
                val active = list.any {
                    it.phase == io.github.techuouo520.folia.bridge.DownloadPhase.QUEUED ||
                        it.phase == io.github.techuouo520.folia.bridge.DownloadPhase.DOWNLOADING
                }
                if (!active) break
                kotlinx.coroutines.delay(900L)
            }
        }
      }
    }
}

