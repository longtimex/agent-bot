package com.agentbot.app.data

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File

// ---- work dir and timezone ----

suspend fun ApiClient.dir(connection: Connection): DirInfo =
    json.decodeFromJsonElement(DirInfo.serializer(), getBody(connection, "/dir"))

/**
 * One level of the server's directory tree. Typing an absolute path is the awkward part
 * of setting a working directory from a phone, so the picker walks it instead.
 */
suspend fun ApiClient.dirBrowse(connection: Connection, path: String): DirListing =
    json.decodeFromJsonElement(
        DirListing.serializer(),
        getBody(connection, "/dir/browse?path=" + Uri.encode(path)),
    )

private suspend fun ApiClient.dirAction(connection: Connection, body: JsonObject): DirInfo {
    val res = send(connection, "POST", "/dir", body)
    val dir = res["dir"]?.jsonObject ?: throw ApiException(500, "响应缺少 dir 字段")
    return json.decodeFromJsonElement(DirInfo.serializer(), dir)
}

suspend fun ApiClient.setDir(connection: Connection, dir: String): DirInfo =
    dirAction(connection, buildJsonObject { put("dir", dir) })

suspend fun ApiClient.resetDir(connection: Connection): DirInfo =
    dirAction(connection, buildJsonObject { put("reset", true) })

suspend fun ApiClient.timezone(connection: Connection): String =
    getBody(connection, "/timezone")["timezone"]?.jsonPrimitive?.content ?: ""

/** Returns the server's confirmation message; the new zone is available via timezone(). */
suspend fun ApiClient.setTimezone(connection: Connection, zone: String): String {
    val res = send(connection, "POST", "/timezone", buildJsonObject { put("timezone", zone) })
    return res["message"]?.jsonPrimitive?.content ?: "时区已更新"
}

// ---- engines and models ----

suspend fun ApiClient.agents(connection: Connection): List<AgentInfo> {
    val res = getBody(connection, "/agents")
    return parseList(res, "agents", AgentInfo.serializer())
}

suspend fun ApiClient.switchAgent(connection: Connection, engine: String): EngineSwitch {
    val res = send(connection, "POST", "/agent", buildJsonObject { put("engine", engine) })
    return json.decodeFromJsonElement(EngineSwitch.serializer(), res)
}

/**
 * Switchable models for an engine; defaults to the session engine like `/model`.
 * The server discovers them from the installed CLI, so [refresh] bypasses its cache.
 */
suspend fun ApiClient.models(
    connection: Connection,
    engine: String? = null,
    refresh: Boolean = false,
): ModelChoices {
    val params = buildList {
        engine?.takeIf { it.isNotBlank() }?.let { add("engine=" + Uri.encode(it)) }
        if (refresh) add("refresh=1")
    }
    val query = if (params.isEmpty()) "/models" else "/models?" + params.joinToString("&")
    // The server nests the list under { models: { engine, models: [...], modelHint } }
    val view = getBody(connection, query)["models"]?.jsonObject ?: return ModelChoices()
    return json.decodeFromJsonElement(ModelChoices.serializer(), view)
}

/** Install/update/uninstall an Agent CLI; may run for several minutes. */
suspend fun ApiClient.agentAction(
    connection: Connection,
    engine: String,
    action: String,
    confirm: Boolean = false,
): AgentActionResult {
    // The server only requires confirm=1 when the CLI was not installed by the bot, but
    // the caller has already shown the command in a dialog either way.
    val query = if (confirm) "?confirm=1" else ""
    val text = executeEncryptedFallback(connection, "POST", "/agents/$engine/$action$query", client = longHttp)
    return json.decodeFromJsonElement(AgentActionResult.serializer(), json.parseToJsonElement(text).jsonObject)
}

// ---- access ----

suspend fun ApiClient.access(connection: Connection): AccessInfo =
    json.decodeFromJsonElement(AccessInfo.serializer(), getBody(connection, "/access"))

suspend fun ApiClient.addAccess(connection: Connection, id: String): AccessResult {
    val res = send(connection, "POST", "/access", buildJsonObject { put("id", id) })
    return json.decodeFromJsonElement(AccessResult.serializer(), res)
}

suspend fun ApiClient.removeAccess(connection: Connection, id: String): AccessResult {
    val res = send(connection, "DELETE", "/access/$id")
    return json.decodeFromJsonElement(AccessResult.serializer(), res)
}

// ---- aliases ----

suspend fun ApiClient.aliases(connection: Connection): List<AliasEntry> =
    parseList(getBody(connection, "/aliases"), "aliases", AliasEntry.serializer())

suspend fun ApiClient.addAlias(connection: Connection, name: String, expansion: String): String {
    val res = send(connection, "POST", "/aliases", buildJsonObject {
        put("name", name)
        put("expansion", expansion)
    })
    return res["message"]?.jsonPrimitive?.content ?: "已创建快捷指令"
}

suspend fun ApiClient.deleteAlias(connection: Connection, name: String) {
    send(connection, "DELETE", "/aliases/$name")
}

/** Probes `{baseURL}/models` so a bad key or URL fails here, not mid-conversation. */
suspend fun ApiClient.testModel(
    connection: Connection,
    baseURL: String,
    apiKey: String?,
    model: String?,
): ModelTestResult {
    val body = buildJsonObject {
        put("baseURL", baseURL)
        apiKey?.takeIf { it.isNotBlank() }?.let { put("apiKey", it) }
        model?.takeIf { it.isNotBlank() }?.let { put("model", it) }
    }
    val res = send(connection, "POST", "/models/test", body)
    return json.decodeFromJsonElement(ModelTestResult.serializer(), res)
}

/** Saves the OpenCode service address; null restores the value from the environment. */
suspend fun ApiClient.setOpencodeUrl(connection: Connection, url: String?): SettingsView {
    val body = buildJsonObject {
        if (url == null) put("opencodeUrl", JsonNull) else put("opencodeUrl", url)
    }
    val res = send(connection, "POST", "/settings", body)
    return json.decodeFromJsonElement(SettingsView.serializer(), res)
}

// ---- per-engine relay ----

suspend fun ApiClient.agentProvider(connection: Connection, engine: String): AgentProviderConfig? =
    json.decodeFromJsonElement(
        AgentProviderView.serializer(),
        getBody(connection, "/models/provider?engine=$engine"),
    ).provider

suspend fun ApiClient.setAgentProvider(
    connection: Connection,
    engine: String,
    baseURL: String,
    apiKey: String,
): AgentProviderConfig? {
    val body = buildJsonObject {
        put("baseURL", baseURL)
        apiKey.takeIf { it.isNotBlank() }?.let { put("apiKey", it) }
    }
    val res = send(connection, "POST", "/models/provider?engine=$engine", body)
    return json.decodeFromJsonElement(AgentProviderView.serializer(), res).provider
}

suspend fun ApiClient.clearAgentProvider(connection: Connection, engine: String): Unit {
    send(connection, "DELETE", "/models/provider?engine=$engine")
}

// ---- per-engine custom models ----

suspend fun ApiClient.agentCustomModels(connection: Connection, engine: String): List<AgentCustomModel> =
    json.decodeFromJsonElement(
        AgentCustomModelList.serializer(),
        getBody(connection, "/models/agent?engine=$engine"),
    ).models

suspend fun ApiClient.addAgentCustomModel(
    connection: Connection,
    engine: String,
    value: String,
    label: String,
    baseURL: String? = null,
    apiKey: String? = null,
): List<AgentCustomModel> {
    val body = buildJsonObject {
        put("value", value)
        put("label", label)
        baseURL?.takeIf { it.isNotBlank() }?.let { put("baseURL", it) }
        apiKey?.takeIf { it.isNotBlank() }?.let { put("apiKey", it) }
    }
    val res = send(connection, "POST", "/models/agent?engine=$engine", body)
    return json.decodeFromJsonElement(AgentCustomModelList.serializer(), res).models
}

suspend fun ApiClient.removeAgentCustomModel(
    connection: Connection,
    engine: String,
    value: String,
): List<AgentCustomModel> {
    val encoded = java.net.URLEncoder.encode(value, "UTF-8")
    val res = send(connection, "DELETE", "/models/agent?engine=$engine&value=$encoded")
    return json.decodeFromJsonElement(AgentCustomModelList.serializer(), res).models
}

// ---- settings ----

suspend fun ApiClient.settings(connection: Connection): SettingsView =
    json.decodeFromJsonElement(SettingsView.serializer(), getBody(connection, "/settings"))

/** Passing null clears the choice so the server falls back to the first installed engine. */
suspend fun ApiClient.setDefaultEngine(connection: Connection, engine: String?): SettingsView {
    val body = buildJsonObject {
        if (engine == null) put("defaultEngine", JsonNull) else put("defaultEngine", engine)
    }
    val res = send(connection, "POST", "/settings", body)
    return json.decodeFromJsonElement(SettingsView.serializer(), res)
}

suspend fun ApiClient.setNotifyChatOnAppTask(connection: Connection, enabled: Boolean): SettingsView {
    val res = send(connection, "POST", "/settings", buildJsonObject { put("notifyChatOnAppTask", enabled) })
    return json.decodeFromJsonElement(SettingsView.serializer(), res)
}

suspend fun ApiClient.syncMessages(connection: Connection, scope: String = "app", limit: Int = 60): TranscriptView =
    json.decodeFromJsonElement(TranscriptView.serializer(), getBody(connection, "/sync/messages?scope=${Uri.encode(scope)}&limit=$limit"))

suspend fun ApiClient.handoffPeer(connection: Connection, scope: String): HandoffResult {
    val res = send(connection, "POST", "/sync/handoff", buildJsonObject { put("scope", scope) })
    return json.decodeFromJsonElement(HandoffResult.serializer(), res)
}

// ---- notices ----

/** Notices raised while no chat was bound; [since] is the newest one already inserted. */
suspend fun ApiClient.notices(connection: Connection, since: Long?): List<AppNotice> {
    val query = since?.let { "?since=$it" } ?: ""
    return json.decodeFromJsonElement(NoticeList.serializer(), getBody(connection, "/notices$query")).notices
}

// ---- accounts ----

suspend fun ApiClient.accounts(connection: Connection): AccountList =
    json.decodeFromJsonElement(AccountList.serializer(), getBody(connection, "/accounts"))

suspend fun ApiClient.addAccount(
    connection: Connection,
    name: String,
    username: String,
    password: String?,
    category: String?,
    url: String?,
    notes: String?,
    tags: List<String> = emptyList(),
    extras: Map<String, String> = emptyMap(),
): String {
    val body = buildJsonObject {
        put("name", name)
        put("username", username)
        password?.takeIf { it.isNotBlank() }?.let { put("password", it) }
        category?.takeIf { it.isNotBlank() }?.let { put("category", it) }
        url?.takeIf { it.isNotBlank() }?.let { put("url", it) }
        notes?.takeIf { it.isNotBlank() }?.let { put("notes", it) }
        if (tags.isNotEmpty()) put("tags", buildJsonArray { tags.forEach { add(it) } })
        if (extras.isNotEmpty()) {
            put("extras", buildJsonObject { extras.forEach { (key, value) -> put(key, value) } })
        }
    }
    val res = send(connection, "POST", "/accounts", body)
    return res["message"]?.jsonPrimitive?.content ?: "已保存"
}

/**
 * Rewrites every field. An empty string clears a field; a blank [password] keeps the old
 * one, so the form does not require retyping it on every edit.
 */
suspend fun ApiClient.updateAccount(
    connection: Connection,
    id: String,
    name: String,
    username: String,
    password: String?,
    category: String,
    url: String,
    notes: String,
    tags: List<String>,
    extras: Map<String, String>,
): String {
    val body = buildJsonObject {
        put("name", name)
        put("username", username)
        password?.takeIf { it.isNotBlank() }?.let { put("password", it) }
        put("category", category)
        put("url", url)
        put("notes", notes)
        put("tags", buildJsonArray { tags.forEach { add(it) } })
        put("extras", buildJsonObject { extras.forEach { (key, value) -> put(key, value) } })
    }
    val res = send(connection, "PATCH", "/accounts/$id", body)
    return res["message"]?.jsonPrimitive?.content ?: "已更新"
}

/** Returns the decrypted password; the caller shows it once and forgets it. */
suspend fun ApiClient.revealAccount(connection: Connection, id: String): String {
    val res = send(connection, "POST", "/accounts/$id/reveal")
    return json.decodeFromJsonElement(AccountReveal.serializer(), res).password
}

suspend fun ApiClient.deleteAccount(connection: Connection, id: String): String {
    val res = send(connection, "DELETE", "/accounts/$id")
    return res["message"]?.jsonPrimitive?.content ?: "已删除"
}

// ---- proxies ----

suspend fun ApiClient.proxies(connection: Connection): ProxyList =
    json.decodeFromJsonElement(ProxyList.serializer(), getBody(connection, "/proxy"))

suspend fun ApiClient.addProxy(connection: Connection, url: String, name: String?): ProxyActionResult {
    val body = buildJsonObject {
        put("url", url)
        name?.takeIf { it.isNotBlank() }?.let { put("name", it) }
    }
    val res = send(connection, "POST", "/proxy", body)
    return json.decodeFromJsonElement(ProxyActionResult.serializer(), res)
}

suspend fun ApiClient.useProxy(connection: Connection, id: Int): ProxyActionResult {
    val res = send(connection, "POST", "/proxy/$id/use")
    return json.decodeFromJsonElement(ProxyActionResult.serializer(), res)
}

suspend fun ApiClient.testProxy(connection: Connection, id: Int): ProxyTestResult {
    val res = send(connection, "POST", "/proxy/$id/test")
    return json.decodeFromJsonElement(ProxyTestResult.serializer(), res)
}

suspend fun ApiClient.disableProxy(connection: Connection): String {
    val res = send(connection, "POST", "/proxy/off")
    return res["message"]?.jsonPrimitive?.content ?: "已停用代理"
}

suspend fun ApiClient.removeProxy(connection: Connection, id: Int): String {
    val res = send(connection, "DELETE", "/proxy/$id")
    return res["message"]?.jsonPrimitive?.content ?: "已删除代理"
}

// ---- ops ----

suspend fun ApiClient.diagnostics(connection: Connection): Diagnostics {
    val res = getBody(connection, "/ops/diag")
    val diag = res["diagnostics"]?.jsonObject ?: throw ApiException(500, "响应缺少 diagnostics 字段")
    return json.decodeFromJsonElement(Diagnostics.serializer(), diag)
}

/** Managed release state plus update channel, shown in the ops screen. */
suspend fun ApiClient.releaseInfo(connection: Connection): Diagnostics {
    val res = getBody(connection, "/ops/release")
    val release = res["release"] as? JsonObject
    val update = res["update"] as? JsonObject
    val startup = res["startup"] as? JsonObject
    return Diagnostics(
        release = release?.let { json.decodeFromJsonElement(ReleaseInfo.serializer(), it) },
        update = update?.let { json.decodeFromJsonElement(UpdateTarget.serializer(), it) },
        startup = startup?.let { json.decodeFromJsonElement(StartupCheck.serializer(), it) },
    )
}

/** Latest App APK the bot hosts; no bytes are transferred until the user asks to install. */
suspend fun ApiClient.androidRelease(connection: Connection, versionCode: Int): AndroidReleaseInfo =
    json.decodeFromJsonElement(
        AndroidReleaseInfo.serializer(),
        getBody(connection, "/android/release?versionCode=$versionCode"),
    )

/**
 * Streams the APK to `dest` through a .part file. Fetching it as one ByteArray would hold
 * a second full copy in the phone heap, and an interrupted install would need a restart.
 */
suspend fun ApiClient.downloadAndroidRelease(connection: Connection, dest: File, expectedSize: Long = 0): File =
    withContext(Dispatchers.IO) {
        if (dest.exists() && (expectedSize <= 0 || dest.length() == expectedSize)) return@withContext dest
        val part = File(dest.parentFile, "${dest.name}.part")
        part.parentFile?.mkdirs()
        part.delete()
        openCall(request(connection, "GET", "/android/release/apk")).use { res ->
            observeServerClock(res)
            if (!res.isSuccessful) {
                val text = res.body?.string().orEmpty()
                throw ApiException(res.code, serverFailure(res.code, text))
            }
            val body = res.body ?: throw ApiException(500, "空的 APK 响应")
            val declared = body.contentLength()
            if (expectedSize > 0 && declared > 0 && declared != expectedSize) {
                throw ApiException(500, "服务器返回的 APK 大小与清单不一致")
            }
            body.byteStream().use { input -> part.outputStream().use { output -> input.copyTo(output) } }
            if (expectedSize > 0 && part.length() != expectedSize) {
                part.delete()
                throw ApiException(500, "APK 下载不完整（大小与清单不一致）")
            }
            if (!part.renameTo(dest)) {
                part.delete()
                throw ApiException(500, "无法保存 APK")
            }
            dest
        }
    }

suspend fun ApiClient.opsService(connection: Connection): ServiceStatus {
    val service = getBody(connection, "/ops/service")["service"]?.jsonObject
        ?: throw ApiException(500, "响应缺少 service 字段")
    return json.decodeFromJsonElement(ServiceStatus.serializer(), service)
}

/** `path` is the server's action id, e.g. `check`, `update`, `restart`, `service/start`. */
suspend fun ApiClient.runOps(connection: Connection, path: String): OpsResult {
    val text = runCatching { executeEncryptedFallback(connection, "POST", "/ops/$path?async=1") }
        .getOrElse { error ->
            // The proxy can answer 502 after forwarding the POST; the server may still have
            // queued the job. Reconnect by action name rather than making the user tap again.
            val latest = runCatching {
                json.parseToJsonElement(
                    executeEncryptedFallback(connection, "GET", "/ops/actions/latest?label=${Uri.encode(path)}"),
                ).jsonObject["job"]?.jsonObject
            }.getOrNull()
            latest?.let { return awaitOpsJob(connection, it, 240) }
            throw error
        }
    val body = json.parseToJsonElement(text).jsonObject
    val job = body["job"]?.jsonObject
        // Older servers ignore query parameters we do not know and answer synchronously.
        ?: return body["result"]?.jsonObject?.let { json.decodeFromJsonElement(OpsResult.serializer(), it) }
        ?: throw ApiException(500, "响应缺少 result 或 job 字段")
    return awaitOpsJob(connection, job, 240)
}

/** Hosted tunnels cut a long POST near 20s; each poll is a fresh, short request. */
private suspend fun ApiClient.awaitOpsJob(connection: Connection, job: JsonObject, attempts: Int): OpsResult {
    val id = job["id"]?.jsonPrimitive?.content ?: throw ApiException(500, "运维任务缺少 id")
    repeat(attempts) {
        val state = json.parseToJsonElement(executeEncryptedFallback(connection, "GET", "/ops/actions/$id")).jsonObject["job"]?.jsonObject
            ?: throw ApiException(500, "运维任务响应缺少 job 字段")
        val result = state["result"]?.jsonObject
        if (state["state"]?.jsonPrimitive?.content == "done") {
            return json.decodeFromJsonElement(OpsResult.serializer(), result ?: throw ApiException(500, "运维任务缺少 result 字段"))
        }
        delay(1_000)
    }
    throw ApiException(0, "运维任务仍在运行，请稍后刷新查看结果")
}

/** 干跑检查更新：GET /ops/check-update，只列出落后提交，不改服务器工作区。 */
suspend fun ApiClient.checkUpdate(connection: Connection): OpsResult {
    val text = executeEncryptedFallback(connection, "GET", "/ops/check-update?async=1")
    val body = json.parseToJsonElement(text).jsonObject
    val job = body["job"]?.jsonObject
        ?: return body["result"]?.jsonObject?.let { json.decodeFromJsonElement(OpsResult.serializer(), it) }
        ?: throw ApiException(500, "响应缺少 result 或 job 字段")
    return awaitOpsJob(connection, job, 120)
}

suspend fun ApiClient.logs(connection: Connection, source: String, lines: Int): LogTail {
    val res = getBody(connection, "/ops/logs?source=$source&lines=$lines")
    return json.decodeFromJsonElement(LogTail.serializer(), res)
}

suspend fun ApiClient.customModels(connection: Connection): CustomModels =
    json.decodeFromJsonElement(CustomModels.serializer(), getBody(connection, "/models/custom"))

suspend fun ApiClient.addCustomModel(
    connection: Connection,
    key: String,
    providerID: String,
    modelID: String,
    label: String?,
    attachment: Boolean? = null,
    contextWindow: Int? = null,
    outputLimit: Int? = null,
    baseURL: String? = null,
    apiKey: String? = null,
): CustomModelResult {
    val body = buildJsonObject {
        put("key", key)
        put("providerID", providerID)
        put("modelID", modelID)
        label?.takeIf { it.isNotBlank() }?.let { put("label", it) }
        attachment?.let { put("attachment", it) }
        contextWindow?.let { put("contextWindow", it) }
        baseURL?.takeIf { it.isNotBlank() }?.let { url ->
            put("provider", buildJsonObject {
                put("baseURL", url)
                apiKey?.takeIf { key -> key.isNotBlank() }?.let { put("apiKey", it) }
            })
        }
        outputLimit?.let { put("outputLimit", it) }
    }
    val res = send(connection, "POST", "/models/custom", body)
    return json.decodeFromJsonElement(CustomModelResult.serializer(), res)
}

suspend fun ApiClient.removeCustomModel(connection: Connection, key: String, force: Boolean): String {
    val res = send(connection, "DELETE", "/models/custom/$key" + if (force) "?force=1" else "")
    return res["message"]?.jsonPrimitive?.content ?: "已删除模型"
}

/** Mirrors `/cc model assign`: bind an agent (or `self`) to a model shorthand. */
suspend fun ApiClient.assignAgent(connection: Connection, agent: String, model: String): AgentAssignment {
    val body = buildJsonObject {
        put("agent", agent)
        put("model", model)
    }
    val res = send(connection, "POST", "/models/assign", body)
    return json.decodeFromJsonElement(AgentAssignment.serializer(), res)
}
