package com.agentbot.app.ui

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import androidx.lifecycle.viewModelScope
import com.agentbot.app.data.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.security.MessageDigest

// ---- env config ----

fun AppViewModel.refreshConfig() {
    guarded("加载配置", onError = { configError = "无法加载配置：${it.message}" }) {
        configError = null
        configView = api.config(conn())
    }
}

internal fun AppViewModel.refreshConfigQuietly() = quietly({ configError = "无法加载配置：$it" }) {
    configView = api.config(conn())
    configError = null
}

/** Returns false when the draft itself is malformed, so its prompt can stay open. */
fun AppViewModel.addConfig(input: String, onResult: (Boolean) -> Unit = {}): Boolean {
    val trimmed = input.trim()
    val space = trimmed.indexOfFirst { it.isWhitespace() }
    if (space <= 0) {
        configActionError = "用法：KEY 值，例如 LOG_LEVEL debug"
        configDraftRejected = true
        onResult(false)
        return false
    }
    return setConfig(trimmed.substring(0, space), trimmed.substring(space + 1).trim(), onResult)
}

/**
 * The server validates asynchronously, so a prompt closes only from [onResult]'s success.
 * Its draft stays in the dialog while a 400 is showing, exactly like ModelsScreen.
 */
fun AppViewModel.setConfig(key: String, value: String, onResult: (Boolean) -> Unit = {}): Boolean {
    if (configBusy) {
        onResult(false)
        return false
    }
    configActionError = null
    configDraftRejected = false
    viewModelScope.launch {
        configBusy = true
        try {
            val result = api.setConfig(conn(), key, value)
            configView = result.config
            toast = result.message.ifBlank { "已更新 $key" }
            if (key.uppercase() == "REMINDER_TIMEZONE") refreshTimezone()
            onResult(true)
        } catch (err: Exception) {
            configActionError = "更新配置失败：${err.message}"
            configDraftRejected = true
            if (screen == Screen.Chat) connectionError = configActionError
            onResult(false)
        } finally {
            configBusy = false
        }
    }
    return true
}

fun AppViewModel.unsetConfig(key: String, onResult: (Boolean) -> Unit = {}) {
    if (configBusy) {
        onResult(false)
        return
    }
    configActionError = null
    viewModelScope.launch {
        configBusy = true
        try {
            val result = api.unsetConfig(conn(), key)
            configView = result.config
            toast = result.message.ifBlank { "已删除 $key" }
            onResult(true)
        } catch (err: Exception) {
            configActionError = "删除配置失败：${err.message}"
            if (screen == Screen.Chat) connectionError = configActionError
            onResult(false)
        } finally {
            configBusy = false
        }
    }
}

fun AppViewModel.refreshAccess() {
    guarded("加载白名单", onError = { accessError = "无法加载白名单：${it.message}" }) {
        accessError = null
        val info = api.access(conn())
        accessUsers = info.users
        allowAllUsers = info.allowAll
    }
}

internal fun AppViewModel.refreshAccessQuietly() = quietly({ accessError = "无法加载白名单：$it" }) {
    val info = api.access(conn())
    accessUsers = info.users
    allowAllUsers = info.allowAll
    accessError = null
}

/** Returns false for an empty/invalid draft; [onResult] reports the server outcome. */
fun AppViewModel.addAccess(id: String, onResult: (Boolean) -> Unit = {}): Boolean {
    val trimmed = id.trim()
    if (trimmed.length !in 1..20 || !trimmed.all(Char::isDigit)) {
        accessActionError = "用户 ID 只能是 20 位以内的数字"
        accessDraftRejected = true
        onResult(false)
        return false
    }
    accessActionError = null
    accessDraftRejected = false
    viewModelScope.launch {
        try {
            val result: AccessResult = api.addAccess(conn(), trimmed)
            accessUsers = result.users
            allowAllUsers = result.allowAll
            toast = result.message ?: "已加入白名单"
            accessDraftRejected = false
            onResult(true)
        } catch (err: Exception) {
            accessActionError = "添加白名单失败：${err.message}"
            accessDraftRejected = true
            if (screen == Screen.Chat) connectionError = accessActionError
            onResult(false)
        }
    }
    return true
}

fun AppViewModel.removeAccess(id: String, onResult: (Boolean) -> Unit = {}) {
    accessActionError = null
    viewModelScope.launch {
        try {
            val result: AccessResult = api.removeAccess(conn(), id)
            accessUsers = result.users
            allowAllUsers = result.allowAll
            toast = result.message ?: "已移出白名单"
            onResult(true)
        } catch (err: Exception) {
            accessActionError = "移除白名单失败：${err.message}"
            if (screen == Screen.Chat) connectionError = accessActionError
            accessDraftRejected = true
            onResult(false)
        }
    }
}

fun AppViewModel.refreshAliases() {
    guarded("加载快捷指令", onError = { aliasesError = "无法加载快捷指令：${it.message}" }) {
        aliasesError = null
        aliases = api.aliases(conn())
    }
}

internal fun AppViewModel.refreshAliasesQuietly() = quietly({ aliasesError = "无法加载快捷指令：$it" }) {
    aliases = api.aliases(conn())
    aliasesError = null
}

fun AppViewModel.refreshAccounts() {
    guarded("加载账号库", onError = { accountLoadError = "无法加载账号库：${it.message}" }) {
        accountLoadError = null
        val list = api.accounts(conn())
        accounts = list.accounts
        accountCategories = list.categories
        accountTags = list.tags
        revealedAccounts = emptyMap()
    }
}

fun AppViewModel.filterAccounts(category: String?) {
    accountFilter = category
}

fun AppViewModel.addAccount(
    name: String,
    username: String,
    password: String?,
    category: String?,
    url: String?,
    notes: String?,
    tags: List<String> = emptyList(),
    extras: Map<String, String> = emptyMap(),
) {
    if (accountBusy) return
    accountBusy = true
    viewModelScope.launch {
        try {
            toast = api.addAccount(conn(), name, username, password, category, url, notes, tags, extras)
            accountError = null
            refreshAccounts()
        } catch (err: Exception) {
            accountError = "保存失败：${err.message}"
        } finally {
            accountBusy = false
        }
    }
}

/** Rewrites an entry; a blank password means "keep the stored one". */
fun AppViewModel.updateAccount(
    id: String,
    name: String,
    username: String,
    password: String?,
    category: String,
    url: String,
    notes: String,
    tags: List<String>,
    extras: Map<String, String>,
) {
    if (accountBusy) return
    accountBusy = true
    viewModelScope.launch {
        try {
            toast = api.updateAccount(conn(), id, name, username, password, category, url, notes, tags, extras)
            accountError = null
            refreshAccounts()
        } catch (err: Exception) {
            accountError = "保存失败：${err.message}"
        } finally {
            accountBusy = false
        }
    }
}

/** Reveals one password; the map is cleared on the next refresh. */
fun AppViewModel.revealAccount(id: String) {
    viewModelScope.launch {
        try {
            revealedAccounts = revealedAccounts + (id to api.revealAccount(conn(), id))
        } catch (err: Exception) {
            accountError = "读取密码失败：${err.message}"
        }
    }
}

fun AppViewModel.hideAccount(id: String) {
    revealedAccounts = revealedAccounts - id
}

/** Drops every decrypted password; called when the vault screen goes away. */
fun AppViewModel.forgetRevealedAccounts() {
    revealedAccounts = emptyMap()
}

fun AppViewModel.deleteAccount(id: String) {
    viewModelScope.launch {
        try {
            toast = api.deleteAccount(conn(), id)
            revealedAccounts = revealedAccounts - id
            refreshAccounts()
        } catch (err: Exception) {
            accountError = "删除失败：${err.message}"
        }
    }
}

/** Silent refresh for the chat palette; a failed lookup must not paint an error banner. */
fun AppViewModel.refreshPalette() {
    silent {
        aliases = api.aliases(conn())
        // The "/" palette needs the bot's own command words; they ride on /help
        if (botCommands.isEmpty()) loadHelp()
    }
}

/** Input format matches `/alias add 名称 指令内容`: first word is the name. */
fun AppViewModel.addAlias(input: String, onResult: (Boolean) -> Unit = {}): Boolean {
    val trimmed = input.trim()
    val name = trimmed.substringBefore(' ').removePrefix("/")
    val expansion = trimmed.substringAfter(' ', "").trim()
    if (name.isEmpty() || expansion.isEmpty()) {
        aliasesActionError = "用法：名称 指令内容，例如：code 审查当前目录的代码"
        aliasesDraftRejected = true
        onResult(false)
        return false
    }
    aliasesActionError = null
    aliasesDraftRejected = false
    viewModelScope.launch {
        try {
            toast = api.addAlias(conn(), name, expansion)
            refreshAliases()
            onResult(true)
        } catch (err: Exception) {
            aliasesActionError = "创建快捷指令失败：${err.message}"
            aliasesDraftRejected = true
            if (screen == Screen.Chat) connectionError = aliasesActionError
            onResult(false)
        }
    }
    return true
}

fun AppViewModel.deleteAlias(name: String, onResult: (Boolean) -> Unit = {}) {
    aliasesActionError = null
    viewModelScope.launch {
        try {
            api.deleteAlias(conn(), name)
            refreshAliases()
            toast = "已删除 /$name"
            onResult(true)
        } catch (err: Exception) {
            aliasesActionError = "删除快捷指令失败：${err.message}"
            aliasesDraftRejected = true
            if (screen == Screen.Chat) connectionError = aliasesActionError
            onResult(false)
        }
    }
}

fun AppViewModel.refreshProxies() {
    guarded("加载代理", onError = { proxiesError = "无法加载代理：${it.message}" }) {
        proxiesError = null
        val list = api.proxies(conn())
        proxies = list.proxies
        activeProxyId = list.active
    }
}

internal fun AppViewModel.refreshProxiesQuietly() = quietly({ proxiesError = "无法加载代理：$it" }) {
    val list = api.proxies(conn())
    proxies = list.proxies
    activeProxyId = list.active
    proxiesError = null
}

/** Returns false for an empty draft; [onResult] reports the server outcome. */
fun AppViewModel.addProxy(input: String, onResult: (Boolean) -> Unit = {}): Boolean {
    val trimmed = input.trim()
    if (trimmed.isEmpty()) {
        proxyActionError = "填写代理地址，例如 socks5://127.0.0.1:1080"
        proxyDraftRejected = true
        onResult(false)
        return false
    }
    val url = trimmed.substringBefore(' ')
    val name = trimmed.substringAfter(' ', "").trim().ifEmpty { null }
    proxyActionError = null
    proxyDraftRejected = false
    viewModelScope.launch {
        proxyBusy = true
        try {
            val result = api.addProxy(conn(), url, name)
            toast = result.message ?: "代理已添加"
            refreshProxies()
            onResult(true)
        } catch (err: Exception) {
            proxyActionError = "添加代理失败：${err.message}"
            proxyDraftRejected = true
            onResult(false)
        } finally {
            proxyBusy = false
        }
    }
    return true
}

fun AppViewModel.useProxy(id: Int) {
    proxyActionError = null
    viewModelScope.launch {
        proxyBusy = true
        try {
            val result = api.useProxy(conn(), id)
            toast = result.message ?: "代理已启用"
            proxyTestMessage = null
            refreshProxies()
        } catch (err: Exception) {
            proxyActionError = "启用代理失败：${err.message}"
        } finally {
            proxyBusy = false
        }
    }
}

fun AppViewModel.testProxy(id: Int) {
    proxyActionError = null
    viewModelScope.launch {
        proxyBusy = true
        try {
            val result = api.testProxy(conn(), id)
            val latency = result.latencyMs?.let { " · ${it}ms" } ?: ""
            proxyTestMessage = (if (result.ok) "连接正常" else "连接失败") + latency +
                (result.message?.takeIf { !result.ok }?.let { "：$it" } ?: "")
        } catch (err: Exception) {
            proxyTestMessage = null
            proxyActionError = "测试代理失败：${err.message}"
        } finally {
            proxyBusy = false
        }
    }
}

fun AppViewModel.removeProxy(id: Int, onResult: (Boolean) -> Unit = {}) {
    proxyActionError = null
    viewModelScope.launch {
        proxyBusy = true
        try {
            toast = api.removeProxy(conn(), id)
            refreshProxies()
            onResult(true)
        } catch (err: Exception) {
            proxyActionError = "删除代理失败：${err.message}"
            onResult(false)
        } finally {
            proxyBusy = false
        }
    }
}

fun AppViewModel.disableProxy() {
    proxyActionError = null
    viewModelScope.launch {
        proxyBusy = true
        try {
            toast = api.disableProxy(conn())
            proxyTestMessage = null
            refreshProxies()
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            proxyActionError = "停用代理失败：${err.message}"
        } finally {
            proxyBusy = false
        }
    }
}

fun AppViewModel.refreshDiagnostics() {
    viewModelScope.launch {
        opsBusy = true
        diagnosticsError = null
        try {
            diagnostics = api.diagnostics(conn())
            val release = api.releaseInfo(conn())
            releaseInfo = release.release
            startupCheck = release.startup
        } catch (err: Exception) {
            diagnostics = null
            diagnosticsError = "加载诊断失败：${err.message ?: err.javaClass.simpleName}"
        } finally {
            opsBusy = false
        }
    }
}

internal fun AppViewModel.refreshDiagnosticsQuietly() = quietly({ diagnosticsError = "加载诊断失败：$it" }) {
    val loaded = api.diagnostics(conn())
    val release = api.releaseInfo(conn())
    diagnostics = loaded
    releaseInfo = release.release
    startupCheck = release.startup
    diagnosticsError = null
}

fun AppViewModel.refreshAndroidRelease() {
    viewModelScope.launch {
        appUpdateError = null
        try {
            androidRelease = api.androidRelease(conn(), appVersionCode.toInt())
        } catch (err: Exception) {
            appUpdateError = "检查更新失败：${err.message}"
        }
    }
}

internal fun AppViewModel.refreshAndroidReleaseQuietly() = quietly({ appUpdateError = "检查更新失败：$it" }) {
    val release = api.androidRelease(conn(), appVersionCode.toInt())
    androidRelease = release
    appUpdateError = null
    if (release?.updateAvailable == true) {
        // One notice per published version: the timer must not turn into a reminder loop.
        val version = release.versionName ?: release.versionCode?.toString()
        if (version != null && version != appUpdateNotified) {
            appUpdateNotified = version
            TaskNotifier.appUpdateAvailable(appContext, version)
        }
    }
}

/**
 * Downloads, verifies and opens the system installer. A debug build and a release build
 * carry different signatures, so replacing one with the other requires an uninstall and
 * loses this phone's local settings; the server never hides that constraint.
 */
fun AppViewModel.downloadAndInstallAppUpdate() {
    if (appUpdateStage != null) return
    val release = androidRelease ?: return
    val versionCode = release.versionCode ?: return
    val sha256 = release.sha256?.lowercase()
    if (!release.configured || sha256 == null || !Regex("^[0-9a-f]{64}$").matches(sha256)) {
        appUpdateError = "服务器没有提供可校验的 APK 清单"
        return
    }
    if (versionCode <= appVersionCode) {
        appUpdateError = "当前已是最新版本（${appVersionName.ifBlank { appVersionCode.toString() }}）"
        return
    }
    viewModelScope.launch {
        appUpdateError = null
        appUpdateStage = "下载中"
        try {
            val dir = File(appContext.cacheDir, "updates")
            dir.mkdirs()
            val apk = File(dir, "agent-bot-v${release.versionName ?: versionCode}.apk")
            // Always fetch a newly published build; a cached file with the same name
            // could belong to a previous manifest with a different checksum.
            if (apk.exists()) apk.delete()
            val downloaded = api.downloadAndroidRelease(conn(), apk, release.size)
            appUpdateStage = "校验中"
            val actual = withContext(Dispatchers.IO) { sha256Of(downloaded) }
            if (actual != sha256) {
                downloaded.delete()
                throw ApiException(0, "APK 校验失败：SHA-256 与清单不一致，已删除下载文件")
            }
            // Manifest size is optional (0 means unknown), but an APK produced by the
            // release pipeline is never empty. Refuse a zero-byte cache hit too, otherwise
            // a failed earlier download could reach the installer without a hash mismatch.
            if (downloaded.length() <= 0) {
                downloaded.delete()
                throw ApiException(0, "APK 下载为空，已删除文件")
            }
            appUpdateStage = "安装中"
            pendingInstallApk = downloaded
            // A fresh user-initiated download may follow a denied permission page, so allow
            // Settings to open again instead of leaving the button silently inactive.
            installSettingsOpened = false
            openInstaller(downloaded)
        } catch (err: ActivityNotFoundException) {
            appUpdateError = "没有可用的 APK 安装器，请允许浏览器/文件管理器安装应用"
        } catch (err: Exception) {
            appUpdateError = "应用更新失败：${err.message}"
        } finally {
            appUpdateStage = null
        }
    }
}

internal fun AppViewModel.sha256Of(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val read = input.read(buffer)
            if (read <= 0) break
            digest.update(buffer, 0, read)
        }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun AppViewModel.openInstaller(apk: File) {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        !appContext.packageManager.canRequestPackageInstalls()
    ) {
        pendingInstallApk = apk
        appUpdateError = "请允许本应用安装未知来源应用；授权并返回后会自动继续安装，无需再次点击"
        if (!installSettingsOpened) {
            installSettingsOpened = true
            val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${appContext.packageName}"))
            settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            appContext.startActivity(settings)
        }
        return
    }
    val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.files", apk)
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "application/vnd.android.package-archive")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
    }
    appContext.startActivity(intent)
    // The system installer now owns the APK; a later foreground return is not a retry.
    pendingInstallApk = null
    installSettingsOpened = false
}

/** Continues an update once the user returns from the install-permission page. */
internal fun AppViewModel.resumePendingInstall() {
    val apk = pendingInstallApk ?: return
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
        !appContext.packageManager.canRequestPackageInstalls()
    ) {
        return
    }
    appUpdateError = null
    try {
        openInstaller(apk)
    } catch (err: ActivityNotFoundException) {
        appUpdateError = "没有可用的 APK 安装器，请允许浏览器/文件管理器安装应用"
    } catch (err: Exception) {
        appUpdateError = "应用更新失败：${err.message}"
    }
}

fun AppViewModel.refreshOpsService() {
    guarded("加载服务状态", onError = { serviceStatusError = "无法加载服务状态：${it.message}" }) {
        serviceStatus = api.opsService(conn())
        serviceStatusError = null
    }
}

internal fun AppViewModel.refreshOpsServiceQuietly() = quietly({ serviceStatusError = "无法加载服务状态：$it" }) {
    serviceStatus = api.opsService(conn())
    serviceStatusError = null
}

/** Runs an /ops action; update/check/restart can take minutes and block the button. */
fun AppViewModel.runOpsAction(path: String, label: String) {
    if (opsActionBusy != null) return
    viewModelScope.launch {
        opsActionBusy = label
        try {
            val result = api.runOps(conn(), path)
            opsResult = result
            toast = result.message ?: "${label}完成"
            if (path.startsWith("service")) refreshOpsService()
        } catch (err: Exception) {
            // A restart may kill the process that is answering this request
            if (path == "restart") toast = "已发送重启指令（连接可能短暂中断，稍后刷新）"
            else connectionError = "${label}失败：${err.message}"
        } finally {
            opsActionBusy = null
        }
    }
}

fun AppViewModel.clearOpsResult() {
    opsResult = null
}

/** 干跑检查更新：与 Telegram「🔍 检查更新」一致，不改动服务器工作区。 */
fun AppViewModel.checkForUpdates() {
    if (opsActionBusy != null) return
    viewModelScope.launch {
        opsActionBusy = "检查更新"
        try {
            val result = api.checkUpdate(conn())
            opsResult = result
            toast = result.message ?: "检查完成"
        } catch (err: Exception) {
            connectionError = "检查更新失败：${err.message}"
        } finally {
            opsActionBusy = null
        }
    }
}

fun AppViewModel.refreshLogs(source: String = logSource, lines: Int = logLines) {
    logSource = source
    logLines = lines
    viewModelScope.launch {
        opsBusy = true
        try {
            logTail = api.logs(conn(), source, lines)
            logError = null
        } catch (err: Exception) {
            logError = "加载日志失败：${err.message}"
        } finally {
            opsBusy = false
        }
    }
}

internal fun AppViewModel.refreshLogsQuietly() = quietly({ logError = "加载日志失败：$it" }) {
    logTail = api.logs(conn(), logSource, logLines)
    logError = null
}
