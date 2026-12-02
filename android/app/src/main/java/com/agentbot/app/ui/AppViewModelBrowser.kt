package com.agentbot.app.ui

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.lifecycle.viewModelScope
import com.agentbot.app.data.ApiException
import com.agentbot.app.data.BrowserFrame
import com.agentbot.app.data.BrowserPageSnapshot
import com.agentbot.app.data.BrowserProfileInfo
import com.agentbot.app.data.BrowserSession
import com.agentbot.app.data.browserBack
import com.agentbot.app.data.browserForward
import com.agentbot.app.data.browserProfiles
import com.agentbot.app.data.browserReload
import com.agentbot.app.data.browserSnapshot
import com.agentbot.app.data.browserTabAction
import com.agentbot.app.data.claimBrowserControl
import com.agentbot.app.data.clickBrowser
import com.agentbot.app.data.clickBrowserElement
import com.agentbot.app.data.closeBrowser
import com.agentbot.app.data.currentBrowser
import com.agentbot.app.data.releaseBrowserControl
import com.agentbot.app.data.deleteBrowserProfile
import com.agentbot.app.data.fillBrowserElement
import com.agentbot.app.data.keyBrowser
import com.agentbot.app.data.navigateBrowser
import com.agentbot.app.data.saveBrowserProfile
import com.agentbot.app.data.scrollBrowser
import com.agentbot.app.data.setBrowserFrameRate
import com.agentbot.app.data.startBrowser
import com.agentbot.app.data.streamBrowser
import com.agentbot.app.data.typeBrowser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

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
    /** Viewer magnification: 1x, 1.5x or 2x. Only the picture scales; the viewport does not. */
    var zoom by mutableStateOf(1f)
    /** Frame rate in force before a drag raised it, so it can be restored on release. */
    var fpsBeforeDrag: Int? = null
    var streamJob: Job? = null
    var gen: Int = 0
}

val AppViewModel.browserSession: BrowserSession? get() = browserState.session
val AppViewModel.browserFrame: ImageBitmap? get() = browserState.frame
val AppViewModel.browserUrl: String get() = browserState.url
val AppViewModel.browserError: String? get() = browserState.error
val AppViewModel.browserBusy: Boolean get() = browserState.busy
val AppViewModel.browserSnapshot: BrowserPageSnapshot? get() = browserState.snapshot
val AppViewModel.browserSnapshotOpen: Boolean get() = browserState.snapshotOpen
val AppViewModel.browserSnapshotBusy: Boolean get() = browserState.snapshotBusy
val AppViewModel.browserProfilesList: List<BrowserProfileInfo> get() = browserState.profiles
val AppViewModel.browserProfileDialogOpen: Boolean get() = browserState.profileDialogOpen
val AppViewModel.browserProfileBusy: Boolean get() = browserState.profileBusy

private fun cleanBrowserUrl(raw: String?): String =
    raw?.takeUnless { it == "about:blank" }.orEmpty()

private fun normalizeClientBrowserUrl(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    if (
        Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://").containsMatchIn(trimmed) ||
        Regex("^(?:about|data|blob):", RegexOption.IGNORE_CASE).containsMatchIn(trimmed)
    ) {
        return trimmed
    }
    return "https://$trimmed"
}

private fun BrowserUiState.clearSessionFields() {
    session = null
    frame = null
    url = ""
    snapshot = null
    snapshotOpen = false
    snapshotBusy = false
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
    if (browserState.busy) return
    if (browserState.session != null && browserState.streamJob?.isActive == true) return
    openBrowser("")
}

fun AppViewModel.openBrowser(url: String = "", profile: String? = null) {
    if (browserState.busy) return
    val gen = ++browserState.gen
    browserState.busy = true
    browserState.error = null
    viewModelScope.launch {
        try {
            val requested = url.trim().takeIf { it.isNotEmpty() }?.let(::normalizeClientBrowserUrl)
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
    val session = browserState.session ?: return
    val gen = browserState.gen
    browserState.streamJob?.cancel()
    browserState.streamJob = viewModelScope.launch(Dispatchers.IO) {
        try {
            api.streamBrowser(
                conn(),
                session.id,
                onSession = { latest ->
                    withContext(Dispatchers.Main) {
                        if (gen != browserState.gen) return@withContext
                        browserState.session = latest
                        val cleaned = cleanBrowserUrl(latest.url)
                        if (cleaned.isNotEmpty()) browserState.url = cleaned
                        browserState.error = latest.error
                    }
                },
                onFrame = { frame ->
                    val image = decodeBrowserFrame(frame)
                    if (image != null) {
                        withContext(Dispatchers.Main) {
                            if (gen == browserState.gen) browserState.frame = image
                        }
                    }
                },
                onClosed = {
                    withContext(Dispatchers.Main) {
                        if (gen != browserState.gen) return@withContext
                        browserState.clearSessionFields()
                        browserState.error = "浏览器会话已关闭（可输入地址或点下方按钮重新启动）"
                    }
                },
            )
        } catch (err: CancellationException) {
            throw err
        } catch (err: ApiException) {
            withContext(Dispatchers.Main) {
                if (gen != browserState.gen) return@withContext
                if (err.code == 404) {
                    browserState.clearSessionFields()
                    browserState.error = "浏览器会话已关闭或过期，请重新打开"
                } else {
                    browserState.error = "浏览器画面断开：${err.message}"
                }
            }
        } catch (err: Exception) {
            withContext(Dispatchers.Main) {
                if (gen == browserState.gen) browserState.error = "浏览器画面断开：${err.message}"
            }
        }
    }
}

fun AppViewModel.detachBrowserViewer() {
    browserState.streamJob?.cancel()
    browserState.streamJob = null
}

/** Explicit hand-off: entering the viewer never steals control from an Agent by itself. */
/** Hands the lease back so the Agent can drive again; the App keeps watching. */
fun AppViewModel.releaseBrowserControl() {
    val session = browserState.session ?: return
    val gen = browserState.gen
    viewModelScope.launch {
        try {
            val released = api.releaseBrowserControl(conn(), session.id)
            if (gen == browserState.gen) browserState.session = released
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "交还控制权失败：${err.message}"
        }
    }
}

/**
 * A slow capture rate makes a drag feel dead: the page moves, but the next picture is up to a
 * fifth of a second away. Raise it while the finger is down, restore afterwards.
 */
fun AppViewModel.beginBrowserDrag() {
    val session = browserState.session ?: return
    if (session.fps >= 10 || browserState.fpsBeforeDrag != null) return
    browserState.fpsBeforeDrag = session.fps
    val gen = browserState.gen
    viewModelScope.launch {
        runCatching { api.setBrowserFrameRate(conn(), session.id, 10) }
            .onSuccess { if (gen == browserState.gen) browserState.session = it }
    }
}

fun AppViewModel.endBrowserDrag() {
    val restore = browserState.fpsBeforeDrag ?: return
    browserState.fpsBeforeDrag = null
    val session = browserState.session ?: return
    val gen = browserState.gen
    viewModelScope.launch {
        runCatching { api.setBrowserFrameRate(conn(), session.id, restore) }
            .onSuccess { if (gen == browserState.gen) browserState.session = it }
    }
}

/** Pinch zoom writes a continuous value; the button cycles the same field. */
fun AppViewModel.setBrowserZoom(value: Float) {
    browserState.zoom = value.coerceIn(1f, 2.5f)
}

fun AppViewModel.cycleBrowserZoom() {
    browserState.zoom = when (browserState.zoom) {
        1f -> 1.5f
        1.5f -> 2f
        else -> 1f
    }
}

fun AppViewModel.takeBrowserControl() {
    val session = browserState.session ?: return
    if (session.control == "user" || browserState.busy) return
    val gen = browserState.gen
    browserState.busy = true
    browserState.error = null
    viewModelScope.launch {
        try {
            val claimed = api.claimBrowserControl(conn(), session.id)
            if (gen == browserState.gen) browserState.session = claimed
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "接管浏览器失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.busy = false
        }
    }
}

fun AppViewModel.navigateBrowser(url: String) {
    val trimmed = url.trim()
    if (trimmed.isEmpty()) {
        browserState.error = "浏览器地址不能为空"
        return
    }
    val session = browserState.session
    if (session == null) {
        openBrowser(trimmed)
        return
    }
    val target = normalizeClientBrowserUrl(trimmed)
    val gen = browserState.gen
    browserState.busy = true
    browserState.error = null
    viewModelScope.launch {
        try {
            val updated = api.navigateBrowser(conn(), session.id, target)
            if (gen == browserState.gen) {
                browserState.session = updated
                browserState.url = cleanBrowserUrl(updated.url).ifEmpty { target }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "浏览器导航失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.busy = false
        }
    }
}

fun AppViewModel.browserClick(x: Float, y: Float, button: String = "left") {
    val session = browserState.session ?: return
    val gen = browserState.gen
    viewModelScope.launch {
        try {
            val updated = api.clickBrowser(conn(), session.id, x, y, button)
            if (gen == browserState.gen) {
                browserState.session = updated
                val cleaned = cleanBrowserUrl(updated.url)
                if (cleaned.isNotEmpty()) browserState.url = cleaned
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "浏览器点击失败：${err.message}"
        }
    }
}

fun AppViewModel.browserType(text: String) {
    val session = browserState.session ?: return
    if (text.isEmpty()) return
    val gen = browserState.gen
    viewModelScope.launch {
        try {
            val updated = api.typeBrowser(conn(), session.id, text)
            if (gen == browserState.gen) browserState.session = updated
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "浏览器输入失败：${err.message}"
        }
    }
}

fun AppViewModel.browserKey(key: String) {
    val session = browserState.session ?: return
    val gen = browserState.gen
    viewModelScope.launch {
        try {
            val updated = api.keyBrowser(conn(), session.id, key)
            if (gen == browserState.gen) {
                browserState.session = updated
                val cleaned = cleanBrowserUrl(updated.url)
                if (cleaned.isNotEmpty()) browserState.url = cleaned
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "浏览器按键失败：${err.message}"
        }
    }
}

fun AppViewModel.browserScroll(deltaX: Float, deltaY: Float) {
    val session = browserState.session ?: return
    val gen = browserState.gen
    viewModelScope.launch {
        try {
            val updated = api.scrollBrowser(conn(), session.id, deltaX, deltaY)
            if (gen == browserState.gen) browserState.session = updated
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "浏览器滚动失败：${err.message}"
        }
    }
}

fun AppViewModel.browserBack() {
    val session = browserState.session ?: return
    val gen = browserState.gen
    viewModelScope.launch {
        try {
            val updated = api.browserBack(conn(), session.id)
            if (gen == browserState.gen) {
                browserState.session = updated
                browserState.url = cleanBrowserUrl(updated.url)
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "浏览器后退失败：${err.message}"
        }
    }
}

fun AppViewModel.browserForward() {
    val session = browserState.session ?: return
    val gen = browserState.gen
    viewModelScope.launch {
        try {
            val updated = api.browserForward(conn(), session.id)
            if (gen == browserState.gen) {
                browserState.session = updated
                browserState.url = cleanBrowserUrl(updated.url)
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "浏览器前进失败：${err.message}"
        }
    }
}

fun AppViewModel.browserReload() {
    val session = browserState.session ?: return
    val gen = browserState.gen
    viewModelScope.launch {
        try {
            val updated = api.browserReload(conn(), session.id)
            if (gen == browserState.gen) {
                browserState.session = updated
                browserState.url = cleanBrowserUrl(updated.url)
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "浏览器刷新失败：${err.message}"
        }
    }
}

fun AppViewModel.cycleBrowserFrameRate() {
    val session = browserState.session ?: return
    val next = when (session.fps) {
        1, 2 -> 5
        3, 4, 5, 6, 7 -> 10
        else -> 2
    }
    val gen = browserState.gen
    viewModelScope.launch {
        try {
            val updated = api.setBrowserFrameRate(conn(), session.id, next)
            if (gen == browserState.gen) browserState.session = updated
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "切换浏览器帧率失败：${err.message}"
        }
    }
}

fun AppViewModel.openBrowserSnapshot() {
    if (browserState.session == null) return
    browserState.snapshotOpen = true
    refreshBrowserSnapshot()
}

fun AppViewModel.dismissBrowserSnapshot() {
    browserState.snapshotOpen = false
}

fun AppViewModel.refreshBrowserSnapshot() {
    val session = browserState.session ?: return
    if (browserState.snapshotBusy) return
    val gen = browserState.gen
    browserState.snapshotBusy = true
    viewModelScope.launch {
        try {
            val snap = api.browserSnapshot(conn(), session.id)
            if (gen == browserState.gen) browserState.snapshot = snap
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "读取页面内容失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.snapshotBusy = false
        }
    }
}

fun AppViewModel.clickBrowserElement(index: Int) {
    val session = browserState.session ?: return
    val gen = browserState.gen
    browserState.snapshotBusy = true
    viewModelScope.launch {
        try {
            val updated = api.clickBrowserElement(conn(), session.id, index)
            if (gen == browserState.gen) {
                browserState.session = updated
                val cleaned = cleanBrowserUrl(updated.url)
                if (cleaned.isNotEmpty()) browserState.url = cleaned
                browserState.snapshotOpen = false
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "点击页面元素失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.snapshotBusy = false
        }
    }
}

fun AppViewModel.fillBrowserElement(index: Int, text: String, submit: Boolean = false) {
    val session = browserState.session ?: return
    val gen = browserState.gen
    browserState.snapshotBusy = true
    viewModelScope.launch {
        try {
            val updated = api.fillBrowserElement(conn(), session.id, index, text, submit)
            if (gen == browserState.gen) {
                browserState.session = updated
                val cleaned = cleanBrowserUrl(updated.url)
                if (cleaned.isNotEmpty()) browserState.url = cleaned
                if (submit) {
                    browserState.snapshotOpen = false
                } else if (browserState.snapshotOpen) {
                    browserState.snapshot = runCatching { api.browserSnapshot(conn(), session.id) }.getOrNull() ?: browserState.snapshot
                }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "填写页面元素失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.snapshotBusy = false
        }
    }
}

fun AppViewModel.newBrowserTab(url: String = "") {
    val session = browserState.session ?: return
    val target = url.trim().takeIf { it.isNotEmpty() }?.let(::normalizeClientBrowserUrl)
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

private suspend fun decodeBrowserFrame(frame: BrowserFrame): ImageBitmap? = withContext(Dispatchers.Default) {
    if (frame.data.isEmpty() || frame.data.length > 12_000_000) return@withContext null
    runCatching {
        val bytes = Base64.decode(frame.data, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }.getOrNull()
}
