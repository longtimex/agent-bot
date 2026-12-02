package com.agentbot.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.IOException
import java.net.URLEncoder
import kotlin.coroutines.coroutineContext

private fun ApiClient.browserFrom(value: JsonElement?): BrowserSession =
    json.decodeFromJsonElement(
        BrowserSession.serializer(),
        value?.jsonObject ?: throw ApiException(500, "响应缺少 browser 字段"),
    )

/** Mutations carry the App's lease; viewing and frame-rate changes remain shared. */
private fun controlledBrowserBody(body: JsonObject): JsonObject =
    JsonObject(body + mapOf("control" to JsonPrimitive("user")))

private suspend fun ApiClient.browserInput(connection: Connection, id: String, body: JsonObject): BrowserSession =
    browserFrom(send(connection, "POST", "/browser/$id/input", controlledBrowserBody(body))["browser"])

suspend fun ApiClient.currentBrowser(connection: Connection): BrowserSession? {
    // No session is answered as {"browser": null}, and a JsonNull is a value, not an absent key:
    // `?.jsonObject` does not short-circuit on it and throws instead. Only a missing key is a
    // protocol error, so null maps to "no session" and openBrowser can go on to create one.
    val element = getBody(connection, "/browser")["browser"]
    if (element == null || element is JsonNull) return null
    return browserFrom(element)
}

suspend fun ApiClient.startBrowser(
    connection: Connection,
    url: String? = null,
    profile: String? = null,
): BrowserSession {
    val body = buildJsonObject {
        url?.takeIf { it.isNotBlank() }?.let { put("url", it) }
        profile?.takeIf { it.isNotBlank() }?.let { put("profile", it) }
        put("control", "user")
    }
    return browserFrom(send(connection, "POST", "/browser", body)["browser"])
}

suspend fun ApiClient.browser(id: String, connection: Connection): BrowserSession =
    browserFrom(getBody(connection, "/browser/$id")["browser"])

suspend fun ApiClient.browserProfiles(connection: Connection): List<BrowserProfileInfo> =
    parseList(getBody(connection, "/browser/profiles"), "profiles", BrowserProfileInfo.serializer())

suspend fun ApiClient.saveBrowserProfile(
    connection: Connection,
    id: String,
    name: String,
): BrowserProfileSaveResult {
    val body = controlledBrowserBody(buildJsonObject { put("name", name) })
    return json.decodeFromJsonElement(BrowserProfileSaveResult.serializer(), send(connection, "POST", "/browser/$id/profile", body))
}

suspend fun ApiClient.deleteBrowserProfile(connection: Connection, name: String) {
    val encoded = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
    send(connection, "DELETE", "/browser/profiles/$encoded")
}

suspend fun ApiClient.navigateBrowser(connection: Connection, id: String, url: String): BrowserSession =
    browserFrom(send(connection, "POST", "/browser/$id/navigate", controlledBrowserBody(buildJsonObject { put("url", url) }))["browser"])

suspend fun ApiClient.clickBrowser(
    connection: Connection,
    id: String,
    x: Float,
    y: Float,
    button: String = "left",
): BrowserSession =
    browserInput(connection, id, buildJsonObject {
        put("type", "click")
        put("x", x)
        put("y", y)
        put("button", button)
    })

suspend fun ApiClient.clickBrowserElement(connection: Connection, id: String, index: Int): BrowserSession =
    browserInput(connection, id, buildJsonObject {
        put("type", "click_ref")
        put("index", index)
        put("button", "left")
    })

suspend fun ApiClient.fillBrowserElement(
    connection: Connection,
    id: String,
    index: Int,
    text: String,
    submit: Boolean = false,
): BrowserSession =
    browserInput(connection, id, buildJsonObject {
        put("type", "fill_ref")
        put("index", index)
        put("text", text)
        put("submit", submit)
    })

suspend fun ApiClient.browserSnapshot(connection: Connection, id: String): BrowserPageSnapshot {
    val snapshot = getBody(connection, "/browser/$id/snapshot")["snapshot"]?.jsonObject
        ?: throw ApiException(500, "响应缺少 snapshot 字段")
    return json.decodeFromJsonElement(BrowserPageSnapshot.serializer(), snapshot)
}

suspend fun ApiClient.browserTabAction(
    connection: Connection,
    id: String,
    action: String,
    index: Int? = null,
    url: String? = null,
): BrowserTabResult {
    val body = controlledBrowserBody(buildJsonObject {
        put("action", action)
        index?.let { put("index", it) }
        url?.takeIf { it.isNotBlank() }?.let { put("url", it) }
    })
    return json.decodeFromJsonElement(BrowserTabResult.serializer(), send(connection, "POST", "/browser/$id/tabs", body))
}

suspend fun ApiClient.browserBack(connection: Connection, id: String): BrowserSession =
    browserFrom(send(connection, "POST", "/browser/$id/back", controlledBrowserBody(buildJsonObject {}))["browser"])

suspend fun ApiClient.browserForward(connection: Connection, id: String): BrowserSession =
    browserFrom(send(connection, "POST", "/browser/$id/forward", controlledBrowserBody(buildJsonObject {}))["browser"])

suspend fun ApiClient.browserReload(connection: Connection, id: String): BrowserSession =
    browserFrom(send(connection, "POST", "/browser/$id/reload", controlledBrowserBody(buildJsonObject {}))["browser"])

suspend fun ApiClient.claimBrowserControl(connection: Connection, id: String): BrowserSession =
    browserFrom(send(connection, "POST", "/browser/$id/control", buildJsonObject { put("control", "user") })["browser"])

/** Hands the lease back to the Agent; the App goes read-only until it claims again. */
suspend fun ApiClient.releaseBrowserControl(connection: Connection, id: String): BrowserSession =
    browserFrom(send(connection, "POST", "/browser/$id/control", buildJsonObject { put("control", "agent") })["browser"])

suspend fun ApiClient.setBrowserFrameRate(connection: Connection, id: String, fps: Int): BrowserSession =
    browserFrom(send(connection, "POST", "/browser/$id/frame-rate", buildJsonObject { put("fps", fps) })["browser"])

suspend fun ApiClient.closeBrowser(connection: Connection, id: String) {
    send(connection, "POST", "/browser/$id/close")
}

/**
 * Streams browser state and JPEG frames over SSE. When paired with an encryption key, frames
 * and state events are encrypted per SSE `data:` line (`x-enc: v1`), falling back once to
 * plaintext if the server explicitly reports `API_ENCRYPTION=0`.
 */
suspend fun ApiClient.streamBrowser(
    connection: Connection,
    id: String,
    onSession: suspend (BrowserSession) -> Unit,
    onFrame: suspend (BrowserFrame) -> Unit,
    onClosed: suspend () -> Unit = {},
): Unit = withContext(Dispatchers.IO) {
    suspend fun runOnce(req: okhttp3.Request): Boolean {
        val call = streamHttp.newCall(req)
        val cancelHook = coroutineContext.job.invokeOnCompletion { if (it != null) call.cancel() }
        try {
            val response = try {
                call.execute()
            } catch (err: IOException) {
                throw IOException(networkHint(err), err)
            }
            response.use { res ->
                observeServerClock(res)
                val encKey = req.header("x-enc")?.let { connectionKeyFor(req) }
                val encrypted = res.header("x-enc") == "v1" && encKey != null
                if (!res.isSuccessful) {
                    val rawErr = res.body?.string().orEmpty()
                    val plainErr = if (encrypted) decryptWithGuard(encKey!!, rawErr) else rawErr
                    if (res.code == 400 && encKey != null && encKeyRejected(plainErr)) {
                        refusedEncKey = encKey
                        return false
                    }
                    throw ApiException(res.code, serverFailure(res.code, plainErr))
                }
                if (res.header("content-type")?.contains("text/event-stream") != true) {
                    val rawBody = res.body?.string().orEmpty()
                    val decoded = if (encrypted) decryptWithGuard(encKey!!, rawBody) else rawBody
                    val snapshot = json.parseToJsonElement(decoded).jsonObject
                    onSession(browserFrom(snapshot["browser"]))
                    return true
                }
                val source = res.body?.source() ?: throw ApiException(500, "空的事件流")
                while (true) {
                    ensureActive()
                    val line = source.readUtf8Line() ?: return true
                    if (!line.startsWith("data: ")) continue
                    val rawData = line.removePrefix("data: ")
                    val decoded = if (encrypted) decryptWithGuard(encKey!!, rawData) else rawData
                    val payload = json.parseToJsonElement(decoded).jsonObject
                    payload["browser"]?.jsonObject?.let { onSession(browserFrom(it)) }
                    payload["frame"]?.jsonObject?.let {
                        onFrame(json.decodeFromJsonElement(BrowserFrame.serializer(), it))
                    }
                    if (payload.containsKey("closed")) {
                        onClosed()
                        return true
                    }
                }
            }
        } finally {
            cancelHook.dispose()
        }
    }

    val initialReq = request(connection, "GET", "/browser/$id/events")
    if (!runOnce(initialReq)) {
        runOnce(request(connection, "GET", "/browser/$id/events"))
    }
}

/** Keyboard input: Enter, Tab, Escape, Backspace and the rest of the named keys. */
suspend fun ApiClient.keyBrowser(connection: Connection, id: String, key: String): BrowserSession =
    browserInput(connection, id, buildJsonObject {
        put("type", "key")
        put("key", key)
    })

/** Types into whatever holds focus. Prefer fillBrowserElement when the target is known. */
suspend fun ApiClient.typeBrowser(connection: Connection, id: String, text: String): BrowserSession =
    browserInput(connection, id, buildJsonObject {
        put("type", "type")
        put("text", text)
    })

/** Scrolls the page; the server clamps deltaY to ±5000. */
suspend fun ApiClient.scrollBrowser(
    connection: Connection,
    id: String,
    deltaX: Float,
    deltaY: Float,
): BrowserSession =
    browserInput(connection, id, buildJsonObject {
        put("type", "scroll")
        put("deltaX", deltaX)
        put("deltaY", deltaY)
    })
