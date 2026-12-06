package com.agentbot.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import com.agentbot.app.data.ApiFormat
import com.agentbot.app.data.BrowserElementSummary
import com.agentbot.app.data.BrowserFocusedElement
import com.agentbot.app.data.BrowserPageSnapshot
import com.agentbot.app.data.BrowserProfileInfo
import com.agentbot.app.data.BrowserTab
import com.agentbot.app.data.formatFileSize
import com.agentbot.app.ui.theme.SurfaceHigh
import com.agentbot.app.ui.theme.TextSecondary
import com.agentbot.app.ui.theme.TextTertiary

/**
 * Floating smart input bar that overlays above the Android IME without crushing the browser canvas.
 * Automatically masks passwords, pre-fills existing input values for instant editing/clearing,
 * supports one-tap clipboard paste, and steps between form fields (`Shift+Tab` / `Tab` / `Enter`).
 */
@Composable
internal fun BrowserSmartFocusOverlay(
    vm: AppViewModel,
    focused: BrowserFocusedElement?,
    modifier: Modifier = Modifier,
) {
    val clipboard = LocalClipboardManager.current
    val focusRequester = remember { FocusRequester() }
    var passwordVisible by remember(focused?.selector, focused?.label) { mutableStateOf(false) }
    val isPassword = focused?.isPassword == true
    val isMultiline = focused?.multiline == true
    val inputKind = focused?.inputType?.lowercase().orEmpty()
    val smartKeyboardType = when {
        isPassword -> KeyboardType.Password
        inputKind == "email" -> KeyboardType.Email
        inputKind == "number" -> KeyboardType.Number
        inputKind == "tel" -> KeyboardType.Phone
        inputKind == "url" -> KeyboardType.Uri
        else -> KeyboardType.Text
    }
    val smartImeAction = when {
        isMultiline -> ImeAction.Default
        inputKind == "search" -> ImeAction.Search
        else -> ImeAction.Done
    }
    val titleText = when {
        isPassword -> "🔒 密码框 · ${focused?.label ?: "密码"}"
        focused?.isEditable == true -> "✏️ 网页输入 · ${focused.label}"
        else -> "⌨️ 发送文本或按键到当前网页焦点"
    }

    LaunchedEffect(Unit) {
        runCatching { focusRequester.requestFocus() }
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .imePadding()
            .padding(horizontal = 10.dp, vertical = 6.dp),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 8.dp,
        shadowElevation = 8.dp,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = titleText,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (!isPassword && !isMultiline && focused?.isEditable == true) {
                        QuietButton(
                            text = if (vm.browserLiveSync) "⚡实时" else "手动填",
                            onClick = { vm.toggleBrowserLiveSync() },
                        )
                    }
                    if (isPassword) {
                        QuietButton(
                            text = if (passwordVisible) "隐藏" else "显示",
                            onClick = { passwordVisible = !passwordVisible },
                        )
                    }
                    QuietButton(
                        text = "粘贴",
                        onClick = {
                            val clip = clipboard.getText()?.text.orEmpty()
                            if (clip.isNotEmpty()) vm.updateFocusDraft(vm.browserFocusDraft + clip)
                        },
                    )
                    if (vm.browserFocusDraft.isNotEmpty()) {
                        QuietButton(text = "清空", onClick = { vm.updateFocusDraft("") })
                    }
                    QuietButton(text = "收起", onClick = { vm.dismissFocusSheet() })
                }
            }

            OutlinedTextField(
                value = vm.browserFocusDraft,
                onValueChange = { vm.updateFocusDraft(it) },
                modifier = Modifier.fillMaxWidth().focusRequester(focusRequester),
                singleLine = !isMultiline,
                maxLines = if (isMultiline) 4 else 1,
                placeholder = { Text(focused?.placeholder ?: "输入内容后点「填入」或「提交」") },
                visualTransformation = if (isPassword && !passwordVisible) {
                    PasswordVisualTransformation()
                } else {
                    VisualTransformation.None
                },
                keyboardOptions = KeyboardOptions(
                    keyboardType = smartKeyboardType,
                    imeAction = smartImeAction,
                    autoCorrectEnabled = !isPassword && inputKind != "email" && inputKind != "url",
                ),
                keyboardActions = KeyboardActions(
                    onDone = { vm.submitFocusedInput(submit = true) },
                    onSearch = { vm.submitFocusedInput(submit = true) },
                ),
            )

            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                PrimaryButton(
                    text = "提交(回车)",
                    onClick = { vm.submitFocusedInput(submit = true) },
                )
                QuietButton(
                    text = "仅填入",
                    onClick = { vm.submitFocusedInput(submit = false) },
                )
                QuietButton(text = "下一项(Tab)", onClick = { vm.stepFocusedField(forward = true) })
                QuietButton(text = "上一项", onClick = { vm.stepFocusedField(forward = false) })
                QuietButton(text = "退格", onClick = { vm.browserKey("Backspace") })
                QuietButton(text = "Esc", onClick = { vm.browserKey("Escape") })
            }
        }
    }
}

@Composable
internal fun BrowserSelectOptionDialog(
    focused: BrowserFocusedElement,
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择 · ${focused.label}") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 100.dp, max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                focused.options.forEach { opt ->
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (opt.selected) MaterialTheme.colorScheme.primaryContainer else SurfaceHigh,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelect(opt.value) },
                    ) {
                        Text(
                            text = (if (opt.selected) "✓ " else "") + opt.label.ifBlank { opt.value },
                            style = MaterialTheme.typography.bodyMedium,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
internal fun BrowserTabsDialog(
    tabs: List<BrowserTab>,
    canControl: Boolean,
    busy: Boolean,
    onSelect: (Int) -> Unit,
    onClose: (Int) -> Unit,
    onNewTab: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var newUrl by remember { mutableStateOf("") }
    val displayTabs = tabs.ifEmpty { listOf(BrowserTab(index = 0, active = true)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("标签页管理 (${displayTabs.size}/8)") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 120.dp, max = 380.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                displayTabs.forEach { tab ->
                    val label = tab.title?.takeIf { it.isNotBlank() } ?: tab.url ?: "空白标签页"
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = if (tab.active) MaterialTheme.colorScheme.primaryContainer else SurfaceHigh,
                        modifier = Modifier
                            .fillMaxWidth()
                            .let { mod ->
                                if (canControl && !tab.active && !busy) {
                                    mod.clickable {
                                        onSelect(tab.index)
                                        onDismiss()
                                    }
                                } else {
                                    mod
                                }
                            },
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(10.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${tab.index + 1}. $label",
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                tab.url?.let { u ->
                                    Text(
                                        text = u,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = TextSecondary,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (canControl) {
                                QuietButton(
                                    text = "关闭",
                                    enabled = !busy,
                                    onClick = { onClose(tab.index) },
                                )
                            }
                        }
                    }
                }
                if (canControl && displayTabs.size < 8) {
                    OutlinedTextField(
                        value = newUrl,
                        onValueChange = { newUrl = it },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true,
                        label = { Text("新标签网址（可留空）") },
                    )
                    PrimaryButton(
                        text = "+ 新建标签页",
                        enabled = !busy,
                        onClick = {
                            onNewTab(newUrl)
                            onDismiss()
                        },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("完成") }
        },
    )
}

@Composable
internal fun BrowserProfilesDialog(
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
internal fun BrowserSnapshotDialog(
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
    val clipboard = LocalClipboardManager.current
    var copiedAt by remember { mutableStateOf(0L) }
    // One effect owns the "已复制" reset; a conditional one would restart on every copy
    LaunchedEffect(copiedAt) {
        if (copiedAt > 0L) {
            delay(1_500)
            copiedAt = 0L
        }
    }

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
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        QuietButton(
                            text = if (System.currentTimeMillis() - copiedAt < 1_500) "已复制 ✓" else "复制正文 (${snapshot.text.length} 字)",
                            enabled = snapshot.text.isNotBlank(),
                            onClick = {
                                clipboard.setText(AnnotatedString(snapshot.text))
                                copiedAt = System.currentTimeMillis()
                            },
                        )
                    }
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
