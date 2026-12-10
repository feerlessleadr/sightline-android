package com.feerlessleadr.sightline.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.ButtonDefaults
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import com.feerlessleadr.sightline.data.AlertsUi
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.feerlessleadr.sightline.data.CameraTag
import com.feerlessleadr.sightline.data.PopupEvent
import com.feerlessleadr.sightline.data.PopupTracker
import androidx.compose.runtime.SideEffect
import com.feerlessleadr.sightline.data.RecentAlert
import com.feerlessleadr.sightline.data.mergeTags
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.feerlessleadr.sightline.data.Camera
import com.feerlessleadr.sightline.data.shownGroups
import com.feerlessleadr.sightline.data.VideoStream
import com.feerlessleadr.sightline.video.StreamRequest

/** The home screen: header, the Live or Alerts tab, and the bottom tab bar. Full screen hides everything but the grid. */
@Composable
fun CameraListScreen(
    session: SessionState,
    onSelectGroup: (String?) -> Unit,
    onRefresh: () -> Unit,
    loadStill: suspend (camera: String, width: Int) -> ByteArray?,
    openVideo: suspend (id: String, size: StreamRequest?) -> VideoStream,
    onOpenCamera: (Camera) -> Unit,
    onTileSize: (group: String, size: TileSize) -> Unit,
    onArrangement: (group: String, value: GroupArrangement) -> Unit,
    onResetLayout: (group: String) -> Unit,
    onLiveVideo: (Boolean) -> Unit,
    onMotionBoxes: (Boolean) -> Unit,
    onPollStatus: suspend () -> Unit,
    onRecentAlerts: suspend () -> List<RecentAlert>,
    onSignInAgain: () -> Unit,
    onSettings: () -> Unit,
    tab: HomeTab,
    onTab: (HomeTab) -> Unit,
    alerts: AlertsUi,
    alertsListState: LazyListState,
    alertsActions: AlertsActions,
) {
    var fullScreen by rememberSaveable { mutableStateOf(false) }
    BackHandler(enabled = fullScreen) { fullScreen = false }
    // A phone on its side is short (about 360-450 dp), so the tall header and tab bar leave the cameras very little room.
    val cfg = androidx.compose.ui.platform.LocalConfiguration.current
    val compact = cfg.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE && cfg.screenHeightDp <= 540
    val nav = if (compact) session.landscapeNav else LandscapeNav.Normal
    val head = if (compact) session.landscapeHeader else LandscapeHeader.Normal
    val hideBars = compact && (nav != LandscapeNav.Normal || head != LandscapeHeader.Normal)
    SystemBarsHidden((fullScreen && tab == HomeTab.Live) || hideBars)
    val serverName = session.info.systemName ?: "Blue Iris"
    val goFullScreen = { onTab(HomeTab.Live); fullScreen = true }

    Row(
        Modifier.fillMaxSize().background(Sl.Background).then(
            if (compact) Modifier.windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)) else Modifier,
        ),
    ) {
    if (!fullScreen && nav == LandscapeNav.Rail) SightlineRail(tab) { onTab(it) }
    Column(Modifier.weight(1f).fillMaxHeight()) {
        if (!fullScreen) {
            if (head == LandscapeHeader.Normal) {
                SightlineHeader(serverName = serverName, onFullScreen = goFullScreen, onMenu = onSettings)
            } else if (tab == HomeTab.Alerts) {
                SlimHeader(serverName = serverName, onFullScreen = goFullScreen, onMenu = onSettings)
            }
        }
        Box(Modifier.weight(1f)) {
            when (tab) {
                HomeTab.Live -> LiveTab(session, onSelectGroup, onRefresh, loadStill, openVideo, onOpenCamera, onTileSize, onArrangement, onResetLayout, onLiveVideo, onMotionBoxes, onPollStatus, onRecentAlerts, onSignInAgain, fullScreen, head.takeIf { it != LandscapeHeader.Normal }, serverName, goFullScreen, onSettings)
                HomeTab.Alerts -> AlertsTab(
                    ui = alerts,
                    groups = session.cameras?.groups.orEmpty(),
                    cameras = session.cameras?.visibleCameras(null, session.showHidden).orEmpty(),
                    listState = alertsListState,
                    actions = alertsActions,
                    previewOn = session.alertPreview,
                )
            }
        }
        if (!fullScreen && nav != LandscapeNav.Rail) SightlineTabBar(tab, slim = nav == LandscapeNav.Bottom) { onTab(it) }
    }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun LiveTab(
    session: SessionState,
    onSelectGroup: (String?) -> Unit,
    onRefresh: () -> Unit,
    loadStill: suspend (camera: String, width: Int) -> ByteArray?,
    openVideo: suspend (id: String, size: StreamRequest?) -> VideoStream,
    onOpenCamera: (Camera) -> Unit,
    onTileSize: (group: String, size: TileSize) -> Unit,
    onArrangement: (group: String, value: GroupArrangement) -> Unit,
    onResetLayout: (group: String) -> Unit,
    onLiveVideo: (Boolean) -> Unit,
    onMotionBoxes: (Boolean) -> Unit,
    onPollStatus: suspend () -> Unit,
    onRecentAlerts: suspend () -> List<RecentAlert>,
    onSignInAgain: () -> Unit,
    fullScreen: Boolean,
    /** Non-null when the phone is on its side: the group row, buttons, logo, full screen and menu share one thin strip. */
    strip: LandscapeHeader?,
    serverName: String,
    onFullScreen: () -> Unit,
    onMenu: () -> Unit,
) {
    // Blue Iris's own motion/trigger state every 2 s and the latest AI results every 4 s, only while this grid is on
    // screen and the app is in front (the web app does the same). With highlights and labels off, a slow check keeps
    // the status dots and the connection banner honest.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    val wantsStatus = session.highlight || session.aiLabels
    var aiTags by remember { mutableStateOf<Map<String, CameraTag>>(emptyMap()) }
    var nowMs by remember { mutableLongStateOf(System.currentTimeMillis()) }
    val shown by rememberUpdatedState(
        session.cameras?.cameras?.filter { it.isEnabled && (!it.hidden || session.showHidden) }?.map { it.optionValue.lowercase() }?.toSet().orEmpty(),
    )
    LaunchedEffect(wantsStatus) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                onPollStatus()
                nowMs = System.currentTimeMillis()
                delay(if (wantsStatus) 2_000L else 8_000L)
            }
        }
    }
    // Pop-ups: a new detection of what the owner chose pops that camera up (only cameras in the group on screen).
    val popupConfig by rememberUpdatedState(session.popup)
    val tracker = remember { PopupTracker() }
    var popupEvent by remember { mutableStateOf<PopupEvent?>(null) }
    var gridNames by remember { mutableStateOf(emptySet<String>()) }
    LaunchedEffect(session.popup.isOn) { if (!session.popup.isOn) popupEvent = null }
    val needsAlerts = wantsStatus || session.popup.isOn
    LaunchedEffect(needsAlerts) {
        if (!needsAlerts) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val alerts = onRecentAlerts()
                if (wantsStatus) aiTags = mergeTags(aiTags, alerts) { shown.isEmpty() || it.lowercase() in shown }
                tracker.consider(alerts, popupConfig, { it.lowercase() in gridNames }, popupEvent != null)?.let { popupEvent = it }
                nowMs = System.currentTimeMillis()
                delay(4_000L)
            }
        }
    }
    // Hide while scrolling: the strip slides away as the cameras are dragged up and returns on a drag down. Fit screen
    // never scrolls, so it never hides there. Only real finger drags count, so the layout change cannot flip it back.
    var stripHidden by remember { mutableStateOf(false) }
    val hideConnection = remember {
        object : androidx.compose.ui.input.nestedscroll.NestedScrollConnection {
            override fun onPreScroll(available: androidx.compose.ui.geometry.Offset, source: androidx.compose.ui.input.nestedscroll.NestedScrollSource): androidx.compose.ui.geometry.Offset {
                if (source == androidx.compose.ui.input.nestedscroll.NestedScrollSource.UserInput) {
                    if (available.y < -4f) stripHidden = true else if (available.y > 4f) stripHidden = false
                }
                return androidx.compose.ui.geometry.Offset.Zero
            }
        }
    }
    Box(Modifier.fillMaxSize()) {
    Column(Modifier.fillMaxSize().then(if (strip == LandscapeHeader.HideOnScroll) Modifier.nestedScroll(hideConnection) else Modifier)) {
        if (!session.online) {
            Row(
                Modifier.fillMaxWidth().background(Sl.Surface2).padding(start = 14.dp, end = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Reconnecting to Blue Iris…", color = Sl.Text, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = { scope.launch { onPollStatus() } }) { Text("Try now") }
                TextButton(onClick = onSignInAgain) { Text("Sign in again") }
            }
        }
        val list = session.cameras
        val groups = list?.groups.orEmpty().shownGroups(session.hiddenGroups)
        val selected = groups.firstOrNull { it.optionValue == session.selectedGroup }
            ?: groups.firstOrNull { it.optionValue == "index" } ?: groups.firstOrNull()
        val groupKey = selected?.optionValue ?: "index"
        // The tile size is remembered separately for a phone on its side, so changing it there leaves upright alone.
        val landscape = androidx.compose.ui.platform.LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE
        val sizeKey = if (landscape) groupKey + LANDSCAPE_SUFFIX else groupKey
        val size = session.tileSizes[sizeKey] ?: TileSize.Auto
        val slim = strip != null
        val tbMod = if (slim) Modifier.height(36.dp) else Modifier
        val tbPad = if (slim) PaddingValues(horizontal = 8.dp) else ButtonDefaults.TextButtonContentPadding
        // Hide while scrolling: the strip floats over the top of the grid (the grid keeps its size and leaves room for it),
        // so sliding it away is a cheap move and the cameras are not laid out again.
        val overlay = strip == LandscapeHeader.HideOnScroll
        val hideStrip = overlay && size != TileSize.Auto && stripHidden
        var stripPx by remember { mutableIntStateOf(0) }
        val stripDp = with(androidx.compose.ui.platform.LocalDensity.current) { stripPx.toDp() }
        val stripContent: @Composable () -> Unit = {
          Column(Modifier.background(if (slim) Sl.Surface else Color.Transparent)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (slim) {
                    Spacer(Modifier.width(12.dp))
                    SlLogo(24.dp)
                }
                if (groups.size > 1) {
                    LazyRow(
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(groups, key = { it.optionValue }) { g ->
                            FilterChip(
                                selected = g.optionValue == selected?.optionValue,
                                onClick = { onSelectGroup(g.optionValue) },
                                label = { Text(g.displayName) },
                            )
                        }
                    }
                } else {
                    if (slim) {
                        Text(serverName, style = MaterialTheme.typography.titleSmall, color = Sl.Text, maxLines = 1, modifier = Modifier.weight(1f).padding(start = 8.dp))
                    } else {
                        Box(Modifier.weight(1f))
                    }
                }
                TextButton(onClick = { onTileSize(sizeKey, TileSize.entries[(size.ordinal + 1) % TileSize.entries.size]) }, modifier = tbMod, contentPadding = tbPad) {
                    Text(size.label)
                }
                TextButton(onClick = { onMotionBoxes(!session.motionBoxes) }, modifier = tbMod, contentPadding = tbPad) {
                    Text("Boxes", color = if (session.motionBoxes) Sl.Accent else Sl.Muted)
                }
                TextButton(onClick = { onLiveVideo(!session.liveVideo) }, modifier = tbMod, contentPadding = tbPad) {
                    Text(if (session.liveVideo) "Live" else "Stills")
                }
                if (slim) {
                    IconAction(Glyph.FullScreen, "Full screen", size = 38.dp, onClick = onFullScreen)
                    IconAction(Glyph.Menu, "Menu", size = 38.dp, onClick = onMenu)
                }
            }
            if (slim) Box(Modifier.fillMaxWidth().height(1.dp).background(Sl.Line))
          }
        }
        if (!overlay) AnimatedVisibility(visible = !fullScreen) { stripContent() }
        session.error?.let {
            Text(it, color = Sl.Live, modifier = Modifier.padding(16.dp))
        }
        // Pull down from the top of the grid to reload the camera list from Blue Iris (shown for at least a moment).
        var refreshing by remember { mutableStateOf(false) }
        val loading by rememberUpdatedState(session.loading)
        LaunchedEffect(refreshing) {
            if (refreshing) {
                delay(700)
                while (loading) delay(100)
                refreshing = false
            }
        }
        PullToRefreshBox(isRefreshing = refreshing, onRefresh = { refreshing = true; onRefresh() }, modifier = Modifier.fillMaxSize()) {
            val cameras = list?.visibleCameras(selected, session.showHidden).orEmpty()
            if (session.loading && list == null) {
                CircularProgressIndicator(Modifier.align(Alignment.Center))
            } else if (cameras.isEmpty() && !session.loading) {
                // Scrollable, so that it can be pulled to refresh too.
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    Text("No cameras to show. Pull down to refresh.", color = Sl.Muted, modifier = Modifier.fillMaxWidth().padding(top = 96.dp, start = 24.dp, end = 24.dp), textAlign = TextAlign.Center)
                }
            } else {
                LiveGrid(
                    group = selected,
                    cameras = cameras,
                    tileSize = size,
                    arrangement = session.arrangements[groupKey] ?: GroupArrangement(),
                    onArrangement = { onArrangement(groupKey, it) },
                    onResetLayout = { onResetLayout(groupKey) },
                    highlight = session.highlight,
                    aiLabels = session.aiLabels,
                    aiTags = aiTags,
                    nowMs = nowMs,
                    motionBoxes = session.motionBoxes,
                    motionSensitivity = session.motionSensitivity,
                    liveVideo = session.liveVideo,
                    loadStill = loadStill,
                    openVideo = openVideo,
                    onOpenCamera = onOpenCamera,
                    onDiagnostics = {},
                    topInset = if (overlay && !fullScreen) stripDp else 0.dp,
                )
            }
            if (overlay) {
                val target = if (fullScreen || hideStrip) -stripPx.toFloat() else 0f
                val offsetY by androidx.compose.animation.core.animateFloatAsState(target, label = "strip")
                Box(
                    Modifier
                        .align(Alignment.TopStart)
                        .fillMaxWidth()
                        .onSizeChanged { stripPx = it.height }
                        .graphicsLayer { translationY = offsetY },
                ) { stripContent() }
            }
        }
    }
    val allCameras = session.cameras
    val shownGroup = allCameras?.groups.orEmpty().shownGroups(session.hiddenGroups).let { g -> g.firstOrNull { it.optionValue == session.selectedGroup } ?: g.firstOrNull { it.optionValue == "index" } ?: g.firstOrNull() }
    val gridCameras = allCameras?.visibleCameras(shownGroup, session.showHidden).orEmpty()
    SideEffect { gridNames = gridCameras.map { it.optionValue.lowercase() }.toSet() }
    val popupCamera = popupEvent?.let { ev -> allCameras?.cameras?.firstOrNull { it.optionValue.equals(ev.camera, ignoreCase = true) } }
    if (popupEvent != null && popupCamera != null) {
        PopupBox(
            event = popupEvent!!,
            camera = popupCamera,
            liveVideo = session.liveVideo,
            loadStill = loadStill,
            openVideo = openVideo,
            onOpen = { popupEvent = null; onOpenCamera(popupCamera) },
            onClose = { popupEvent = null },
            modifier = Modifier.align(Alignment.Center).padding(12.dp),
        )
    }
    }
}
