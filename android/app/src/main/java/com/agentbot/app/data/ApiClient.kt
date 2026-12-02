package com.agentbot.app.data

import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.net.URI
import javax.net.ssl.SSLException
import java.util.concurrent.TimeUnit

/** A request the server answered with a non-2xx status; message carries the API error text. */
class ApiException(val code: Int, message: String) : Exception(message)

/** Thrown when the app has no usable server settings yet. */
class NotConfiguredException : Exception("尚未配置服务器地址与令牌")

/**
 * What a rejected token means in the UI. The server's own 401 body explains the
 * `Authorization` header, which is true but useless: every request here carries one, so a
 * rejection can only mean the stored token stopped matching the bot (rotated, or the bot was
 * reinstalled and regenerated it). Rewritten at the throw site because a dozen screens render
 * `err.message` verbatim.
 */
private const val UNAUTHORIZED_HINT = "访问令牌已失效，请在「设置」重新填写或扫码配对"

/**
 * OkHttp's exceptions name classes and hostnames, which is useful in a crash report and useless
 * on a pairing screen. The three failures a tunnel setup actually produces each get an action:
 * the tunnel stopped or the address/port is wrong, DNS does not resolve, or TLS was intercepted.
 */
internal fun networkHint(err: IOException): String = when (err) {
    is UnknownHostException ->
        "无法解析服务器地址。请核对隧道域名/IP；Instabox 端口发布或 Cloudflare 临时隧道的地址每次重建可能变化。"
    is SocketTimeoutException ->
        "连接超时。确认 Bot 与隧道仍在运行、端口指向正确，并检查手机网络。"
    is ConnectException ->
        "无法连接服务器。请确认 API 已启动、隧道/端口发布仍在运行，且 API_PUBLIC_URL 与当前隧道地址一致。"
    is SSLException ->
        "HTTPS 证书校验失败。请检查反向代理证书与系统时间；临时调试可改用 Tailscale 内网 HTTP，公网不要关闭证书校验。"
    else -> "网络连接失败：${err.message ?: err.javaClass.simpleName}"
}

/**
 * Shown when the stored pairing key cannot be used at all. Copying the key out of Telegram's
 * code block tends to add a line break, and a key that is one character short is rejected by
 * the JCE layer with a message about key length — neither tells the user which field to fix.
 */
private const val PAIRING_KEY_HINT = "配对密钥无效：应为服务端下发的 44 位 base64（32 字节），请在「设置」重新扫码或完整粘贴"

/** Beyond this, the answer's `Date` is not a clock worth following. */
private const val DAY_MS = 24L * 3600_000

data class Connection(
    val baseUrl: String,
    val token: String,
    /** 消息级加密配对密钥（base64）；为空时全部请求走明文。 */
    val encKey: String? = null,
)

/**
 * Thin client for the bot's /api/v1 surface. The bot may run a self-signed or
 * plain-HTTP endpoint, so the client tolerates cleartext by trusting the user's
 * explicit configuration rather than wiring a custom SSL context.
 */
class ApiClient {
    internal val json = Json { ignoreUnknownKeys = true }

    /**
     * Server clock minus this device's clock, in ms, learned from the `Date` header of the last
     * answered request. Task and history timestamps are written by that other clock, so an elapsed
     * or "…前" label measured against `System.currentTimeMillis()` is off by whatever the phone is
     * off by — a device one hour behind shows a task that started minutes ago as 「已运行 0 秒」 and
     * looks hung rather than slow.
     */
    @Volatile
    var clockOffsetMs: Long = 0L
        private set

    /** The server's clock as this device reads it. */
    fun serverNow(): Long = System.currentTimeMillis() + clockOffsetMs

    /** Ignores an absent or absurd header: a proxy with a broken clock is worse than no clock. */
    internal fun observeServerClock(res: okhttp3.Response) {
        val header = res.header("Date") ?: return
        val millis = runCatching { java.time.Instant.from(java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.parse(header)).toEpochMilli() }
            .getOrNull() ?: return
        val delta = millis - System.currentTimeMillis()
        if (kotlin.math.abs(delta) < DAY_MS) clockOffsetMs = delta
    }

    /** The saved pairing key this server refuses because it no longer encrypts; see [executeEncryptedFallback]. */
    @Volatile
    internal var refusedEncKey: String? = null

    fun clearRefusedEncKey() {
        refusedEncKey = null
    }

    fun isEncryptionRefused(encKey: String?): Boolean =
        !encKey.isNullOrBlank() && encKey == refusedEncKey
    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        // Four queued prompts plus the running one each hold an SSE stream: the default
        // five-per-host would put every ordinary call behind them until a task finished.
        .dispatcher(Dispatcher().apply { maxRequestsPerHost = 16 })
        // The bot closes an idle keep-alive socket after 5s (src/api.ts) and tunnels/NAT drop
        // them sooner still. OkHttp's default pool keeps them 5 minutes, so the next tap went out
        // on a socket already dead and failed with "unexpected end of stream". Expire them first.
        .connectionPool(ConnectionPool(5, 4, TimeUnit.SECONDS))
        .retryOnConnectionFailure(true)
        .addInterceptor(IdempotentRetry)
        .build()

    /**
     * Attachment uploads stream from disk and are bounded by the phone's uplink, not by a
     * short socket read timeout. Agent installs, git pulls and builds also take minutes,
     * so those long-running calls share this client.
     */
    internal val longHttp: OkHttpClient = http.newBuilder()
        .readTimeout(30, TimeUnit.MINUTES)
        .writeTimeout(30, TimeUnit.MINUTES)
        .build()

    /**
     * One quiet retry for a read that died on the wire: a Wi-Fi/cellular handover, a tunnel that
     * recycled its connection, a pooled socket the server already closed. Only GET is repeated;
     * a POST may already have started a task, and running it twice costs a second Agent run.
     * The SSE stream is excluded too: its caller reconnects with its own backoff.
     */
    private object IdempotentRetry : Interceptor {
        override fun intercept(chain: Interceptor.Chain): okhttp3.Response {
            val request = chain.request()
            val retryable = request.method == "GET" && !request.url.encodedPath.endsWith("/events")
            if (!retryable) return chain.proceed(request)
            var last: IOException? = null
            for (attempt in 0 until 2) {
                try {
                    return chain.proceed(request)
                } catch (err: IOException) {
                    // A timeout means the server is slow, not that the socket was stale
                    if (err is SocketTimeoutException || chain.call().isCanceled()) throw err
                    last = err
                    if (attempt == 0) Thread.sleep(300)
                }
            }
            throw last!!
        }
    }

    private fun url(connection: Connection, path: String): String =
        connection.baseUrl.trimEnd('/') + "/api/v1" + path

    // 加密只覆盖 JSON 请求/响应；SSE 流、媒体与备份是原始字节/长连接，保持明文。
    // 用段判断而非带引号的斜杠字面量，避免 appParity 的路径扫描把辅助函数当成端点。
    private fun encryptionSkipped(path: String): Boolean {
        val segments = path.split('?').first().split('/')
        // /export is sent as a raw attachment too, so the server never encrypts its body.
        // Browser SSE (/browser/:id/events) supports per-frame AES-GCM when paired; task SSE stays plain.
        return (segments.contains("events") && !segments.contains("browser")) ||
            segments.contains("media") ||
            segments.contains("export") ||
            segments.lastOrNull() == "screenshot" ||
            (segments.contains("android") && segments.lastOrNull() == "apk") ||
            segments.lastOrNull() == "backup"
    }

    /**
     * 配对密钥的字节形式。`/api` 的二维码给的是标准 base64（32 字节、44 字符），但从 Telegram
     * 里长按复制几乎总会夹进换行：Base64 解码器把它报成「Illegal character」，SecretKeySpec 把
     * 长度差一位的键报成「Invalid key length」，于是每个请求都死在本地、连不上服务端，而界面上
     * 只留下半句 JCE 的话，用户完全不知道是自己粘贴的密钥坏了。空白去掉、长度验掉，失败就说清
     * 该怎么做。
     */
    private fun encryptionKeyBytes(encKey: String): ByteArray {
        val cleaned = encKey.filterNot { it.isWhitespace() }
        val bytes = runCatching { java.util.Base64.getDecoder().decode(cleaned) }
            .getOrElse { throw ApiException(0, PAIRING_KEY_HINT) }
        if (bytes.size != 32) throw ApiException(0, PAIRING_KEY_HINT)
        return bytes
    }

    /**
     * `base64(iv || ciphertext || tag)` of the request body. Bytes all the way through: one picked
     * video already costs its size twice on a phone heap (the file, then its Base64), and routing
     * the request through a JSON String and a Base64 String would add two more copies of it before
     * the socket ever sees a byte.
     */
    private fun encryptBody(encKey: String, plaintext: ByteArray): ByteArray {
        val keyBytes = encryptionKeyBytes(encKey)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, javax.crypto.spec.SecretKeySpec(keyBytes, "AES"))
        val iv = cipher.iv
        val out = ByteArray(iv.size + cipher.getOutputSize(plaintext.size))
        iv.copyInto(out)
        // Encrypt straight into the tail of the wire buffer instead of a second array.
        cipher.doFinal(plaintext, 0, plaintext.size, out, iv.size)
        val encoder = java.util.Base64.getEncoder()
        val sink = java.io.ByteArrayOutputStream((out.size + 2) / 3 * 4)
        encoder.wrap(sink).use { it.write(out) }
        return sink.toByteArray()
    }

    private fun decryptBody(encKey: String, payload: String): String {
        val raw = java.util.Base64.getDecoder().decode(payload)
        if (raw.size < 12 + 16) throw ApiException(0, "加密响应不完整")
        val keyBytes = encryptionKeyBytes(encKey)
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(
            javax.crypto.Cipher.DECRYPT_MODE,
            javax.crypto.spec.SecretKeySpec(keyBytes, "AES"),
            javax.crypto.spec.GCMParameterSpec(128, raw, 0, 12),
        )
        return cipher.doFinal(raw, 12, raw.size - 12).toString(Charsets.UTF_8)
    }

    private fun isSensitivePath(path: String): Boolean {
        val segments = path.split('?').first().split('/').filter { it.isNotEmpty() }
        val first = segments.firstOrNull() ?: return false
        if (first in setOf("accounts", "config", "proxies", "proxy", "hooks")) return true
        if (first == "models" && segments.any { it == "provider" || it == "custom" }) return true
        return segments.contains("secret") || segments.contains("secrets")
    }

    internal fun request(connection: Connection, method: String, path: String, body: JsonObject? = null): Request {
        val builder = Request.Builder()
            .url(url(connection, path))
            .header("Authorization", "Bearer ${connection.token}")
        val encKey = connection.encKey?.takeIf {
            it.isNotBlank() && (it != refusedEncKey || isSensitivePath(path)) && !encryptionSkipped(path)
        }
        if (encKey != null) {
            builder.header("x-enc", "v1")
            // 响应解密时 execute 只拿得到 Request，把密钥挂在 tag 上随身携带
            builder.tag(EncKeyTag::class.java, EncKeyTag(encKey))
        }
        when {
            body != null -> {
                val plaintext = json.encodeToString(JsonObject.serializer(), body).toByteArray(Charsets.UTF_8)
                val wire = if (encKey != null) encryptBody(encKey, plaintext) else plaintext
                builder.method(
                    method,
                    wire.toRequestBody("application/json; charset=utf-8".toMediaType()),
                )
            }
            method == "DELETE" || method == "POST" -> builder.method(method, ByteArray(0).toRequestBody(null))
            else -> builder.get()
        }
        return builder.build()
    }

    /** Keeps the exception type (polling treats IOException as transient) but replaces its text. */
    internal fun openCall(request: Request, client: OkHttpClient = http): okhttp3.Response =
        try {
            client.newCall(request).execute()
        } catch (err: IOException) {
            throw IOException(networkHint(err), err)
        }

    private suspend fun execute(request: Request, client: OkHttpClient = http): String = withContext(Dispatchers.IO) {
        openCall(request, client).use { res ->
            observeServerClock(res)
            val text = res.body?.string().orEmpty()
            // 错误响应同样可能是密文（服务端对所有 JSON 应答一视同仁），先还原再提取消息
            val encKey = request.header("x-enc")?.let { connectionKeyFor(request) }
            val plain = if (res.header("x-enc") == "v1" && encKey != null) decryptWithGuard(encKey, text) else text
            if (!res.isSuccessful) {
                if (res.code == 400 && encKey != null && encKeyRejected(plain)) {
                    throw EncryptionRefused(encKey)
                }
                throw ApiException(res.code, serverFailure(res.code, plain))
            }
            // 发起时带了加密头且服务端同样以加密应答，才解密
            if (res.header("x-enc") == "v1" && encKey != null) plain else text
        }
    }

    /**
     * Falls back to plaintext only when the server explicitly reports `API_ENCRYPTION=0` on
     * non-sensitive requests. Credential/secret endpoints and AEAD tag mismatches never downgrade
     * silently: a tampered response or rotated key requires the user to re-pair.
     */
    internal suspend fun executeEncryptedFallback(
        connection: Connection,
        method: String,
        path: String,
        body: JsonObject? = null,
        client: OkHttpClient = http,
    ): String = try {
        execute(request(connection, method, path, body), client)
    } catch (err: EncryptionRefused) {
        if (isSensitivePath(path)) {
            throw ApiException(400, "服务端未启用消息加密，已拒绝自动降级明文传输敏感凭据；请开启加密或重新配对")
        }
        refusedEncKey = err.encKey
        execute(request(connection, method, path, body), client)
    }

    /**
     * Only match an explicit server notice that message encryption is disabled (`API_ENCRYPTION=0`).
     * Key mismatches ("解密请求体失败") and AEAD failures must not auto-downgrade to cleartext.
     */
    internal fun encKeyRejected(body: String): Boolean =
        body.contains("x-enc") && body.contains("API_ENCRYPTION")

    private class EncryptionRefused(val encKey: String) : Exception()

    /**
     * 解密失败统一转成 ApiException，避免裸 crypto 异常冒泡到界面；认证标签对不上（密钥不匹配或
     * 密文被篡改）绝不静默降级明文，直接提示用户在「设置」重新扫码配对。
     */
    internal fun decryptWithGuard(encKey: String, payload: String): String =
        runCatching { decryptBody(encKey, payload) }.getOrElse {
            if (it is ApiException) throw it
            if (it is javax.crypto.AEADBadTagException || it is javax.crypto.BadPaddingException) {
                throw ApiException(0, "响应密文校验失败（配对密钥不匹配或内容被篡改），请在「设置」重新扫码配对")
            }
            throw ApiException(0, "解密响应失败：${it.message}")
        }

    /** execute 只有 Request 可用；从 Authorization 旁路找不回 Connection，改为请求时挂在 tag 上。 */
    internal fun connectionKeyFor(request: Request): String? = request.tag(EncKeyTag::class.java)?.value

    class EncKeyTag(val value: String)

    /**
     * 非 2xx 的响应体：能按 JSON 读出 `error` 就用 Bot 给的说明；读不出来（反向代理或隧道在
     * Bot 重启期间回的 HTML 502 页面）就只留状态码，不把一坨标签刷到界面上。401 不看响应体，
     * 直接换成 [UNAUTHORIZED_HINT]——那句「请携带 Authorization」对带着令牌的用户毫无帮助。
     */
    internal fun serverFailure(code: Int, body: String?): String =
        if (code == 401) UNAUTHORIZED_HINT else runCatching {
            body?.let { json.parseToJsonElement(it).jsonObject["error"]?.jsonPrimitive?.content }
        }.getOrNull() ?: "HTTP $code"

    internal suspend fun getBody(connection: Connection, path: String): JsonObject =
        json.parseToJsonElement(executeEncryptedFallback(connection, "GET", path)).jsonObject

    internal suspend fun send(connection: Connection, method: String, path: String, body: JsonObject? = null): JsonObject =
        json.parseToJsonElement(executeEncryptedFallback(connection, method, path, body)).jsonObject

    internal fun <T> parseList(obj: JsonObject, field: String, deserializer: kotlinx.serialization.KSerializer<T>): List<T> {
        // A reverse proxy can answer 200 with an error document while the Bot restarts. Treating
        // a missing collection as [] would paint a failed read as a genuinely empty list.
        val element = obj[field] ?: throw ApiException(0, "响应缺少 $field 列表，请确认 Bot 仍在运行")
        val array = element.jsonArray
        return array.map { json.decodeFromJsonElement(deserializer, it.jsonObject) }
    }

    // ---- lifecycle ----

    suspend fun health(connection: Connection): Health =
        json.decodeFromJsonElement(Health.serializer(), getBody(connection, "/health"))

    suspend fun session(connection: Connection): Session =
        json.decodeFromJsonElement(Session.serializer(), getBody(connection, "/session"))

    /** Every session the token can see, so the App can show what the Telegram side runs. */
    suspend fun peers(connection: Connection): List<Peer> =
        parseList(getBody(connection, "/peers"), "peers", Peer.serializer())

    /** Adopts another session's engine, model and working directory for this App. */
    suspend fun followPeer(connection: Connection, scope: String): String {
        val res = send(connection, "POST", "/peers/follow", buildJsonObject { put("scope", scope) })
        return res["message"]?.jsonPrimitive?.content ?: "已跟随对端设置"
    }

    suspend fun status(connection: Connection): Status =
        json.decodeFromJsonElement(Status.serializer(), getBody(connection, "/status"))

    /** Session and pairing details (mirrors Telegram's `/id` and `/api`). */
    suspend fun info(connection: Connection): ServerInfo =
        json.decodeFromJsonElement(ServerInfo.serializer(), getBody(connection, "/info"))

    /** Telegram's `/help`, `/help full` and `/help cc`, served from one shared copy. */
    suspend fun help(connection: Connection): HelpView =
        json.decodeFromJsonElement(HelpView.serializer(), getBody(connection, "/help"))

    // ---- chat ----

    suspend fun submitTask(
        connection: Connection,
        text: String,
        attachments: List<PendingAttachment> = emptyList(),
        engine: String? = null,
        model: String? = null,
        mode: String = "run",
    ): Task {
        // With files, POST /task is multipart so the picked bytes stream from disk. The
        // JSON form stays for text-only requests and for servers that predate multipart.
        val res = if (attachments.isEmpty()) {
            send(connection, "POST", "/task", buildJsonObject {
                put("text", text)
                engine?.takeIf { it.isNotBlank() }?.let { put("engine", it) }
                model?.takeIf { it.isNotBlank() }?.let { put("model", it) }
                put("mode", mode)
            })
        } else {
            submitMultipart(connection, text, attachments, engine, model, mode)
        }
        val task = res["task"]?.jsonObject ?: throw ApiException(500, "响应缺少 task 字段")
        return json.decodeFromJsonElement(Task.serializer(), task)
    }

    /** Streams files with OkHttp's multipart writer; no file is buffered as ByteArray/Base64. */
    private suspend fun submitMultipart(
        connection: Connection,
        text: String,
        attachments: List<PendingAttachment>,
        engine: String?,
        model: String?,
        mode: String,
    ): JsonObject = withContext(Dispatchers.IO) {
        val encKey = connection.encKey?.takeIf { it.isNotBlank() && it != refusedEncKey }
        // Encryption wraps one JSON string, so multipart uploads stay plaintext exactly
        // like SSE, media and backups. Document that in Settings so the switch is honest.
        val multipart = okhttp3.MultipartBody.Builder().setType(okhttp3.MultipartBody.FORM)
            .addFormDataPart("text", text)
            .addFormDataPart("attachments", "true")
            .apply {
                engine?.takeIf { it.isNotBlank() }?.let { addFormDataPart("engine", it) }
                model?.takeIf { it.isNotBlank() }?.let { addFormDataPart("model", it) }
                addFormDataPart("mode", mode)
                attachments.forEachIndexed { index, att ->
                    val body = att.file.asRequestBody(att.mime.toMediaTypeOrNull())
                    addFormDataPart("file$index", att.name, body)
                    addFormDataPart("name$index", att.name)
                    addFormDataPart("mime$index", att.mime)
                }
            }
            .build()
        val builder = Request.Builder()
            .url(url(connection, "/task"))
            .header("Authorization", "Bearer ${connection.token}")
            .post(multipart)
        if (encKey != null) {
            // The server knows this endpoint's file parts are not encrypted; sending the
            // header would make it try to decrypt a multipart body and answer 400.
            builder.tag(EncKeyTag::class.java, EncKeyTag(encKey))
        }
        openCall(builder.build(), longHttp).use { res ->
            observeServerClock(res)
            val body = res.body?.string().orEmpty()
            if (!res.isSuccessful) throw ApiException(res.code, serverFailure(res.code, body))
            runCatching { json.parseToJsonElement(body).jsonObject }.getOrElse {
                throw ApiException(500, "服务器返回的不是 JSON")
            }
        }
    }

    suspend fun task(connection: Connection, id: String): Task {
        val res = getBody(connection, "/task/$id")
        val task = res["task"]?.jsonObject ?: throw ApiException(500, "响应缺少 task 字段")
        return json.decodeFromJsonElement(Task.serializer(), task)
    }

    /**
     * Streams task snapshots from the SSE endpoint until the terminal state.
     * Returns normally on done/failed/cancelled; throws when the stream cannot
     * be established or closes early, so the caller can fall back to polling.
     */
    /**
     * The server pings every 15s. A stream that goes quiet for longer is dead: a tunnel or NAT
     * dropped it without a FIN, which OkHttp's 30s read timeout only half covered and proxies
     * that buffer pings defeated entirely. Failing fast hands the task to [pollTaskLoop].
     */
    internal val streamHttp: OkHttpClient = http.newBuilder()
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    suspend fun streamTask(connection: Connection, id: String, onEvent: suspend (Task) -> Unit): Unit =
        withContext(Dispatchers.IO) {
            val call = streamHttp.newCall(request(connection, "GET", "/task/$id/events"))
            val cancelHook = coroutineContext.job.invokeOnCompletion { if (it != null) call.cancel() }
            try {
                val response = try {
                    call.execute()
                } catch (err: IOException) {
                    throw IOException(networkHint(err), err)
                }
                response.use { res ->
                    if (!res.isSuccessful) throw ApiException(res.code, serverFailure(res.code, res.body?.string()))
                    // A task that had already settled when the request arrived answers with one
                    // plain JSON snapshot instead of a stream (src/api.ts), so read that too.
                    if (res.header("content-type")?.contains("text/event-stream") != true) {
                        val snapshot = json.parseToJsonElement(res.body?.string().orEmpty()).jsonObject
                        val settled = snapshot["task"]?.jsonObject?.let { json.decodeFromJsonElement(Task.serializer(), it) }
                            ?: throw ApiException(500, "快照响应缺少 task 字段")
                        onEvent(settled)
                        return@use
                    }
                    val source = res.body?.source() ?: throw ApiException(500, "空的事件流")
                    while (true) {
                        // 阻塞读不响应协程取消:每行之间主动检查,离开页面时线程及时释放
                        ensureActive()
                        // Heartbeats arrive as ": ping" comments; data frames as "data: {json}"
                        val line = source.readUtf8Line() ?: throw java.io.IOException("事件流提前关闭")
                        if (!line.startsWith("data: ")) continue
                        val payload = line.removePrefix("data: ")
                        val obj = json.parseToJsonElement(payload).jsonObject
                        val task = obj["task"]?.jsonObject?.let { json.decodeFromJsonElement(Task.serializer(), it) }
                            ?: throw java.io.IOException("事件缺少 task 字段")
                        onEvent(task)
                        if (!task.isRunning) return@withContext
                    }
                }
            } finally {
                cancelHook.dispose()
            }
        }

    suspend fun freezeStatus(connection: Connection): FreezeStatus = json.decodeFromJsonElement(FreezeStatus.serializer(), getBody(connection, "/freeze")["freeze"] ?: throw ApiException(500, "响应缺少 freeze 字段"))

    suspend fun setFreeze(connection: Connection, active: Boolean, reason: String? = null): FreezeStatus {
        val body = buildJsonObject {
            put("active", active)
            reason?.takeIf { it.isNotBlank() }?.let { put("reason", it) }
        }
        val res = send(connection, "POST", "/freeze", body)
        return json.decodeFromJsonElement(FreezeStatus.serializer(), res["freeze"] ?: throw ApiException(500, "响应缺少 freeze 字段"))
    }

    suspend fun stopTasks(connection: Connection): List<String> {
        val res = send(connection, "POST", "/stop")
        return res["stopped"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
    }

    /**
     * Parks the current session in 历史会话 and starts a fresh one. Returns the archive id the
     * old session got, so the App can file its local transcript under the same id; null when
     * there was no context to keep.
     */
    suspend fun newSession(connection: Connection, title: String? = null): String? {
        val res = send(connection, "POST", "/new", buildJsonObject { if (title != null) put("title", title) })
        return res["archivedId"]?.jsonPrimitive?.content
    }

    /** Restores the working tree to how it was before the last CLI task; the reply says what happened. */
    /** 安全输入: the value goes into the server's vault, never into a prompt. */
    suspend fun provideSecret(connection: Connection, taskId: String, name: String, value: String): SecretProvideResult {
        val res = send(connection, "POST", "/task/$taskId/secret", buildJsonObject {
            put("name", name)
            put("value", value)
        })
        return json.decodeFromJsonElement(SecretProvideResult.serializer(), res)
    }

    suspend fun listSecrets(connection: Connection): List<SecretInfo> =
        parseList(getBody(connection, "/tasks/secrets"), "secrets", SecretInfo.serializer())

    suspend fun clearSecrets(connection: Connection): Int {
        val res = send(connection, "DELETE", "/tasks/secrets")
        return res["cleared"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
    }

    suspend fun workspaceDiff(connection: Connection): WorkspaceDiff =
        json.decodeFromJsonElement(WorkspaceDiff.serializer(), getBody(connection, "/diff"))

    suspend fun undoChanges(connection: Connection): String {
        val res = send(connection, "POST", "/undo")
        return res["message"]?.jsonPrimitive?.content ?: "已处理撤销请求"
    }

    suspend fun commitChanges(connection: Connection, message: String): CommitResult {
        val res = send(connection, "POST", "/commit", buildJsonObject { put("message", message) })
        return json.decodeFromJsonElement(CommitResult.serializer(), res)
    }

    suspend fun archivedSessions(connection: Connection): List<ArchivedSession> =
        parseList(getBody(connection, "/sessions"), "sessions", ArchivedSession.serializer())

    /** Renames and/or pins a 历史会话 entry; the server answers with the updated entry. */
    suspend fun updateArchivedSession(
        connection: Connection,
        id: String,
        title: String? = null,
        pinned: Boolean? = null,
    ): ArchivedSession {
        val res = send(connection, "PUT", "/sessions/$id", buildJsonObject {
            if (title != null) put("title", title)
            if (pinned != null) put("pinned", pinned)
        })
        val archived = res["archived"]?.jsonObject ?: throw ApiException(500, "响应缺少 archived 字段")
        return json.decodeFromJsonElement(ArchivedSession.serializer(), archived)
    }

    suspend fun resumeSession(connection: Connection, id: String): SessionResume =
        json.decodeFromJsonElement(SessionResume.serializer(), send(connection, "POST", "/sessions/$id/resume"))

    suspend fun deleteArchivedSession(connection: Connection, id: String) {
        send(connection, "DELETE", "/sessions/$id")
    }

    /** Stops one task: a queued entry is dropped, a running one is aborted. */
    suspend fun pauseTask(connection: Connection, id: String): Task {
        val res = send(connection, "POST", "/task/$id/pause")
        val task = res["task"]?.jsonObject ?: throw ApiException(500, "响应缺少 task 字段")
        return json.decodeFromJsonElement(Task.serializer(), task)
    }

    suspend fun resumeTask(connection: Connection, id: String): Task {
        val res = send(connection, "POST", "/task/$id/resume")
        val task = res["task"]?.jsonObject ?: throw ApiException(500, "响应缺少 task 字段")
        return json.decodeFromJsonElement(Task.serializer(), task)
    }

    suspend fun stopTask(connection: Connection, id: String): Task {
        val res = send(connection, "POST", "/task/$id/stop")
        val task = res["task"]?.jsonObject ?: throw ApiException(500, "响应缺少 task 字段")
        return json.decodeFromJsonElement(Task.serializer(), task)
    }

    /**
     * Re-runs a finished task on the server, which replays the stored prompt with
     * its attachments and model pin — the twin of Telegram's `/retry`.
     */
    suspend fun retryTask(connection: Connection, id: String): Task {
        val res = send(connection, "POST", "/task/$id/retry")
        val task = res["task"]?.jsonObject ?: throw ApiException(500, "响应缺少 task 字段")
        return json.decodeFromJsonElement(Task.serializer(), task)
    }

    /** Tasks queued or running for the app session, oldest first. */
    suspend fun queue(connection: Connection): List<Task> {
        val res = getBody(connection, "/queue")
        return parseList(res, "tasks", Task.serializer())
    }

    /**
     * Recent task records, newest first — including the settled ones `/queue` drops, which is
     * what lets the queue screen re-run any of them instead of only the last message.
     */
    suspend fun tasks(connection: Connection, limit: Int = 20): List<Task> {
        val res = getBody(connection, "/tasks?limit=$limit")
        return parseList(res, "tasks", Task.serializer())
    }

    /** Telegram's 「清空排队」: cancels queued tasks only and returns their ids. */
    suspend fun clearQueue(connection: Connection): List<String> {
        val res = send(connection, "POST", "/queue/clear")
        return res["cleared"]?.jsonArray?.map { it.jsonPrimitive.content } ?: emptyList()
    }

    /**
     * One reply media item, streamed into [dest] and returned when complete; same auth and SSRF
     * guards as Telegram delivery. Nothing here goes through the heap: a video at the server's
     * `MAX_MEDIA_MB=100` ceiling buffered as a ByteArray took two copies to open and killed the
     * process on most devices before the viewer ever appeared.
     */
    suspend fun taskMediaTo(connection: Connection, taskId: String, index: Int, dest: File): File =
        withContext(Dispatchers.IO) {
            openCall(request(connection, "GET", "/task/$taskId/media/$index")).use { res ->
                if (!res.isSuccessful) throw ApiException(res.code, serverFailure(res.code, res.body?.string()))
                val input = res.body?.byteStream() ?: throw ApiException(500, "空的媒体响应")
                // A distinct scratch name per call: the bubble's thumbnail and an explicit tap can
                // fetch the same item at once, and two sequential writers would interleave it.
                val part = File(dest.parentFile, "${dest.name}.${System.nanoTime()}.part")
                try {
                    part.outputStream().use { out -> input.copyTo(out) }
                    // Renaming keeps a dropped connection's half file out of the cache: the caller
                    // treats any existing file as complete and would never re-download it.
                    // Android refuses renameTo() when the destination exists on some filesystems,
                    // which is exactly the case after an evicted entry is fetched again.
                    dest.delete()
                    if (!part.renameTo(dest)) throw ApiException(500, "无法写入媒体缓存")
                    dest
                } finally {
                    part.delete()
                }
            }
        }


}

/** Parse helpers shared with the settings screen. */
object ApiFormat {
    /**
     * Normalizes user input like "1.2.3.4:3080" or "agent-bot.example.com" to a full base URL.
     * `/api` prints the endpoint as `.../api/v1`, and that is what people paste here, so a
     * trailing API prefix is dropped: requests append it themselves.
     *
     * Only the prefix is dropped, never the path in front of it. A bot behind nginx on a shared
     * domain runs at `https://example.com/agent-bot` (that is what `API_PUBLIC_URL` holds), and
     * stripping back to the origin would send every request to `https://example.com/api/v1/...`,
     * which is another site's router or a 404. The result still has to be an address with a host,
     * so a pasted "http://api" is left alone rather than reduced to "http://".
     */
    fun normalizeBaseUrl(raw: String): String {
        var value = raw.trim()
        if (value.isEmpty()) return value
        if (!value.startsWith("http://") && !value.startsWith("https://")) value = "http://$value"
        value = value.trimEnd('/')
        val stripped = value.removeSuffix("/api/v1").removeSuffix("/api")
        return if (HOST_WITH_PATH.matches(stripped)) stripped else value
    }

    private val HOST_WITH_PATH: Regex = Regex("https?://[^/]+(/[^/]+)*$")

    /** The endpoint every request actually hits, shown under the field so a subpath typo is visible. */
    fun apiUrl(baseUrl: String): String = "${normalizeBaseUrl(baseUrl).trimEnd('/')}/api/v1"

    /**
     * Catches the pairing mistakes that make an address unreachable before the request leaves the
     * phone. `127.0.0.1` on a phone is the phone itself, not the Instabox VM, and public plain HTTP
     * sends both content and the Bearer token in clear text. Returns null when there is nothing to
     * warn about.
     */
    fun connectionWarning(baseUrl: String): String? {
        val url = normalizeBaseUrl(baseUrl)
        if (url.isBlank()) return null
        val uri = runCatching { URI(url) }.getOrNull() ?: return "地址格式无效，请填写 http(s)://主机[:端口][/子路径]。"
        val host = uri.host?.removeSurrounding("[", "]")?.lowercase() ?: return "地址缺少主机名。"
        if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "0.0.0.0") {
            return "这是手机自己的回环地址，不是云电脑。请填 Instabox 端口发布/隧道地址，或改用 USB adb reverse。"
        }
        if (uri.scheme != "https" && !isPrivateHost(host) && !host.endsWith(".local") && host != "localhost") {
            return "公网 HTTP 会明文传输令牌和对话，建议使用 Instabox HTTPS 端口发布、反向代理或 Tailscale；若坚持 HTTP 请开启 API_ENCRYPTION=1。"
        }
        return null
    }

    private fun isPrivateHost(host: String): Boolean {
        val octets = host.split('.').mapNotNull { it.toIntOrNull() }
        if (octets.size == 4 && octets.all { it in 0..255 }) {
            return octets[0] == 10 ||
                (octets[0] == 172 && octets[1] in 16..31) ||
                (octets[0] == 192 && octets[1] == 168) ||
                (octets[0] == 169 && octets[1] == 254) ||
                (octets[0] == 100 && octets[1] in 64..127) ||
                octets[0] == 127
        }
        // A domain such as fdns.example.com starts with "fd" too; only IPv6 literals have ':'.
        return host.contains(':') && (host.startsWith("fc") || host.startsWith("fd") || host.startsWith("fe80:"))
    }

    fun epochMsToUtcString(ms: Long): String =
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.CHINA)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            .format(java.util.Date(ms)) + " UTC"

    fun epochMsToLocalString(ms: Long): String =
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ms))
}
