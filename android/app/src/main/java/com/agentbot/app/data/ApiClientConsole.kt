package com.agentbot.app.data

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

// ---- cc-switch ----

/** Lists providers and runs `--version`; each cc-switch call may take up to 20s. */
suspend fun ApiClient.ccStatus(connection: Connection): CcStatus {
    val text = executeEncryptedFallback(connection, "GET", "/cc", client = longHttp)
    return json.decodeFromJsonElement(CcStatus.serializer(), json.parseToJsonElement(text).jsonObject)
}

suspend fun ApiClient.ccUse(connection: Connection, id: String): CcActionResult {
    val res = send(connection, "POST", "/cc/use", buildJsonObject { put("id", id) })
    return json.decodeFromJsonElement(CcActionResult.serializer(), res)
}

/** Omitting [id] tests the current provider, mirroring `/cc test`. */
suspend fun ApiClient.ccTest(connection: Connection, id: String?): CcTestResult {
    val body = buildJsonObject { id?.takeIf { it.isNotBlank() }?.let { put("id", it) } }
    val text = executeEncryptedFallback(connection, "POST", "/cc/test", body, client = longHttp)
    return json.decodeFromJsonElement(CcTestResult.serializer(), json.parseToJsonElement(text).jsonObject)
}

/** `/cc stream <id>` and `/cc models <id>` — both talk to the provider, so they are slow. */
private suspend fun ApiClient.ccProviderText(connection: Connection, kind: String, id: String): CcText {
    val path = "/cc/$kind?id=" + Uri.encode(id)
    val text = executeEncryptedFallback(connection, "GET", path, client = longHttp)
    return json.decodeFromJsonElement(CcText.serializer(), json.parseToJsonElement(text))
}

suspend fun ApiClient.ccStream(connection: Connection, id: String): CcText = ccProviderText(connection, "stream", id)

suspend fun ApiClient.ccProviderModels(connection: Connection, id: String): CcText = ccProviderText(connection, "models", id)

suspend fun ApiClient.ccProxy(connection: Connection): String = ccTextResource(connection, "/cc/proxy")

suspend fun ApiClient.ccMcp(connection: Connection): String = ccTextResource(connection, "/cc/mcp")

suspend fun ApiClient.ccPrompts(connection: Connection): String = ccTextResource(connection, "/cc/prompts")

/** Read-only cc-switch views offered by the server, with their target prompts. */
suspend fun ApiClient.ccViews(connection: Connection): List<CcViewSpec> {
    val text = executeEncryptedFallback(connection, "GET", "/cc/views", client = longHttp)
    return parseList(json.parseToJsonElement(text).jsonObject, "views", CcViewSpec.serializer())
}

/** One view from [ccViews]; [target] is the id/keyword the view asks for. */
suspend fun ApiClient.ccView(connection: Connection, name: String, target: String? = null): String {
    val suffix = target?.takeIf { it.isNotBlank() }?.let { "&target=" + Uri.encode(it) } ?: ""
    val text = executeEncryptedFallback(connection, "GET", "/cc/view?name=${Uri.encode(name)}$suffix", client = longHttp)
    return json.parseToJsonElement(text).jsonObject["text"]?.jsonPrimitive?.content.orEmpty()
}

/** `env check`/`env tools` shell out to cc-switch, so this shares the long client. */
suspend fun ApiClient.ccEnv(connection: Connection, mode: String): CcText {
    val text = executeEncryptedFallback(connection, "GET", "/cc/env?mode=$mode", client = longHttp)
    return json.decodeFromJsonElement(CcText.serializer(), json.parseToJsonElement(text))
}

private suspend fun ApiClient.ccTextResource(connection: Connection, path: String): String {
    val text = executeEncryptedFallback(connection, "GET", path, client = longHttp)
    return json.parseToJsonElement(text).jsonObject["text"]?.jsonPrimitive?.content.orEmpty()
}

suspend fun ApiClient.ccSyncMcp(connection: Connection): CcActionResult {
    val text = executeEncryptedFallback(connection, "POST", "/cc/mcp/sync", client = longHttp)
    return json.decodeFromJsonElement(CcActionResult.serializer(), json.parseToJsonElement(text).jsonObject)
}

suspend fun ApiClient.ccActivatePrompt(connection: Connection, id: String): CcActionResult {
    val text = executeEncryptedFallback(
        connection,
        "POST",
        "/cc/prompts/activate",
        buildJsonObject { put("id", id) },
        longHttp,
    )
    return json.decodeFromJsonElement(CcActionResult.serializer(), json.parseToJsonElement(text).jsonObject)
}

suspend fun ApiClient.ccDeactivatePrompt(connection: Connection): CcActionResult {
    val text = executeEncryptedFallback(connection, "POST", "/cc/prompts/deactivate", client = longHttp)
    return json.decodeFromJsonElement(CcActionResult.serializer(), json.parseToJsonElement(text).jsonObject)
}

/** `/cc mcp import <json>` — paste a full mcpServers block. */
suspend fun ApiClient.ccImportMcp(connection: Connection, raw: String): CcActionResult {
    val body = buildJsonObject { put("json", raw) }
    val text = executeEncryptedFallback(connection, "POST", "/cc/mcp/import", body, client = longHttp)
    return json.decodeFromJsonElement(CcActionResult.serializer(), json.parseToJsonElement(text).jsonObject)
}

/** `/cc prompt new <name>` — creates a prompt file from the given body. */
suspend fun ApiClient.ccCreatePrompt(connection: Connection, name: String, content: String): CcActionResult {
    val body = buildJsonObject {
        put("name", name)
        put("content", content)
    }
    val text = executeEncryptedFallback(connection, "POST", "/cc/prompts/create", body, client = longHttp)
    return json.decodeFromJsonElement(CcActionResult.serializer(), json.parseToJsonElement(text).jsonObject)
}

/** `/cc sessions search <关键词>`: cc-switch scans its session index, so this is slow. */
suspend fun ApiClient.ccSessionsSearch(connection: Connection, query: String): CcText {
    val path = "/cc/sessions?q=" + Uri.encode(query)
    val text = executeEncryptedFallback(connection, "GET", path, client = longHttp)
    return json.decodeFromJsonElement(CcText.serializer(), json.parseToJsonElement(text))
}

/** `/cc deeplink <ccswitch://…>`: the caller confirms first, so `confirm` replays that tap. */
suspend fun ApiClient.ccDeeplink(connection: Connection, url: String): CcActionResult {
    val body = buildJsonObject {
        put("url", url)
        put("confirm", true)
    }
    val text = executeEncryptedFallback(connection, "POST", "/cc/deeplink", body, client = longHttp)
    return json.decodeFromJsonElement(CcActionResult.serializer(), json.parseToJsonElement(text).jsonObject)
}

/** `/cc quota <id>`: read-only usage, never the credit-burning `--reset`. */
suspend fun ApiClient.ccQuota(connection: Connection, id: String): CcText = ccProviderText(connection, "quota", id)

/** Values the create-form offers; cc-switch owns them, so the app never hardcodes them. */
suspend fun ApiClient.ccProviderMeta(connection: Connection): CcProviderMeta =
    json.decodeFromJsonElement(CcProviderMeta.serializer(), getBody(connection, "/cc/providers"))

/** `/cc provider add …`: the key goes out but the server masks it in every reply. */
suspend fun ApiClient.ccAddProvider(connection: Connection, draft: CcProviderDraft): CcActionResult {
    val body = buildJsonObject {
        put("name", draft.name)
        draft.id?.let { put("id", it) }
        draft.template?.let { put("template", it) }
        draft.baseUrl?.let { put("baseUrl", it) }
        draft.apiKey?.let { put("apiKey", it) }
        draft.model?.let { put("model", it) }
        draft.apiFormat?.let { put("apiFormat", it) }
        draft.config?.let { put("config", it) }
    }
    val text = executeEncryptedFallback(connection, "POST", "/cc/providers", body, client = longHttp)
    return json.decodeFromJsonElement(CcActionResult.serializer(), json.parseToJsonElement(text).jsonObject)
}

/** Mutating cc-switch commands the server allows; drives the app's danger zone. */
suspend fun ApiClient.ccExecCommands(connection: Connection): List<CcExecCommand> {
    val text = executeEncryptedFallback(connection, "GET", "/cc/exec", client = longHttp)
    return parseList(json.parseToJsonElement(text).jsonObject, "commands", CcExecCommand.serializer())
}

suspend fun ApiClient.ccExec(connection: Connection, name: String, arg: String?, confirm: Boolean): CcExecResult {
    val body = buildJsonObject {
        put("name", name)
        arg?.takeIf { it.isNotBlank() }?.let { put("arg", it) }
        if (confirm) put("confirm", true)
    }
    val text = executeEncryptedFallback(connection, "POST", "/cc/exec", body, client = longHttp)
    return json.decodeFromJsonElement(CcExecResult.serializer(), json.parseToJsonElement(text))
}

// ---- magpie ----

/** `/magpie`: CLI availability, version, gateway health, and the server's view/command lists. */
suspend fun ApiClient.magpieOverview(connection: Connection): MagpieOverview {
    val text = executeEncryptedFallback(connection, "GET", "/magpie", client = longHttp)
    return json.decodeFromJsonElement(MagpieOverview.serializer(), json.parseToJsonElement(text).jsonObject)
}

/** One read-only magpie view; long views (quota/usage) share the long client. */
suspend fun ApiClient.magpieView(connection: Connection, name: String, target: String? = null): MagpieViewResult {
    val suffix = target?.takeIf { it.isNotBlank() }?.let { "&target=" + Uri.encode(it) } ?: ""
    val text = executeEncryptedFallback(connection, "GET", "/magpie/view?name=${Uri.encode(name)}$suffix", client = longHttp)
    return json.decodeFromJsonElement(MagpieViewResult.serializer(), json.parseToJsonElement(text).jsonObject)
}

/**
 * Telegram's `/magpie run <argv>`: any non-interactive magpie command. `confirm` answers
 * the server guard's own request; destructive commands refuse without it.
 */
suspend fun ApiClient.magpieRun(connection: Connection, args: List<String>, confirm: Boolean): MagpieRunResult {
    val body = buildJsonObject {
        put("args", buildJsonArray { args.forEach { add(it) } })
        if (confirm) put("confirm", true)
    }
    val text = executeEncryptedFallback(connection, "POST", "/magpie/run", body, client = longHttp)
    return json.decodeFromJsonElement(MagpieRunResult.serializer(), json.parseToJsonElement(text))
}

/** Runs one server-listed command; its name and target are validated again by the bot. */
suspend fun ApiClient.magpieExec(
    connection: Connection,
    name: String,
    target: String? = null,
    confirm: Boolean = false,
): MagpieExecResult {
    val body = buildJsonObject {
        put("name", name)
        target?.takeIf { it.isNotBlank() }?.let { put("target", it) }
        if (confirm) put("confirm", true)
    }
    val text = executeEncryptedFallback(connection, "POST", "/magpie/exec", body, client = longHttp)
    return json.decodeFromJsonElement(MagpieExecResult.serializer(), json.parseToJsonElement(text))
}

/** Dedicated secret-safe `provider add` route: the server masks the exact key on output and error. */
suspend fun ApiClient.magpieAddProvider(connection: Connection, preset: String, key: String): MagpieRunResult {
    val body = buildJsonObject {
        put("preset", preset)
        put("key", key)
    }
    val text = executeEncryptedFallback(connection, "POST", "/magpie/provider", body, client = longHttp)
    return json.decodeFromJsonElement(MagpieRunResult.serializer(), json.parseToJsonElement(text))
}

/** Dedicated `magpie <agent> <model>` route. */
suspend fun ApiClient.magpieSetAgent(connection: Connection, agent: String, model: String): MagpieRunResult {
    val body = buildJsonObject {
        put("agent", agent)
        put("model", model)
    }
    val text = executeEncryptedFallback(connection, "POST", "/magpie/agent", body, client = longHttp)
    return json.decodeFromJsonElement(MagpieRunResult.serializer(), json.parseToJsonElement(text))
}

/** Dedicated `magpie group add <name> <pairs...>` route. */
suspend fun ApiClient.magpieAddGroup(connection: Connection, name: String, pairs: List<String>): MagpieRunResult {
    val body = buildJsonObject {
        put("name", name)
        put("pairs", buildJsonArray { pairs.forEach { add(it) } })
    }
    val text = executeEncryptedFallback(connection, "POST", "/magpie/group", body, client = longHttp)
    return json.decodeFromJsonElement(MagpieRunResult.serializer(), json.parseToJsonElement(text))
}

/**
 * Telegram's `/cc run <argv>`: one non-interactive cc-switch command as the words the
 * server's guard accepts. `confirm` answers the guard's own request for confirmation.
 */
suspend fun ApiClient.ccRun(connection: Connection, args: List<String>, confirm: Boolean): CcRunResult {
    val body = buildJsonObject {
        put("args", buildJsonArray { args.forEach { add(it) } })
        if (confirm) put("confirm", true)
    }
    val text = executeEncryptedFallback(connection, "POST", "/cc/run", body, client = longHttp)
    return json.decodeFromJsonElement(CcRunResult.serializer(), json.parseToJsonElement(text))
}

/**
 * Both Hermes memory blobs plus cc-switch's limits summary, in one read. Three CLI calls
 * behind it, so it gets the long client like every other cc-switch view.
 */
suspend fun ApiClient.hermes(connection: Connection): HermesMemory {
    val text = executeEncryptedFallback(connection, "GET", "/cc/hermes", client = longHttp)
    return json.decodeFromJsonElement(HermesMemory.serializer(), json.parseToJsonElement(text).jsonObject)
}

/**
 * `set` and `clear` overwrite the blob and `enable`/`disable` decide whether Hermes loads
 * it, so the first two only post once the screen has confirmed. The reply carries the
 * stored text, which is what the editor shows again.
 */
suspend fun ApiClient.hermesAction(
    connection: Connection,
    kind: String,
    action: String,
    content: String? = null,
    confirm: Boolean = false,
): HermesResult {
    val body = buildJsonObject {
        put("kind", kind)
        put("action", action)
        content?.let { put("content", it) }
        if (confirm) put("confirm", true)
    }
    val text = executeEncryptedFallback(connection, "POST", "/cc/hermes", body, client = longHttp)
    return json.decodeFromJsonElement(HermesResult.serializer(), json.parseToJsonElement(text))
}

// ---- env config ----

suspend fun ApiClient.config(connection: Connection): ConfigView =
    json.decodeFromJsonElement(ConfigView.serializer(), getBody(connection, "/config"))

suspend fun ApiClient.setConfig(connection: Connection, key: String, value: String): ConfigResult {
    val res = send(connection, "PUT", "/config/$key", buildJsonObject { put("value", value) })
    return json.decodeFromJsonElement(ConfigResult.serializer(), res)
}

suspend fun ApiClient.unsetConfig(connection: Connection, key: String): ConfigResult {
    val res = send(connection, "DELETE", "/config/$key")
    return json.decodeFromJsonElement(ConfigResult.serializer(), res)
}

/**
 * [reset] is the button's meaning: drop the session's own pick whatever the word spells,
 * so an engine that lists a model named `default` cannot hijack the recovery action.
 */
suspend fun ApiClient.setModel(connection: Connection, model: String, reset: Boolean = false): String {
    val res = send(connection, "POST", "/model", buildJsonObject {
        put("model", model)
        if (reset) put("reset", true)
    })
    return res["message"]?.jsonPrimitive?.content ?: "已切换"
}

// ---- history and usage ----

/** Entries plus the total stored on the server, so the app can show "N / 共 M". */
/** Fetches the history export document (markdown or json) as raw text. */
suspend fun ApiClient.exportHistory(connection: Connection, format: String = "markdown"): String =
    withContext(Dispatchers.IO) {
        openCall(request(connection, "GET", "/export?format=$format")).use { res ->
            val text = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw ApiException(res.code, serverFailure(res.code, text))
            text
        }
    }

suspend fun ApiClient.history(connection: Connection, limit: Int = 20): Pair<List<HistoryEntry>, Int> {
    val res = getBody(connection, "/history?limit=$limit")
    val entries = parseList(res, "history", HistoryEntry.serializer())
    return entries to (res["total"]?.jsonPrimitive?.content?.toIntOrNull() ?: entries.size)
}

/** Deletes this App session's history and returns how many records actually existed. */
suspend fun ApiClient.clearHistory(connection: Connection): Int {
    val res = send(connection, "DELETE", "/history")
    return res["cleared"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
}

/** Downloads the gzipped data backup produced by GET /ops/backup. */
suspend fun ApiClient.backupData(connection: Connection): ByteArray =
    withContext(Dispatchers.IO) {
        openCall(request(connection, "GET", "/ops/backup")).use { res ->
            val bytes = res.body?.bytes() ?: ByteArray(0)
            if (!res.isSuccessful) {
                throw ApiException(res.code, serverFailure(res.code, bytes.decodeToString()))
            }
            bytes
        }
    }

suspend fun ApiClient.usage(connection: Connection): Pair<Usage, List<UsageTrendDay>> {
    val res = getBody(connection, "/usage")
    val summary = res["usage"]?.jsonObject?.let { json.decodeFromJsonElement(Usage.serializer(), it) } ?: Usage()
    val trend = parseList(res, "trend", UsageTrendDay.serializer())
    return summary to trend
}

suspend fun ApiClient.usageReport(connection: Connection): DailyReport =
    json.decodeFromJsonElement(DailyReport.serializer(), getBody(connection, "/usage/report"))

// ---- reminders ----

suspend fun ApiClient.reminders(connection: Connection): List<Reminder> {
    val res = getBody(connection, "/reminders")
    return parseList(res, "reminders", Reminder.serializer())
}

suspend fun ApiClient.addReminder(connection: Connection, text: String): Reminder {
    val res = send(connection, "POST", "/reminders", buildJsonObject { put("text", text) })
    val reminder = res["reminder"]?.jsonObject ?: throw ApiException(500, "响应缺少 reminder 字段")
    return json.decodeFromJsonElement(Reminder.serializer(), reminder)
}

/** Postpones a pending one-shot reminder; the server returns the row with the new time. */
suspend fun ApiClient.snoozeReminder(connection: Connection, id: Long, minutes: Int): Reminder {
    val res = send(connection, "POST", "/reminders/$id/snooze", buildJsonObject { put("minutes", minutes) })
    val reminder = res["reminder"]?.jsonObject ?: throw ApiException(500, "响应缺少 reminder 字段")
    return json.decodeFromJsonElement(Reminder.serializer(), reminder)
}

suspend fun ApiClient.deleteReminder(connection: Connection, id: Long) {
    send(connection, "DELETE", "/reminders/$id")
}

// ---- schedules ----

suspend fun ApiClient.schedules(connection: Connection): List<Schedule> {
    val res = getBody(connection, "/schedules")
    return parseList(res, "schedules", Schedule.serializer())
}

suspend fun ApiClient.addSchedule(connection: Connection, text: String): Schedule {
    val res = send(connection, "POST", "/schedules", buildJsonObject { put("text", text) })
    val schedule = res["schedule"]?.jsonObject ?: throw ApiException(500, "响应缺少 schedule 字段")
    return json.decodeFromJsonElement(Schedule.serializer(), schedule)
}

suspend fun ApiClient.pauseSchedule(connection: Connection, id: Long, pause: Boolean): Schedule {
    val res = send(connection, "POST", "/schedules/$id/${if (pause) "pause" else "resume"}")
    val schedule = res["schedule"]?.jsonObject ?: throw ApiException(500, "响应缺少 schedule 字段")
    return json.decodeFromJsonElement(Schedule.serializer(), schedule)
}

suspend fun ApiClient.deleteSchedule(connection: Connection, id: Long) {
    send(connection, "DELETE", "/schedules/$id")
}

/** Telegram's 「▶️ 运行」: executes now without touching dueAt or repeat. */
suspend fun ApiClient.runSchedule(connection: Connection, id: Long): Schedule {
    val res = send(connection, "POST", "/schedules/$id/run")
    val schedule = res["schedule"]?.jsonObject ?: throw ApiException(500, "响应缺少 schedule 字段")
    return json.decodeFromJsonElement(Schedule.serializer(), schedule)
}

suspend fun ApiClient.budget(connection: Connection): BudgetStatus {
    val res = send(connection, "GET", "/budget")
    return json.decodeFromJsonElement(BudgetStatus.serializer(), res)
}

suspend fun ApiClient.setBudget(connection: Connection, dailyUsd: Double?, monthlyUsd: Double?): BudgetStatus {
    val body = buildJsonObject {
        if (dailyUsd != null) put("dailyUsd", dailyUsd)
        if (monthlyUsd != null) put("monthlyUsd", monthlyUsd)
    }
    val res = send(connection, "POST", "/budget", body)
    return json.decodeFromJsonElement(BudgetStatus.serializer(), res)
}

suspend fun ApiClient.approvals(connection: Connection): ApprovalsView {
    val res = send(connection, "GET", "/approvals")
    return json.decodeFromJsonElement(ApprovalsView.serializer(), res)
}

suspend fun ApiClient.setApprovalMode(connection: Connection, mode: String): ApprovalsView {
    val res = send(connection, "PUT", "/approvals/mode", buildJsonObject { put("mode", mode) })
    return json.decodeFromJsonElement(ApprovalsView.serializer(), res)
}

suspend fun ApiClient.decideApproval(connection: Connection, id: String, decision: String): ApprovalsView {
    val res = send(connection, "POST", "/approvals/$id/decide", buildJsonObject { put("decision", decision) })
    return json.decodeFromJsonElement(ApprovalsView.serializer(), res)
}

suspend fun ApiClient.webhooks(connection: Connection): WebhooksView {
    val res = send(connection, "GET", "/hooks")
    return json.decodeFromJsonElement(WebhooksView.serializer(), res)
}

suspend fun ApiClient.createWebhook(
    connection: Connection,
    name: String,
    promptTemplate: String,
    engine: String? = null,
    silentToken: String? = null,
): WebhookActionResult {
    val body = buildJsonObject {
        put("name", name)
        put("promptTemplate", promptTemplate)
        if (!engine.isNullOrBlank()) put("engine", engine)
        if (!silentToken.isNullOrBlank()) put("silentToken", silentToken)
    }
    val res = send(connection, "POST", "/hooks", body)
    return json.decodeFromJsonElement(WebhookActionResult.serializer(), res)
}

suspend fun ApiClient.toggleWebhook(connection: Connection, id: String): WebhookActionResult {
    val res = send(connection, "POST", "/hooks/$id/toggle")
    return json.decodeFromJsonElement(WebhookActionResult.serializer(), res)
}

suspend fun ApiClient.testWebhook(connection: Connection, id: String): WebhookActionResult {
    val raw = executeEncryptedFallback(
        connection,
        "POST",
        "/hooks/$id/test",
        buildJsonObject { put("event", "test") },
        longHttp,
    )
    val res = json.parseToJsonElement(raw).jsonObject
    return json.decodeFromJsonElement(WebhookActionResult.serializer(), res)
}

suspend fun ApiClient.deleteWebhook(connection: Connection, id: String): WebhookActionResult {
    val res = send(connection, "DELETE", "/hooks/$id")
    return json.decodeFromJsonElement(WebhookActionResult.serializer(), res)
}
