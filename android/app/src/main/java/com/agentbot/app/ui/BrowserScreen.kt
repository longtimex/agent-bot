package com.agentbot.app.ui

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agentbot.app.data.formatFileSize
import com.agentbot.app.ui.theme.AppSpacing
import com.agentbot.app.ui.theme.SurfaceHigh
import com.agentbot.app.ui.theme.TextSecondary

/**
 * Compact, high-density browser workspace:
 *  - Single-row capsule address & tab bar (frees ~85% screen height, 96% in fullscreen mode)
 *  - Floating smart focus input sheet & native `<select>` / file upload pickers
 *  - Seamless handoff back to ChatScreen (`交还并继续`)
 */
@Composable
fun BrowserScreen(vm: AppViewModel) {
    val context = LocalContext.current
    val session = vm.browserSession
    val hasSession = session != null
    val canControl = hasSession && session?.control == "user"
    val fullscreen = vm.browserFullscreen

    var urlDraft by remember { mutableStateOf(vm.browserUrl) }
    var editingUrl by remember { mutableStateOf(false) }
    var tabsDialogOpen by remember { mutableStateOf(false) }
    var menuOpen by remember { mutableStateOf(false) }

    val filePicker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            vm.uploadUriToBrowser(context, uri)
        } else {
            vm.dismissUploadPrompt()
        }
    }

    // A browser's back button walks its own history first; leaving the screen is the last resort
    val canGoBackInPage = canControl && session?.canGoBack == true
    BackHandler(enabled = fullscreen || vm.browserFocusSheetOpen || vm.browserFindOpen || editingUrl || canGoBackInPage) {
        when {
            vm.browserFocusSheetOpen -> vm.dismissFocusSheet()
            vm.browserFindOpen -> vm.closeBrowserFind()
            editingUrl -> editingUrl = false
            fullscreen -> vm.toggleBrowserFullscreen()
            canGoBackInPage -> vm.browserBack()
        }
    }

    LaunchedEffect(Unit) { vm.ensureBrowserAttached() }
    LaunchedEffect(vm.browserUrl, editingUrl) {
        if (!editingUrl) urlDraft = vm.browserUrl
    }
    DisposableEffect(Unit) { onDispose { vm.onLeaveBrowserScreen() } }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize().padding(top = if (fullscreen) 4.dp else 8.dp)) {
            if (!fullscreen) {
                BrowserCompactTopBar(
                    vm = vm,
                    urlDraft = urlDraft,
                    editingUrl = editingUrl,
                    menuOpen = menuOpen,
                    onUrlDraftChange = { urlDraft = it },
                    onStartEditUrl = { editingUrl = true },
                    onCancelEditUrl = {
                        editingUrl = false
                        urlDraft = vm.browserUrl
                    },
                    onSubmitUrl = { chosen ->
                        editingUrl = false
                        urlDraft = chosen
                        vm.navigateBrowser(chosen)
                    },
                    onOpenTabs = { tabsDialogOpen = true },
                    onToggleMenu = { menuOpen = !menuOpen },
                    onDismissMenu = { menuOpen = false },
                    onPickUpload = { filePicker.launch("*/*") },
                )

                if (vm.browserFindOpen && hasSession) {
                    BrowserFindBar(vm = vm)
                }

                if (session != null && session.tabs.size >= 2) {
                    BrowserTabStrip(
                        tabs = session.tabs,
                        canControl = canControl,
                        busy = vm.browserBusy,
                        onSelect = { vm.selectBrowserTab(it) },
                        onClose = { vm.closeBrowserTab(it) },
                        onNewTab = { vm.newBrowserTab("") },
                    )
                }

                if (vm.browserBusy || session?.status == "loading") {
                    LoadingBar(Modifier.padding(horizontal = AppSpacing.screen))
                }
                if (vm.browserError != null) {
                    // "reconnecting…" is progress, not a failure; red made it look fatal
                    val reconnecting = vm.browserError!!.contains("正在自动重连")
                    Row(
                        modifier = Modifier.padding(horizontal = AppSpacing.screen, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        InlineNotice(
                            text = vm.browserError!!,
                            modifier = Modifier.weight(1f),
                            tone = if (reconnecting) {
                                MaterialTheme.colorScheme.tertiary
                            } else {
                                MaterialTheme.colorScheme.error
                            },
                        )
                        QuietButton(text = "×", onClick = { vm.dismissBrowserError() })
                    }
                }
                vm.visibleBrowserJsDialog?.let { jsMsg ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AppSpacing.screen, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "💬 网页提示：$jsMsg",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        QuietButton(text = "知道了", onClick = { vm.dismissBrowserJsDialog() })
                    }
                }
                if (session != null && vm.hasUnreadBrowserDownload) {
                    val lastIdx = session.downloads.lastIndex
                    val latestDl = session.downloads[lastIdx]
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = AppSpacing.screen, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "📥 已下载 ${latestDl.name} (${formatFileSize(latestDl.bytes)})",
                            style = MaterialTheme.typography.bodySmall,
                            color = TextSecondary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        QuietButton(
                            text = if (vm.browserDownloadBusy) "读取中…" else "打开/保存",
                            enabled = !vm.browserDownloadBusy,
                            onClick = { vm.openBrowserDownload(lastIdx) },
                        )
                        if (session.downloads.size > 1) {
                            QuietButton(
                                text = "全部(${session.downloads.size})",
                                onClick = { vm.openBrowserDownloadsDialog() },
                            )
                        }
                        QuietButton(text = "×", onClick = { vm.dismissLatestDownloadBanner() })
                    }
                }
            }

            BrowserCanvas(
                vm = vm,
                urlDraft = urlDraft,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(
                        horizontal = if (fullscreen) 4.dp else AppSpacing.screen,
                        vertical = 4.dp,
                    ),
            )

            if (!fullscreen) {
                BrowserCompactBottomBar(vm = vm)
            }
        }

        // Fullscreen floating control pill
        if (fullscreen) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color.Black.copy(alpha = 0.65f),
                modifier = Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp),
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Fullscreen hides the whole chrome; without these the only way to navigate
                    // is to leave fullscreen first
                    if (canControl && hasSession) {
                        Text(
                            text = "◀",
                            color = if (session?.canGoBack == true) Color.White else Color.White.copy(alpha = 0.35f),
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier
                                .clickable(enabled = session?.canGoBack == true) { vm.browserBack() }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                        Text(
                            text = "▶",
                            color = if (session?.canGoForward == true) Color.White else Color.White.copy(alpha = 0.35f),
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier
                                .clickable(enabled = session?.canGoForward == true) { vm.browserForward() }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                    }
                    Text(
                        text = "退出全屏",
                        color = Color.White,
                        style = MaterialTheme.typography.labelMedium,
                        modifier = Modifier
                            .clickable { vm.toggleBrowserFullscreen() }
                            .padding(horizontal = 6.dp, vertical = 4.dp),
                    )
                    if (canControl) {
                        Text(
                            text = "⌨️ 输入",
                            color = Color.White,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier
                                .clickable { vm.openManualFocusSheet() }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                    } else if (hasSession) {
                        Text(
                            text = "接管",
                            color = MaterialTheme.colorScheme.primary,
                            style = MaterialTheme.typography.labelMedium,
                            modifier = Modifier
                                .clickable { vm.takeBrowserControl() }
                                .padding(horizontal = 6.dp, vertical = 4.dp),
                        )
                    }
                }
            }
        }

        // Floating smart focus input bar (overlays above soft keyboard without crushing canvas!)
        if (vm.browserFocusSheetOpen && canControl) {
            BrowserSmartFocusOverlay(
                vm = vm,
                focused = session?.focusedElement,
                modifier = Modifier.align(Alignment.BottomCenter),
            )
        }
    }

    val selectFocused = session?.focusedElement?.takeIf { vm.browserSelectSheetOpen && it.tag == "select" }
    if (selectFocused != null) {
        BrowserSelectOptionDialog(
            focused = selectFocused,
            onSelect = { vm.chooseBrowserSelectOption(it) },
            onDismiss = { vm.dismissSelectSheet() },
        )
    }

    if (vm.browserUploadPromptOpen && canControl) {
        AlertDialog(
            onDismissRequest = { vm.dismissUploadPrompt() },
            title = { Text("上传文件到网页") },
            text = { Text("当前点击了网页文件上传框，是否从手机选择图片或文件（最大 20MB）填入？") },
            confirmButton = {
                TextButton(onClick = { filePicker.launch("*/*") }) { Text("选择手机文件") }
            },
            dismissButton = {
                TextButton(onClick = { vm.dismissUploadPrompt() }) { Text("取消") }
            },
        )
    }

    if (tabsDialogOpen && session != null) {
        BrowserTabsDialog(
            tabs = session.tabs,
            canControl = canControl,
            busy = vm.browserBusy,
            onSelect = { vm.selectBrowserTab(it) },
            onClose = { vm.closeBrowserTab(it) },
            onNewTab = { vm.newBrowserTab(it) },
            onDismiss = { tabsDialogOpen = false },
        )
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

    vm.browserLongPressTarget?.let { target ->
        BrowserLongPressDialog(vm = vm, target = target, canControl = canControl)
    }

    if (vm.browserDownloadsDialogOpen && session != null) {
        BrowserDownloadsDialog(
            downloads = session.downloads,
            busy = vm.browserDownloadBusy,
            onOpenDownload = { vm.openBrowserDownload(it) },
            onDismiss = { vm.dismissBrowserDownloadsDialog() },
        )
    }

    if (vm.browserAskAiOpen) {
        BrowserAskAiDialog(vm = vm)
    }
}

@Composable
private fun BrowserCompactTopBar(
    vm: AppViewModel,
    urlDraft: String,
    editingUrl: Boolean,
    menuOpen: Boolean,
    onUrlDraftChange: (String) -> Unit,
    onStartEditUrl: () -> Unit,
    onCancelEditUrl: () -> Unit,
    onSubmitUrl: (String) -> Unit,
    onOpenTabs: () -> Unit,
    onToggleMenu: () -> Unit,
    onDismissMenu: () -> Unit,
    onPickUpload: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val session = vm.browserSession
    val hasSession = session != null
    val canControl = hasSession && session?.control == "user"

    if (editingUrl) {
        BrowserOmniboxEditor(
            vm = vm,
            urlDraft = urlDraft,
            canNavigate = !hasSession || canControl,
            onUrlDraftChange = onUrlDraftChange,
            onSubmitUrl = onSubmitUrl,
            onCancel = onCancelEditUrl,
        )
        return
    }

    val displayAddress = vm.browserUrl.ifBlank { session?.title ?: "点击输入网址或搜索…" }
    val tabCount = session?.tabs?.size?.coerceAtLeast(1) ?: 1
    val isBookmarked = vm.isCurrentBrowserPageBookmarked

    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = AppSpacing.screen, vertical = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIconButton(Icons.Filled.ArrowBack, "返回聊天", onClick = { vm.navigate(Screen.Chat) })

        Surface(
            shape = RoundedCornerShape(18.dp),
            color = SurfaceHigh,
            modifier = Modifier
                .weight(1f)
                // Stay clickable while the AI holds the lease, so the tap can explain itself
                .clickable {
                    if (!hasSession || canControl) onStartEditUrl()
                    else vm.showToast("AI 正在操作浏览器，点「接管操作」后可修改地址")
                },
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = when {
                        !hasSession -> "🌐"
                        !canControl -> "🤖"
                        vm.browserUrl.startsWith("https://") -> "🔒"
                        else -> "🌐"
                    },
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    text = displayAddress,
                    style = MaterialTheme.typography.bodySmall,
                    color = if (vm.browserUrl.isBlank()) TextSecondary else MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                session?.profile?.let { prof ->
                    Text(
                        text = prof,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            }
        }

        if (vm.browserUrl.isNotEmpty()) {
            QuietButton(
                text = if (isBookmarked) "★" else "☆",
                onClick = { vm.toggleCurrentPageBookmark() },
            )
        }

        if (hasSession) {
            QuietButton(text = "标签 $tabCount", onClick = onOpenTabs)
        }

        Box {
            AppIconButton(Icons.Filled.MoreVert, "更多选项", onClick = onToggleMenu)
            DropdownMenu(expanded = menuOpen, onDismissRequest = onDismissMenu) {
                if (hasSession) {
                    DropdownMenuItem(
                        text = { Text("🔍 页内查找关键词") },
                        onClick = {
                            onDismissMenu()
                            vm.openBrowserFind()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("🤖 让 AI 分析/操作此页") },
                        onClick = {
                            onDismissMenu()
                            vm.openBrowserAskAi()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(if (vm.browserScreenshotBusy) "正在生成高清截图…" else "📸 保存/分享当前网页截图") },
                        enabled = !vm.browserScreenshotBusy,
                        onClick = {
                            onDismissMenu()
                            vm.saveOrShareBrowserScreenshot()
                        },
                    )
                }
                if (vm.browserUrl.isNotEmpty()) {
                    DropdownMenuItem(
                        text = { Text("📋 复制当前网址") },
                        onClick = {
                            onDismissMenu()
                            clipboard.setText(AnnotatedString(vm.browserUrl))
                            vm.showToast("已复制当前网页地址")
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("↗ 在手机系统浏览器打开") },
                        onClick = {
                            onDismissMenu()
                            vm.openUrlInSystemBrowser(vm.browserUrl)
                        },
                    )
                }
                if (session != null && session.downloads.isNotEmpty()) {
                    DropdownMenuItem(
                        text = { Text("📥 网页下载记录 (${session.downloads.size})") },
                        onClick = {
                            onDismissMenu()
                            vm.openBrowserDownloadsDialog()
                        },
                    )
                }
                DropdownMenuItem(
                    text = { Text("🔐 登录态档案" + (session?.profile?.let { " ($it)" } ?: "")) },
                    onClick = {
                        onDismissMenu()
                        vm.openBrowserProfiles()
                    },
                )
                if (hasSession && session != null) {
                    DropdownMenuItem(
                        text = { Text(if (session.viewport.mobile) "切换为桌面版视口 (1280×800)" else "切换为手机自适应视口") },
                        onClick = {
                            onDismissMenu()
                            vm.toggleBrowserDesktopMode()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(if (session.viewport.dpr >= 2) "画质：高清 HD (点此切省流)" else "画质：省流 SD (点此切高清)") },
                        onClick = {
                            onDismissMenu()
                            vm.toggleBrowserHdMode()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("推流帧率：${session.fps} FPS (点击切换)") },
                        onClick = {
                            onDismissMenu()
                            vm.cycleBrowserFrameRate()
                        },
                    )
                    if (canControl) {
                        DropdownMenuItem(
                            text = { Text("上传手机文件到当前焦点") },
                            onClick = {
                                onDismissMenu()
                                onPickUpload()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("关闭远程浏览器") },
                        onClick = {
                            onDismissMenu()
                            vm.closeBrowser()
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun BrowserCompactBottomBar(vm: AppViewModel) {
    val session = vm.browserSession ?: return
    val canControl = session.control == "user"

    if (!canControl) {
        Surface(
            color = MaterialTheme.colorScheme.primaryContainer,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .fillMaxWidth()
                .padding(start = AppSpacing.screen, end = AppSpacing.screen, bottom = 8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "🤖 AI 正在操作浏览器",
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                    Text(
                        text = session.lastAction?.summary ?: "如需手动输密码或过验证码，请点右侧接管",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.8f),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                PrimaryButton(
                    text = "接管操作",
                    enabled = !vm.browserBusy,
                    onClick = { vm.takeBrowserControl() },
                )
                QuietButton(
                    text = "全屏看",
                    onClick = { vm.toggleBrowserFullscreen() },
                )
            }
        }
        return
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(start = AppSpacing.screen, end = AppSpacing.screen, bottom = 8.dp)
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIconButton(Icons.Filled.ArrowBack, "后退", enabled = session.canGoBack, onClick = { vm.browserBack() })
        AppIconButton(Icons.Filled.ArrowForward, "前进", enabled = session.canGoForward, onClick = { vm.browserForward() })
        AppIconButton(Icons.Filled.Refresh, "刷新", onClick = { vm.browserReload() })
        QuietButton(text = "⌨️ 输入", onClick = { vm.openManualFocusSheet() })
        // The handoff pair sits before the rarely used tools: it used to scroll off the right edge
        PrimaryButton(text = "交还继续", onClick = { vm.releaseAndContinueAgent() })
        QuietButton(text = "仅交还", onClick = { vm.releaseBrowserControl() })
        QuietButton(text = "🤖 问AI", onClick = { vm.openBrowserAskAi() })
        QuietButton(text = "查找", onClick = { vm.openBrowserFind() })
        QuietButton(text = "DOM", onClick = { vm.openBrowserSnapshot() })
        QuietButton(text = "${String.format(java.util.Locale.US, "%.1f", vm.browserZoom)}x", onClick = { vm.cycleBrowserZoom() })
        QuietButton(text = "全屏", onClick = { vm.toggleBrowserFullscreen() })
    }
}
