package com.agentbot.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.core.content.FileProvider
import androidx.lifecycle.viewModelScope
import com.agentbot.app.data.ShareIntents
import com.agentbot.app.data.browserBack
import com.agentbot.app.data.browserForward
import com.agentbot.app.data.browserReload
import com.agentbot.app.data.browserSnapshot
import com.agentbot.app.data.claimBrowserControl
import com.agentbot.app.data.clickBrowser
import com.agentbot.app.data.clickBrowserElement
import com.agentbot.app.data.downloadBrowserMediaTo
import com.agentbot.app.data.fillBrowserElement
import com.agentbot.app.data.fillFocusedBrowser
import com.agentbot.app.data.keyBrowser
import com.agentbot.app.data.mediaMime
import com.agentbot.app.data.navigateBrowser
import com.agentbot.app.data.releaseBrowserControl
import com.agentbot.app.data.scrollBrowser
import com.agentbot.app.data.selectBrowserOption
import com.agentbot.app.data.setBrowserFrameRate
import com.agentbot.app.data.typeBrowser
import com.agentbot.app.data.uploadBrowserFile
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

private const val MAX_BROWSER_UPLOAD_BYTES = 20 * 1024 * 1024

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

/** Hands the lease back so the Agent can drive again; the App keeps watching. */
fun AppViewModel.releaseBrowserControl() {
    val session = browserState.session ?: return
    val gen = browserState.gen
    browserState.focusSheetOpen = false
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

/** Releases browser control back to Agent, returns to Chat with Mini PiP, and prompts continuation if idle. */
fun AppViewModel.releaseAndContinueAgent(customNote: String = "") {
    val session = browserState.session ?: return
    val gen = browserState.gen
    browserState.focusSheetOpen = false
    browserState.fullscreen = false
    browserState.pipDismissedId = null
    viewModelScope.launch {
        try {
            val released = api.releaseBrowserControl(conn(), session.id)
            if (gen == browserState.gen) browserState.session = released
            navigate(Screen.Chat)
            val prompt = customNote.trim().ifEmpty { "我已在浏览器完成登录/验证操作，请继续执行刚才的任务。" }
            if (!hasLiveTask && !busy) {
                send(prompt)
            } else {
                showToast("已交还浏览器控制权，Agent 可继续操作")
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "交还控制权失败：${err.message}"
        }
    }
}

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
    val target = normalizeClientBrowserUrl(trimmed, browserState.searchEngine)
    val gen = browserState.gen
    browserState.busy = true
    browserState.error = null
    browserState.focusSheetOpen = false
    browserState.findOpen = false
    viewModelScope.launch {
        try {
            val updated = api.navigateBrowser(conn(), session.id, target)
            if (gen == browserState.gen) {
                browserState.session = updated
                val resolvedUrl = cleanBrowserUrl(updated.url).ifEmpty { target }
                browserState.url = resolvedUrl
                recordBrowserHistory(resolvedUrl, updated.title)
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
                if (button == "left") {
                    browserState.applyFocusReaction(updated.focusedElement)
                }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "浏览器点击失败：${err.message}"
        }
    }
}

fun AppViewModel.openManualFocusSheet() {
    val focused = browserState.session?.focusedElement
    if (focused?.isEditable == true && !focused.isPassword) {
        browserState.focusDraft = focused.value
    } else {
        browserState.focusDraft = ""
    }
    browserState.focusSheetOpen = true
}

fun AppViewModel.dismissFocusSheet() {
    browserState.liveSyncJob?.cancel()
    browserState.focusSheetOpen = false
}

fun AppViewModel.updateFocusDraft(text: String) {
    browserState.focusDraft = text
    scheduleLiveFocusSync(text)
}

/** Sends the floating input bar text (atomically replacing focused input when editable, else typing). */
fun AppViewModel.submitFocusedInput(submit: Boolean = false) {
    browserState.liveSyncJob?.cancel()
    val session = browserState.session ?: return
    val text = browserState.focusDraft
    val focused = session.focusedElement
    val gen = browserState.gen
    viewModelScope.launch {
        try {
            val updated = if (focused?.isEditable == true) {
                api.fillFocusedBrowser(conn(), session.id, text, submit)
            } else {
                if (text.isNotEmpty()) api.typeBrowser(conn(), session.id, text) else session
            }.let { afterText ->
                if (focused?.isEditable != true && submit) api.keyBrowser(conn(), session.id, "Enter") else afterText
            }
            if (gen == browserState.gen) {
                browserState.session = updated
                val cleaned = cleanBrowserUrl(updated.url)
                if (cleaned.isNotEmpty()) browserState.url = cleaned
                if (submit) {
                    browserState.focusSheetOpen = false
                    browserState.focusDraft = ""
                } else {
                    showToast("已填入网页输入框")
                }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "网页输入失败：${err.message}"
        }
    }
}

/** Moves focus across form fields (`Tab` / `Shift+Tab`), saving any current edit first. */
fun AppViewModel.stepFocusedField(forward: Boolean = true) {
    val session = browserState.session ?: return
    val gen = browserState.gen
    val pendingText = browserState.focusDraft
    val wasEditable = session.focusedElement?.isEditable == true
    viewModelScope.launch {
        try {
            if (wasEditable && (pendingText.isNotEmpty() || session.focusedElement?.isPassword != true)) {
                api.fillFocusedBrowser(conn(), session.id, pendingText, false)
            }
            val updated = api.keyBrowser(conn(), session.id, if (forward) "Tab" else "Shift+Tab")
            if (gen == browserState.gen) {
                browserState.session = updated
                browserState.applyFocusReaction(updated.focusedElement)
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "切换表单焦点失败：${err.message}"
        }
    }
}

fun AppViewModel.dismissSelectSheet() {
    browserState.selectSheetOpen = false
}

fun AppViewModel.chooseBrowserSelectOption(value: String) {
    val session = browserState.session ?: return
    val selector = session.focusedElement?.selector
    val gen = browserState.gen
    browserState.selectSheetOpen = false
    viewModelScope.launch {
        try {
            val updated = api.selectBrowserOption(conn(), session.id, value, selector = selector)
            if (gen == browserState.gen) browserState.session = updated
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "选择下拉项失败：${err.message}"
        }
    }
}

fun AppViewModel.dismissUploadPrompt() {
    browserState.uploadPromptOpen = false
}

fun AppViewModel.uploadUriToBrowser(context: Context, uri: Uri) {
    val session = browserState.session ?: return
    val selector = session.focusedElement?.selector
    val gen = browserState.gen
    browserState.uploadPromptOpen = false
    browserState.busy = true
    viewModelScope.launch {
        try {
            val (fileName, encoded) = withContext(Dispatchers.IO) {
                val resolver = context.contentResolver
                var resolvedName = "upload.bin"
                resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) resolvedName = cursor.getString(idx)?.takeIf { it.isNotBlank() } ?: resolvedName
                    }
                }
                val sink = ByteArrayOutputStream()
                val buf = ByteArray(64 * 1024)
                var total = 0
                resolver.openInputStream(uri)?.use { sourceStream ->
                    while (true) {
                        val read = sourceStream.read(buf)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_BROWSER_UPLOAD_BYTES) {
                            throw IllegalArgumentException("上传文件超过 20MB 上限")
                        }
                        sink.write(buf, 0, read)
                    }
                } ?: throw IllegalArgumentException("无法读取所选文件")
                if (total == 0) throw IllegalArgumentException("所选文件为空")
                resolvedName to Base64.encodeToString(sink.toByteArray(), Base64.NO_WRAP)
            }
            val updated = api.uploadBrowserFile(conn(), session.id, fileName, encoded, selector = selector)
            if (gen == browserState.gen) {
                browserState.session = updated
                showToast("已上传文件：$fileName")
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            if (gen == browserState.gen) browserState.error = "网页上传文件失败：${err.message}"
        } finally {
            if (gen == browserState.gen) browserState.busy = false
        }
    }
}

fun AppViewModel.openBrowserDownload(index: Int) {
    val session = browserState.session ?: return
    val dl = session.downloads.getOrNull(index) ?: return
    if (browserState.downloadBusy) return
    browserState.downloadBusy = true
    viewModelScope.launch {
        try {
            val dir = File(appContext.cacheDir, "browser-downloads")
            val safeName = dl.name.replace(Regex("[^a-zA-Z0-9._\\-\\u4e00-\\u9fa5]"), "_").ifBlank { "download-$index.bin" }
            val dest = File(dir, "${session.id}-$index-$safeName")
            val downloaded = api.downloadBrowserMediaTo(conn(), session.id, index, dest)
            val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.files", downloaded)
            val mime = mediaMime(dl.name)
            val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
            try {
                appContext.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(flags))
            } catch (_: ActivityNotFoundException) {
                val share = Intent(Intent.ACTION_SEND).setType(mime)
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(flags)
                appContext.startActivity(
                    ShareIntents.chooser(appContext, share, dl.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            browserState.error = "打开下载文件失败：${err.message}"
        } finally {
            browserState.downloadBusy = false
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
                browserState.applyFocusReaction(updated.focusedElement)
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
