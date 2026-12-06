package com.agentbot.app.ui

import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.lifecycle.viewModelScope
import com.agentbot.app.data.BrowserBookmark
import com.agentbot.app.data.BrowserFindResult
import com.agentbot.app.data.BrowserHistoryItem
import com.agentbot.app.data.BrowserPrefsStore
import com.agentbot.app.data.BrowserSearchEngine
import com.agentbot.app.data.ShareIntents
import com.agentbot.app.data.clickBrowser
import com.agentbot.app.data.downloadBrowserScreenshotTo
import com.agentbot.app.data.fillFocusedBrowser
import com.agentbot.app.data.findInBrowser
import com.agentbot.app.data.inspectBrowserAt
import com.agentbot.app.data.releaseBrowserControl
import com.agentbot.app.data.scrollBrowser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

internal fun AppViewModel.ensureBrowserLocalPrefsLoaded() {
    if (browserState.prefsLoaded) return
    browserState.prefsLoaded = true
    browserState.bookmarks = BrowserPrefsStore.loadBookmarks(appContext)
    browserState.history = BrowserPrefsStore.loadHistory(appContext)
    browserState.searchEngine = BrowserPrefsStore.loadSearchEngine(appContext)
}

internal fun AppViewModel.recordBrowserHistory(rawUrl: String?, title: String?) {
    val url = rawUrl?.trim().orEmpty()
    if (!url.startsWith("http://") && !url.startsWith("https://")) return
    ensureBrowserLocalPrefsLoaded()
    val cleanTitle = title?.trim()?.takeUnless { it == "about:blank" }.orEmpty()
    val existingTop = browserState.history.firstOrNull()
    if (existingTop != null && existingTop.url == url && (cleanTitle.isEmpty() || existingTop.title == cleanTitle)) {
        return
    }
    val entry = BrowserHistoryItem(
        url = url,
        title = cleanTitle.ifEmpty { existingTop?.takeIf { it.url == url }?.title.orEmpty() },
        visitedAt = serverNow(),
    )
    val updated = listOf(entry) + browserState.history.filterNot { it.url == url }.take(29)
    browserState.history = updated
    BrowserPrefsStore.saveHistory(appContext, updated)
}

fun AppViewModel.toggleCurrentPageBookmark() {
    ensureBrowserLocalPrefsLoaded()
    val url = browserState.url.trim()
    if (url.isEmpty()) {
        showToast("当前没有可收藏的网页地址")
        return
    }
    val exists = browserState.bookmarks.any { it.url == url }
    val updated = if (exists) {
        browserState.bookmarks.filterNot { it.url == url }
    } else {
        val title = browserState.session?.title?.trim()?.takeIf { it.isNotEmpty() } ?: url
        listOf(BrowserBookmark(url = url, title = title, addedAt = serverNow())) + browserState.bookmarks
    }
    browserState.bookmarks = updated
    BrowserPrefsStore.saveBookmarks(appContext, updated)
    showToast(if (exists) "已取消收藏该网页" else "★ 已添加到浏览器书签")
}

fun AppViewModel.removeBrowserBookmark(url: String) {
    ensureBrowserLocalPrefsLoaded()
    val updated = browserState.bookmarks.filterNot { it.url == url }
    browserState.bookmarks = updated
    BrowserPrefsStore.saveBookmarks(appContext, updated)
}

fun AppViewModel.removeBrowserHistoryItem(url: String) {
    ensureBrowserLocalPrefsLoaded()
    val updated = browserState.history.filterNot { it.url == url }
    browserState.history = updated
    BrowserPrefsStore.saveHistory(appContext, updated)
}

fun AppViewModel.clearBrowserHistory() {
    browserState.history = emptyList()
    BrowserPrefsStore.saveHistory(appContext, emptyList())
    showToast("已清空最近浏览记录")
}

fun AppViewModel.chooseBrowserSearchEngine(engine: BrowserSearchEngine) {
    browserState.searchEngine = engine
    BrowserPrefsStore.saveSearchEngine(appContext, engine)
}

fun AppViewModel.toggleBrowserLiveSync() {
    browserState.liveSync = !browserState.liveSync
    if (!browserState.liveSync) browserState.liveSyncJob?.cancel()
}

internal fun AppViewModel.scheduleLiveFocusSync(draft: String) {
    browserState.liveSyncJob?.cancel()
    if (!browserState.liveSync) return
    val session = browserState.session ?: return
    val focused = session.focusedElement ?: return
    if (!focused.isEditable || focused.isPassword || focused.multiline || session.control != "user") return
    val gen = browserState.gen
    browserState.liveSyncJob = viewModelScope.launch {
        delay(340)
        if (gen != browserState.gen || !browserState.focusSheetOpen) return@launch
        val current = browserState.session ?: return@launch
        if (current.control != "user" || current.focusedElement?.isEditable != true) return@launch
        runCatching {
            api.fillFocusedBrowser(conn(), current.id, draft, submit = false)
        }.onSuccess { updated ->
            if (gen == browserState.gen) browserState.session = updated
        }
    }
}

fun AppViewModel.inspectBrowserLongPress(x: Float, y: Float) {
    val session = browserState.session ?: return
    val gen = browserState.gen
    viewModelScope.launch {
        try {
            val res = api.inspectBrowserAt(conn(), session.id, x, y)
            if (gen == browserState.gen) {
                browserState.session = res.browser
                browserState.longPressTarget = res.target
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "读取长按元素失败：${err.message}"
        }
    }
}

fun AppViewModel.dismissBrowserLongPress() {
    browserState.longPressTarget = null
}

fun AppViewModel.triggerBrowserContextMenu(x: Float, y: Float) {
    browserState.longPressTarget = null
    browserClick(x, y, "right")
}

fun AppViewModel.openUrlInSystemBrowser(rawUrl: String) {
    val target = rawUrl.trim()
    if (target.isEmpty()) return
    runCatching {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(target)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        appContext.startActivity(intent)
    }.onFailure {
        showToast("无法调起系统浏览器：${it.message}")
    }
}

fun AppViewModel.openBrowserFind() {
    if (browserState.session == null) return
    browserState.findOpen = true
}

fun AppViewModel.closeBrowserFind() {
    browserState.findJob?.cancel()
    browserState.findJob = null
    browserState.findOpen = false
    val session = browserState.session ?: return
    val gen = browserState.gen
    browserState.findResult = BrowserFindResult()
    viewModelScope.launch {
        runCatching { api.findInBrowser(conn(), session.id, "", "clear") }
            .onSuccess { if (gen == browserState.gen) browserState.session = it.browser }
    }
}

fun AppViewModel.updateBrowserFindQuery(query: String) {
    browserState.findQuery = query
    // Search as you type, the way every browser does it. 350ms keeps one request per burst;
    // the server serialises find calls per session, so an older answer cannot overwrite a newer one.
    browserState.findJob?.cancel()
    browserState.findJob = null
    if (query.isBlank()) {
        browserState.findResult = BrowserFindResult()
        // Drop the highlights left on the page, or clearing the box would look like a no-op
        runBrowserFind("clear")
        return
    }
    browserState.findJob = viewModelScope.launch {
        delay(350)
        if (browserState.findOpen) runBrowserFind("find")
    }
}

fun AppViewModel.runBrowserFind(action: String = "find") {
    val session = browserState.session ?: return
    val q = browserState.findQuery.trim()
    if (q.isEmpty() && action != "clear") {
        browserState.findResult = BrowserFindResult()
        return
    }
    val gen = browserState.gen
    browserState.findBusy = true
    viewModelScope.launch {
        try {
            val res = api.findInBrowser(conn(), session.id, q, action)
            if (gen == browserState.gen) {
                browserState.session = res.browser
                browserState.findResult = res.result
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "页内查找失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.findBusy = false
        }
    }
}

fun AppViewModel.scrollBrowserToTop() {
    val session = browserState.session ?: return
    val jump = -(session.scrollY.coerceAtLeast(session.viewport.height * 2)).toFloat()
    browserScroll(0f, jump)
}

fun AppViewModel.scrollBrowserToBottom() {
    val session = browserState.session ?: return
    val remaining = (session.scrollHeight - session.scrollY).coerceAtLeast(session.viewport.height * 2)
    browserScroll(0f, remaining.toFloat())
}

fun AppViewModel.saveOrShareBrowserScreenshot() {
    val session = browserState.session ?: return
    if (browserState.screenshotBusy) return
    browserState.screenshotBusy = true
    viewModelScope.launch {
        try {
            val dir = File(appContext.cacheDir, "browser-downloads")
            val dest = File(dir, "screenshot-${session.id}-${serverNow()}.jpg")
            val saved = api.downloadBrowserScreenshotTo(conn(), session.id, dest)
            val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.files", saved)
            val share = Intent(Intent.ACTION_SEND)
                .setType("image/jpeg")
                .putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            appContext.startActivity(
                ShareIntents.chooser(appContext, share, "保存或分享网页截图").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            browserState.error = "导出网页截图失败：${err.message}"
        } finally {
            browserState.screenshotBusy = false
        }
    }
}

fun AppViewModel.openBrowserDownloadsDialog() {
    browserState.downloadsDialogOpen = true
    browserState.dismissedDownloadCount = browserState.session?.downloads?.size ?: 0
}

fun AppViewModel.dismissBrowserDownloadsDialog() {
    browserState.downloadsDialogOpen = false
}

fun AppViewModel.dismissLatestDownloadBanner() {
    browserState.dismissedDownloadCount = browserState.session?.downloads?.size ?: 0
}

fun AppViewModel.dismissBrowserJsDialog() {
    browserState.dismissedDialogText = browserState.session?.lastDialog
}

fun AppViewModel.openBrowserAskAi() {
    browserState.askAiOpen = true
}

fun AppViewModel.dismissBrowserAskAi() {
    browserState.askAiOpen = false
}

fun AppViewModel.askAiAboutCurrentPage(instruction: String, handoffControl: Boolean = false) {
    val cleanInstruction = instruction.trim()
    if (cleanInstruction.isEmpty()) return
    val session = browserState.session
    val url = browserState.url.ifBlank { session?.url.orEmpty() }
    val title = session?.title?.takeIf { it.isNotBlank() }
    browserState.askAiOpen = false
    browserState.fullscreen = false
    browserState.focusSheetOpen = false
    browserState.pipDismissedId = null
    viewModelScope.launch {
        if (handoffControl && session != null && session.control == "user") {
            runCatching { api.releaseBrowserControl(conn(), session.id) }
                .onSuccess { browserState.session = it }
        }
        val contextHeader = buildString {
            append("【当前共享浏览器页面】")
            if (title != null) append(" $title")
            if (url.isNotEmpty()) append(" ($url)")
            append("\n")
            append(cleanInstruction)
        }
        navigate(Screen.Chat)
        if (!hasLiveTask && !busy) {
            send(contextHeader)
        } else {
            updateDraft(contextHeader)
            showToast("当前有任务运行中，已将网页指令填入聊天输入框")
        }
    }
}
