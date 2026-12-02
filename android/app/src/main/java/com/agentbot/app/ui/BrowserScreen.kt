package com.agentbot.app.ui

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import kotlinx.coroutines.delay
import android.os.SystemClock
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.agentbot.app.data.ApiFormat
import com.agentbot.app.data.BrowserElementSummary
import com.agentbot.app.data.BrowserPageSnapshot
import com.agentbot.app.data.BrowserProfileInfo
import com.agentbot.app.data.BrowserTab
import com.agentbot.app.data.BrowserViewport
import com.agentbot.app.data.formatFileSize
import com.agentbot.app.ui.theme.AppSpacing
import com.agentbot.app.ui.theme.SurfaceHigh
import com.agentbot.app.ui.theme.TextSecondary
import com.agentbot.app.ui.theme.TextTertiary
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/** Server-side Chromium viewer with multi-tab strip, encrypted profiles, proxy status, and DOM reader. */
@Composable
fun BrowserScreen(vm: AppViewModel) {
    var urlDraft by remember { mutableStateOf(vm.browserUrl) }
    var urlFocused by remember { mutableStateOf(false) }
    var typeDraft by remember { mutableStateOf("") }
    var viewportSize by remember { mutableStateOf(IntSize.Zero) }
    val session = vm.browserSession
    val hasSession = session != null
    val control = session?.control ?: "user"
    val canControl = hasSession && control == "user"
    val zoom = vm.browserState.zoom
    val frame = vm.browserFrame
    // A finger-sized ring where the tap landed: the server round trip means the page reacts
    // hundreds of milliseconds later, and without this the tap looks lost
    // The picture pans locally as the finger moves; the server's scroll catches up a frame later.
    // pendingPan is what we have already asked for, so that only the confirmed part is unwound
    // when a fresh frame arrives — otherwise the page would jump twice.
    var dragOffset by remember { mutableStateOf(Offset.Zero) }
    var pendingPan by remember { mutableStateOf(Offset.Zero) }
    var tapAt by remember { mutableStateOf<Offset?>(null) }
    val tapAlpha = animateFloatAsState(if (tapAt != null) 1f else 0f, tween(180), label = "tap")

    LaunchedEffect(Unit) { vm.ensureBrowserAttached() }
    LaunchedEffect(vm.browserUrl, urlFocused) {
        if (!urlFocused) urlDraft = vm.browserUrl
    }
    DisposableEffect(Unit) { onDispose { vm.detachBrowserViewer() } }
    LaunchedEffect(frame) {
        if (pendingPan != Offset.Zero) {
            dragOffset -= pendingPan
            pendingPan = Offset.Zero
        }
    }
    LaunchedEffect(tapAt) {
        if (tapAt != null) {
            delay(200)
            tapAt = null
        }
    }

    val badges = buildList {
        session?.profile?.let { add("登录态:$it") }
        session?.proxy?.let { add("代理:$it") }
    }.joinToString(" · ")

    Column(modifier = Modifier.fillMaxSize().padding(top = 12.dp)) {
        ScreenHeader(
            title = "浏览器",
            subtitle = when {
                !hasSession -> "服务端 Chromium 远程浏览器"
                canControl -> "实时画面" + (if (badges.isNotEmpty()) " · $badges" else "")
                else -> "Agent 控制中" + (if (badges.isNotEmpty()) " · $badges" else "")
            },
            modifier = Modifier.padding(horizontal = AppSpacing.screen),
            onBack = { vm.navigate(Screen.Chat) },
        )
        if (vm.browserBusy) LoadingBar(Modifier.padding(horizontal = AppSpacing.screen))
        if (vm.browserError != null) {
            InlineNotice(
                text = vm.browserError!!,
                modifier = Modifier.padding(horizontal = AppSpacing.screen, vertical = 4.dp),
                tone = MaterialTheme.colorScheme.error,
            )
        }
        if (session?.lastDialog != null) {
            InlineNotice(
                text = "最近网页弹窗：${session.lastDialog}",
                modifier = Modifier.padding(horizontal = AppSpacing.screen, vertical = 2.dp),
            )
        }
        if (session != null && session.downloads.isNotEmpty()) {
            val latestDl = session.downloads.last()
            InlineNotice(
                text = "已下载到 ${latestDl.path}（${formatFileSize(latestDl.bytes)}）",
                modifier = Modifier.padding(horizontal = AppSpacing.screen, vertical = 2.dp),
            )
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.screen, vertical = 4.dp)
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AppIconButton(Icons.Filled.ArrowBack, "后退", enabled = canControl, onClick = { vm.browserBack() })
            AppIconButton(Icons.Filled.ArrowForward, "前进", enabled = canControl, onClick = { vm.browserForward() })
            AppIconButton(Icons.Filled.Refresh, "刷新", enabled = canControl, onClick = { vm.browserReload() })
            QuietButton(
                text = "页面内容",
                enabled = hasSession,
                onClick = { vm.openBrowserSnapshot() },
            )
            QuietButton(
                text = session?.profile?.let { "档案:$it" } ?: "登录态",
                enabled = true,
                onClick = { vm.openBrowserProfiles() },
            )
            QuietButton(
                text = "${session?.fps ?: 5} FPS",
                enabled = hasSession,
                onClick = { vm.cycleBrowserFrameRate() },
            )
            QuietButton(
                text = "${zoom}x",
                enabled = hasSession,
                onClick = { vm.cycleBrowserZoom() },
            )
            if (hasSession && canControl) {
                QuietButton(text = "交还", onClick = { vm.releaseBrowserControl() })
            }
            AppIconButton(
                Icons.Filled.Close,
                "关闭浏览器",
                enabled = hasSession,
                onClick = { vm.closeBrowser() },
            )
        }

        if (hasSession && session != null) {
            BrowserTabStrip(
                tabs = session.tabs,
                canControl = canControl && !vm.browserBusy,
                onSelect = { vm.selectBrowserTab(it) },
                onClose = { vm.closeBrowserTab(it) },
                onNewTab = { vm.newBrowserTab("") },
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = AppSpacing.screen, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = urlDraft,
                onValueChange = { urlDraft = it },
                modifier = Modifier
                    .weight(1f)
                    .onFocusChanged { urlFocused = it.isFocused },
                singleLine = true,
                placeholder = { Text("example.com 或 https://...") },
                label = { Text("地址") },
                keyboardOptions = KeyboardOptions(
                    keyboardType = KeyboardType.Uri,
                    imeAction = ImeAction.Go,
                    autoCorrectEnabled = false,
                ),
                keyboardActions = KeyboardActions(
                    onGo = {
                        if (!hasSession || canControl) vm.navigateBrowser(urlDraft)
                    },
                ),
            )
            if (hasSession && !canControl) {
                QuietButton(text = "接管", enabled = !vm.browserBusy, onClick = { vm.takeBrowserControl() })
            }
            PrimaryButton(
                text = "打开",
                enabled = (!hasSession || canControl) && !vm.browserBusy,
                onClick = { vm.navigateBrowser(urlDraft) },
            )
        }

        val viewport = session?.viewport ?: BrowserViewport()
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(horizontal = AppSpacing.screen, vertical = 6.dp)
                .background(SurfaceHigh, RoundedCornerShape(12.dp))
                .onSizeChanged { viewportSize = it }
                // `frame` must not key these: it changes 5-10 times a second, and every change
                // tears down the detector mid-gesture — which is what made dragging feel stuck
                .pointerInput(viewport, viewportSize, canControl, zoom) {
                    if (canControl) {
                        detectTapGestures(
                            onTap = { point ->
                                mapBrowserPoint(unzoom(point, viewportSize, zoom) - dragOffset, viewportSize, viewport)
                                    ?.let {
                                        tapAt = point
                                        vm.browserClick(it.first, it.second)
                                    }
                            },
                            onLongPress = { point ->
                                mapBrowserPoint(unzoom(point, viewportSize, zoom) - dragOffset, viewportSize, viewport)
                                    ?.let {
                                        tapAt = point
                                        vm.browserClick(it.first, it.second, "right")
                                    }
                            },
                        )
                    }
                }
                // One gesture loop for both pan and pinch: two separate detectors would fight
                // over the same pointers. Nothing is consumed until the finger passes the touch
                // slop, so a plain tap still reaches detectTapGestures above.
                .pointerInput(viewport, viewportSize, canControl) {
                    if (canControl) {
                        var accX = 0f
                        var accY = 0f
                        var lastFlushMs = 0L
                        fun flush(force: Boolean) {
                            val scale = browserScale(viewportSize, viewport) ?: return
                            if (!force && abs(accX) < 36f && abs(accY) < 36f) return
                            if (abs(accX) <= 4f && abs(accY) <= 4f) return
                            vm.browserScroll(-accX / (scale * vm.browserState.zoom), -accY / (scale * vm.browserState.zoom))
                            pendingPan += Offset(accX, accY)
                            accX = 0f
                            accY = 0f
                            lastFlushMs = SystemClock.uptimeMillis()
                        }
                        awaitEachGesture {
                            awaitFirstDown(requireUnconsumed = false)
                            var moved = false
                            var pinched = false
                            var startZoom = vm.browserState.zoom
                            var accumulatedZoom = 1f
                            while (true) {
                                val event = awaitPointerEvent()
                                val pressed = event.changes.count { it.pressed }
                                if (pressed == 0) break
                                val gestureZoom = event.calculateZoom()
                                val pan = event.calculatePan()
                                if (pressed >= 2 && gestureZoom != 1f) {
                                    if (!moved) {
                                        vm.beginBrowserDrag()
                                        moved = true
                                    }
                                    pinched = true
                                    accumulatedZoom *= gestureZoom
                                    vm.setBrowserZoom(startZoom * accumulatedZoom)
                                    event.changes.forEach { it.consume() }
                                    continue
                                }
                                if (!moved && pan.getDistance() <= viewConfiguration.touchSlop) continue
                                if (!moved) {
                                    vm.beginBrowserDrag()
                                    moved = true
                                }
                                accX += pan.x
                                accY += pan.y
                                val limit = max(viewportSize.height.toFloat(), 240f) * 0.9f
                                dragOffset = Offset(
                                    (dragOffset.x + pan.x).coerceIn(-limit, limit),
                                    (dragOffset.y + pan.y).coerceIn(-limit, limit),
                                )
                                event.changes.forEach { it.consume() }
                                if (SystemClock.uptimeMillis() - lastFlushMs >= 120L) flush(force = false)
                            }
                            if (moved && !pinched) flush(force = true)
                            accX = 0f
                            accY = 0f
                            if (moved) vm.endBrowserDrag()
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (frame != null) {
                Image(
                    bitmap = frame,
                    contentDescription = "浏览器画面",
                    modifier = Modifier.fillMaxSize().graphicsLayer(
                        scaleX = zoom,
                        scaleY = zoom,
                        translationX = dragOffset.x,
                        translationY = dragOffset.y,
                    ),
                    contentScale = ContentScale.Fit,
                )
                tapAt?.let { mark ->
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        drawCircle(
                            color = Color.White.copy(alpha = 0.30f * tapAlpha.value),
                            radius = 26f,
                            center = mark,
                        )
                        drawCircle(
                            color = Color.White.copy(alpha = 0.55f * tapAlpha.value),
                            radius = 26f,
                            center = mark,
                            style = Stroke(width = 2f),
                        )
                    }
                }
            } else if (!hasSession && !vm.browserBusy) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("浏览器当前未开启", color = TextSecondary)
                    PrimaryButton(text = "启动浏览器", onClick = { vm.openBrowser(urlDraft) })
                }
            } else {
                Text("正在等待浏览器画面…", color = TextSecondary)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = AppSpacing.screen, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            OutlinedTextField(
                value = typeDraft,
                onValueChange = { typeDraft = it },
                modifier = Modifier.weight(1f),
                singleLine = true,
                label = { Text("发送到当前焦点") },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (canControl && typeDraft.isNotEmpty()) {
                            vm.browserType(typeDraft)
                            typeDraft = ""
                        }
                    },
                ),
            )
            PrimaryButton(
                text = "输入",
                enabled = canControl && typeDraft.isNotEmpty(),
                onClick = {
                    vm.browserType(typeDraft)
                    typeDraft = ""
                },
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = AppSpacing.screen, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuietButton(text = "退格", enabled = canControl, onClick = { vm.browserKey("Backspace") })
            QuietButton(text = "Tab", enabled = canControl, onClick = { vm.browserKey("Tab") })
            QuietButton(text = "Esc", enabled = canControl, onClick = { vm.browserKey("Escape") })
            QuietButton(text = "回车", enabled = canControl, onClick = { vm.browserKey("Enter") })
        }
        Surface(
            // No horizontal+bottom overload exists; only horizontal+vertical or all four sides
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = AppSpacing.screen, end = AppSpacing.screen, bottom = 10.dp),
            color = Color.Transparent,
        ) {
            Text(
                text = (if (!hasSession || canControl) "" else "Agent 控制中 · ") +
                    (session?.title ?: session?.url ?: "尚未打开网页"),
                color = TextSecondary,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    if (vm.browserSnapshotOpen) {
        BrowserSnapshotDialog(
            snapshot = vm.browserSnapshot,
            busy = vm.browserSnapshotBusy,
            canControl = canControl,
            onRefresh = { vm.refreshBrowserSnapshot() },
            onDismiss = { vm.dismissBrowserSnapshot() },
            onClickElement = { vm.clickBrowserElement(it) },
            onFillElement = { idx, txt, sub -> vm.fillBrowserElement(idx, txt, sub) },
        )
    }

    if (vm.browserProfileDialogOpen) {
        BrowserProfilesDialog(
            profiles = vm.browserProfilesList,
            currentProfile = session?.profile,
            hasSession = hasSession,
            busy = vm.browserProfileBusy,
            onSaveCurrent = { vm.saveCurrentBrowserProfile(it) },
            onSwitchProfile = { vm.switchBrowserProfile(it) },
            onDeleteProfile = { vm.removeBrowserProfile(it) },
            onDismiss = { vm.dismissBrowserProfiles() },
        )
    }
}

@Composable
private fun BrowserProfilesDialog(
    profiles: List<BrowserProfileInfo>,
    currentProfile: String?,
    hasSession: Boolean,
    busy: Boolean,
    onSaveCurrent: (String) -> Unit,
    onSwitchProfile: (String) -> Unit,
    onDeleteProfile: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var nameDraft by remember(currentProfile) { mutableStateOf(currentProfile ?: "default") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("加密浏览器登录态档案") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 160.dp, max = 400.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (busy) LoadingBar()
                Text(
                    text = "登录态（Cookie 与 LocalStorage）使用服务端密钥加密保存；绑定档案后关闭或刷新会自动同步登录状态。",
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                )
                OutlinedTextField(
                    value = nameDraft,
                    onValueChange = { nameDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("档案名称（如 default / work / github）") },
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (hasSession) {
                        PrimaryButton(
                            text = "保存当前登录态",
                            enabled = !busy && nameDraft.isNotBlank(),
                            onClick = { onSaveCurrent(nameDraft) },
                        )
                    }
                    QuietButton(
                        text = "以此档案启动",
                        enabled = !busy && nameDraft.isNotBlank(),
                        onClick = { onSwitchProfile(nameDraft) },
                    )
                }
                if (profiles.isEmpty() && !busy) {
                    Text("暂无已保存的登录态档案。", color = TextTertiary, style = MaterialTheme.typography.bodySmall)
                }
                profiles.forEach { item ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (item.name == currentProfile) MaterialTheme.colorScheme.primaryContainer else SurfaceHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.name + (if (item.name == currentProfile) "（当前绑定）" else ""),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    text = "${ApiFormat.epochMsToLocalString(item.updatedAt)} · ${formatFileSize(item.bytes)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = TextSecondary,
                                )
                            }
                            QuietButton(text = "加载", enabled = !busy, onClick = { onSwitchProfile(item.name) })
                            QuietButton(text = "删除", enabled = !busy, onClick = { onDeleteProfile(item.name) })
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )
}

@Composable
private fun BrowserTabStrip(
    tabs: List<BrowserTab>,
    canControl: Boolean,
    onSelect: (Int) -> Unit,
    onClose: (Int) -> Unit,
    onNewTab: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.screen, vertical = 2.dp)
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val displayTabs = tabs.ifEmpty { listOf(BrowserTab(index = 0, active = true)) }
        displayTabs.forEach { tab ->
            val label = (tab.title?.takeIf { it.isNotBlank() } ?: tab.url?.takeIf { it.isNotBlank() } ?: "新标签页")
                .take(18)
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = if (tab.active) MaterialTheme.colorScheme.primaryContainer else SurfaceHigh,
                modifier = if (canControl && !tab.active) {
                    Modifier.clickable { onSelect(tab.index) }
                } else {
                    Modifier
                },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${tab.index + 1}. $label",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (tab.active) {
                            MaterialTheme.colorScheme.onPrimaryContainer
                        } else {
                            MaterialTheme.colorScheme.onSurface
                        },
                        maxLines = 1,
                    )
                    if (canControl) {
                        Text(
                            text = "×",
                            style = MaterialTheme.typography.labelMedium,
                            color = TextSecondary,
                            modifier = Modifier
                                .clickable { onClose(tab.index) }
                                .padding(horizontal = 2.dp),
                        )
                    }
                }
            }
        }
        if (canControl && displayTabs.size < 8) {
            QuietButton(text = "+ 新标签", enabled = true, onClick = onNewTab)
        }
    }
}

@Composable
private fun BrowserSnapshotDialog(
    snapshot: BrowserPageSnapshot?,
    busy: Boolean,
    canControl: Boolean,
    onRefresh: () -> Unit,
    onDismiss: () -> Unit,
    onClickElement: (Int) -> Unit,
    onFillElement: (Int, String, Boolean) -> Unit,
) {
    var mode by remember { mutableStateOf("text") }
    var fillTarget by remember { mutableStateOf<BrowserElementSummary?>(null) }
    var fillDraft by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(snapshot?.title?.takeIf { it.isNotBlank() } ?: "页面 DOM 内容")
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    QuietButton(
                        text = if (mode == "text") "● 正文文本" else "正文文本",
                        enabled = true,
                        onClick = { mode = "text" },
                    )
                    QuietButton(
                        text = (if (mode == "elements") "● " else "") + "交互元素 (${snapshot?.elements?.size ?: 0})",
                        enabled = true,
                        onClick = { mode = "elements" },
                    )
                }
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 180.dp, max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (busy) LoadingBar()
                if (snapshot == null && !busy) {
                    Text("尚未读取到页面内容，请点击「刷新」重试。", color = TextSecondary)
                } else if (snapshot != null && mode == "text") {
                    Text(
                        text = "滚动位置 ${snapshot.meta.scrollY}/${snapshot.meta.scrollHeight}px · 视口 ${snapshot.meta.viewportWidth}×${snapshot.meta.viewportHeight}",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextTertiary,
                    )
                    if (snapshot.headings.isNotEmpty()) {
                        Text(
                            text = "大纲：" + snapshot.headings.take(8).joinToString(" / ") { "H${it.level} ${it.text}" },
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary,
                        )
                    }
                    SelectionContainer {
                        Text(
                            text = snapshot.text.ifBlank { "（当前页面没有可见正文文本）" },
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                        )
                    }
                } else if (snapshot != null) {
                    if (!canControl) {
                        Text("当前由 Agent 控制；接管后可直接点击或填写下列元素。", style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                    }
                    if (snapshot.elements.isEmpty()) {
                        Text("当前页面未检测到可见可交互元素。", color = TextSecondary)
                    }
                    snapshot.elements.forEach { el ->
                        val isTextInput = el.tag == "input" && el.inputType !in setOf("submit", "button", "checkbox", "radio", "file") || el.tag == "textarea"
                        Surface(
                            shape = RoundedCornerShape(8.dp),
                            color = SurfaceHigh,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(8.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Text(
                                        text = "#${el.index} [${el.tag}${el.inputType?.let { ":$it" } ?: ""}] ${el.label}",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    val detail = listOfNotNull(
                                        el.value?.let { "值: $it" },
                                        el.placeholder?.let { "提示: $it" },
                                        el.href?.let { "链接: ${it.take(48)}" },
                                        if (!el.inViewport) "视口外" else null,
                                    ).joinToString(" · ")
                                    if (detail.isNotEmpty()) {
                                        Text(detail, style = MaterialTheme.typography.bodySmall, color = TextSecondary)
                                    }
                                }
                                if (canControl) {
                                    if (isTextInput) {
                                        QuietButton(
                                            text = "填写",
                                            enabled = !busy,
                                            onClick = {
                                                fillTarget = el
                                                fillDraft = if (el.value == "***") "" else el.value.orEmpty()
                                            },
                                        )
                                    } else {
                                        QuietButton(
                                            text = "点击",
                                            enabled = !busy,
                                            onClick = { onClickElement(el.index) },
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onRefresh, enabled = !busy) { Text("刷新") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("关闭") }
        },
    )

    val target = fillTarget
    if (target != null) {
        AlertDialog(
            onDismissRequest = { fillTarget = null },
            title = { Text("填写 #${target.index} ${target.label}") },
            text = {
                OutlinedTextField(
                    value = fillDraft,
                    onValueChange = { fillDraft = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = target.tag != "textarea",
                    label = { Text(target.placeholder ?: "输入文本") },
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = {
                        onFillElement(target.index, fillDraft, false)
                        fillTarget = null
                    }) { Text("仅填充") }
                    TextButton(onClick = {
                        onFillElement(target.index, fillDraft, true)
                        fillTarget = null
                    }) { Text("填充并回车") }
                }
            },
            dismissButton = {
                TextButton(onClick = { fillTarget = null }) { Text("取消") }
            },
        )
    }
}

private fun browserScale(canvas: IntSize, viewport: BrowserViewport): Float? {
    if (canvas.width <= 0 || canvas.height <= 0 || viewport.width <= 0 || viewport.height <= 0) return null
    val scale = min(canvas.width.toFloat() / viewport.width, canvas.height.toFloat() / viewport.height)
    return scale.takeIf { it > 0f }
}

/**
 * `graphicsLayer` scales around the element centre without changing layout, so a touch has to be
 * folded back through the same centre before it can be mapped onto the fixed viewport.
 */
private fun unzoom(point: Offset, size: IntSize, zoom: Float): Offset {
    if (zoom == 1f || size.width <= 0 || size.height <= 0) return point
    val cx = size.width / 2f
    val cy = size.height / 2f
    return Offset((point.x - cx) / zoom + cx, (point.y - cy) / zoom + cy)
}

/** Maps a touch in the scaled image back to the server's fixed viewport. */
private fun mapBrowserPoint(point: Offset, canvas: IntSize, viewport: BrowserViewport): Pair<Float, Float>? {
    val scale = browserScale(canvas, viewport) ?: return null
    val left = (canvas.width - viewport.width * scale) / 2f
    val top = (canvas.height - viewport.height * scale) / 2f
    if (point.x < left || point.y < top || point.x > left + viewport.width * scale || point.y > top + viewport.height * scale) {
        return null
    }
    val x = ((point.x - left) / scale).coerceIn(0f, (viewport.width - 1).toFloat())
    val y = ((point.y - top) / scale).coerceIn(0f, (viewport.height - 1).toFloat())
    return x to y
}
