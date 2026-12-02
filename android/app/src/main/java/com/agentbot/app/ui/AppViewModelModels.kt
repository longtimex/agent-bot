package com.agentbot.app.ui

import androidx.lifecycle.viewModelScope
import com.agentbot.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

fun AppViewModel.refreshCustomModels() {
    if (customModelsBusy) return
    customModelsBusy = true
    guarded(
        "加载自定义模型",
        onError = { customModelsError = "无法加载自定义模型：${it.message}" },
    ) {
        customModelsError = null
        try {
            val result = api.customModels(conn())
            customModels = result.models
            agentBindings = result.agents
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            customModelsError = "无法加载自定义模型：${err.message}"
        }
        customModelsBusy = false
    }
}

/** Input format matches `/cc model add 简称 provider/modelID [显示名]`. */
/** Structured form: provider block is created when baseURL is given. */
fun AppViewModel.addCustomModelFull(
    key: String,
    providerID: String,
    modelID: String,
    label: String,
    baseURL: String,
    apiKey: String,
    onDone: (Boolean) -> Unit = {},
) {
    guarded(
        "添加模型",
        onError = {
            modelActionError = it.message
            modelDraftRejected = true
            onDone(false)
        },
    ) {
        api.addCustomModel(
            conn(),
            key.trim().ifBlank { modelID.substringAfterLast('/').lowercase() },
            providerID.trim(),
            modelID.trim(),
            label.trim().ifBlank { null },
            baseURL = baseURL.trim().ifBlank { null },
            apiKey = apiKey.trim().ifBlank { null },
        )
        modelDraftRejected = false
        refreshCustomModels()
        val liveOpenCode = session?.engine
        toast = if (liveOpenCode != null && liveOpenCode != "opencode") {
            "已添加模型 $key（当前会话在 $liveOpenCode，切回 OpenCode 后才能选用）"
        } else {
            "已添加模型 $key"
        }
        onDone(true)
    }
}

fun AppViewModel.addCustomModel(input: String): Boolean {
    val tokens = input.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (tokens.size < 2) {
        modelActionError = "用法：简称 provider/modelID [显示名] [--attachment] [--context N] [--output N]"
        modelDraftRejected = true
        return false
    }
    val key = tokens[0]
    val slash = tokens[1].indexOf('/')
    if (slash <= 0 || slash == tokens[1].length - 1) {
        modelActionError = "第二项必须是 provider/modelID，例如 custom/my-model-id"
        modelDraftRejected = true
        return false
    }
    val providerID = tokens[1].substring(0, slash)
    val modelID = tokens[1].substring(slash + 1)
    // Telegram's `/cc model add` flags, spelled the same way here so one line works in either client
    var attachment: Boolean? = null
    var contextWindow: Int? = null
    var outputLimit: Int? = null
    val labelParts = mutableListOf<String>()
    var index = 2
    while (index < tokens.size) {
        val token = tokens[index]
        val equals = token.indexOf('=')
        val name = if (equals > 0) token.substring(0, equals) else token
        val inline = if (equals > 0) token.substring(equals + 1) else null
        when (name) {
            "--attachment", "--vision", "-a" -> {
                attachment = true
                index += 1
            }

            "--context", "--ctx" -> {
                val raw = inline ?: tokens.getOrNull(index + 1)
                contextWindow = positiveLimit(name, raw) ?: return false
                index += if (inline == null) 2 else 1
            }

            "--output", "--max-output" -> {
                val raw = inline ?: tokens.getOrNull(index + 1)
                outputLimit = positiveLimit(name, raw) ?: return false
                index += if (inline == null) 2 else 1
            }

            else -> {
                if (token.startsWith("-")) {
                    modelActionError = "未知参数：$token"
                    modelDraftRejected = true
                    return false
                }
                labelParts.add(token)
                index += 1
            }
        }
    }
    val label = labelParts.joinToString(" ").ifBlank { null }
    viewModelScope.launch {
        modelBusy = true
        try {
            val result = api.addCustomModel(conn(), key, providerID, modelID, label, attachment, contextWindow, outputLimit)
            modelActionError = null
            modelDraftRejected = false
            toast = result.message ?: "已添加模型"
            refreshCustomModels()
            refreshModels()
        } catch (err: Exception) {
            modelActionError = "添加模型失败：${err.message}"
            modelDraftRejected = false
        } finally {
            modelBusy = false
        }
    }
    return true
}

/** `--context 200000` and `--output 64000` take a positive integer, or the dialog says so. */
internal fun AppViewModel.positiveLimit(flag: String, raw: String?): Int? {
    val value = raw?.toIntOrNull()
    if (value == null || value <= 0) {
        modelActionError = "$flag 需要一个正整数，例如 $flag 200000。"
        modelDraftRejected = true
        return null
    }
    return value
}

/** Mirrors `/cc model assign`: bind an agent (or `self`) to a model shorthand. */
fun AppViewModel.assignAgentModel(agent: String, model: String) {
    if (modelBusy) return
    viewModelScope.launch {
        modelBusy = true
        try {
            val result = api.assignAgent(conn(), agent, model)
            modelActionError = null
            modelDraftRejected = false
            toast = result.sessionMessage?.let { "${result.message} $it" } ?: result.message
            refreshCustomModels()
            refreshSession()
        } catch (err: Exception) {
            modelActionError = "绑定 Agent 模型失败：${err.message}"
            modelDraftRejected = false
        } finally {
            modelBusy = false
        }
    }
}

fun AppViewModel.removeCustomModel(key: String, force: Boolean = false) {
    viewModelScope.launch {
        modelBusy = true
        try {
            toast = api.removeCustomModel(conn(), key, force)
            modelActionError = null
            modelDraftRejected = false
            modelDeleteBlocked = null
            modelDeleteBlockedKey = null
            refreshCustomModels()
            refreshModels()
            refreshSession()
        } catch (err: ApiException) {
            if (err.code == 409 && !force) {
                modelDeleteBlocked = err.message
                modelDeleteBlockedKey = key
            } else {
                modelActionError = "删除模型失败：${err.message}"
            }
        } catch (err: Exception) {
            modelActionError = "删除模型失败：${err.message}"
        } finally {
            modelBusy = false
        }
    }
}

fun AppViewModel.clearModelDeleteBlocked() {
    modelDeleteBlocked = null
    modelDeleteBlockedKey = null
}

/** Installs, updates or uninstalls an Agent CLI; the caller confirms first. */
fun AppViewModel.runAgentAction(engine: String, action: String) {
    if (agentBusy != null) return
    viewModelScope.launch {
        agentBusy = engine
        try {
            // The dialog already showed the command, so a removal the bot did not perform
            // can go ahead without a second round trip.
            val result = api.agentAction(conn(), engine, action, confirm = action == "uninstall")
            agentResult = result
            toast = result.message ?: "操作完成"
            agents = api.agents(conn())
            session = api.session(conn())
        } catch (err: Exception) {
            connectionError = "操作失败：${err.message}"
        } finally {
            agentBusy = null
        }
    }
}

fun AppViewModel.clearAgentResult() {
    agentResult = null
}

fun AppViewModel.switchAgent(engine: String) {
    guarded("切换引擎") { applyEngine(engine) }
}

internal suspend fun AppViewModel.applyEngine(engine: String) {
    val result = api.switchAgent(conn(), engine)
    session = result.session
    // The server's own note covers "already on this engine" and a missing CLI binary
    toast = result.message ?: "已切换到 ${result.session.engineLabel ?: engine}"
    refreshModels()
}

/** `/agent <id>` resolves against the server's engine list, the way Telegram's `/agent` does. */
fun AppViewModel.switchAgentByQuery(query: String) {
    val wanted = query.trim().lowercase()
    guarded("切换引擎") {
        if (agents.isEmpty()) agents = api.agents(conn())
        val hit = agents.matchEngine(wanted)
        if (hit == null) {
            val ids = agents.map { it.id }
            // An older server does not list the built-in engine, so always name it
            val choices = if ("opencode" in ids) ids else ids + "opencode"
            connectionError = "未识别的 Agent 引擎：$query，可选：${choices.joinToString("、")}"
        } else {
            applyEngine(hit.id)
        }
    }
}

fun AppViewModel.setModel(model: ModelEntry) {
    guarded("切换模型") { applyModel(model) }
}

internal suspend fun AppViewModel.applyModel(model: ModelEntry) {
    val message = api.setModel(conn(), model.value)
    session = api.session(conn())
    toast = message
}

/** `/model <id|label>` picks a listed model, matching the same words Telegram accepts. */
fun AppViewModel.selectModelByQuery(query: String) {
    val wanted = query.trim().lowercase()
    guarded("切换模型") {
        if (modelChoices.models.isEmpty()) modelChoices = api.models(conn())
        val hit = modelChoices.models.matchModel(wanted)
        if (hit == null) {
            connectionError = modelMissMessage(modelChoices, query)
        } else {
            applyModel(hit)
        }
    }
}

/** Telegram's refusal for a `/model <word>` that lands on nothing, worded per engine. */
internal fun AppViewModel.modelMissMessage(choices: ModelChoices, query: String): String {
    if (choices.models.isNotEmpty()) {
        return "未找到模型：$query，可选：${choices.models.joinToString("、") { it.label }}"
    }
    return choices.modelHint?.let {
        "当前没有可列出的模型：$it（仍可直接输入模型 ID）"
    } ?: "该引擎没有返回模型信息；可在「引擎管理」改用 OpenCode，或直接发送 /model <模型ID>。"
}

/** `/engine <id>` pins the next message to a CLI engine without touching the session. */
fun AppViewModel.pinEngineByQuery(query: String) {
    val wanted = query.trim().lowercase()
    if (wanted == "opencode") {
        // The built-in engine is listed now, but a pin only means "use something else",
        // so asking for OpenCode clears it rather than pinning its id
        updateOneOffEngine(null)
        toast = "下一条消息交给 OpenCode"
        return
    }
    guarded("设置一次性引擎") {
        if (agents.isEmpty()) agents = api.agents(conn())
        val hit = agents.matchEngine(wanted)
        if (hit == null) {
            connectionError = "未识别的 Agent 引擎：$query"
        } else {
            updateOneOffEngine(hit.id)
            toast = "下一条消息交给 ${hit.label}"
        }
    }
}

/** `/model! <id|label>` pins the next message's model for the pinned engine. */
fun AppViewModel.pinModelByQuery(query: String) {
    val wanted = query.trim().lowercase()
    val local = if (oneOffEngine != null) oneOffChoices else modelChoices
    local.models.matchModel(wanted)?.let {
        updateOneOffModel(it.value)
        toast = "下一条消息的模型：${it.label}"
        return
    }
    guarded("设置一次性模型") {
        val choices = api.models(conn(), oneOffModelEngine)
        if (oneOffEngine != null) {
            oneOffChoices = choices
            oneOffModelsError = null
        } else {
            modelChoices = choices
            modelsError = null
        }
        val hit = choices.models.matchModel(wanted)
        // A CLI that lists nothing but names a format takes the word as typed, like Telegram
        val raw = query.trim()
        if (hit != null) {
            updateOneOffModel(hit.value)
            toast = "下一条消息的模型：${hit.label}"
        } else if (choices.models.isEmpty() && choices.modelHint != null) {
            updateOneOffModel(raw)
            toast = "下一条消息的模型：$raw"
        } else {
            connectionError = modelMissMessage(choices, query)
        }
    }
}

// ---- Hermes memory ----

fun AppViewModel.refreshHermes() {
    if (hermesBusy) return
    hermesBusy = true
    hermesError = null
    viewModelScope.launch {
        try {
            hermes = api.hermes(conn())
            hermesError = null
            connectionError = null
        } catch (err: Exception) {
            hermesError = if (err is NotConfiguredException) err.message else "无法加载 Hermes 记忆：${err.message}"
        } finally {
            hermesBusy = false
        }
    }
}

/** `set` and `clear` replace the whole file, so the screen confirms before either posts. */
fun AppViewModel.saveHermes(kind: String, content: String) = hermesWrite(kind, "set", content)

fun AppViewModel.clearHermes(kind: String) = hermesWrite(kind, "clear", null)

fun AppViewModel.setHermesEnabled(kind: String, enabled: Boolean) =
    hermesWrite(kind, if (enabled) "enable" else "disable", null)

internal fun AppViewModel.hermesWrite(kind: String, action: String, content: String?) {
    if (hermesBusy) return
    hermesBusy = true
    hermesError = null
    hermesMessage = null
    viewModelScope.launch {
        try {
            val result = api.hermesAction(conn(), kind, action, content, confirm = action == "set" || action == "clear")
            // The server reports what the file holds now, so the editor shows stored text.
            // When that refresh itself failed the state fields are absent: keeping the last
            // read beats painting an empty editor over text the user might then save back.
            if (result.refreshed) {
                hermes = HermesMemory(
                    limits = result.limits,
                    memory = result.memory,
                    user = result.user,
                    memoryEnabled = result.memoryEnabled,
                    userEnabled = result.userEnabled,
                )
            }
            hermesMessage = result.message
        } catch (err: Exception) {
            hermesError = if (err is NotConfiguredException) err.message else "Hermes 记忆操作失败：${err.message}"
        } finally {
            hermesBusy = false
        }
    }
}
