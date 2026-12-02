package com.agentbot.app.ui

import androidx.lifecycle.viewModelScope
import com.agentbot.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

// ---- cc-switch console ----

/** Reloads the console's server-driven tables, so views and actions never drift apart. */
internal suspend fun AppViewModel.reloadCcTables() {
    ccCatalogReady = false
    ccCatalogError = null
    try {
        // Publish the three responses together: a `/cc` word is resolved only after the
        // catalog that names it is complete, never against a half-replaced list.
        val status = api.ccStatus(conn())
        val commands = if (status.available) api.ccExecCommands(conn()) else emptyList()
        val views = if (status.available) api.ccViews(conn()) else emptyList()
        ccStatus = status
        ccCommands = commands
        ccViews = views
    } catch (err: CancellationException) {
        throw err
    } catch (err: Exception) {
        ccCatalogError = err.message ?: "读取失败"
        throw err
    } finally {
        // A failed read must release a typed request too, so CcScreen can report it instead
        // of leaving the console waiting forever for a refresh that may never be tapped.
        ccCatalogReady = true
    }
}

fun AppViewModel.refreshCc() {
    // Navigation reaches this synchronously, before CcScreen can resolve a pending `/cc`.
    ccCatalogReady = false
    ccCatalogError = null
    guarded("加载 cc-switch") {
        reloadCcTables()
    }
}

internal fun AppViewModel.refreshCcQuietly() {
    if (ccBusy) return
    ccCatalogReady = false
    quietly({ ccCatalogError = "无法读取 cc-switch：$it" }) {
        reloadCcTables()
    }
}

/** Loads cc-switch's templates and API formats before the provider form opens. */
fun AppViewModel.ccProviderFormMeta() {
    if (ccBusy) return
    viewModelScope.launch {
        ccBusy = true
        try {
            ccProviderMeta = api.ccProviderMeta(conn())
        } catch (err: Exception) {
            toast = "读取 Provider 模板失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

/** `/cc provider add …`: the typed twin of the Telegram command. */
fun AppViewModel.ccAddProvider(draft: CcProviderDraft) {
    if (ccBusy) return
    val name = draft.name.trim()
    if (name.isEmpty()) {
        toast = "请填写 Provider 名称"
        return
    }
    viewModelScope.launch {
        ccBusy = true
        try {
            val optional = { value: String? -> value?.trim()?.takeIf { it.isNotEmpty() } }
            val result = api.ccAddProvider(
                conn(),
                draft.copy(
                    name = name,
                    id = optional(draft.id),
                    baseUrl = optional(draft.baseUrl),
                    apiKey = optional(draft.apiKey),
                    model = optional(draft.model),
                    config = optional(draft.config),
                ),
            )
            toast = result.message.ifBlank { if (result.ok) "已创建 Provider「$name」" else "创建 Provider 失败" }
            ccPanelTitle = "新建 Provider · $name"
            ccPanelText = result.text
            // A new provider changes the list and the danger zone in one go
            refreshCcAfterMutation()
        } catch (err: Exception) {
            // The console cannot see the chat banner, so the failure has to be a toast
            toast = "创建 Provider 失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

fun AppViewModel.ccUse(id: String) {
    if (ccBusy) return
    viewModelScope.launch {
        ccBusy = true
        try {
            val result = api.ccUse(conn(), id)
            toast = result.message.ifBlank { "已切换 Provider" }
            ccTestMessage = null
            refreshCcAfterMutation()
        } catch (err: Exception) {
            toast = "切换 Provider 失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

/** Tests the given provider, or the current one when [id] is null (same as `/cc test`). */
fun AppViewModel.ccTest(id: String? = null) {
    if (ccBusy) return
    viewModelScope.launch {
        ccBusy = true
        ccTestMessage = "测速中…"
        try {
            val result = api.ccTest(conn(), id)
            ccTestMessage = if (result.ok) {
                buildString {
                    append(result.id)
                    result.latencyMs?.let { append(" · ").append(it).append("ms") }
                    result.status?.takeIf { it.isNotBlank() }?.let { append(" · ").append(it) }
                }
            } else {
                "${result.id} 测速失败：${result.text.take(300)}"
            }
        } catch (err: Exception) {
            ccTestMessage = "测速失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

/** Loads one of the console's dedicated text panels (proxy, MCP, prompts, env). */
fun AppViewModel.ccShowPanel(kind: String) {
    if (ccBusy) return
    viewModelScope.launch {
        ccBusy = true
        try {
            val (title, text) = when (kind) {
                "proxy" -> "cc-switch 代理" to api.ccProxy(conn())
                "mcp" -> "MCP 列表" to api.ccMcp(conn())
                "prompts" -> "提示词" to api.ccPrompts(conn())
                "env-tools" -> "环境工具" to api.ccEnv(conn(), "tools").text
                else -> "环境检查" to api.ccEnv(conn(), "check").text
            }
            ccPanelTitle = title
            ccPanelText = text
        } catch (err: Exception) {
            toast = "加载 $kind 失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

/** Opens one of the server-listed read-only views; [target] is needed by some of them. */
fun AppViewModel.ccShowView(view: CcViewSpec, target: String? = null) {
    if (ccBusy) return
    viewModelScope.launch {
        ccBusy = true
        try {
            ccPanelTitle = "🔍 ${view.label}"
            ccPanelText = api.ccView(conn(), view.name, target)
        } catch (err: Exception) {
            toast = "加载 ${view.label} 失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

fun AppViewModel.ccSyncMcp() {
    if (ccBusy) return
    viewModelScope.launch {
        ccBusy = true
        try {
            val result = api.ccSyncMcp(conn())
            toast = result.message.ifBlank { "MCP 已同步" }
            ccPanelTitle = "MCP 列表"
            ccPanelText = api.ccMcp(conn())
        } catch (err: Exception) {
            toast = "同步 MCP 失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

fun AppViewModel.ccActivatePrompt(id: String) {
    if (ccBusy) return
    viewModelScope.launch {
        ccBusy = true
        try {
            val result = api.ccActivatePrompt(conn(), id)
            toast = result.message.ifBlank { "提示词已启用" }
            ccPanelTitle = "提示词"
            ccPanelText = api.ccPrompts(conn())
        } catch (err: Exception) {
            toast = "启用提示词失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

fun AppViewModel.ccDeactivatePrompt() {
    if (ccBusy) return
    viewModelScope.launch {
        ccBusy = true
        try {
            val result = api.ccDeactivatePrompt(conn())
            toast = result.message.ifBlank { "提示词已停用" }
            ccPanelTitle = "提示词"
            ccPanelText = api.ccPrompts(conn())
        } catch (err: Exception) {
            toast = "停用提示词失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

/** `/cc stream <id>`: confirms the provider really streams instead of only answering. */
fun AppViewModel.ccStream(id: String) {
    if (ccBusy || id.isBlank()) return
    viewModelScope.launch {
        ccBusy = true
        try {
            val result = api.ccStream(conn(), id)
            ccPanelTitle = "流式检查 · $id"
            ccPanelText = result.text
        } catch (err: Exception) {
            toast = "流式检查失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

/** `/cc models <id>`: the model list the provider itself reports. */
fun AppViewModel.ccProviderModels(id: String) {
    if (ccBusy || id.isBlank()) return
    viewModelScope.launch {
        ccBusy = true
        try {
            val result = api.ccProviderModels(conn(), id)
            ccPanelTitle = "可用模型 · $id"
            ccPanelText = result.text
        } catch (err: Exception) {
            toast = "拉取模型列表失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

/** `/cc mcp import <json>`: paste an mcpServers block, then the list refreshes. */
fun AppViewModel.ccImportMcp(raw: String) {
    if (ccBusy) return
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) {
        toast = "请粘贴 MCP 配置 JSON"
        return
    }
    viewModelScope.launch {
        ccBusy = true
        try {
            val result = api.ccImportMcp(conn(), trimmed)
            toast = result.message.ifBlank { "已提交 MCP 导入" }
            ccPanelTitle = "MCP 列表"
            ccPanelText = api.ccMcp(conn())
        } catch (err: Exception) {
            toast = "导入 MCP 失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

/** `/cc prompt new <name>`: create a prompt file, then the list refreshes. */
fun AppViewModel.ccCreatePrompt(name: String, content: String) {
    if (ccBusy) return
    val promptName = name.trim()
    if (promptName.isEmpty() || content.isBlank()) {
        toast = "请填写名称与提示词内容"
        return
    }
    if (promptName.any { it.isWhitespace() }) {
        toast = "提示词名称不能包含空格"
        return
    }
    viewModelScope.launch {
        ccBusy = true
        try {
            val result = api.ccCreatePrompt(conn(), promptName, content)
            toast = result.message.ifBlank { "已创建提示词 $promptName" }
            ccPanelTitle = "提示词"
            ccPanelText = api.ccPrompts(conn())
        } catch (err: Exception) {
            toast = "创建提示词失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

/** `/cc sessions search <关键词>`; the read-only listing stays on the 会话 view. */
fun AppViewModel.ccSessionsSearch(query: String) {
    if (ccBusy) return
    val trimmed = query.trim()
    if (trimmed.isEmpty()) {
        toast = "请输入搜索关键词"
        return
    }
    if (trimmed.startsWith("-")) {
        toast = "关键词不能以 - 开头"
        return
    }
    viewModelScope.launch {
        ccBusy = true
        try {
            val result = api.ccSessionsSearch(conn(), trimmed)
            ccPanelTitle = "🔍 会话搜索 · $trimmed"
            ccPanelText = result.text
        } catch (err: Exception) {
            toast = "搜索会话失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

/** `/cc deeplink <ccswitch://…>` after the app-side confirmation. */
fun AppViewModel.ccDeeplink(url: String) {
    if (ccBusy) return
    val trimmed = url.trim()
    if (!trimmed.startsWith("ccswitch://v1/import?")) {
        toast = "只接受 ccswitch://v1/import?... 形式的链接"
        return
    }
    viewModelScope.launch {
        ccBusy = true
        try {
            val result = api.ccDeeplink(conn(), trimmed)
            toast = result.message.ifBlank { if (result.ok) "已导入 Deep Link" else "Deep Link 导入失败" }
            ccPanelTitle = "Deep Link 导入"
            ccPanelText = result.text
            // A link can add providers, so the console should show the new state at once
            refreshCcAfterMutation()
        } catch (err: Exception) {
            toast = "Deep Link 导入失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

/** `/cc quota <id>`: usage read-out only, never the credit-burning reset. */
fun AppViewModel.ccQuota(id: String) {
    if (ccBusy || id.isBlank()) return
    viewModelScope.launch {
        ccBusy = true
        try {
            val result = api.ccQuota(conn(), id)
            ccPanelTitle = "配额 · $id"
            ccPanelText = result.text
        } catch (err: Exception) {
            toast = "读取配额失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}


/**
 * Telegram's `/cc run <argv>` for any command its guard accepts: the App types the same
 * words. A refusal that asks for confirmation opens the dialog instead of failing, and
 * confirming re-sends the identical argv with `confirm`.
 */
fun AppViewModel.runCcRaw(words: String, confirm: Boolean) {
    if (ccBusy) return
    val argv = ccRawArgv(words)
    if (argv.isEmpty()) {
        toast = "没有要执行的 cc-switch 参数"
        return
    }
    viewModelScope.launch {
        ccBusy = true
        try {
            val result = api.ccRun(conn(), argv, confirm)
            val shown = result.command.ifBlank { argv.joinToString(" ") }
            toast = result.message.ifBlank { if (result.ok) "已完成：$shown" else "执行失败：$shown" }
            ccPanelTitle = "⌨️ $shown"
            ccPanelText = result.text
            ccRawConfirmation = null
            // Provider commands change what the console lists, so its header refreshes
            if (argv.first() == "provider" || argv.first() == "use") refreshCcAfterMutation()
        } catch (err: ApiException) {
            if (!confirm && err.code == 400 && err.message.orEmpty().contains("需要确认")) {
                ccRawConfirmation = words
            } else {
                toast = "cc-switch 执行失败：${err.message}"
            }
        } catch (err: Exception) {
            toast = "cc-switch 执行失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

fun AppViewModel.confirmCcRaw() {
    val words = ccRawConfirmation ?: return
    ccRawConfirmation = null
    runCcRaw(words, true)
}

fun AppViewModel.dismissCcRaw() {
    ccRawConfirmation = null
}

/** Runs one allowlisted mutating command; the server re-checks the confirm flag. */
fun AppViewModel.runCcExec(name: String, arg: String?, confirm: Boolean) {
    if (ccBusy) return
    val command = ccCommands.find { it.name == name } ?: return
    viewModelScope.launch {
        ccBusy = true
        try {
            val result = api.ccExec(conn(), name, arg, confirm)
            toast = result.message.ifBlank { if (result.ok) "已完成：${command.label}" else "执行失败：${command.label}" }
            ccPanelTitle = "🛠 ${command.label}"
            ccPanelText = result.text
            if (name.startsWith("provider-")) refreshCcAfterMutation()
        } catch (err: Exception) {
            // Same page rule as above: cc failures must not be filed under the chat
            toast = "${command.label} 失败：${err.message}"
        } finally {
            ccBusy = false
        }
    }
}

fun AppViewModel.clearCcPanel() {
    ccPanelTitle = null
    ccPanelText = null
    ccTestMessage = null
}

/** Closes the speed-test sheet without touching the output panel behind it. */
fun AppViewModel.clearCcTestMessage() {
    ccTestMessage = null
}

/** A provider write already succeeded; a failed list re-read must not turn it into a failure. */
internal suspend fun AppViewModel.refreshCcAfterMutation() {
    try {
        reloadCcTables()
    } catch (err: CancellationException) {
        throw err
    } catch (_: Exception) {
        showToast("操作已完成，但列表刷新失败；请点右上角刷新")
    }
}

// ---- magpie ----

fun AppViewModel.refreshMagpie() {
    if (magpieRefreshing) return
    magpieRefreshing = true
    magpieError = null
    guarded("加载 magpie", onError = { magpieError = "无法加载 magpie 状态：${it.message}" }) {
        try {
            reloadMagpie()
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            magpieError = if (err is NotConfiguredException) err.message else "无法加载 magpie 状态：${err.message}"
            throw err
        } finally {
            magpieRefreshing = false
        }
    }
}

internal fun AppViewModel.refreshMagpieQuietly() {
    if (magpieRefreshing) return
    magpieRefreshing = true
    viewModelScope.launch {
        try {
            reloadMagpie()
            magpieError = null
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            magpieError = if (err is NotConfiguredException) err.message else "无法加载 magpie 状态：${err.message}"
        } finally {
            magpieRefreshing = false
        }
    }
}

internal suspend fun AppViewModel.reloadMagpie() {
    magpie = api.magpieOverview(conn())
}

/** Runs one read-only view; the server owns the argv, so only a listed name is accepted. */
fun AppViewModel.showMagpieView(name: String, target: String? = null) {
    if (magpieRunning) return
    viewModelScope.launch {
        magpieRunning = true
        magpieError = null
        try {
            val result = api.magpieView(conn(), name, target)
            magpieTitle = result.label.ifBlank { name }
            magpieOutput = result.text.ifBlank { "（无输出）" }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            magpieError = "读取 magpie 视图失败：${err.message}"
            magpieTitle = "magpie 错误"
            magpieOutput = err.message ?: "读取失败"
        } finally {
            magpieRunning = false
        }
    }
}

/** Adds a magpie provider through the dedicated secret-safe route (exact-value masking). */
fun AppViewModel.addMagpieProvider(preset: String, apiKey: String) {
    if (magpieRunning) return
    val safePreset = preset.trim()
    val safeKey = apiKey.trim()
    if (safePreset.isEmpty() || safeKey.isEmpty()) {
        toast = "请填写预设名称与 API Key"
        return
    }
    viewModelScope.launch {
        magpieRunning = true
        magpieError = null
        try {
            val result = api.magpieAddProvider(conn(), safePreset, safeKey)
            magpieTitle = "添加 Provider · $safePreset"
            magpieOutput = result.text.ifBlank { "已添加 Provider $safePreset" }
            toast = "已添加 Provider $safePreset"
            try {
                reloadMagpie()
            } catch (err: CancellationException) {
                throw err
            } catch (_: Exception) {
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            magpieError = "添加 Provider 失败：${err.message}"
        } finally {
            magpieRunning = false
        }
    }
}

/**
 * Telegram's `/magpie <cmd>` and `/magpie run <argv>`. Routes `provider add`,
 * `agent <agent> <model>`, and `group add` to their dedicated server endpoints so
 * secrets never touch raw passthrough and Telegram shorthand syntax works identically.
 */
fun AppViewModel.runMagpie(words: String, confirm: Boolean = false) {
    if (magpieRunning) return
    val rawTokens = tokenizeShellWords(words)
    if (rawTokens.isEmpty()) {
        toast = "没有要执行的 magpie 参数"
        return
    }
    val first = rawTokens[0].lowercase()
    // Telegram-style `/magpie status|panel` refreshes the overview instead of failing in CLI.
    if (rawTokens.size == 1 && (first == "status" || first == "panel")) {
        refreshMagpie()
        return
    }
    if (rawTokens.size == 1 && first == "help") {
        magpieTitle = "magpie 帮助"
        magpieOutput = "常用参数：providers、presets、agents、ls、models [agent]、groups、quota、usage [today|7d|30d|all]、claude deepseek/deepseek-chat、sync"
        return
    }
    // Strip Telegram's optional leading `run` verb.
    val tokens = if (first == "run") rawTokens.drop(1) else rawTokens
    if (tokens.isEmpty()) {
        toast = "用法：输入要传给 magpie 的参数，例如 providers"
        return
    }
    viewModelScope.launch {
        magpieRunning = true
        magpieError = null
        try {
            val cmd = tokens[0].lowercase()
            val sub = tokens.getOrNull(1)?.lowercase()
            val (title, result, mutating) = when {
                cmd == "provider" && sub == "add" && tokens.size >= 4 -> {
                    val preset = tokens[2]
                    val key = tokens.drop(3).joinToString(" ")
                    Triple("provider add $preset", api.magpieAddProvider(conn(), preset, key), true)
                }
                cmd == "agent" && tokens.size >= 3 -> {
                    val agent = tokens[1]
                    val model = tokens.drop(2).joinToString(" ")
                    Triple("$agent $model", api.magpieSetAgent(conn(), agent, model), true)
                }
                cmd == "agent" && tokens.size == 2 -> {
                    val agent = tokens[1]
                    Triple(agent, api.magpieRun(conn(), listOf(agent), confirm), false)
                }
                cmd == "group" && sub == "add" && tokens.size >= 4 -> {
                    val name = tokens[2]
                    val pairs = tokens.drop(3)
                    Triple("group add $name", api.magpieAddGroup(conn(), name, pairs), true)
                }
                else -> {
                    Triple(
                        tokens.take(3).joinToString(" "),
                        api.magpieRun(conn(), tokens, confirm),
                        cmd == "provider" || cmd == "group" || cmd == "sync",
                    )
                }
            }
            magpieTitle = title
            magpieOutput = result.text.ifBlank { "（无输出）" }
            magpieConfirmation = null
            // The command already succeeded; a refresh hiccup must not turn it into a failure.
            if (mutating) {
                try {
                    reloadMagpie()
                } catch (err: CancellationException) {
                    throw err
                } catch (_: Exception) {
                }
            }
        } catch (err: CancellationException) {
            throw err
        } catch (err: ApiException) {
            if (!confirm && err.code == 400 && err.message.orEmpty().contains("需要确认")) {
                magpieConfirmation = words
            } else {
                magpieError = "magpie 执行失败：${err.message}"
            }
        } catch (err: Exception) {
            magpieError = "magpie 执行失败：${err.message}"
        } finally {
            magpieRunning = false
        }
    }
}

fun AppViewModel.confirmMagpieRun() {
    val words = magpieConfirmation ?: return
    magpieConfirmation = null
    runMagpie(words, true)
}

fun AppViewModel.dismissMagpieRun() {
    magpieConfirmation = null
}

/**
 * Runs one command from the server's own catalog. A command that needs a target is never
 * sent without one, and a destructive one is sent only after the confirmation dialog.
 */
fun AppViewModel.runMagpieCommand(name: String, target: String? = null, confirm: Boolean = false) {
    if (magpieRunning) return
    val spec = magpie?.commands?.find { it.name == name } ?: return
    val value = target?.trim()?.takeIf { it.isNotEmpty() }
    if (spec.needsTarget && value == null) {
        toast = "请填写${spec.targetLabel}"
        return
    }
    viewModelScope.launch {
        magpieRunning = true
        magpieError = null
        try {
            val result = api.magpieExec(conn(), name, value, confirm)
            magpieTitle = result.label.ifBlank { spec.label }
            magpieOutput = result.text.ifBlank { "（无输出）" }
            magpieCommandConfirmation = null
            refreshMagpieAfterCommand(name)
        } catch (err: CancellationException) {
            throw err
        } catch (err: ApiException) {
            if (!confirm && err.code == 400 && err.message.orEmpty().contains("需要确认")) {
                magpieCommandConfirmation = spec to value
            } else {
                magpieError = "magpie 执行失败：${err.message}"
            }
        } catch (err: Exception) {
            magpieError = "magpie 执行失败：${err.message}"
        } finally {
            magpieRunning = false
        }
    }
}

fun AppViewModel.confirmMagpieCommand() {
    val (spec, target) = magpieCommandConfirmation ?: return
    magpieCommandConfirmation = null
    runMagpieCommand(spec.name, target, true)
}

fun AppViewModel.dismissMagpieCommand() {
    magpieCommandConfirmation = null
}

/** A write can change the gateway header, so reload it without hiding a successful command. */
internal suspend fun AppViewModel.refreshMagpieAfterCommand(name: String) {
    val mutating = setOf("sync", "update", "daemon-start", "daemon-stop", "daemon-restart", "provider-rm", "group-rm")
    if (name !in mutating) return
    try {
        reloadMagpie()
    } catch (err: CancellationException) {
        throw err
    } catch (_: Exception) {
    }
}

fun AppViewModel.clearMagpieOutput() {
    magpieTitle = ""
    magpieOutput = ""
}
