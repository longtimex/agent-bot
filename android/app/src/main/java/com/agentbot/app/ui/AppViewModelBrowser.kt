package com.agentbot.app.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.viewModelScope
import com.agentbot.app.data.ApiException
import com.agentbot.app.data.BrowserBookmark
import com.agentbot.app.data.BrowserFindResult
import com.agentbot.app.data.BrowserFocusedElement
import com.agentbot.app.data.BrowserFrame
import com.agentbot.app.data.BrowserHistoryItem
import com.agentbot.app.data.BrowserHitTarget
import com.agentbot.app.data.BrowserPageSnapshot
import com.agentbot.app.data.BrowserPrefsStore
import com.agentbot.app.data.BrowserProfileInfo
import com.agentbot.app.data.BrowserSearchEngine
import com.agentbot.app.data.BrowserSession
import com.agentbot.app.data.browserProfiles
import com.agentbot.app.data.browserTabAction
import com.agentbot.app.data.closeBrowser
import com.agentbot.app.data.currentBrowser
import com.agentbot.app.data.deleteBrowserProfile
import com.agentbot.app.data.navigateBrowser
import com.agentbot.app.data.saveBrowserProfile
import com.agentbot.app.data.setBrowserFrameRate
import com.agentbot.app.data.setBrowserViewport
import com.agentbot.app.data.startBrowser
import com.agentbot.app.data.streamBrowser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

private val BROWSER_RECONNECT_DELAYS_MS = longArrayOf(1_000L, 2_000L, 4_000L, 6_000L, 8_000L)

/** Isolated state holder for the server-side Chromium viewer, keeping AppViewModel lean. */
internal class BrowserUiState {
    var session by mutableStateOf<BrowserSession?>(null)
    var frame by mutableStateOf<ImageBitmap?>(null)
    var url by mutableStateOf("")
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    var snapshot by mutableStateOf<BrowserPageSnapshot?>(null)
    var snapshotOpen by mutableStateOf(false)
    var snapshotBusy by mutableStateOf(false)
    var profiles by mutableStateOf<List<BrowserProfileInfo>>(emptyList())
    var profileDialogOpen by mutableStateOf(false)
    var profileBusy by mutableStateOf(false)
    /** Viewer magnification (1f..3f) and 2D pan offset in screen pixels when zoomed in. */
    var zoom by mutableStateOf(1f)
    var panOffset by mutableStateOf(Offset.Zero)
    var fullscreen by mutableStateOf(false)
    /** Smart floating input sheet & `<select>` / file upload prompts driven by `focusedElement`. */
    var focusSheetOpen by mutableStateOf(false)
    var focusDraft by mutableStateOf("")
    var selectSheetOpen by mutableStateOf(false)
    var uploadPromptOpen by mutableStateOf(false)
    var downloadBusy by mutableStateOf(false)
    var screenshotBusy by mutableStateOf(false)
    var prefsLoaded by mutableStateOf(false)
    var bookmarks by mutableStateOf<List<BrowserBookmark>>(emptyList())
    var history by mutableStateOf<List<BrowserHistoryItem>>(emptyList())
    var searchEngine by mutableStateOf(BrowserSearchEngine.BING)
    var longPressTarget by mutableStateOf<BrowserHitTarget?>(null)
    var findOpen by mutableStateOf(false)
    var findQuery by mutableStateOf("")
    var findResult by mutableStateOf(BrowserFindResult())
    var findBusy by mutableStateOf(false)
    /** Debounce for find-as-you-type; the last keystroke wins. */
    var findJob: Job? = null
    var liveSync by mutableStateOf(true)
    var liveSyncJob: Job? = null
    var downloadsDialogOpen by mutableStateOf(false)
    var dismissedDownloadCount by mutableStateOf(0)
    var dismissedDialogText by mutableStateOf<String?>(null)
    var askAiOpen by mutableStateOf(false)
    /** ChatScreen live Mini PiP state. */
    var pipExpanded by mutableStateOf(true)
    var pipDismissedId by mutableStateOf<String?>(null)
    /** Frame rate in force before a drag raised it, so it can be restored on release. */
    var fpsBeforeDrag: Int? = null
    /** Canvas width in px: frames are decoded no larger than this (or 1080), never 2560. */
    var canvasWidthPx: Int = 0
    /** Last canvas orientation, so only a rotation clears the user's zoom (not a tab strip). */
    var lastLandscape: Boolean? = null
    var viewportSyncJob: Job? = null
    var streamJob: Job? = null
    var gen: Int = 0
}

val AppViewModel.browserSession: BrowserSession? get() = browserState.session
val AppViewModel.browserFrame: ImageBitmap? get() = browserState.frame
val AppViewModel.browserUrl: String get() = browserState.url
val AppViewModel.browserError: String? get() = browserState.error
val AppViewModel.browserBusy: Boolean get() = browserState.busy
val AppViewModel.browserZoom: Float get() = browserState.zoom
val AppViewModel.browserPanOffset: Offset get() = browserState.panOffset
val AppViewModel.browserFullscreen: Boolean get() = browserState.fullscreen
val AppViewModel.browserSnapshot: BrowserPageSnapshot? get() = browserState.snapshot
val AppViewModel.browserSnapshotOpen: Boolean get() = browserState.snapshotOpen
val AppViewModel.browserSnapshotBusy: Boolean get() = browserState.snapshotBusy
val AppViewModel.browserProfilesList: List<BrowserProfileInfo> get() = browserState.profiles
val AppViewModel.browserProfileDialogOpen: Boolean get() = browserState.profileDialogOpen
val AppViewModel.browserProfileBusy: Boolean get() = browserState.profileBusy
val AppViewModel.browserFocusSheetOpen: Boolean get() = browserState.focusSheetOpen
val AppViewModel.browserFocusDraft: String get() = browserState.focusDraft
val AppViewModel.browserSelectSheetOpen: Boolean get() = browserState.selectSheetOpen
val AppViewModel.browserUploadPromptOpen: Boolean get() = browserState.uploadPromptOpen
val AppViewModel.browserDownloadBusy: Boolean get() = browserState.downloadBusy
val AppViewModel.browserScreenshotBusy: Boolean get() = browserState.screenshotBusy
val AppViewModel.browserBookmarks: List<BrowserBookmark> get() = browserState.bookmarks
val AppViewModel.browserRecentHistory: List<BrowserHistoryItem> get() = browserState.history
val AppViewModel.browserSearchEngine: BrowserSearchEngine get() = browserState.searchEngine
val AppViewModel.browserLongPressTarget: BrowserHitTarget? get() = browserState.longPressTarget
val AppViewModel.browserFindOpen: Boolean get() = browserState.findOpen
val AppViewModel.browserFindQuery: String get() = browserState.findQuery
val AppViewModel.browserFindResult: BrowserFindResult get() = browserState.findResult
val AppViewModel.browserFindBusy: Boolean get() = browserState.findBusy
val AppViewModel.browserLiveSync: Boolean get() = browserState.liveSync
val AppViewModel.browserDownloadsDialogOpen: Boolean get() = browserState.downloadsDialogOpen
val AppViewModel.browserAskAiOpen: Boolean get() = browserState.askAiOpen
val AppViewModel.isCurrentBrowserPageBookmarked: Boolean
    get() {
        val currentUrl = browserState.url.trim()
        return currentUrl.isNotEmpty() && browserState.bookmarks.any { it.url == currentUrl }
    }
val AppViewModel.hasUnreadBrowserDownload: Boolean
    get() {
        val total = browserState.session?.downloads?.size ?: 0
        return total > 0 && total > browserState.dismissedDownloadCount
    }
val AppViewModel.visibleBrowserJsDialog: String?
    get() {
        val msg = browserState.session?.lastDialog?.takeIf { it.isNotBlank() } ?: return null
        return msg.takeIf { it != browserState.dismissedDialogText }
    }
val AppViewModel.browserPipExpanded: Boolean get() = browserState.pipExpanded
val AppViewModel.browserPipVisible: Boolean
    get() {
        val current = browserState.session ?: return false
        return browserState.pipDismissedId != current.id
    }

internal fun cleanBrowserUrl(raw: String?): String =
    raw?.takeUnless { it == "about:blank" }.orEmpty()

internal fun normalizeClientBrowserUrl(
    raw: String,
    engine: BrowserSearchEngine = BrowserSearchEngine.BING,
): String = BrowserPrefsStore.resolveOmniboxInput(raw, engine)

internal fun BrowserUiState.clearSessionFields() {
    session = null
    frame = null
    url = ""
    zoom = 1f
    panOffset = Offset.Zero
    fullscreen = false
    snapshot = null
    snapshotOpen = false
    snapshotBusy = false
    focusSheetOpen = false
    focusDraft = ""
    selectSheetOpen = false
    uploadPromptOpen = false
    longPressTarget = null
    findOpen = false
    findQuery = ""
    findResult = BrowserFindResult()
    downloadsDialogOpen = false
    dismissedDownloadCount = 0
    dismissedDialogText = null
    askAiOpen = false
}

internal fun BrowserUiState.applyFocusReaction(focused: BrowserFocusedElement?) {
    if (focused == null) {
        focusSheetOpen = false
        selectSheetOpen = false
        uploadPromptOpen = false
        return
    }
    when {
        focused.isEditable -> {
            focusDraft = if (focused.isPassword) "" else focused.value
            focusSheetOpen = true
            selectSheetOpen = false
            uploadPromptOpen = false
        }
        focused.tag == "select" && focused.options.isNotEmpty() -> {
            selectSheetOpen = true
            focusSheetOpen = false
            uploadPromptOpen = false
        }
        focused.isFile -> {
            uploadPromptOpen = true
            focusSheetOpen = false
            selectSheetOpen = false
        }
        else -> {
            focusSheetOpen = false
            selectSheetOpen = false
            uploadPromptOpen = false
        }
    }
}

fun AppViewModel.resetBrowserState() {
    browserState.gen += 1
    detachBrowserViewer()
    browserState.clearSessionFields()
    browserState.busy = false
    browserState.error = null
    browserState.profileDialogOpen = false
    browserState.profileBusy = false
}

/** Attaches or starts a viewer when entering BrowserScreen without racing `/browser <url>`. */
fun AppViewModel.ensureBrowserAttached() {
    ensureBrowserLocalPrefsLoaded()
    if (browserState.busy) return
    val current = browserState.session
    if (current != null && browserState.streamJob?.isActive == true) {
        if (current.fps < 5) {
            silent {
                val updated = api.setBrowserFrameRate(conn(), current.id, 5)
                browserState.session = updated
            }
        }
        return
    }
    openBrowser("")
}

/** Keeps a low-FPS stream alive for ChatScreen Mini PiP when an Agent or task is active. */
fun AppViewModel.onLeaveBrowserScreen() {
    browserState.fullscreen = false
    browserState.focusSheetOpen = false
    val current = browserState.session
    // Only a live task shows the chat PiP, so only a live task justifies keeping the stream.
    // "The agent still owns the page" with no task running was an invisible 2 FPS drain.
    if (current != null && hasLiveTask && browserState.pipDismissedId != current.id) {
        silent {
            if (current.fps > 2) {
                browserState.session = api.setBrowserFrameRate(conn(), current.id, 2)
            }
        }
        return
    }
    detachBrowserViewer()
}

/** Gently checks whether a live Agent task has opened the shared browser so ChatScreen can show Mini PiP. */
fun AppViewModel.probeBrowserForChatPip() {
    if (!configured || browserState.busy) return
    if (browserState.session != null && browserState.streamJob?.isActive == true) return
    silent {
        val live = api.currentBrowser(conn()) ?: return@silent
        if (browserState.pipDismissedId == live.id) return@silent
        browserState.session = live
        browserState.url = cleanBrowserUrl(live.url)
        attachBrowserViewer()
    }
}

fun AppViewModel.toggleBrowserPipExpanded() {
    browserState.pipExpanded = !browserState.pipExpanded
}

fun AppViewModel.dismissBrowserPip() {
    browserState.pipDismissedId = browserState.session?.id
    if (screen != Screen.Browser) {
        detachBrowserViewer()
    }
}

fun AppViewModel.openBrowserFromPip() {
    browserState.pipDismissedId = null
    navigate(Screen.Browser)
}

fun AppViewModel.openBrowser(url: String = "", profile: String? = null) {
    if (browserState.busy) return
    val gen = ++browserState.gen
    browserState.busy = true
    browserState.error = null
    browserState.pipDismissedId = null
    viewModelScope.launch {
        try {
            ensureBrowserLocalPrefsLoaded()
            val requested = url.trim().takeIf { it.isNotEmpty() }?.let { normalizeClientBrowserUrl(it, browserState.searchEngine) }
            val cleanProfile = profile?.trim()?.takeIf { it.isNotEmpty() }
            if (cleanProfile != null) {
                val started = api.startBrowser(conn(), requested, cleanProfile)
                if (gen != browserState.gen) return@launch
                browserState.session = started
                browserState.url = cleanBrowserUrl(started.url).ifEmpty { requested.orEmpty() }
                attachBrowserViewer()
            } else {
                val existing = api.currentBrowser(conn())
                if (existing != null) {
                    if (gen != browserState.gen) return@launch
                    browserState.session = existing
                    browserState.url = requested ?: cleanBrowserUrl(existing.url)
                    attachBrowserViewer()
                    if (requested != null) {
                        if (existing.control != "user") {
                            browserState.error = "当前由 Agent 控制；请先点「接管」再打开新地址"
                        } else {
                            val updated = api.navigateBrowser(conn(), existing.id, requested)
                            if (gen == browserState.gen) {
                                browserState.session = updated
                                browserState.url = cleanBrowserUrl(updated.url).ifEmpty { requested }
                            }
                        }
                    }
                } else {
                    val created = api.startBrowser(conn(), requested)
                    if (gen != browserState.gen) return@launch
                    browserState.session = created
                    browserState.url = cleanBrowserUrl(created.url).ifEmpty { requested.orEmpty() }
                    attachBrowserViewer()
                }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "打开浏览器失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.busy = false
        }
    }
}

fun AppViewModel.attachBrowserViewer() {
    val initialSession = browserState.session ?: return
    val sessionId = initialSession.id
    val gen = browserState.gen
    browserState.streamJob?.cancel()
    browserState.streamJob = viewModelScope.launch(Dispatchers.IO) {
        var attempt = 0
        while (gen == browserState.gen) {
            var closedCleanly = false
            try {
                api.streamBrowser(
                    conn(),
                    sessionId,
                    onSession = { latest ->
                        attempt = 0
                        withContext(Dispatchers.Main) {
                            if (gen != browserState.gen) return@withContext
                            browserState.session = latest
                            val cleaned = cleanBrowserUrl(latest.url)
                            if (cleaned.isNotEmpty()) {
                                browserState.url = cleaned
                                recordBrowserHistory(cleaned, latest.title)
                            }
                            browserState.error = latest.error
                        }
                    },
                    onFrame = { frame ->
                        attempt = 0
                        val image = decodeBrowserFrame(frame, browserState.canvasWidthPx)
                        if (image != null) {
                            withContext(Dispatchers.Main) {
                                if (gen == browserState.gen) {
                                    browserState.frame = image
                                    if (browserState.error?.startsWith("画面连接中断") == true) {
                                        browserState.error = browserState.session?.error
                                    }
                                }
                            }
                        }
                    },
                    onClosed = {
                        closedCleanly = true
                        withContext(Dispatchers.Main) {
                            if (gen != browserState.gen) return@withContext
                            browserState.clearSessionFields()
                            browserState.error = "浏览器会话已关闭（可输入地址或点下方按钮重新启动）"
                        }
                    },
                )
                if (closedCleanly) break
            } catch (err: CancellationException) {
                throw err
            } catch (err: ApiException) {
                if (err.code == 404 || err.code == 401 || err.code == 403) {
                    withContext(Dispatchers.Main) {
                        if (gen != browserState.gen) return@withContext
                        if (err.code == 404) {
                            browserState.clearSessionFields()
                            browserState.error = "浏览器会话已关闭或过期，请重新打开"
                        } else {
                            browserState.error = "浏览器画面断开：${err.message}"
                        }
                    }
                    break
                }
                if (attempt >= BROWSER_RECONNECT_DELAYS_MS.size) {
                    withContext(Dispatchers.Main) {
                        if (gen == browserState.gen) browserState.error = "浏览器画面断开：${err.message}"
                    }
                    break
                }
            } catch (err: Exception) {
                if (attempt >= BROWSER_RECONNECT_DELAYS_MS.size) {
                    withContext(Dispatchers.Main) {
                        if (gen == browserState.gen) browserState.error = "浏览器画面断开：${err.message}"
                    }
                    break
                }
            }
            val backoff = BROWSER_RECONNECT_DELAYS_MS[attempt.coerceAtMost(BROWSER_RECONNECT_DELAYS_MS.lastIndex)]
            attempt += 1
            withContext(Dispatchers.Main) {
                if (gen == browserState.gen && browserState.session != null) {
                    browserState.error = "画面连接中断，正在自动重连（第 $attempt 次）…"
                }
            }
            delay(backoff)
        }
    }
}

/** Dismisses a sticky error banner without waiting for the next action to clear it. */
fun AppViewModel.dismissBrowserError() {
    browserState.error = null
}

/** Re-attaches the frame stream after it gave up, without reopening the browser session. */
fun AppViewModel.retryBrowserStream() {
    val session = browserState.session ?: return
    if (browserState.streamJob?.isActive == true) return
    browserState.error = null
    attachBrowserViewer()
    silent {
        if (session.fps < 5) {
            browserState.session = api.setBrowserFrameRate(conn(), session.id, 5)
        }
    }
}

fun AppViewModel.detachBrowserViewer() {
    browserState.viewportSyncJob?.cancel()
    browserState.viewportSyncJob = null
    browserState.liveSyncJob?.cancel()
    browserState.liveSyncJob = null
    browserState.streamJob?.cancel()
    browserState.streamJob = null
}

/** Matches server mobile viewport aspect ratio to the phone's canvas so black sidebars disappear. */
fun AppViewModel.syncBrowserViewportToCanvas(canvasWidthPx: Int, canvasHeightPx: Int) {
    browserState.canvasWidthPx = canvasWidthPx
    val session = browserState.session ?: return
    if (!session.viewport.mobile || canvasWidthPx < 120 || canvasHeightPx < 120) return
    // Match the canvas aspect in both orientations. A fixed 412px width letterboxed a landscape
    // phone into a 412x360 strip with wide empty bars on either side.
    val landscape = canvasWidthPx > canvasHeightPx
    // A rotation invalidates the zoom anchor and can leave the page half off-screen; a tab strip
    // appearing changes the canvas too, but must not throw the user's zoom away.
    if (browserState.lastLandscape != null && browserState.lastLandscape != landscape) {
        browserState.zoom = 1f
        browserState.panOffset = Offset.Zero
    }
    browserState.lastLandscape = landscape
    val base = 412
    val targetWidth: Int
    val targetHeight: Int
    if (landscape) {
        targetHeight = base
        targetWidth = ((base.toFloat() * canvasWidthPx.toFloat()) / canvasHeightPx.toFloat())
            .roundToInt()
            .coerceIn(560, 1_280)
    } else {
        targetWidth = base
        targetHeight = ((base.toFloat() * canvasHeightPx.toFloat()) / canvasWidthPx.toFloat())
            .roundToInt()
            .coerceIn(360, 1_040)
    }
    if (
        abs(session.viewport.height - targetHeight) < 28 &&
        abs(session.viewport.width - targetWidth) < 28
    ) {
        return
    }
    val gen = browserState.gen
    browserState.viewportSyncJob?.cancel()
    browserState.viewportSyncJob = viewModelScope.launch {
        delay(220)
        if (gen != browserState.gen) return@launch
        val latest = browserState.session ?: return@launch
        if (!latest.viewport.mobile) return@launch
        if (abs(latest.viewport.height - targetHeight) < 28 && abs(latest.viewport.width - targetWidth) < 28) {
            return@launch
        }
        runCatching {
            api.setBrowserViewport(conn(), latest.id, targetWidth, targetHeight, latest.viewport.dpr, true)
        }.onSuccess {
            if (gen == browserState.gen) browserState.session = it
        }
    }
}

fun AppViewModel.toggleBrowserDesktopMode() {
    val session = browserState.session ?: return
    if (browserState.busy) return
    val nextMobile = !session.viewport.mobile
    val nextWidth = if (nextMobile) 412 else 1_280
    val nextHeight = if (nextMobile) 780 else 800
    val gen = browserState.gen
    browserState.busy = true
    browserState.zoom = 1f
    browserState.panOffset = Offset.Zero
    viewModelScope.launch {
        try {
            val updated = api.setBrowserViewport(conn(), session.id, nextWidth, nextHeight, session.viewport.dpr, nextMobile)
            if (gen == browserState.gen) {
                browserState.session = updated
                showToast(if (nextMobile) "已切换为手机版视口" else "已切换为桌面版视口 (1280×800)")
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "切换视口模式失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.busy = false
        }
    }
}

fun AppViewModel.toggleBrowserHdMode() {
    val session = browserState.session ?: return
    if (browserState.busy) return
    val nextDpr = if (session.viewport.dpr >= 2) 1 else 2
    val gen = browserState.gen
    browserState.busy = true
    viewModelScope.launch {
        try {
            val updated = api.setBrowserViewport(
                conn(),
                session.id,
                session.viewport.width,
                session.viewport.height,
                nextDpr,
                session.viewport.mobile,
            )
            if (gen == browserState.gen) {
                browserState.session = updated
                showToast(if (nextDpr == 2) "已开启高清渲染 (HD 2x)" else "已切换为省流标清 (SD 1x)")
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "切换清晰度失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.busy = false
        }
    }
}

fun AppViewModel.toggleBrowserFullscreen() {
    browserState.fullscreen = !browserState.fullscreen
}

fun AppViewModel.setBrowserZoomAndPan(zoom: Float, pan: Offset) {
    val clampedZoom = zoom.coerceIn(1f, 3f)
    browserState.zoom = clampedZoom
    browserState.panOffset = if (clampedZoom <= 1.01f) Offset.Zero else pan
}

fun AppViewModel.cycleBrowserZoom() {
    val next = when {
        browserState.zoom < 1.4f -> 1.75f
        browserState.zoom < 2.2f -> 2.5f
        else -> 1f
    }
    browserState.zoom = next
    if (next == 1f) browserState.panOffset = Offset.Zero
}

fun AppViewModel.resetBrowserZoom() {
    browserState.zoom = 1f
    browserState.panOffset = Offset.Zero
}

fun AppViewModel.newBrowserTab(url: String = "") {
    val session = browserState.session ?: return
    val target = url.trim().takeIf { it.isNotEmpty() }?.let { normalizeClientBrowserUrl(it, browserState.searchEngine) }
    val gen = browserState.gen
    browserState.busy = true
    browserState.error = null
    viewModelScope.launch {
        try {
            val res = api.browserTabAction(conn(), session.id, "new", url = target)
            if (gen == browserState.gen && res.browser != null) {
                browserState.session = res.browser
                browserState.url = cleanBrowserUrl(res.browser.url).ifEmpty { target.orEmpty() }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "新建标签页失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.busy = false
        }
    }
}

fun AppViewModel.selectBrowserTab(index: Int) {
    val session = browserState.session ?: return
    val gen = browserState.gen
    browserState.busy = true
    browserState.error = null
    viewModelScope.launch {
        try {
            val res = api.browserTabAction(conn(), session.id, "select", index = index)
            if (gen == browserState.gen && res.browser != null) {
                browserState.session = res.browser
                browserState.url = cleanBrowserUrl(res.browser.url)
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "切换标签页失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.busy = false
        }
    }
}

fun AppViewModel.closeBrowserTab(index: Int) {
    val session = browserState.session ?: return
    val gen = browserState.gen
    browserState.busy = true
    browserState.error = null
    viewModelScope.launch {
        try {
            val res = api.browserTabAction(conn(), session.id, "close", index = index)
            if (gen == browserState.gen) {
                if (res.closed || res.browser == null) {
                    detachBrowserViewer()
                    browserState.clearSessionFields()
                } else {
                    browserState.session = res.browser
                    browserState.url = cleanBrowserUrl(res.browser.url)
                }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "关闭标签页失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.busy = false
        }
    }
}

fun AppViewModel.openBrowserProfiles() {
    browserState.profileDialogOpen = true
    refreshBrowserProfiles()
}

fun AppViewModel.dismissBrowserProfiles() {
    browserState.profileDialogOpen = false
}

fun AppViewModel.refreshBrowserProfiles() {
    if (browserState.profileBusy) return
    browserState.profileBusy = true
    viewModelScope.launch {
        try {
            browserState.profiles = api.browserProfiles(conn())
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            browserState.error = "读取登录态档案失败：${err.message}"
        } finally {
            browserState.profileBusy = false
        }
    }
}

fun AppViewModel.saveCurrentBrowserProfile(name: String) {
    val session = browserState.session ?: return
    val trimmed = name.trim()
    if (trimmed.isEmpty()) {
        browserState.error = "登录态档案名不能为空"
        return
    }
    val gen = browserState.gen
    browserState.profileBusy = true
    viewModelScope.launch {
        try {
            val saved = api.saveBrowserProfile(conn(), session.id, trimmed)
            if (gen == browserState.gen) {
                browserState.session = saved.browser
                browserState.profiles = runCatching { api.browserProfiles(conn()) }.getOrNull() ?: browserState.profiles
                showToast("已加密保存登录态档案：${saved.profile.name}")
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "保存登录态档案失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.profileBusy = false
        }
    }
}

fun AppViewModel.switchBrowserProfile(name: String) {
    val trimmed = name.trim()
    if (trimmed.isEmpty()) return
    browserState.profileDialogOpen = false
    openBrowser(browserState.url, trimmed)
}

fun AppViewModel.removeBrowserProfile(name: String) {
    if (browserState.profileBusy) return
    browserState.profileBusy = true
    viewModelScope.launch {
        try {
            api.deleteBrowserProfile(conn(), name)
            browserState.profiles = api.browserProfiles(conn())
            showToast("已删除登录态档案：$name")
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            browserState.error = "删除登录态档案失败：${err.message}"
        } finally {
            browserState.profileBusy = false
        }
    }
}

fun AppViewModel.closeBrowser() {
    val session = browserState.session
    browserState.gen += 1
    detachBrowserViewer()
    browserState.clearSessionFields()
    browserState.busy = false
    if (session == null) return
    viewModelScope.launch {
        try {
            api.closeBrowser(conn(), session.id)
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            browserState.error = "关闭浏览器失败：${err.message}"
        }
    }
}

private suspend fun decodeBrowserFrame(frame: BrowserFrame, canvasWidthPx: Int): ImageBitmap? =
    withContext(Dispatchers.Default) {
        if (frame.data.isEmpty() || frame.data.length > 16_000_000) return@withContext null
        runCatching {
            val bytes = Base64.decode(frame.data, Base64.DEFAULT)
            // A desktop/HD frame can be 2560px wide: decoding it whole costs ~16MB per frame and
            // makes the collector stutter at 5 FPS. Keep at least the canvas width so 3x zoom
            // still has pixels to show, and halve anything wider.
            val target = max(canvasWidthPx, 1_080)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= target) sample *= 2
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)?.asImageBitmap()
        }.getOrNull()
    }
