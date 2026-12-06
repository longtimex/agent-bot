package com.agentbot.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.agentbot.app.data.ApiFormat
import com.agentbot.app.data.BrowserDownload
import com.agentbot.app.data.BrowserHitTarget
import com.agentbot.app.data.BrowserSearchEngine
import com.agentbot.app.data.BrowserTab
import com.agentbot.app.data.formatFileSize
import com.agentbot.app.ui.theme.AppSpacing
import com.agentbot.app.ui.theme.SurfaceHigh
import com.agentbot.app.ui.theme.TextSecondary
import com.agentbot.app.ui.theme.TextTertiary

@Composable
internal fun BrowserOmniboxEditor(
    vm: AppViewModel,
    urlDraft: String,
    canNavigate: Boolean,
    onUrlDraftChange: (String) -> Unit,
    onSubmitUrl: (String) -> Unit,
    onCancel: () -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val focusRequester = remember { FocusRequester() }
    val needle = urlDraft.trim().lowercase()
    val matchedBookmarks = remember(vm.browserBookmarks, needle) {
        if (needle.isEmpty()) vm.browserBookmarks.take(6)
        else vm.browserBookmarks.filter {
            it.url.lowercase().contains(needle) || it.title.lowercase().contains(needle)
        }.take(4)
    }
    val matchedHistory = remember(vm.browserRecentHistory, needle) {
        if (needle.isEmpty()) vm.browserRecentHistory.take(4)
        else vm.browserRecentHistory.filter {
            it.url.lowercase().contains(needle) || it.title.lowercase().contains(needle)
        }.take(4)
    }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.screen, vertical = 4.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 6.dp,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = urlDraft,
                    onValueChange = onUrlDraftChange,
                    modifier = Modifier.weight(1f).focusRequester(focusRequester),
                    singleLine = true,
                    placeholder = { Text("输入网址或直接输入搜索词…") },
                    keyboardOptions = KeyboardOptions(
                        keyboardType = KeyboardType.Text,
                        imeAction = ImeAction.Go,
                        autoCorrectEnabled = false,
                    ),
                    keyboardActions = KeyboardActions(onGo = { if (canNavigate) onSubmitUrl(urlDraft) }),
                )
                PrimaryButton(
                    text = "前往",
                    enabled = canNavigate && !vm.browserBusy && urlDraft.isNotBlank(),
                    onClick = { onSubmitUrl(urlDraft) },
                )
                QuietButton(text = "取消", onClick = onCancel)
            }

            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BrowserSearchEngine.entries.forEach { eng ->
                    val selected = vm.browserSearchEngine == eng
                    QuietButton(
                        text = (if (selected) "● " else "") + eng.label,
                        onClick = { vm.chooseBrowserSearchEngine(eng) },
                    )
                }
                QuietButton(
                    text = "粘贴前往",
                    enabled = canNavigate,
                    onClick = {
                        val clip = clipboard.getText()?.text?.trim().orEmpty()
                        if (clip.isNotEmpty()) {
                            onUrlDraftChange(clip)
                            onSubmitUrl(clip)
                        }
                    },
                )
                if (urlDraft.isNotEmpty()) {
                    QuietButton(text = "清空", onClick = { onUrlDraftChange("") })
                }
            }

            if (matchedBookmarks.isNotEmpty() || matchedHistory.isNotEmpty()) {
                Column(
                    modifier = Modifier.fillMaxWidth().heightIn(max = 200.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    matchedBookmarks.forEach { bm ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = canNavigate) { onSubmitUrl(bm.url) }
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("★", color = MaterialTheme.colorScheme.primary)
                            Text(
                                text = bm.title.ifBlank { bm.url },
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = bm.url,
                                style = MaterialTheme.typography.labelSmall,
                                color = TextTertiary,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                    matchedHistory.forEach { item ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = canNavigate) { onSubmitUrl(item.url) }
                                .padding(horizontal = 6.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("🕘", style = MaterialTheme.typography.bodySmall)
                            Text(
                                text = item.title.ifBlank { item.url },
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BrowserQuickStartOverlay(
    vm: AppViewModel,
    hasSession: Boolean,
    canNavigate: Boolean,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth().padding(16.dp),
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
        tonalElevation = 4.dp,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(max = 420.dp)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (hasSession) "快速起始页" else "云端共享浏览器",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = "点击顶部胶囊可输网址或用 ${vm.browserSearchEngine.label} 搜索，也可一键打开书签",
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                    )
                }
                if (!hasSession && !vm.browserBusy) {
                    PrimaryButton(text = "启动空白页", onClick = { vm.openBrowser("") })
                }
            }

            if (vm.browserBookmarks.isNotEmpty()) {
                Text("★ 常用书签", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    vm.browserBookmarks.take(12).forEach { bm ->
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = SurfaceHigh,
                            modifier = Modifier.clickable(enabled = canNavigate && !vm.browserBusy) {
                                vm.navigateBrowser(bm.url)
                            },
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = bm.title.ifBlank { bm.url },
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "×",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextTertiary,
                                    modifier = Modifier.clickable { vm.removeBrowserBookmark(bm.url) },
                                )
                            }
                        }
                    }
                }
            }

            if (vm.browserRecentHistory.isNotEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("🕘 最近访问", style = MaterialTheme.typography.labelMedium, color = TextSecondary)
                    QuietButton(text = "清空记录", onClick = { vm.clearBrowserHistory() })
                }
                vm.browserRecentHistory.take(8).forEach { item ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = SurfaceHigh,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(enabled = canNavigate && !vm.browserBusy) {
                                vm.navigateBrowser(item.url)
                            },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = item.title.ifBlank { item.url },
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = item.url,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextTertiary,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = "×",
                                color = TextTertiary,
                                modifier = Modifier
                                    .clickable { vm.removeBrowserHistoryItem(item.url) }
                                    .padding(horizontal = 6.dp, vertical = 2.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun BrowserTabStrip(
    tabs: List<BrowserTab>,
    canControl: Boolean,
    busy: Boolean,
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
        tabs.forEach { tab ->
            val rawLabel = tab.title?.takeIf { it.isNotBlank() } ?: tab.url ?: "新标签"
            val shortLabel = if (rawLabel.length > 16) rawLabel.take(16) + "…" else rawLabel
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = if (tab.active) MaterialTheme.colorScheme.primaryContainer else SurfaceHigh,
                modifier = Modifier.let { mod ->
                    if (canControl && !tab.active && !busy) mod.clickable { onSelect(tab.index) } else mod
                },
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "${tab.index + 1}. $shortLabel",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (tab.active) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                    )
                    if (canControl && !busy) {
                        Text(
                            text = "×",
                            style = MaterialTheme.typography.labelSmall,
                            color = TextSecondary,
                            modifier = Modifier.clickable { onClose(tab.index) },
                        )
                    }
                }
            }
        }
        if (canControl && tabs.size < 8) {
            QuietButton(text = "+", enabled = !busy, onClick = onNewTab)
        }
    }
}

@Composable
internal fun BrowserFindBar(vm: AppViewModel) {
    val focusRequester = remember { FocusRequester() }
    val res = vm.browserFindResult

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = AppSpacing.screen, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedTextField(
            value = vm.browserFindQuery,
            onValueChange = { vm.updateBrowserFindQuery(it) },
            modifier = Modifier.weight(1f).focusRequester(focusRequester),
            singleLine = true,
            placeholder = { Text("页内查找关键词…") },
            keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
            keyboardActions = KeyboardActions(onSearch = { vm.runBrowserFind("find") }),
        )
        Text(
            text = if (res.query.isNotEmpty()) "${res.activeMatch}/${res.totalMatches}" else "0/0",
            style = MaterialTheme.typography.labelMedium,
            color = TextSecondary,
        )
        QuietButton(
            text = if (res.query == vm.browserFindQuery.trim() && res.totalMatches > 0) "▼" else "查找",
            enabled = !vm.browserFindBusy && vm.browserFindQuery.isNotBlank(),
            onClick = {
                val same = res.query.equals(vm.browserFindQuery.trim(), ignoreCase = true) && res.totalMatches > 0
                vm.runBrowserFind(if (same) "next" else "find")
            },
        )
        if (res.totalMatches > 1) {
            QuietButton(
                text = "▲",
                enabled = !vm.browserFindBusy,
                onClick = { vm.runBrowserFind("prev") },
            )
        }
        QuietButton(text = "关闭", onClick = { vm.closeBrowserFind() })
    }
}

@Composable
internal fun BrowserLongPressDialog(
    vm: AppViewModel,
    target: BrowserHitTarget,
    canControl: Boolean,
) {
    val clipboard = LocalClipboardManager.current
    val onDismiss = { vm.dismissBrowserLongPress() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("元素快捷操作 <${target.tag}>") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                target.href?.let { href ->
                    Text("🔗 $href", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                target.src?.let { src ->
                    Text("🖼️ $src", style = MaterialTheme.typography.bodySmall, color = TextSecondary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
                if (target.text.isNotBlank()) {
                    Text(
                        text = target.text.take(160),
                        style = MaterialTheme.typography.bodySmall,
                        color = TextSecondary,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                target.href?.let { href ->
                    if (canControl) {
                        PrimaryButton(
                            text = "在新标签页打开链接",
                            onClick = {
                                onDismiss()
                                vm.newBrowserTab(href)
                            },
                        )
                        QuietButton(
                            text = "当前标签页打开",
                            onClick = {
                                onDismiss()
                                vm.navigateBrowser(href)
                            },
                        )
                    }
                    QuietButton(
                        text = "复制链接地址",
                        onClick = {
                            clipboard.setText(AnnotatedString(href))
                            vm.showToast("已复制链接地址")
                            onDismiss()
                        },
                    )
                    QuietButton(
                        text = "用手机系统浏览器打开",
                        onClick = {
                            onDismiss()
                            vm.openUrlInSystemBrowser(href)
                        },
                    )
                }

                target.src?.let { src ->
                    if (canControl && src.startsWith("http")) {
                        QuietButton(
                            text = "在新标签页查看原图",
                            onClick = {
                                onDismiss()
                                vm.newBrowserTab(src)
                            },
                        )
                    }
                    QuietButton(
                        text = "复制图片地址",
                        onClick = {
                            clipboard.setText(AnnotatedString(src))
                            vm.showToast("已复制图片链接")
                            onDismiss()
                        },
                    )
                }

                if (target.text.isNotBlank()) {
                    QuietButton(
                        text = "复制该段文字",
                        onClick = {
                            clipboard.setText(AnnotatedString(target.text))
                            vm.showToast("已复制文字内容")
                            onDismiss()
                        },
                    )
                }

                if (canControl && target.isEditable) {
                    QuietButton(
                        text = "打开悬浮输入条填写",
                        onClick = {
                            onDismiss()
                            vm.browserClick(target.x.toFloat(), target.y.toFloat(), "left")
                        },
                    )
                }

                if (canControl) {
                    QuietButton(
                        text = "向网页发送右键菜单事件",
                        onClick = { vm.triggerBrowserContextMenu(target.x.toFloat(), target.y.toFloat()) },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
internal fun BrowserDownloadsDialog(
    downloads: List<BrowserDownload>,
    busy: Boolean,
    onOpenDownload: (Int) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("网页下载记录 (${downloads.size})") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 100.dp, max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (downloads.isEmpty()) {
                    Text("当前会话暂无网页下载文件。", color = TextSecondary, style = MaterialTheme.typography.bodySmall)
                }
                downloads.indices.reversed().forEach { idx ->
                    val dl = downloads[idx]
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = SurfaceHigh,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(dl.name, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    text = "${formatFileSize(dl.bytes)} · ${ApiFormat.epochMsToLocalString(dl.completedAt)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TextSecondary,
                                )
                            }
                            PrimaryButton(
                                text = if (busy) "读取中…" else "打开/保存",
                                enabled = !busy,
                                onClick = { onOpenDownload(idx) },
                            )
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
internal fun BrowserAskAiDialog(vm: AppViewModel) {
    var customPrompt by remember { mutableStateOf("") }
    val session = vm.browserSession
    val pageLabel = session?.title?.takeIf { it.isNotBlank() } ?: vm.browserUrl.ifBlank { "当前页面" }

    AlertDialog(
        onDismissRequest = { vm.dismissBrowserAskAi() },
        title = { Text("🤖 让 AI 处理当前网页") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    text = pageLabel,
                    style = MaterialTheme.typography.bodySmall,
                    color = TextSecondary,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                QuietButton(
                    text = "📝 读取并总结当前网页核心内容",
                    onClick = { vm.askAiAboutCurrentPage("请读取当前共享浏览器页面快照（snapshot），用中文总结核心要点。", handoffControl = false) },
                )
                QuietButton(
                    text = "📊 提取本页关键数据、列表或表格",
                    onClick = { vm.askAiAboutCurrentPage("请读取当前共享浏览器页面内容，提取其中的关键数据、列表或表格并整理成清晰 Markdown。", handoffControl = false) },
                )
                QuietButton(
                    text = "🌐 翻译当前网页正文为中文",
                    onClick = { vm.askAiAboutCurrentPage("请读取当前共享浏览器页面正文，将其准确翻译为通顺的中文。", handoffControl = false) },
                )
                QuietButton(
                    text = "🕹️ 接管当前浏览器并继续自动化操作",
                    onClick = { vm.askAiAboutCurrentPage("我已打开目标网页并将控制权交给你，请查看当前浏览器状态并继续帮我操作。", handoffControl = true) },
                )
                OutlinedTextField(
                    value = customPrompt,
                    onValueChange = { customPrompt = it },
                    modifier = Modifier.fillMaxWidth(),
                    maxLines = 3,
                    label = { Text("自定义指令（自动附带当前网页信息）") },
                )
                PrimaryButton(
                    text = "发送给 AI（带画中画返回聊天）",
                    enabled = customPrompt.isNotBlank(),
                    onClick = { vm.askAiAboutCurrentPage(customPrompt, handoffControl = true) },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { vm.dismissBrowserAskAi() }) { Text("取消") }
        },
    )
}
