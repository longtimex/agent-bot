package com.agentbot.app.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import android.provider.MediaStore
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import com.agentbot.app.data.*
import com.agentbot.app.widget.QuickEntry
import com.agentbot.app.widget.WidgetStateStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** One chat bubble. Assistant messages with a taskId poll their task until it settles. */
data class ChatMessage(
    val role: Role,
    val text: String,
    val taskId: String? = null,
    val status: String? = null,
    /** Stable server error class, persisted with the bubble so a restart keeps the diagnosis. */
    val errorCode: String? = null,
    /** Actual engine chosen for this task and any fallback explanation from the server. */
    val engineNote: String? = null,
    /** True for a read-only preview task. */
    val dryRun: Boolean = false,
    /** Live progress line reported by the server while the task runs. */
    val progress: String? = null,
    /** The answer so far while it is being written; never persisted, the reply replaces it. */
    val partial: String? = null,
    /** Server-side start time, used to tick the elapsed label while running. */
    val startedAt: Long? = null,
    val at: Long = System.currentTimeMillis(),
    /** Reply media the agent produced, mirroring what Telegram receives. */
    val media: List<TaskMedia> = emptyList(),
    /** Attachments sent with this user message (names/sizes only). */
    val attachments: List<SentAttachment> = emptyList(),
    /** Set while this user message is waiting in the offline outbox. */
    val outboxId: String? = null,
    /** Secrets the Agent asked for in this reply; each shows a 安全输入 card. */
    val secretRequests: List<SecretRequest> = emptyList(),
    /** Stable per-bubble identity so Compose LazyColumn never collides on same-millisecond timestamps. */
    val localId: String = java.util.UUID.randomUUID().toString(),
) {
    enum class Role { USER, ASSISTANT }
}

/** Oldest notices shown on the very first poll; the rest are summarised in one bubble. */
private const val FIRST_NOTICE_LIMIT = 20

sealed interface Screen {
    data object Chat : Screen
    data object History : Screen
    data object Reminders : Screen
    data object Schedules : Screen
    data object Approvals : Screen
    data object Webhooks : Screen
    data object Session : Screen
    data object Sessions : Screen
    data object Workspace : Screen
    data object Queue : Screen
    data object Agents : Screen
    data object Ops : Screen
    data object Proxy : Screen
    data object Aliases : Screen
    data object Accounts : Screen
    data object Access : Screen
    data object Models : Screen
    data object Cc : Screen
    data object Magpie : Screen
    data object Hermes : Screen
    data object Config : Screen
    data object Status : Screen
    data object Help : Screen
    data object Browser : Screen
    data object Settings : Screen
}

class AppViewModel(
    internal val settings: SettingsRepository,
    context: Context,
) : ViewModel() {
    internal val appContext = context.applicationContext
    internal val api = ApiClient()

    /**
     * The server's clock, for labels built from server timestamps (`startedAt`, `lastAt`, a history
     * row's time). The device's own clock is a different clock and the two are never synced here.
     */
    fun serverNow(): Long = api.serverNow()

    var screen by mutableStateOf<Screen>(Screen.Chat)
        internal set

    var configured by mutableStateOf(settings.connection() != null)
        internal set

    /** Configured server address, shown alongside server-reported pairing info. */
    val serverUrl: String get() = settings.baseUrl

    var serverInfo by mutableStateOf<ServerInfo?>(null)
        internal set

    var helpView by mutableStateOf<HelpView?>(null)
        internal set

    /** A failed help read must not leave the page spinning on "正在加载帮助…". */
    var helpError by mutableStateOf<String?>(null)
        internal set

    /** Distinguishes first load from a failed refresh when [helpView] is still null. */
    var helpBusy by mutableStateOf(false)
        internal set

    /** Selected `/help` tab: basic, full or cc. */
    var helpSection by mutableStateOf("basic")
        internal set

    /** Command words the bot answers, as listed by the server next to the help copy. */
    var botCommands by mutableStateOf<List<BotCommand>>(emptyList())
        internal set

    /** Extra words that run a listed command, e.g. `tz` for `timezone`. */
    var botAliases by mutableStateOf<Map<String, String>>(emptyMap())
        internal set

    /**
     * The banner both ends share: the ViewModel fills it from failed calls, and screens write
     * local failures into it (microphone, camera, export), so the setter stays open.
     */
    var connectionError by mutableStateOf<String?>(null)

    /**
     * Why the last pairing probe failed. Kept beside the address and token fields so a typo or
     * a rotated token is explained where it can be fixed. A failed probe must not write
     * [connectionError]: the previously saved pairing is still live, so the chat should not
     * look offline because someone tried a new address.
     */
    var connectionProbeError by mutableStateOf<String?>(null)

    var session by mutableStateOf<Session?>(null)
        internal set

    /** Server-wide emergency stop. A frozen server rejects new tasks until explicitly thawed. */
    var freezeState by mutableStateOf(FreezeStatus())
        internal set
    /** Server-side browser viewer state; behaviour lives in AppViewModelBrowser.kt. */
    internal val browserState = BrowserUiState()

    /** When true, the next chat message is submitted as an OpenCode-only read-only preview. */
    var dryRunNext by mutableStateOf(false)
        internal set

    /** The Bot's other live sessions — normally the Telegram chat this App shadows. */
    var peers by mutableStateOf<List<Peer>>(emptyList())
        internal set

    var health by mutableStateOf<Health?>(null)
        internal set

    var messages by mutableStateOf<List<ChatMessage>>(emptyList())
        internal set

    /** Task the chat should scroll to and highlight (set from a completion notification). */
    var focusTaskId by mutableStateOf<String?>(null)
        internal set

    /** Decoded reply images keyed "taskId/index"; bubbles request them the first time they show. */
    var mediaImages by mutableStateOf<Map<String, Bitmap>>(emptyMap())
        internal set

    /** Media keys that failed to download or decode. */
    var mediaErrors by mutableStateOf<Set<String>>(emptySet())
        internal set

    /** Human-readable reason per failed media key; the bubble shows it instead of a dead spinner. */
    var mediaErrorDetails by mutableStateOf<Map<String, String>>(emptyMap())
        internal set

    private val mediaLoads = mutableSetOf<String>()

    var busy by mutableStateOf(false)
        internal set

    /**
     * The server refuses session rewiring (`/new`, `/model`, `/dir`, peers follow) while a
     * prompt is queued or running, exactly as Telegram's buttons do; switching the engine is
     * still allowed because it only points the next task elsewhere.
     */
    val hasLiveTask: Boolean
        get() = messages.any {
            it.role == ChatMessage.Role.ASSISTANT && (it.status == "queued" || it.status == "running")
        }

    var agents by mutableStateOf<List<AgentInfo>>(emptyList())
        internal set

    /** A failed engine read must not look like a bot that has no engines. */
    var agentsError by mutableStateOf<String?>(null)

    /** The explicit default; null means the server picks the first installed CLI. */
    var defaultEngine by mutableStateOf<String?>(null)
        internal set

    /** What an unset key actually runs on, used to mark one card in the list. */
    var effectiveDefaultEngine by mutableStateOf<String?>(null)
        internal set

    var modelChoices by mutableStateOf(ModelChoices())
        internal set

    /** A failed model read must not look like an engine that supports no models. */
    var modelsError by mutableStateOf<String?>(null)
        internal set

    var modelsLoading by mutableStateOf(false)
        internal set

    /** The session engine's switchable models; `hint` explains an engine that lists none. */
    val models: List<ModelEntry> get() = modelChoices.models
    val modelHint: String? get() = modelChoices.modelHint

    /** Why an empty list is empty, worded for the picker rather than a generic CLI note. */
    val modelEmptyText: String
        get() {
            if (modelsError != null) return modelsError!!
            if (modelsLoading) return "正在从 Agent 读取可用模型…"
            modelHint?.takeIf { it.isNotBlank() }?.let { return it }
            return when (modelChoices.source) {
                "none" -> "该 Agent 没有提供模型查询接口；可直接发送 /model <模型ID>。"
                "probe" -> "Agent 当前没有返回可用模型；可直接发送 /model <模型ID> 指定。"
                else -> "暂未发现可用模型；可直接发送 /model <模型ID>。"
            }
        }

    var customModels by mutableStateOf<List<CustomModel>>(emptyList())
        internal set

    /** Only a completed read may show "还没有自定义模型". */
    var customModelsError by mutableStateOf<String?>(null)
        internal set

    /** A rejected add/bind/delete stays on the model page, where the action was started. */
    var modelActionError by mutableStateOf<String?>(null)

    /** The last add/bind failure came from the form itself, so its dialog shows the reason. */
    var modelDraftRejected by mutableStateOf(false)
        internal set

    var agentBindings by mutableStateOf<List<AgentBinding>>(emptyList())
        internal set

    var modelBusy by mutableStateOf(false)
        internal set

    /** First custom-model read is in flight; the empty state is withheld until it finishes. */
    var customModelsBusy by mutableStateOf(false)
        internal set

    /** Set when a delete is blocked by in-use bindings; the dialog offers a force delete. */
    var modelDeleteBlocked by mutableStateOf<String?>(null)
        internal set

    var modelDeleteBlockedKey by mutableStateOf<String?>(null)
        internal set

    var ccStatus by mutableStateOf<CcStatus?>(null)
        internal set

    /** True once status, views and commands came from one completed catalog read. */
    var ccCatalogReady by mutableStateOf(false)
        internal set

    /** Why the last catalog read failed; a pending `/cc` must report this instead of using stale rows. */
    var ccCatalogError by mutableStateOf<String?>(null)
        internal set

    /** Mutating `/cc` commands the server allowlists; rendered as the danger zone. */
    var ccCommands by mutableStateOf<List<CcExecCommand>>(emptyList())
        internal set

    /** Read-only `/cc` views the server offers; some want an id or keyword. */
    var ccViews by mutableStateOf<List<CcViewSpec>>(emptyList())
        internal set

    /** Values for the provider create form; fetched when the form opens. */
    var ccProviderMeta by mutableStateOf<CcProviderMeta?>(null)
        internal set

    /** A cc-switch sub-command is running (speedtest can take a while). */
    var ccBusy by mutableStateOf(false)
        internal set

    var ccTestMessage by mutableStateOf<String?>(null)
        internal set

    /** Last text sub-panel (proxy / mcp / prompts / env), shown in a card. */
    var ccPanelTitle by mutableStateOf<String?>(null)
        internal set

    var ccPanelText by mutableStateOf<String?>(null)
        internal set

    /**
     * Words the bot wants confirmed before a raw cc-switch run: which commands need a tap is
     * the server guard's decision, so the App only asks when Telegram would ask too.
     */
    var ccRawConfirmation by mutableStateOf<String?>(null)
        internal set

    // ---- magpie ----
    var magpie by mutableStateOf<MagpieOverview?>(null)
    internal var magpieRefreshing by mutableStateOf(false)
    internal var magpieRunning by mutableStateOf(false)
    val magpieBusy: Boolean get() = magpieRefreshing || magpieRunning

    /** A failed overview read must not render as "not installed" or "not loaded yet". */
    var magpieError by mutableStateOf<String?>(null)
        internal set

    var magpieTitle by mutableStateOf("")
    var magpieOutput by mutableStateOf("")
    /** Words awaiting the user's confirmation (the server refused with 「需要确认」). */
    var magpieConfirmation by mutableStateOf<String?>(null)
        internal set

    /** A listed command waiting for its target and/or confirmation. */
    var magpieCommandConfirmation by mutableStateOf<Pair<MagpieSpec, String?>?>(null)
        internal set

    /** Opens the confirmation dialog for a listed command; the screen never writes state directly. */
    fun requestMagpieCommand(command: MagpieSpec, target: String? = null) {
        magpieCommandConfirmation = command to target
    }

    /** Hermes' MEMORY.md / USER.md and the limits line, loaded when the screen opens. */
    var hermes by mutableStateOf<HermesMemory?>(null)
        internal set

    var hermesBusy by mutableStateOf(false)
        internal set

    /** Last write result, so a truncated-by-budget warning survives the refresh. */
    var hermesMessage by mutableStateOf<String?>(null)
        internal set

    /** Why the memory page has no state, distinct from a memory that loaded successfully. */
    var hermesError by mutableStateOf<String?>(null)
        internal set

    var configView by mutableStateOf<ConfigView?>(null)
        internal set

    var configBusy by mutableStateOf(false)
        internal set

    /** A failed .env read must not look like a server with no configuration. */
    var configError by mutableStateOf<String?>(null)
        internal set

    /** A rejected .env write stays on the config page, where the edit was started. */
    var configActionError by mutableStateOf<String?>(null)

    /** The last config write failed in the prompt itself, so its dialog shows the reason. */
    var configDraftRejected by mutableStateOf(false)

    var history by mutableStateOf<List<HistoryEntry>>(emptyList())
        internal set

    /** Window size the app requests, the equivalent of Telegram's `/history <条数>`. */
    var historyLimit by mutableStateOf(30)
        internal set

    /** Records the server still holds, which can exceed what the window shows. */
    var historyTotal by mutableStateOf(0)
        internal set

    /** A failed history read keeps the last rows visible and reports the refresh failure. */
    var historyError by mutableStateOf<String?>(null)
        internal set

    /** True while the history page is reading its first page, so it can withhold the empty state. */
    var historyBusy by mutableStateOf(false)
        internal set

    var reminders by mutableStateOf<List<Reminder>>(emptyList())
        internal set

    var schedules by mutableStateOf<List<Schedule>>(emptyList())
        internal set

    /** Why an automation page has no rows, when the read itself failed instead of returning []. */
    var remindersError by mutableStateOf<String?>(null)
        internal set

    var schedulesError by mutableStateOf<String?>(null)
        internal set

    /** First page read is in flight; the empty state must wait for it. */
    var remindersBusy by mutableStateOf(false)
        internal set

    var schedulesBusy by mutableStateOf(false)
        internal set

    /** A 409 is not a transient read failure: no chat channel can receive this automation. */
    var remindersUnavailable by mutableStateOf<String?>(null)
        internal set

    var schedulesUnavailable by mutableStateOf<String?>(null)
        internal set

    var usage by mutableStateOf<Usage?>(null)
        internal set

    var trend by mutableStateOf<List<UsageTrendDay>>(emptyList())
        internal set

    /** Cross-chat aggregate from `/usage/report`; covers Telegram and the App together. */
    var dailyReport by mutableStateOf<DailyReport?>(null)
        internal set

    /** Daily/monthly USD budget limits and alert status from `/budget`. */
    var budgetStatus by mutableStateOf<BudgetStatus?>(null)
        internal set

    /** Live interactive high-risk approvals state from `/approvals`. */
    var approvalsView by mutableStateOf<ApprovalsView?>(null)
        internal set
    var approvalsBusy by mutableStateOf(false)
        internal set
    var approvalsError by mutableStateOf<String?>(null)
        internal set
    var approvalsActionError by mutableStateOf<String?>(null)

    /** Inbound Webhook trigger definitions from `/hooks`. */
    var webhooksView by mutableStateOf<WebhooksView?>(null)
        internal set
    var webhooksBusy by mutableStateOf(false)
        internal set
    var webhooksError by mutableStateOf<String?>(null)
        internal set
    var webhooksActionError by mutableStateOf<String?>(null)

    var status by mutableStateOf<Status?>(null)
        internal set

    /** Why the status dashboard has no numbers, kept on the page instead of only in the banner. */
    var statusError by mutableStateOf<String?>(null)
        internal set

    var statusBusy by mutableStateOf(false)
        internal set

    var dirInfo by mutableStateOf<DirInfo?>(null)
        internal set

    /** Session settings are read from four endpoints; this reports the first failed one. */
    var sessionError by mutableStateOf<String?>(null)
        internal set

    /** A rejected directory/timezone/follow write stays on the session page. */
    var sessionActionError by mutableStateOf<String?>(null)

    /** The last session write was rejected by the prompt itself, so its dialog shows it inline. */
    var sessionDraftRejected by mutableStateOf(false)

    var sessionBusy by mutableStateOf(false)
        internal set

    /** 历史会话: sessions 新建会话 parked on the server, newest first. */
    var archivedSessions by mutableStateOf<List<ArchivedSession>>(emptyList())
        internal set

    var archivedLoading by mutableStateOf(false)
        internal set

    var archivedError by mutableStateOf<String?>(null)
        internal set

    fun clearArchivedError() {
        archivedError = null
    }

    /** The entry a resume or delete is waiting on, so its row can show progress and ignore taps. */
    var archivedBusyId by mutableStateOf<String?>(null)
        internal set

    /** 历史会话 search: titles, engines and models match here; the stored chat text is searched off Main. */
    var archivedQuery by mutableStateOf("")
        internal set

    private var archivedTextHits by mutableStateOf<Set<String>>(emptySet())
    private var archivedSearch: Job? = null

    val visibleArchivedSessions: List<ArchivedSession>
        get() {
            val q = archivedQuery.trim()
            if (q.isEmpty()) return archivedSessions
            return archivedSessions.filter { entry ->
                listOfNotNull(entry.title, entry.engineLabel, entry.engine, entry.model).any { it.contains(q, ignoreCase = true) } ||
                    entry.id in archivedTextHits
            }
        }

    fun updateArchivedQuery(query: String) {
        archivedQuery = query
        archivedSearch?.cancel()
        val q = query.trim()
        if (q.isEmpty()) {
            archivedTextHits = emptySet()
            return
        }
        val ids = archivedSessions.map { it.id }
        archivedSearch = viewModelScope.launch {
            // Typing is a burst: search once it pauses
            delay(250)
            val hits = withContext(Dispatchers.IO) { LocalStore.transcriptsMatching(appContext, ids, q) }
            if (archivedQuery.trim() == q) archivedTextHits = hits
        }
    }

    fun renameArchivedSession(id: String, title: String) {
        val name = title.trim()
        if (name.isEmpty()) return
        updateArchived(id, "重命名") { api.updateArchivedSession(conn(), id, title = name) }
    }

    fun toggleArchivedPin(entry: ArchivedSession) {
        updateArchived(entry.id, if (entry.pinned) "取消置顶" else "置顶") {
            api.updateArchivedSession(conn(), entry.id, pinned = !entry.pinned)
        }
    }

    private fun updateArchived(id: String, what: String, request: suspend () -> ArchivedSession) {
        if (archivedBusyId != null) return
        archivedBusyId = id
        archivedError = null
        viewModelScope.launch {
            try {
                request()
                // Reloaded rather than patched: a pin moves the entry, and the server owns the order
                archivedSessions = api.archivedSessions(conn())
                toast = "已$what"
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                archivedError = if (err is NotConfiguredException) err.message else "${what}失败：${err.message}"
            } finally {
                archivedBusyId = null
            }
        }
    }

    /** Where the working-directory picker is standing; null while it is closed. */
    var dirBrowse by mutableStateOf<DirListing?>(null)
        internal set

    var dirBrowseBusy by mutableStateOf(false)
        internal set

    /** Its own error line: a banner would hide behind the dialog. */
    var dirBrowseError by mutableStateOf<String?>(null)
        internal set

    var timezone by mutableStateOf<String?>(null)
        internal set

    var queue by mutableStateOf<List<Task>>(emptyList())
        internal set

    /** Settled records behind the queue screen; the server prunes old ones, so best effort. */
    var recentTasks by mutableStateOf<List<Task>>(emptyList())
        internal set

    /** A failed queue read must not look like an idle queue. */
    var queueError by mutableStateOf<String?>(null)

    /** Why the last queue action failed, while the previously loaded list stays on screen. */
    var queueActionError by mutableStateOf<String?>(null)

    var diagnostics by mutableStateOf<Diagnostics?>(null)
        internal set

    /** Why the last diagnostics load failed, shown inside the ops screen instead of only as a banner. */
    var diagnosticsError by mutableStateOf<String?>(null)
        internal set

    var logTail by mutableStateOf<LogTail?>(null)
        internal set

    var logSource by mutableStateOf("bot")
        internal set

    var logLines by mutableStateOf(80)
        internal set

    var opsBusy by mutableStateOf(false)
        internal set

    var serviceStatus by mutableStateOf<ServiceStatus?>(null)
        internal set

    /** Why the service card is missing or stale, instead of a silent keep-last-successful read. */
    var serviceStatusError by mutableStateOf<String?>(null)
        internal set

    /** Why the log panel kept its previous tail instead of showing a fresh read. */
    var logError by mutableStateOf<String?>(null)
        internal set

    var opsResult by mutableStateOf<OpsResult?>(null)
        internal set

    /** Managed release state and update channel, loaded alongside diagnostics. */
    var releaseInfo by mutableStateOf<ReleaseInfo?>(null)
        internal set

    /** Startup self-check from data/startup-check.json, when the server exposes it. */
    var startupCheck by mutableStateOf<StartupCheck?>(null)
        internal set

    /** Installed App version, read from the package manager rather than BuildConfig. */
    private val packageInfo: android.content.pm.PackageInfo? = runCatching {
        appContext.packageManager.getPackageInfo(appContext.packageName, 0)
    }.getOrNull()

    val appVersionName: String = packageInfo?.versionName ?: ""

    val appVersionCode: Long =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo?.longVersionCode ?: 0L
        } else {
            @Suppress("DEPRECATION")
            packageInfo?.versionCode?.toLong() ?: 0L
        }

    /** Latest APK advertised by the bot; null until /android/release answers. */
    var androidRelease by mutableStateOf<AndroidReleaseInfo?>(null)
        internal set

    /** "downloading" / "verifying" / "installing" while the App update is in flight. */
    var appUpdateStage by mutableStateOf<String?>(null)
        internal set

    var appUpdateError by mutableStateOf<String?>(null)
        internal set

    /**
     * The version already announced, stored rather than kept in memory: the check also runs
     * on launch, and an in-memory flag would notify again every time the App is reopened.
     */
    internal var appUpdateNotified: String?
        get() = appContext.getSharedPreferences("agent_bot", Context.MODE_PRIVATE)
            .getString("app_update_notified", null)
        set(value) {
            appContext.getSharedPreferences("agent_bot", Context.MODE_PRIVATE)
                .edit()
                .putString("app_update_notified", value)
                .apply()
        }

    /** A verified APK waiting for the user to grant the installer permission and come back. */
    internal var pendingInstallApk: File? = null

    /** Prevents returning to an unchanged permission page from opening Settings in a loop. */
    internal var installSettingsOpened = false

    /** Label of the running ops action (update/build can take minutes). */
    var opsActionBusy by mutableStateOf<String?>(null)
        internal set

    /** Engine id while an install/update/uninstall runs; installs can take minutes. */
    var agentBusy by mutableStateOf<String?>(null)
        internal set

    var agentResult by mutableStateOf<AgentActionResult?>(null)
        internal set

    var aliases by mutableStateOf<List<AliasEntry>>(emptyList())
        internal set

    var aliasesError by mutableStateOf<String?>(null)
        internal set

    /** A rejected shortcut create/delete stays on the shortcut page. */
    var aliasesActionError by mutableStateOf<String?>(null)

    /** The last alias rejection came from the draft itself, so its prompt shows it inline. */
    var aliasesDraftRejected by mutableStateOf(false)

    var accounts by mutableStateOf<List<AccountEntry>>(emptyList())
        internal set

    /** Category chips: the server derives them from the entries, so any name is valid. */
    var accountCategories by mutableStateOf<List<AccountCategory>>(emptyList())
        internal set

    /** Tag chips, derived the same way; an entry may carry several. */
    var accountTags by mutableStateOf<List<AccountCategory>>(emptyList())
        internal set

    /** Null means every category. Written through [filterAccounts]. */
    var accountFilter by mutableStateOf<String?>(null)
        internal set

    var accountError by mutableStateOf<String?>(null)

    /** Only a failed list load fills the page; a save/delete failure shows in the notice bar. */
    var accountLoadError by mutableStateOf<String?>(null)

    var accountBusy by mutableStateOf(false)
        internal set

    /** Decrypted passwords for the entries the user asked to reveal, keyed by id. */
    var revealedAccounts by mutableStateOf<Map<String, String>>(emptyMap())
        internal set

    var accessUsers by mutableStateOf<List<String>>(emptyList())
        internal set

    var allowAllUsers by mutableStateOf(false)
        internal set

    /** Why the whitelist page is empty, when its read failed instead of returning no users. */
    var accessError by mutableStateOf<String?>(null)
        internal set

    /** A rejected add/remove stays on the whitelist page instead of the chat banner. */
    var accessActionError by mutableStateOf<String?>(null)

    /** The last whitelist rejection came from the draft itself, so its prompt shows it inline. */
    var accessDraftRejected by mutableStateOf(false)

    var proxies by mutableStateOf<List<ProxyInfo>>(emptyList())
        internal set

    var activeProxyId by mutableStateOf<Int?>(null)
        internal set

    /** Why the proxy list is empty, when its read failed instead of returning no proxies. */
    var proxiesError by mutableStateOf<String?>(null)
        internal set

    var proxyBusy by mutableStateOf(false)
        internal set

    /** Result of the last proxy connectivity test, shown above the list. */
    var proxyTestMessage by mutableStateOf<String?>(null)
        internal set

    /** Add/test/enable/remove failures stay on the proxy page, not the chat banner. */
    var proxyActionError by mutableStateOf<String?>(null)

    /** The last add was rejected before any request could be sent. */
    var proxyDraftRejected by mutableStateOf(false)

    var toast by mutableStateOf<String?>(null)
        internal set

    /** Attachments staged for the next message; cleared on send. */
    var pendingAttachments by mutableStateOf<List<PendingAttachment>>(emptyList())
        internal set

    /**
     * Engine for the next message only, matching `POST /task`'s engine override. The session
     * default (and Telegram) stay untouched, so a one-off Codex run cannot strand the chat.
     */
    var oneOffEngine by mutableStateOf<String?>(null)
        internal set

    /** Model for the next message only, the companion of the engine pin above. */
    var oneOffModel by mutableStateOf<String?>(null)
        internal set

    /** Switchable models for the pinned engine, loaded when the pin changes. */
    var oneOffChoices by mutableStateOf(ModelChoices())
        internal set

    var oneOffChoicesLoading by mutableStateOf(false)
        internal set

    /** A failed read for the pinned engine must not look like that engine has no models. */
    var oneOffModelsError by mutableStateOf<String?>(null)
        internal set

    val oneOffModels: List<ModelEntry> get() = oneOffChoices.models
    val oneOffModelHint: String? get() = oneOffChoices.modelHint

    val oneOffEngineLabel: String?
        get() = oneOffEngine?.let { id -> agents.firstOrNull { it.id == id }?.label ?: id }

    fun updateOneOffEngine(engine: String?) {
        oneOffEngine = engine?.takeIf { it.isNotBlank() }
        oneOffModel = null
        oneOffChoices = ModelChoices()
        oneOffModelsError = null
        val pinned = oneOffEngine ?: return
        // A pin may target another engine than the session, so ask for that engine's list
        silent {
            val requestEngine = pinned
            oneOffChoicesLoading = true
            try {
                val choices = api.models(conn(), requestEngine)
                // Switching engines quickly leaves the older request in flight. A response
                // for an engine the user already left must not overwrite the new list.
                if (oneOffEngine == requestEngine) oneOffChoices = choices
            } catch (err: Exception) {
                if (oneOffEngine == requestEngine) {
                    oneOffModelsError = "无法加载该引擎的模型：${err.message}"
                }
            } finally {
                if (oneOffEngine == requestEngine) oneOffChoicesLoading = false
            }
        }
    }

    /** The engine a one-off model belongs to: the pin, else the session's current engine. */
    val oneOffModelEngine: String?
        get() = oneOffEngine ?: session?.engine

    /** Retries the pinned engine's list without clearing the engine or the chosen model. */
    fun reloadOneOffModels() {
        val pinned = oneOffEngine ?: return
        silent {
            oneOffChoicesLoading = true
            try {
                val choices = api.models(conn(), pinned, refresh = true)
                if (oneOffEngine == pinned) {
                    oneOffChoices = choices
                    oneOffModelsError = null
                }
            } catch (err: Exception) {
                if (oneOffEngine == pinned) {
                    oneOffModelsError = "无法加载该引擎的模型：${err.message}"
                }
            } finally {
                if (oneOffEngine == pinned) oneOffChoicesLoading = false
            }
        }
    }

    /** Models for the picker's model section, with an empty list only after a successful read. */
    val pinPickerModels: List<ModelEntry>
        get() = if (oneOffEngine != null) oneOffModels else models

    val pinPickerModelHint: String?
        get() = if (oneOffEngine != null) oneOffModelHint else modelHint

    val pinPickerModelsError: String?
        get() = if (oneOffEngine != null) oneOffModelsError else modelsError

    val pinPickerModelsLoading: Boolean
        get() = if (oneOffEngine != null) oneOffChoicesLoading else modelsLoading

    fun updateOneOffModel(model: String?) {
        oneOffModel = model?.takeIf { it.isNotBlank() }
    }

    /** Clears the next message's overrides without touching the session's saved defaults. */
    fun clearOneOffPin() {
        oneOffEngine = null
        oneOffModel = null
        oneOffChoices = ModelChoices()
        oneOffModelsError = null
    }

    val oneOffModelLabel: String?
        get() = oneOffModel?.let { value -> pinPickerModels.firstOrNull { it.value == value }?.label ?: value }

    /** Silent engine list for the chat picker; the Agents screen owns the error-banner version. */
    fun refreshAgentsQuietly() {
        silent { agents = api.agents(conn()) }
    }

    /** Unsent input, persisted so switching screens or a process restart keeps the text. */
    var draft by mutableStateOf("")
        internal set

    /** The reply the next message follows up on; it travels ahead of the text as a quote. */
    var quotedReply by mutableStateOf<String?>(null)
        internal set

    fun quoteReply(text: String) {
        quotedReply = text.trim().takeIf { it.isNotEmpty() }
    }

    fun clearQuote() {
        quotedReply = null
    }

    /**
     * The quoted reply as Markdown `>` lines, then the follow-up. Long replies keep their head
     * and tail: what is being asked about is usually a passage the user can point at, not the
     * whole answer, and a full file would crowd the question out of a CLI's argv.
     */
    private fun withQuote(quote: String, text: String): String {
        val clipped = if (quote.length <= MAX_QUOTE_CHARS) quote else
            quote.take(MAX_QUOTE_CHARS * 2 / 3) + "\n…\n" + quote.takeLast(MAX_QUOTE_CHARS / 3)
        val quoted = clipped.lines().joinToString("\n") { "> $it" }
        return "$quoted\n\n$text"
    }

    fun updateDraft(text: String) {
        draft = text
        // Every keystroke lands here, and one preferences commit serializes the whole file —
        // including the stored chat. Conflated, typing keeps only the last text worth writing.
        draftWrites.trySend(text)
    }

    private val polls = mutableMapOf<String, Job>()

    /**
     * Task ids with a retry request in flight. POST /task/{id}/retry is not idempotent — the server
     * starts a whole new Agent run for every accepted call — so a second tap issued while the first
     * request was still on the wire used to bill two complete runs for one press.
     */
    private val retrying = mutableSetOf<String>()

    /**
     * The chat and the unsent draft are handed to one background writer instead of being stored on
     * the caller's thread. Conflated: a burst of SSE progress frames (or keystrokes) keeps only the
     * newest value, and the writer never exits while values may still arrive, so nothing queued
     * during a write can be dropped.
     */
    private val historyWrites = Channel<List<ChatMessage>>(Channel.CONFLATED)
    private val draftWrites = Channel<String>(Channel.CONFLATED)

    // Declared before init on purpose: Kotlin runs property initializers and init blocks in source
    // order, so a state the init block writes must already exist, and a field declared below it
    // would be reset to its initializer afterwards (the network callback reference was, so it was
    // never unregistered).
    /** Text messages written while the bot was unreachable, oldest first. */
    var outbox by mutableStateOf<List<OutboxEntry>>(emptyList())
        internal set

    private var outboxJob: Job? = null

    /** Wakes the sender out of its backoff: the network came back or the App returned to the foreground. */
    private val outboxWake = Channel<Unit>(Channel.CONFLATED)

    private var networkCallback: android.net.ConnectivityManager.NetworkCallback? = null

    init {
        messages = LocalStore.loadMessages(appContext)
        outbox = LocalStore.loadOutbox(appContext)
        draft = LocalStore.loadDraft(appContext)
        // The app opens straight on Chat, so navigate() never runs on a cold start
        pollNotices()
        // The two stored values share one writer each and stay alive for the ViewModel: a writer
        // that ends between sends is how a queued snapshot goes missing.
        viewModelScope.launch(Dispatchers.IO) {
            for (snapshot in historyWrites) {
                LocalStore.writeHistory(appContext, snapshot)
                // The widget and the tile follow the stored chat; publish skips unchanged states
                publishWidget(snapshot)
                delay(HISTORY_WRITE_DELAY_MS)
            }
        }
        viewModelScope.launch(Dispatchers.IO) { publishWidget(messages) }
        viewModelScope.launch(Dispatchers.IO) {
            for (text in draftWrites) {
                LocalStore.saveDraft(appContext, text)
                delay(DRAFT_WRITE_DELAY_MS)
            }
        }
        TaskNotifier.ensureChannel(appContext)
        watchNetwork()
        // A task may still be running after the process was killed: resume polling it
        if (settings.connection() != null) {
            startOutbox()
            loadSettings()
            refreshApprovalsQuietly()
            refreshFreezeQuietly()
            messages.filter { it.taskId != null && (it.status == "queued" || it.status == "running") }
                .forEach { message -> message.taskId?.let { pollTask(it) } }
            // The release check runs once here and then on a timer: opening the App should be
            // enough to learn that a new build exists.
            refreshAndroidReleaseQuietly()
            viewModelScope.launch {
                while (true) {
                    delay(APP_UPDATE_CHECK_INTERVAL_MS)
                    refreshAndroidReleaseQuietly()
                }
            }
        }
    }

    fun stageAttachment(attachment: PendingAttachment): Boolean {
        if (pendingAttachments.size >= AttachmentLimits.MAX_COUNT) {
            LocalStore.discard(attachment)
            toast = "最多附带 ${AttachmentLimits.MAX_COUNT} 个附件"
            return false
        }
        pendingAttachments = pendingAttachments + attachment
        return true
    }

    fun removeAttachment(index: Int) {
        val removed = pendingAttachments.getOrNull(index) ?: return
        pendingAttachments = pendingAttachments.filterIndexed { i, _ -> i != index }
        LocalStore.discard(removed)
    }

    /** Copies a picked file into app cache off the main thread; upload streams it later. */
    fun stageAttachmentFrom(context: Context, uri: Uri) {
        viewModelScope.launch {
            try {
                stageAttachment(withContext(Dispatchers.IO) { LocalStore.read(context, uri) })
            } catch (err: Exception) {
                connectionError = "读取附件失败：${err.message}"
            }
        }
    }

    /**
     * Reads a finished voice note the same way and sends it, as Telegram does when the button is
     * released. The recording is deleted here rather than by the caller: reading it is a suspend
     * call now, so a cleanup that ran beside it could remove the file before it was opened.
     */
    fun stageVoiceNote(context: Context, file: File, onStaged: () -> Unit) {
        viewModelScope.launch {
            try {
                val uri = FileProvider.getUriForFile(context, "${context.packageName}.files", file)
                val attachment = withContext(Dispatchers.IO) { LocalStore.read(context, uri) }
                // Some resolvers cannot name .m4a; keep the server's audio path intact.
                val audio = if (attachment.mime.startsWith("audio/")) attachment else attachment.copy(mime = "audio/mp4")
                if (stageAttachment(audio)) onStaged()
            } catch (err: Exception) {
                connectionError = "语音发送失败：${err.message}"
            } finally {
                runCatching { file.delete() }
            }
        }
    }

    /** Text shared from another app, handed to the chat input once it is composed. */
    var sharedDraft by mutableStateOf<String?>(null)
        internal set

    /** ACTION_SEND from other apps: fill the draft and stage streams, never auto-send. */
    fun acceptShare(context: Context, text: String?, uris: List<Uri>) {
        val clean = text?.trim().orEmpty()
        if (clean.isNotEmpty()) sharedDraft = clean
        navigate(Screen.Chat)
        if (uris.isEmpty()) return
        viewModelScope.launch {
            var staged = 0
            val failures = mutableListOf<String>()
            for (uri in uris) {
                try {
                    val attachment = withContext(Dispatchers.IO) { LocalStore.read(context, uri) }
                    if (stageAttachment(attachment)) staged++ else LocalStore.discard(attachment)
                } catch (err: Exception) {
                    failures += err.message ?: "无法读取"
                }
            }
            if (staged < uris.size) {
                val reason = failures.firstOrNull { it.isNotBlank() }
                toast = when {
                    staged == 0 && reason != null -> "分享内容无法读取：$reason"
                    staged == 0 -> "分享内容无法读取"
                    reason != null -> "部分分享内容无法读取（已导入 $staged/${uris.size}）：$reason"
                    else -> "部分分享内容无法读取（已导入 $staged/${uris.size}）"
                }
            }
        }
    }

    fun consumeSharedDraft() {
        sharedDraft = null
    }

    /** Jumps to the chat and asks it to reveal this task's message (notification tap). */
    private fun publishWidget(snapshot: List<ChatMessage>) {
        runCatching { WidgetStateStore.publish(appContext, WidgetStateStore.summarize(snapshot, outbox.size, configured)) }
    }

    /** Set by the widget / tile / launcher shortcut; the composer consumes it once it is on screen. */
    var composeRequested by mutableStateOf(false)
        internal set

    /** Start recording as soon as the composer appears; only an entry the App built can ask for it. */
    var voiceRequested by mutableStateOf(false)
        internal set

    fun openEntry(entry: String, trusted: Boolean) {
        when (entry) {
            QuickEntry.SESSIONS -> navigate(Screen.Sessions)
            QuickEntry.QUEUE -> navigate(Screen.Queue)
            else -> {
                navigate(Screen.Chat)
                // Not paired yet: the request would fire much later, after pairing, out of nowhere
                if (!configured) return
                if (entry == QuickEntry.VOICE && trusted) voiceRequested = true else composeRequested = true
            }
        }
    }

    fun consumeComposeRequest() {
        composeRequested = false
    }

    fun consumeVoiceRequest() {
        voiceRequested = false
    }

    fun focusTask(taskId: String) {
        focusTaskId = taskId
        navigate(Screen.Chat)
    }

    fun consumeFocusTask() {
        focusTaskId = null
    }

    fun navigate(to: Screen) {
        screen = to
        connectionError = null
        when (to) {
            // Reminders raised while the App was closed are waiting in the server mailbox
            Screen.Chat -> pollNotices()
            Screen.History -> refreshHistory()
            Screen.Reminders -> refreshReminders()
            Screen.Schedules -> refreshSchedules()
            Screen.Approvals -> refreshApprovals()
            Screen.Webhooks -> refreshWebhooks()
            Screen.Session -> {
                refreshSessionSettings()
            }
            Screen.Sessions -> refreshArchivedSessions()
            Screen.Workspace -> refreshWorkspace()
            Screen.Queue -> refreshQueue()
            Screen.Agents -> refreshAgents()
            Screen.Ops -> {
                refreshDiagnostics()
                refreshLogs()
                refreshOpsService()
            }
            Screen.Settings -> refreshAndroidRelease()
            Screen.Proxy -> refreshProxies()
            Screen.Aliases -> refreshAliases()
            Screen.Accounts -> refreshAccounts()
            Screen.Access -> refreshAccess()
            Screen.Models -> {
                refreshCustomModels()
                if (agents.isEmpty()) refreshAgentsQuietly()
            }
            Screen.Cc -> refreshCc()
            Screen.Magpie -> refreshMagpie()
            Screen.Hermes -> refreshHermes()
            Screen.Config -> refreshConfig()
            Screen.Status -> refreshStatus()
            Screen.Help -> refreshHelp()
            else -> Unit
        }
        // 未配置连接时导航不再发出注定失败的请求；设置页会在验证成功后建立会话。
        if (session == null && configured) refreshSession()
    }

    /**
     * Probes the typed pairing before replacing what is saved. A wrong tunnel address must fail
     * in front of the fields that need fixing and must not clobber a working old connection; only
     * after health and session both answer does the repository change and the chat open.
     */
    suspend fun saveConnection(baseUrl: String, token: String, encKey: String? = null): Result<Unit> {
        val candidate = Connection(baseUrl.trim(), token.trim(), encKey?.trim()?.ifBlank { null })
        api.clearRefusedEncKey()
        return try {
            val probedHealth = api.health(candidate)
            val probedSession = api.session(candidate)
            settings.baseUrl = candidate.baseUrl
            settings.token = candidate.token
            settings.encKey = candidate.encKey.orEmpty()
            resetBrowserState()
            configured = true
            health = probedHealth
            session = probedSession
            serverInfo = runCatching { api.info(candidate) }.getOrNull()
            connectionError = null
            connectionProbeError = null
            loadSettings()
            refreshApprovalsQuietly()
            Result.success(Unit)
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            // The saved repository and the live health/session state belong to the old pairing;
            // a typo in a new address must not make a working connection look offline.
            connectionProbeError = if (err is NotConfiguredException) err.message else "连接失败：${err.message}"
            Result.failure(err)
        }
    }

    internal fun conn(): Connection = settings.connection() ?: throw NotConfiguredException()

    /**
     * Runs a suspended block, surfacing failures as an in-app error banner.
     *
     * Cancellation is not a failure: leaving the Activity clears the ViewModel scope while a
     * request is mid-flight, and catching that as an error would report a healthy call as broken.
     */
    internal fun guarded(
        label: String,
        onError: ((Throwable) -> Unit)? = null,
        block: suspend () -> Unit,
    ): Job = viewModelScope.launch {
        try {
            block()
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            // A rejected token already arrives here as UNAUTHORIZED_HINT: ApiException is built
            // from serverFailure(), so no branch has to special-case the server's raw 401 text.
            connectionError = if (err is NotConfiguredException) err.message else "${label}失败：${err.message}"
            onError?.invoke(err)
        }
    }

    fun refreshSession() {
        guarded("连接") {
            health = api.health(conn())
            session = api.session(conn())
            // /info is supplemental. A server that is healthy but older or briefly failing
            // this endpoint must still count as connected; the pages fall back to their
            // own reads.
            serverInfo = runCatching { api.info(conn()) }.getOrNull()
            connectionError = null
        }
    }

    fun refreshPeers() {
        guarded("加载对端会话", onError = { sessionError = "无法加载对端会话：${it.message}" }) {
            sessionError = null
            peers = api.peers(conn())
        }
    }

    /** Reloads the reads behind 会话设置 together so Retry means the whole page. */
    fun refreshSessionSettings() {
        if (sessionBusy) return
        sessionBusy = true
        sessionError = null
        viewModelScope.launch {
            try {
                val loadedDir = api.dir(conn())
                val loadedTimezone = api.timezone(conn())
                val loadedPeers = api.peers(conn())
                dirInfo = loadedDir
                timezone = loadedTimezone
                peers = loadedPeers
                runCatching { api.settings(conn()) }.getOrNull()?.let { view ->
                    defaultEngine = view.defaultEngine
                    effectiveDefaultEngine = view.effective
                    opencodeUrl = view.opencodeUrl
                    opencodeUrlEffective = view.opencodeUrlEffective
                    notifyChatOnAppTask = view.notifyChatOnAppTask
                }
                sessionError = null
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                sessionError =
                    if (err is NotConfiguredException) err.message else "无法加载会话设置：${err.message}"
            } finally {
                sessionBusy = false
            }
        }
    }

    /**
     * Takes the other end's engine, model and work dir for this App. Nothing is pushed to
     * Telegram — the two sessions stay separate, and this only aligns the App with it.
     */
    fun followPeer(scope: String, onResult: (Boolean) -> Unit = {}) {
        viewModelScope.launch {
            try {
                sessionActionError = null
                toast = api.followPeer(conn(), scope)
                session = api.session(conn())
                peers = api.peers(conn())
                onResult(true)
            } catch (err: Exception) {
                sessionActionError = "跟随对端会话失败：${err.message}"
                onResult(false)
            }
        }
    }

    /** Refreshes the visible tab after the app returns to the foreground. */
    fun onForeground() {
        resumePendingInstall()
        refreshConnectionQuietly()
        pollNotices()
        refreshApprovalsQuietly()
        startOutbox()
        outboxWake.trySend(Unit)
        when (screen) {
            Screen.History -> refreshHistoryQuietly()
            Screen.Reminders -> refreshRemindersQuietly()
            Screen.Schedules -> refreshSchedulesQuietly()
            Screen.Approvals -> refreshApprovals()
            Screen.Webhooks -> refreshWebhooks()
            Screen.Workspace -> refreshWorkspace()
            Screen.Accounts -> refreshAccounts()
            Screen.Hermes -> refreshHermes()
            Screen.Queue -> pollQueue()
            Screen.Agents -> refreshAgents()
            Screen.Models -> refreshCustomModels()
            Screen.Session -> refreshSessionSettings()
            Screen.Sessions -> refreshArchivedSessions()
            Screen.Status -> refreshStatus()
            Screen.Proxy -> refreshProxiesQuietly()
            Screen.Aliases -> refreshAliasesQuietly()
            Screen.Access -> refreshAccessQuietly()
            Screen.Cc -> refreshCcQuietly()
            Screen.Magpie -> if (!magpieBusy) refreshMagpieQuietly()
            Screen.Config -> refreshConfigQuietly()
            Screen.Help -> refreshHelp()
            Screen.Ops -> if (opsActionBusy == null) {
                refreshDiagnosticsQuietly()
                refreshOpsServiceQuietly()
                refreshLogsQuietly()
            }
            Screen.Settings -> refreshAndroidReleaseQuietly()
            Screen.Browser -> ensureBrowserAttached()
            else -> Unit
        }
    }

    /** A background read that still owns its page's error state, so stale rows are labelled. */
    internal fun quietly(
        failure: (String?) -> Unit,
        block: suspend () -> Unit,
    ) = viewModelScope.launch {
        try {
            block()
        } catch (err: CancellationException) {
            throw err
        } catch (err: Exception) {
            failure(if (err is NotConfiguredException) err.message else err.message ?: "读取失败")
        }
    }

    private fun refreshConnectionQuietly() = quietly({ connectionError = "重新连接失败：$it" }) {
        health = api.health(conn())
        session = api.session(conn())
        serverInfo = runCatching { api.info(conn()) }.getOrNull()
        refreshFreezeQuietly()
        connectionError = null
    }

    /** Like [guarded] but for background refreshes where a banner would only be noise. */
    internal fun silent(block: suspend () -> Unit) = viewModelScope.launch {
        try {
            block()
        } catch (err: CancellationException) {
            throw err
        } catch (_: Exception) {
        }
    }

    fun refreshAgents() {
        guarded("加载引擎", onError = { agentsError = "无法加载引擎：${it.message}" }) {
            agentsError = null
            agents = api.agents(conn())
            // Which card carries the "default" mark; a failed read must not hide the list
            try {
                val view = api.settings(conn())
                defaultEngine = view.defaultEngine
                effectiveDefaultEngine = view.effective
                opencodeUrl = view.opencodeUrl
                opencodeUrlEffective = view.opencodeUrlEffective
            } catch (_: Exception) {
                // older server without /settings
            }
        }
    }

    /** Result of the last connectivity probe, shown inside the add-model dialog. */
    var modelTestResult by mutableStateOf<ModelTestResult?>(null)

    var modelTesting by mutableStateOf(false)
        internal set

    /** Clears a previous rejection so a reopened dialog starts clean. */
    fun resetModelDraft() {
        modelDraftRejected = false
        modelActionError = null
        agentModelError = null
    }

    fun resetModelTest() {
        modelTestResult = null
        modelTesting = false
    }

    /**
     * Probes the endpoint inside a settings JSON, so a hand-written provider block fails here
     * instead of after it has been applied. Takes the first provider the block declares.
     */
    fun testJsonProvider(config: String) {
        try {
            val root = kotlinx.serialization.json.Json.parseToJsonElement(config).jsonObject
            val blocks = (root["provider"] as? kotlinx.serialization.json.JsonObject)?.values ?: listOf(root)
            for (block in blocks) {
                val options = block.jsonObject["options"] as? kotlinx.serialization.json.JsonObject ?: continue
                val baseURL = options["baseURL"]?.jsonPrimitive?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content
                    ?: continue
                val apiKey = options["apiKey"]?.jsonPrimitive?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.content
                val model = (block.jsonObject["models"] as? kotlinx.serialization.json.JsonObject)?.keys?.firstOrNull()
                testModelConnection(baseURL, apiKey ?: "", model ?: "")
                return
            }
            val msg = "JSON 里没有找到 provider.options.baseURL，无法测试"
            modelTestResult = ModelTestResult(ok = false, message = msg)
            toast = msg
        } catch (err: Exception) {
            val msg = "JSON 解析失败：${err.message}"
            modelTestResult = ModelTestResult(ok = false, message = msg)
            toast = msg
        }
    }

    /** Probes the endpoint before the model is written, so a bad key fails here. */
    fun testModelConnection(baseURL: String, apiKey: String, model: String) {
        if (modelTesting) return
        modelTesting = true
        modelTestResult = null
        viewModelScope.launch {
            try {
                modelTestResult = api.testModel(conn(), baseURL, apiKey, model)
            } catch (err: Exception) {
                modelTestResult = ModelTestResult(ok = false, message = "测试失败：${err.message}")
            } finally {
                modelTesting = false
            }
        }
    }

    // ---- per-engine custom models ----

    /** Which engine the model screen is editing; "opencode" keeps the original registry view. */
    var agentModelEngine by mutableStateOf("opencode")
        internal set

    /** Relay configured for [agentModelEngine], nil when the engine talks to its vendor. */
    var agentProvider by mutableStateOf<AgentProviderConfig?>(null)
        internal set

    fun clearLoadedAgentProvider() {
        agentProvider = null
    }

    fun loadAgentProvider(engine: String = agentModelEngine) {
        if (engine == "opencode") {
            agentProvider = null
            return
        }
        val target = engine
        agentProvider = null
        guarded("加载中转站", onError = { if (agentModelEngine == target) agentModelError = "无法加载中转站配置：${it.message}" }) {
            val loaded = api.agentProvider(conn(), target)
            if (agentModelEngine == target) agentProvider = loaded
        }
    }

    fun saveAgentProvider(baseURL: String, apiKey: String) {
        val engine = agentModelEngine
        if (engine == "opencode") return
        guarded("保存中转站", onError = { toast = "保存失败：${it.message}" }) {
            val saved = api.setAgentProvider(conn(), engine, baseURL.trim(), apiKey.trim())
            if (agentModelEngine == engine) agentProvider = saved
            toast = "中转站已保存：${baseURL.trim()}"
        }
    }

    fun clearAgentProvider() {
        val engine = agentModelEngine
        if (engine == "opencode") return
        guarded("清除中转站", onError = { toast = "清除失败：${it.message}" }) {
            api.clearAgentProvider(conn(), engine)
            if (agentModelEngine == engine) agentProvider = null
            toast = "已恢复使用官方端点"
        }
    }

    /** Hand-added ids for [agentModelEngine]; empty for OpenCode, which uses its own registry. */
    var agentCustomModels by mutableStateOf<List<AgentCustomModel>>(emptyList())
        internal set

    var agentModelError by mutableStateOf<String?>(null)

    fun selectAgentModelEngine(engine: String) {
        if (engine == agentModelEngine) return
        agentModelEngine = engine
        agentModelError = null
        agentProvider = null
        agentCustomModels = emptyList()
        if (engine != "opencode") loadAgentCustomModels(engine)
    }

    fun loadAgentCustomModels(engine: String = agentModelEngine) {
        if (engine == "opencode") {
            agentCustomModels = emptyList()
            return
        }
        val target = engine
        guarded("加载自定义模型", onError = { if (agentModelEngine == target) agentModelError = "无法加载自定义模型：${it.message}" }) {
            if (agentModelEngine == target) agentModelError = null
            val loaded = api.agentCustomModels(conn(), target)
            if (agentModelEngine == target) agentCustomModels = loaded
        }
    }

    /** CLI engines get the same form as OpenCode: id, display name and an optional endpoint. */
    fun addAgentCustomModelFull(
        engine: String,
        value: String,
        label: String,
        baseURL: String,
        apiKey: String,
        onDone: (Boolean) -> Unit = {},
    ) {
        if (engine == "opencode") {
            onDone(false)
            return
        }
        guarded(
            "添加模型",
            onError = {
                agentModelError = "添加失败：${it.message}"
                modelDraftRejected = true
                onDone(false)
            },
        ) {
            agentCustomModels = api.addAgentCustomModel(
                conn(),
                engine,
                value.trim(),
                label.trim(),
                baseURL.trim().ifBlank { null },
                apiKey.trim().ifBlank { null },
            )
            agentModelError = null
            val live = session?.engine
            toast = if (live != null && live != engine) {
                // Adding to another engine is legal, but it cannot answer until that engine runs
                "已添加 $value（当前会话在 $live，切换后才能选用）"
            } else {
                "已添加 $value"
            }
            refreshModels()
            onDone(true)
        }
    }

    fun addAgentCustomModel(value: String, label: String) {
        val engine = agentModelEngine
        if (engine == "opencode") return
        guarded("添加自定义模型", onError = { agentModelError = "添加失败：${it.message}" }) {
            agentCustomModels = api.addAgentCustomModel(conn(), engine, value.trim(), label.trim())
            agentModelError = null
            toast = "已添加 $value"
            // The switcher list is served from the merged catalog, so refresh it too
            refreshModels(force = true)
        }
    }

    fun removeAgentCustomModel(value: String) {
        val engine = agentModelEngine
        if (engine == "opencode") return
        guarded("删除自定义模型", onError = { agentModelError = "删除失败：${it.message}" }) {
            agentCustomModels = api.removeAgentCustomModel(conn(), engine, value)
            refreshModels(force = true)
        }
    }

    /** Saved OpenCode service address, and what the running server actually dials. */
    var opencodeUrl by mutableStateOf<String?>(null)
        internal set

    var opencodeUrlEffective by mutableStateOf("")
        internal set

    var notifyChatOnAppTask by mutableStateOf(false)
        internal set

    /** Reads the settings the ops card displays; failures are silent, the card falls back. */
    fun loadSettings() {
        viewModelScope.launch {
            try {
                val view = api.settings(conn())
                defaultEngine = view.defaultEngine
                effectiveDefaultEngine = view.effective
                opencodeUrl = view.opencodeUrl
                opencodeUrlEffective = view.opencodeUrlEffective
                notifyChatOnAppTask = view.notifyChatOnAppTask
            } catch (_: Exception) {
                // older server without /settings
            }
        }
    }

    fun toggleNotifyChatOnAppTask(enabled: Boolean) {
        guarded("跨端完成提醒", onError = { toast = "保存失败：${it.message}" }) {
            val view = api.setNotifyChatOnAppTask(conn(), enabled)
            notifyChatOnAppTask = view.notifyChatOnAppTask
            toast = if (view.notifyChatOnAppTask) "已开启 App 任务完成同步提醒聊天端" else "已关闭跨端完成提醒"
        }
    }

    fun restoreServerTranscript(scope: String = "app") {
        guarded("恢复对话记录") {
            val view = api.syncMessages(conn(), scope)
            if (view.messages.isEmpty()) {
                toast = "服务端暂无可恢复的对话记录"
            } else {
                messages = view.messages.mapIndexed { idx, item ->
                    ChatMessage(
                        role = if (item.role == "user") ChatMessage.Role.USER else ChatMessage.Role.ASSISTANT,
                        text = item.text,
                        status = if (item.role == "assistant") "done" else null,
                        at = if (item.at > 0) item.at else System.currentTimeMillis(),
                        localId = "tr-$idx-${item.id.ifBlank { item.at.toString() }}",
                    )
                }
                persistMessages()
                toast = "已从服务端恢复 ${view.messages.size} 条对话记录"
                navigate(Screen.Chat)
            }
        }
    }

    fun handoffPeer(scope: String, onDone: (Boolean) -> Unit = {}) {
        if (hasLiveTask) {
            sessionActionError = "任务执行中，请先停止当前任务再接管对端会话"
            onDone(false)
            return
        }
        viewModelScope.launch {
            try {
                val res = api.handoffPeer(conn(), scope)
                session = res.session
                if (res.messages.isNotEmpty()) {
                    messages = res.messages.mapIndexed { idx, item ->
                        ChatMessage(
                            role = if (item.role == "user") ChatMessage.Role.USER else ChatMessage.Role.ASSISTANT,
                            text = item.text,
                            status = if (item.role == "assistant") "done" else null,
                            at = if (item.at > 0) item.at else System.currentTimeMillis(),
                            localId = "ho-$idx-${item.id.ifBlank { item.at.toString() }}",
                        )
                    }
                    persistMessages()
                }
                sessionActionError = null
                toast = res.message.ifBlank { "已接管对端会话" }
                onDone(true)
                navigate(Screen.Chat)
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                sessionActionError = if (err is NotConfiguredException) err.message else "接管失败：${err.message}"
                onDone(false)
            }
        }
    }

    fun saveOpencodeUrl(url: String) {
        guarded("保存服务地址", onError = { toast = "保存失败：${it.message}" }) {
            val view = api.setOpencodeUrl(conn(), url.trim().ifBlank { null })
            opencodeUrl = view.opencodeUrl
            opencodeUrlEffective = view.opencodeUrlEffective
            toast = "服务地址已保存，重启 Bot 后生效"
        }
    }

    /** Passing null clears the explicit choice and restores "first installed". */
    fun chooseDefaultEngine(engine: String?) {
        // A rejected choice has to surface too: the button would otherwise look inert
        guarded("设置默认引擎", onError = { toast = it.message }) {
            val view = api.setDefaultEngine(conn(), engine)
            defaultEngine = view.defaultEngine
            effectiveDefaultEngine = view.effective
            toast = if (engine == null) "已恢复自动选择默认引擎" else "默认引擎已设为 $engine"
        }
    }

    fun refreshModels(force: Boolean = false) {
        if (modelsLoading) return
        modelsLoading = true
        viewModelScope.launch {
            try {
                modelsError = null
                modelChoices = api.models(conn(), refresh = force)
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                modelsError = if (err is NotConfiguredException) err.message else "无法加载模型：${err.message}"
            } finally {
                modelsLoading = false
            }
        }
    }

    fun refreshHistory() {
        if (historyBusy) return
        historyBusy = true
        historyError = null
        guarded("加载历史", onError = { historyError = "无法加载任务历史：${it.message}" }) {
            try {
                loadHistory()
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                historyError = if (err is NotConfiguredException) err.message else "无法加载任务历史：${err.message}"
                throw err
            } finally {
                historyBusy = false
            }
        }
    }

    /** Foreground/return refresh: same failure marker, without a duplicated global banner. */
    private fun refreshHistoryQuietly() {
        if (historyBusy) return
        historyBusy = true
        viewModelScope.launch {
            try {
                loadHistory()
                historyError = null
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                historyError = if (err is NotConfiguredException) err.message else "无法加载任务历史：${err.message}"
            } finally {
                historyBusy = false
            }
        }
    }

    fun updateHistoryLimit(limit: Int) {
        if (limit == historyLimit) return
        historyLimit = limit
        refreshHistory()
    }

    private suspend fun loadHistory() {
        val page = api.history(conn(), historyLimit)
        history = page.first
        historyTotal = page.second
    }

    /** The full history document for the share sheet; throws on transport errors. */
    suspend fun historyExport(format: String = "markdown"): String = api.exportHistory(conn(), format)

    /**
     * Set by a typed `/export json` so the history page runs the share sheet it already
     * owns; the ViewModel has no Android intent business.
     */
    var exportRequested by mutableStateOf<String?>(null)
        internal set

    fun requestExport(format: String) {
        exportRequested = format
        navigate(Screen.History)
    }

    fun clearExportRequest() {
        exportRequested = null
    }

    /**
     * A destructive maintenance action typed as `/restart`, `/update` or
     * `/service opencode stop`; the ops page keeps the confirmation dialog so a
     * typed word can never run it without a tap, exactly like Telegram's confirm card.
     */
    var opsConfirmRequested by mutableStateOf<Pair<String, String>?>(null)
        internal set

    fun requestOpsConfirm(path: String, label: String) {
        opsConfirmRequested = path to label
        navigate(Screen.Ops)
    }

    fun clearOpsConfirmRequest() {
        opsConfirmRequested = null
    }

    /**
     * `/agents install codex` typed in the chat box. The engine page owns the confirmation
     * dialog, so a word the user typed never installs, updates or removes a CLI by itself —
     * Telegram sends a confirm card for these too, and the server re-checks every guard.
     */
    var agentConfirmRequested by mutableStateOf<Pair<String, String>?>(null)
        internal set

    fun requestAgentConfirm(engine: String, action: String) {
        agentConfirmRequested = engine to action
        navigate(Screen.Agents)
    }

    fun clearAgentConfirmRequest() {
        agentConfirmRequested = null
    }

    /**
     * `/cc provider current` typed in the chat box. The console resolves it against the
     * word pairs the server sends (`GET /cc/views` and `GET /cc/exec`), so a destructive
     * one still goes through that page's confirmation dialog rather than running on text.
     */
    var ccRunRequested by mutableStateOf<String?>(null)
        internal set

    fun requestCcWords(arg: String) {
        ccRunRequested = arg
        navigate(Screen.Cc)
    }

    fun clearCcRunRequest() {
        ccRunRequested = null
    }

    fun clearHistory() {
        guarded("清空历史") {
            val cleared = api.clearHistory(conn())
            history = emptyList()
            historyTotal = 0
            toast = if (cleared > 0) "已清空 $cleared 条历史" else "没有可清空的历史"
        }
    }

    fun refreshHelp() {
        if (helpBusy) return
        helpBusy = true
        guarded("加载帮助", onError = { helpError = "无法加载帮助：${it.message}" }) {
            helpError = null
            try {
                loadHelp()
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                helpError = "无法加载帮助：${err.message}"
            }
            helpBusy = false
        }
    }

    /** The help copy and the command list come from one endpoint, so they never drift apart. */
    internal suspend fun loadHelp() {
        val view = api.help(conn())
        helpView = view
        botCommands = view.commands
        botAliases = view.aliases
    }

    fun selectHelpSection(id: String) {
        helpSection = id
        if (helpView == null) refreshHelp()
    }

    fun refreshDir() {
        guarded("加载工作目录", onError = { sessionError = "无法加载工作目录：${it.message}" }) {
            sessionError = null
            dirInfo = api.dir(conn())
        }
    }

    /** Opens the picker on the session's own directory, or wherever the caller names. */
    fun openDirBrowser(path: String? = null) {
        dirBrowseError = null
        loadDir(path ?: dirInfo?.workDir ?: "")
    }

    fun closeDirBrowser() {
        dirBrowse = null
        dirBrowseError = null
    }

    /** Read-only walk of the server's tree; nothing here touches the session. */
    fun loadDir(path: String) {
        if (dirBrowseBusy) return
        dirBrowseBusy = true
        viewModelScope.launch {
            try {
                dirBrowse = api.dirBrowse(conn(), path)
                dirBrowseError = null
            } catch (err: Exception) {
                dirBrowseError =
                    if (err is NotConfiguredException) err.message else "读取目录失败：${err.message}"
            } finally {
                dirBrowseBusy = false
            }
        }
    }

    /** Hands the browsed path to the same call the typed dialog uses, so both agree. */
    fun chooseDir(path: String) {
        closeDirBrowser()
        setWorkDir(path)
    }

    /** Returns false for an empty draft; [onResult] reports the server outcome. */
    fun setWorkDir(path: String, onResult: (Boolean) -> Unit = {}): Boolean {
        if (path.isBlank()) {
            sessionActionError = "填写服务器上的目录路径，例如 /data/workspace/project"
            sessionDraftRejected = true
            onResult(false)
            return false
        }
        sessionActionError = null
        sessionDraftRejected = false
        viewModelScope.launch {
            try {
                dirInfo = api.setDir(conn(), path)
                session = api.session(conn())
                toast = "工作目录已更新"
                onResult(true)
            } catch (err: Exception) {
                sessionActionError = "切换工作目录失败：${err.message}"
                sessionDraftRejected = true
                if (screen == Screen.Chat) connectionError = sessionActionError
                onResult(false)
            }
        }
        return true
    }

    fun resetWorkDir() {
        sessionActionError = null
        viewModelScope.launch {
            try {
                dirInfo = api.resetDir(conn())
                session = api.session(conn())
                toast = "已恢复默认工作目录"
            } catch (err: Exception) {
                sessionActionError = "恢复默认目录失败：${err.message}"
                if (screen == Screen.Chat) connectionError = sessionActionError
            }
        }
    }

    fun refreshTimezone() {
        guarded("加载时区", onError = { sessionError = "无法加载时区：${it.message}" }) {
            sessionError = null
            timezone = api.timezone(conn())
        }
    }

    /** Returns false for an empty draft; [onResult] reports the server outcome. */
    fun changeTimezone(zone: String, onResult: (Boolean) -> Unit = {}): Boolean {
        if (zone.isBlank()) {
            sessionActionError = "填写 IANA 时区名，例如 Asia/Shanghai"
            sessionDraftRejected = true
            onResult(false)
            return false
        }
        sessionActionError = null
        sessionDraftRejected = false
        viewModelScope.launch {
            try {
                val message = api.setTimezone(conn(), zone)
                timezone = api.timezone(conn())
                session = api.session(conn())
                toast = message
                onResult(true)
            } catch (err: Exception) {
                sessionActionError = "切换时区失败：${err.message}"
                sessionDraftRejected = true
                if (screen == Screen.Chat) connectionError = sessionActionError
                onResult(false)
            }
        }
        return true
    }

    fun refreshQueue() {
        guarded("加载队列", onError = { queueError = "无法加载任务队列：${it.message}" }) {
            try {
                val nextQueue = api.queue(conn())
                val nextRecent = api.tasks(conn()).filterNot { it.isRunning }
                queue = nextQueue
                recentTasks = nextRecent
                queueError = null
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                queueError = if (err is NotConfiguredException) err.message else "无法加载任务队列：${err.message}"
                throw err
            }
        }
    }

    /** Auto-refresh for the queue screen: a flaky link must not paint an error banner. */
    fun pollQueue() {
        viewModelScope.launch {
            try {
                val records = api.tasks(conn())
                val nextQueue = api.queue(conn())
                queue = nextQueue
                recentTasks = records.filterNot { it.isRunning }
                // A successful poll proves the read works again. Keep a prior failure visible
                // only until this point; the initial read sets it, later polls must not erase it
                // before the corresponding data actually arrives.
                queueError = null
            } catch (err: Exception) {
                if (queue.isEmpty() && recentTasks.isEmpty()) {
                    queueError = if (err is NotConfiguredException) err.message else "无法加载任务队列：${err.message}"
                }
            }
        }
    }

    fun toggleDryRun() {
        dryRunNext = !dryRunNext
        toast = if (dryRunNext) "下一条消息将只读演练，仅 OpenCode 支持" else "已关闭只读演练"
    }

    fun pauseCurrent() {
        val id = messages.lastOrNull {
            it.taskId != null && (it.status == "queued" || it.status == "running")
        }?.taskId
        if (id == null) {
            toast = "当前没有正在执行的任务"
            return
        }
        pauseTask(id)
    }

    fun pauseTask(id: String) {
        guarded("暂停任务", onError = { connectionError = "暂停失败：${it.message}" }) {
            try {
                val task = api.pauseTask(conn(), id)
                applyTaskSnapshot(id, task)
                toast = "已保存检查点"
            } catch (err: ApiException) {
                if (err.code != 409) throw err
                toast = "任务已经结束"
            }
        }
    }

    fun resumeTask(id: String) {
        guarded("继续任务", onError = { connectionError = "继续失败：${it.message}" }) {
            val task = api.resumeTask(conn(), id)
            updateMessage(id) { it.copy(status = task.status, text = "", progress = task.progress, partial = task.partial) }
            persistMessages()
            pollTask(id)
            toast = "已从检查点继续"
        }
    }

    fun resumeLastPaused() {
        val id = messages.lastOrNull { it.taskId != null && it.status == "paused" }?.taskId
        if (id == null) {
            toast = "没有已暂停的任务"
            return
        }
        resumeTask(id)
    }

    fun setFrozen(active: Boolean, reason: String? = null) {
        guarded("切换全局冻结", onError = { connectionError = "冻结操作失败：${it.message}" }) {
            freezeState = api.setFreeze(conn(), active, reason)
            toast = if (freezeState.active) "已全局冻结" else "已解除全局冻结"
            refreshQueue()
        }
    }

    fun refreshFreeze() {
        guarded("加载冻结状态", onError = { connectionError = "无法读取冻结状态：${it.message}" }) {
            freezeState = api.freezeStatus(conn())
        }
    }

    private fun refreshFreezeQuietly() = silent {
        freezeState = api.freezeStatus(conn())
    }

    fun stopTask(id: String) {
        guarded("停止任务", onError = { queueActionError = "停止任务失败：${it.message}" }) {
            try {
                api.stopTask(conn(), id)
                queueActionError = null
                toast = "已请求停止"
            } catch (err: ApiException) {
                // The queue list is refreshed asynchronously, so a row can have settled between
                // being drawn and being tapped. That is not an error worth an error banner.
                if (err.code != 409) throw err
                toast = "这条任务已经结束了"
            }
            refreshQueue()
        }
    }

    /** Re-runs one failed or stopped assistant message; the server replays the original prompt. */
    fun retryTask(taskId: String) {
        if (messages.none { it.taskId == taskId }) return
        if (!retrying.add(taskId)) return
        viewModelScope.launch {
            try {
                // the stored task carries attachments and the one-off model pin, which a
                // client-side text copy would silently drop
                val task = api.retryTask(conn(), taskId)
                // The list can change while the request is in flight (新建会话 empties it),
                // so the bubble is located again by task id instead of a captured index.
                val position = messages.indexOfFirst { it.taskId == taskId }
                val replacement = ChatMessage(ChatMessage.Role.ASSISTANT, "", taskId = task.id, status = task.status)
                messages = if (position < 0) {
                    messages + replacement
                } else {
                    messages.toMutableList().also { list -> list[position] = replacement }
                }
                persistMessages()
                pollTask(task.id)
                toast = "已重新提交任务"
            } catch (err: ApiException) {
                // The server prunes old tasks; then only the local history can help,
                // at the cost of attachments and the model pin
                if (err.code != 404) {
                    connectionError = "重试失败：${err.message}"
                } else {
                    val position = messages.indexOfFirst { it.taskId == taskId }
                    if (position < 0) connectionError = "重试失败：这条消息已不在聊天里"
                    else resendFromHistory(position)
                }
            } catch (err: Exception) {
                connectionError = "重试失败：${err.message}"
            } finally {
                retrying.remove(taskId)
            }
        }
    }

    /**
     * Re-runs a record from the task list. No local bubble points at it, so the server's replay
     * (prompt, attachments and model pin included) comes back as a new one.
     */
    fun retryRecord(taskId: String) {
        if (!retrying.add(taskId)) return
        viewModelScope.launch {
            try {
                val task = api.retryTask(conn(), taskId)
                messages = messages + ChatMessage(
                    ChatMessage.Role.ASSISTANT,
                    "",
                    taskId = task.id,
                    status = task.status,
                )
                persistMessages()
                pollTask(task.id)
                refreshQueue()
                toast = "已重新提交任务，结果可在聊天中查看"
            } catch (err: Exception) {
                queueActionError = "重试失败：${err.message}"
            } finally {
                retrying.remove(taskId)
            }
        }
    }

    /** Text-only resend of the prompt preceding message [index]. */
    private fun resendFromHistory(index: Int) {
        val prompt = messages.subList(0, index).lastOrNull { it.role == ChatMessage.Role.USER }?.text
        if (prompt.isNullOrBlank()) {
            toast = "没有可重试的任务"
            return
        }
        if (!send(prompt)) toast = "任务执行中，请先等待或停止当前任务"
    }

    /** The button's intent: always drop this session's own model pick. */
    fun resetModel() {
        guarded("清除模型选择") {
            val message = api.setModel(conn(), "default", reset = true)
            session = api.session(conn())
            toast = message
        }
    }

    /**
     * Sends a typed `/model <word>` untouched: the server owns Telegram's rule, so a word
     * naming a real model switches to it and any other reset word restores the default.
     */
    fun applyModelWord(word: String) {
        val raw = word.trim()
        if (raw.isEmpty()) return
        guarded("切换模型") {
            val message = api.setModel(conn(), raw)
            session = api.session(conn())
            toast = message
        }
    }

    /** Newest notice already inserted; persisted so a restart does not repeat the list. */
    private var noticesCursor: Long
        get() = appContext.getSharedPreferences("agentbot", android.content.Context.MODE_PRIVATE)
            .getLong("notices.cursor", 0L)
        set(value) {
            appContext.getSharedPreferences("agentbot", android.content.Context.MODE_PRIVATE)
                .edit().putLong("notices.cursor", value).apply()
        }

    private var noticesPolledAt = 0L
    private var noticesFailures = 0

    /**
     * Pulls the notices a chat-less deployment left for us. Throttled because [navigate] runs on
     * every screen change, and one open mailbox check per minute is plenty.
     */
    fun pollNotices() {
        val now = System.currentTimeMillis()
        if (now - noticesPolledAt < 60_000) return
        noticesPolledAt = now
        refreshFreezeQuietly()
        viewModelScope.launch {
            try {
                val cursor = noticesCursor
                val list = api.notices(conn(), cursor.takeIf { it > 0 })
                if (list.isEmpty()) return@launch
                // A first run shows the newest few and accounts for the rest, so nothing is
                // dropped silently and the chat does not open with a wall of old bubbles.
                val shown = if (cursor == 0L && list.size > FIRST_NOTICE_LIMIT) {
                    list.takeLast(FIRST_NOTICE_LIMIT)
                } else {
                    list
                }
                val skipped = list.size - shown.size
                noticesFailures = 0
                messages = messages + buildList {
                    if (skipped > 0) {
                        add(
                            ChatMessage(
                                ChatMessage.Role.ASSISTANT,
                                "📬 另有 $skipped 条更早的提醒未展开",
                                at = shown.first().at - 1,
                                localId = "notice-skip-${shown.first().id.ifBlank { shown.first().at.toString() }}",
                            ),
                        )
                    }
                    shown.forEachIndexed { idx, notice ->
                        add(
                            ChatMessage(
                                ChatMessage.Role.ASSISTANT,
                                notice.text,
                                at = notice.at,
                                localId = "notice-$idx-${notice.id.ifBlank { notice.at.toString() }}",
                            ),
                        )
                    }
                }
                persistMessages()
                noticesCursor = list.maxOf { it.at }
            } catch (err: Exception) {
                // Stay quiet on a blip, but say something once it is clearly not a blip:
                // otherwise "the reminder never arrived" has no visible cause.
                noticesFailures++
                if (noticesFailures >= 3) {
                    noticesFailures = 0
                    toast = "无法获取提醒：${err.message}"
                }
            }
        }
    }

    fun newChat() {
        // Queued messages belong to this conversation; a new one would send them into the wrong context
        if (outbox.isNotEmpty()) {
            toast = "还有 ${outbox.size} 条离线消息等待发送，发出后再开启新会话"
            return
        }
        // The server refuses a reset while a task runs (409, like Telegram's button); checking
        // here avoids a pointless request and gives the user the same actionable message.
        if (hasLiveTask) {
            toast = "任务执行中，请先停止当前任务再开启新会话"
            return
        }
        guarded("新会话") {
            val transcript = messages
            val archivedId = api.newSession(conn(), sessionTitle(transcript))
            // The server parked the old session under this id; the bubbles go with it, so 历史会话
            // can bring both back together
            if (archivedId != null) {
                withContext(Dispatchers.IO) { LocalStore.archiveTranscript(appContext, archivedId, transcript) }
            }
            session = api.session(conn())
            // Only clear the local transcript after the server accepted the reset. Clearing first
            // left the user staring at an empty chat when the request failed, while the server still
            // held the old context.
            messages = emptyList()
            mediaImages = emptyMap()
            mediaErrors = emptySet()
            mediaErrorDetails = emptyMap()
            // Trailing history writes are the only writer of the stored chat, so the reset goes
            // through them too: calling clearMessages here could be overtaken by an in-flight
            // snapshot and bring the old bubbles back on the next launch.
            persistMessages()
            toast = if (archivedId != null) "已开启新会话，原会话可在「历史会话」切回" else "已开启新会话"
        }
    }

    /** The first thing the user asked: what a list of past sessions is recognised by. */
    private fun sessionTitle(transcript: List<ChatMessage>): String? =
        transcript.firstOrNull { it.role == ChatMessage.Role.USER && it.text.isNotBlank() }
            ?.text?.lineSequence()?.firstOrNull { it.isNotBlank() }?.trim()?.take(60)

    fun hasArchivedTranscript(id: String): Boolean = LocalStore.hasTranscript(appContext, id)

    /** `/undo`: the server restores the files the last CLI task changed, when it safely can. */
    // ---- 安全输入 ----

    /** `taskId/NAME` of the cards being submitted, so one tap cannot send a value twice. */
    var secretBusy by mutableStateOf<Set<String>>(emptySet())
        internal set

    /** Plain http:// without active message encryption: the value would cross the network readable. */
    val secretTransportExposed: Boolean
        get() = settings.baseUrl.trim().startsWith("http://", ignoreCase = true) &&
            (settings.encKey.isBlank() || api.isEncryptionRefused(settings.encKey) || health?.encryption == false)

    /**
     * Sends one value straight to the server's vault. It is never kept here: the card clears its
     * field through [onSent], and only the request's provided flag is stored with the bubble.
     * Once the last one is in, the server queues the Agent's continuation and it is followed
     * like any other task.
     */
    fun provideSecret(taskId: String, name: String, value: String, onSent: () -> Unit) {
        val busyKey = "$taskId/$name"
        if (value.isEmpty() || busyKey in secretBusy) return
        secretBusy = secretBusy + busyKey
        viewModelScope.launch {
            try {
                val result = api.provideSecret(conn(), taskId, name, value)
                onSent()
                val names = messages.firstOrNull { it.taskId == taskId }?.secretRequests?.map { it.name }.orEmpty()
                updateMessage(taskId) { message ->
                    message.copy(secretRequests = message.secretRequests.map { if (it.name == name) it.copy(provided = true) else it })
                }
                val next = result.task
                if (next != null) {
                    messages = messages +
                        ChatMessage(ChatMessage.Role.USER, "🔐 已通过安全输入提供：${names.ifEmpty { listOf(name) }.joinToString("、")}") +
                        ChatMessage(ChatMessage.Role.ASSISTANT, "", taskId = next.id, status = next.status)
                    persistMessages()
                    pollTask(next.id)
                } else {
                    toast = "已安全保存 $name，还需要：${result.remaining.joinToString("、")}"
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                connectionError = "提交密钥失败：${err.message}"
            } finally {
                secretBusy = secretBusy - busyKey
            }
        }
    }

    /** 忽略: the card goes away here; the Agent simply does not get the value. */
    fun dismissSecret(taskId: String, name: String) {
        updateMessage(taskId) { message -> message.copy(secretRequests = message.secretRequests.filterNot { it.name == name }) }
    }

    fun showSecrets() {
        guarded("查看密钥") {
            val saved = api.listSecrets(conn())
            toast = if (saved.isEmpty()) {
                "本会话没有通过安全输入保存的密钥"
            } else {
                "已保存（值不显示，24 小时后清除）：" + saved.joinToString("、") { it.name } + "。发送 /secrets clear 清除"
            }
        }
    }

    fun clearSecrets() {
        guarded("清除密钥") {
            val cleared = api.clearSecrets(conn())
            toast = if (cleared > 0) "已清除 $cleared 个保存的密钥" else "本会话没有保存密钥"
        }
    }

    var workspaceDiff by mutableStateOf<WorkspaceDiff?>(null)
        internal set

    var workspaceBusy by mutableStateOf(false)
        internal set

    var workspaceError by mutableStateOf<String?>(null)
        internal set

    fun clearWorkspaceError() {
        workspaceError = null
    }

    fun refreshWorkspace() {
        if (workspaceBusy) return
        workspaceBusy = true
        workspaceError = null
        viewModelScope.launch {
            try {
                workspaceDiff = api.workspaceDiff(conn())
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                workspaceError = if (err is NotConfiguredException) err.message else "读取代码改动失败：${err.message}"
            } finally {
                workspaceBusy = false
            }
        }
    }

    fun undoChanges() {
        if (hasLiveTask) {
            toast = "任务执行中，请先停止当前任务再撤销"
            return
        }
        guarded("撤销改动") {
            toast = api.undoChanges(conn())
            if (screen == Screen.Workspace) refreshWorkspace()
        }
    }

    fun commitChanges(message: String) {
        if (hasLiveTask) {
            toast = "任务执行中，请先停止当前任务再提交"
            return
        }
        val text = message.trim()
        if (text.isEmpty()) {
            toast = "提交说明不能为空"
            return
        }
        guarded("提交改动") {
            val res = api.commitChanges(conn(), text)
            toast = res.message
            if (screen == Screen.Workspace) refreshWorkspace()
        }
    }

    fun refreshArchivedSessions() {
        if (archivedLoading) return
        archivedLoading = true
        archivedError = null
        viewModelScope.launch {
            try {
                val loaded = api.archivedSessions(conn())
                archivedSessions = loaded
                // A search typed before the list arrived ran over no entries: run it again
                if (archivedQuery.isNotBlank()) updateArchivedQuery(archivedQuery)
                // The server keeps 20; transcripts of the ones it evicted can never be resumed
                withContext(Dispatchers.IO) { LocalStore.pruneTranscripts(appContext, loaded.map { it.id }.toSet()) }
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                archivedError = if (err is NotConfiguredException) err.message else "无法加载历史会话：${err.message}"
            } finally {
                archivedLoading = false
            }
        }
    }

    /**
     * Switches back to a parked session: the server restores its engine, model and context, and
     * the current one is parked in its place, so nothing is lost either way.
     */
    fun resumeArchivedSession(id: String) {
        if (outbox.isNotEmpty()) {
            archivedError = "还有 ${outbox.size} 条离线消息等待发送，发出后再切换会话"
            return
        }
        if (hasLiveTask) {
            archivedError = "任务执行中，请先停止当前任务再切换会话"
            return
        }
        if (archivedBusyId != null) return
        archivedBusyId = id
        archivedError = null
        viewModelScope.launch {
            try {
                val current = messages
                val result = api.resumeSession(conn(), id)
                // Nothing to do when it was already the open conversation
                if (result.archived == null && archivedSessions.firstOrNull { it.id == id }?.current == true) {
                    toast = result.message ?: "这就是当前会话"
                    navigate(Screen.Chat)
                    return@launch
                }
                val restored = withContext(Dispatchers.IO) {
                    // The conversation being left keeps its bubbles under its own entry
                    result.archived?.let { LocalStore.archiveTranscript(appContext, it.id, current) }
                    LocalStore.takeTranscript(appContext, id)
                }
                session = result.session
                messages = restored
                mediaImages = emptyMap()
                mediaErrors = emptySet()
                mediaErrorDetails = emptyMap()
                persistMessages()
                toast = result.message ?: "已切回历史会话"
                navigate(Screen.Chat)
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                archivedError = if (err is NotConfiguredException) err.message else "切换会话失败：${err.message}"
            } finally {
                archivedBusyId = null
            }
        }
    }

    fun deleteArchivedSession(id: String) {
        if (archivedBusyId != null) return
        archivedBusyId = id
        archivedError = null
        viewModelScope.launch {
            try {
                api.deleteArchivedSession(conn(), id)
                withContext(Dispatchers.IO) { LocalStore.dropTranscript(appContext, id) }
                archivedSessions = archivedSessions.filter { it.id != id }
                toast = "已删除历史会话"
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                archivedError = if (err is NotConfiguredException) err.message else "删除历史会话失败：${err.message}"
            } finally {
                archivedBusyId = null
            }
        }
    }

    /**
     * Runs a typed `/command [args]` line the way Telegram's router does, so arguments
     * no longer turn a command into an AI prompt. Returns false when the word is not one
     * the bot lists — then the text is a prompt (or a user shortcut for the server to expand).
     */
    fun runSlash(raw: String): Boolean {
        val line = raw.trim()
        if (!line.startsWith("/")) return false
        val parts = line.split(SLASH_SPACES)
        val word = parts.first().removePrefix("/").substringBefore("@").lowercase()
        if (word.isEmpty()) return false
        val arg = parts.drop(1).joinToString(" ").trim()
        if (word in ONE_OFF_WORDS) return applyOneOffSlashCommand(this, word, arg)
        val name = botAliases[word] ?: word
        // An outdated server may not send the list yet, so the App's own table counts as known too
        if (!(name in SLASH_COMMANDS || botCommands.any { it.command == name })) return false
        applySlashCommand(this, name, arg)
        return true
    }

    /** Asks the chat screen to open the one-off engine/model picker (a bare `/engine` or `/model!`). */
    var pinPickerRequested by mutableStateOf(false)
        internal set

    fun requestPinPicker() {
        pinPickerRequested = true
    }

    fun clearPinPickerRequest() {
        pinPickerRequested = false
    }

    /** Queues a prompt; returns false when it was rejected (busy or empty). */
    fun send(text: String, dryRun: Boolean = false): Boolean {
        val raw = text.trim()
        // A bot command typed with arguments is executed, not sent to the AI, exactly
        // as Telegram's router does. Unknown words fall through as prompts.
        if (raw.startsWith("/") && runSlash(raw)) return true
        if (busy) return false
        val attachments = pendingAttachments
        val useDryRun = dryRun || dryRunNext
        // A model pin without an engine pin still belongs to the session engine. Passing the
        // engine explicitly prevents the server from interpreting an unpinned model (which may
        // be a CLI-only id) as an OpenCode model.
        val engine = oneOffEngine ?: oneOffModel?.let { session?.engine }
        val model = oneOffModel
        if (raw.isEmpty() && attachments.isEmpty()) return false
        // A quote needs a question to go with it; on its own it stays pinned to the composer
        val quote = quotedReply?.takeIf { raw.isNotEmpty() }
        val prompt = if (quote != null) withQuote(quote, raw) else raw
        if (useDryRun && outbox.isNotEmpty()) {
            toast = "只读演练需要联网；请先等离线消息发送完成"
            return false
        }
        // While messages wait offline, a new one joins the end of the line so the order holds
        if (outbox.isNotEmpty()) {
            if (attachments.isNotEmpty()) {
                toast = "还有离线消息等待发送，附件请等它们发出后再发"
                return false
            }
            enqueueOffline(prompt, engine, model)
            return true
        }
        // busy 在 launch 外置位:协程要等调度才跑,窗口内快速连发会双双通过检查
        busy = true
        viewModelScope.launch {
            try {
                // `/name` shortcuts expand server-side with the bot's 3-hop rule, so submit as typed.
                val task = api.submitTask(conn(), prompt, attachments, engine, model, if (useDryRun) "dry-run" else "run")
                // Cleared only once the server took it: a failed send keeps both text and quote
                if (quote != null) quotedReply = null
                if (useDryRun) dryRunNext = false
                oneOffEngine = null
                oneOffModel = null
                oneOffChoices = ModelChoices()
                // Only the files this request actually carried. Clearing the strip instead would
                // silently drop an attachment the user picked while a large upload was in flight.
                pendingAttachments = pendingAttachments.filterNot { staged -> attachments.any { it === staged } }
                attachments.forEach { LocalStore.discard(it) }
                val sentAt = System.currentTimeMillis()
                val sent = attachments.map { SentAttachment(it.name, it.mime, it.sizeBytes) }
                messages = messages + ChatMessage(ChatMessage.Role.USER, prompt, at = sentAt, attachments = sent) +
                    ChatMessage(ChatMessage.Role.ASSISTANT, "", taskId = task.id, status = task.status, dryRun = task.isDryRun, at = sentAt)
                persistMessages()
                pollTask(task.id)
            } catch (err: CancellationException) {
                throw err
            } catch (err: IOException) {
                // The bot could not be reached at all, so it never saw this message: keep it on the
                // phone and send it when the connection is back. A failure after the request may
                // have arrived (a timeout) is not queued, because a resend could run it twice.
                if (!useDryRun && attachments.isEmpty() && neverReachedServer(err)) {
                    enqueueOffline(prompt, engine, model)
                    toast = "暂时连不上服务器，消息已暂存，恢复后自动发送"
                } else {
                    connectionError = "发送失败：${err.message}"
                    if (draft.isBlank()) updateDraft(raw)
                    oneOffEngine = engine
                    oneOffModel = model
                }
            } catch (err: Exception) {
                connectionError = "发送失败：${err.message}"
                // Give the text back so a dropped connection never eats the prompt.
                if (draft.isBlank()) updateDraft(raw)
                // ...and keep the one-off pins so a plain retry repeats the same request.
                oneOffEngine = engine
                oneOffModel = model
            } finally {
                busy = false
            }
        }
        return true
    }

    // ---- offline outbox ----

    /** Connection refused, unknown host, no route: the request never left the phone. */
    private fun neverReachedServer(err: Throwable): Boolean {
        var cause: Throwable? = err
        while (cause != null) {
            if (cause is java.net.ConnectException || cause is java.net.UnknownHostException || cause is java.net.NoRouteToHostException) {
                return true
            }
            cause = cause.cause
        }
        return false
    }

    private fun enqueueOffline(prompt: String, engine: String?, model: String?) {
        val entry = OutboxEntry(id = java.util.UUID.randomUUID().toString(), prompt = prompt, engine = engine, model = model, at = System.currentTimeMillis())
        outbox = outbox + entry
        LocalStore.saveOutbox(appContext, outbox)
        messages = messages + ChatMessage(ChatMessage.Role.USER, prompt, at = entry.at, outboxId = entry.id)
        persistMessages()
        // The quote and the one-off pins went into the queued message
        quotedReply = null
        oneOffEngine = null
        oneOffModel = null
        oneOffChoices = ModelChoices()
        startOutbox()
    }

    /** Puts every queued message back into the composer and forgets the queue. */
    fun cancelOutbox() {
        if (outbox.isEmpty()) return
        val texts = outbox.map { it.prompt }
        val ids = outbox.map { it.id }.toSet()
        outbox = emptyList()
        LocalStore.saveOutbox(appContext, outbox)
        messages = messages.filterNot { it.outboxId in ids }
        persistMessages()
        updateDraft(listOf(draft, *texts.toTypedArray()).filter { it.isNotBlank() }.joinToString("\n\n"))
        toast = "已取消待发送消息，内容放回了输入框"
    }

    private fun startOutbox() {
        if (outbox.isEmpty() || outboxJob?.isActive == true || settings.connection() == null) return
        outboxJob = viewModelScope.launch {
            var failures = 0
            while (outbox.isNotEmpty()) {
                val entry = outbox.first()
                val retry = try {
                    val task = api.submitTask(conn(), entry.prompt, emptyList(), entry.engine, entry.model)
                    sentFromOutbox(entry, task.id, task.status)
                    failures = 0
                    false
                } catch (err: CancellationException) {
                    throw err
                } catch (err: IOException) {
                    if (neverReachedServer(err)) {
                        true
                    } else {
                        // It may have arrived: do not risk a second Agent run, let the user decide
                        dropFromOutbox(entry, "离线消息发送结果不确定（${err.message}），已放回输入框，请确认后再发")
                        false
                    }
                } catch (err: ApiException) {
                    // Busy (409), restarting behind a proxy (5xx), rate-limited or re-pairing: try again later
                    if (err.code == 409 || err.code == 401 || err.code == 408 || err.code == 429 || err.code >= 500) {
                        true
                    } else {
                        dropFromOutbox(entry, "离线消息发送失败：${err.message}，已放回输入框")
                        false
                    }
                } catch (err: NotConfiguredException) {
                    // Kept for when the connection is set up again
                    return@launch
                }
                if (retry) {
                    failures++
                    // Woken early by a network change or the App coming back to the foreground
                    withTimeoutOrNull(minOf(5_000L shl minOf(failures, 4), 60_000L)) { outboxWake.receive() }
                }
            }
        }
    }

    /** The queued bubble becomes a sent one, with its answer right below it. */
    private fun sentFromOutbox(entry: OutboxEntry, taskId: String, status: String) {
        outbox = outbox.filterNot { it.id == entry.id }
        LocalStore.saveOutbox(appContext, outbox)
        val reply = ChatMessage(ChatMessage.Role.ASSISTANT, "", taskId = taskId, status = status)
        val index = messages.indexOfFirst { it.outboxId == entry.id }
        messages = if (index < 0) {
            messages + ChatMessage(ChatMessage.Role.USER, entry.prompt, at = entry.at) + reply
        } else {
            messages.toMutableList().also { list ->
                list[index] = list[index].copy(outboxId = null)
                list.add(index + 1, reply)
            }
        }
        persistMessages()
        pollTask(taskId)
    }

    private fun dropFromOutbox(entry: OutboxEntry, reason: String) {
        outbox = outbox.filterNot { it.id == entry.id }
        LocalStore.saveOutbox(appContext, outbox)
        messages = messages.filterNot { it.outboxId == entry.id }
        persistMessages()
        if (draft.isBlank()) updateDraft(entry.prompt)
        connectionError = reason
    }

    /**
     * Re-runs the last task whatever its outcome, which is Telegram's `/retry`: a good answer
     * is replayable just as easily as a broken one. Picking the task id means the server
     * resubmits the original prompt with its attachments and model pin, so unlike a local
     * text resend the retry is never silently degraded.
     */
    fun retryLastTask() {
        val last = messages.lastOrNull { it.role == ChatMessage.Role.ASSISTANT && it.taskId != null }
        if (last?.taskId != null) {
            if (last.status == "queued" || last.status == "running") {
                toast = "上一条任务还在执行，请先停止或等待"
                return
            }
            retryTask(last.taskId)
            return
        }
        // Only a task the server no longer remembers has to be rebuilt from local history
        val lastUser = messages.lastOrNull { it.role == ChatMessage.Role.USER }
        if (lastUser == null || lastUser.text.isBlank()) {
            toast = "没有可重试的任务"
            return
        }
        if (!send(lastUser.text)) toast = "任务执行中，请先等待或停止当前任务"
    }

    /**
     * The error banner's 重试. The banner is global, so most of what reaches it has nothing to do
     * with the last task: an attachment that could not be read, a screen that failed to load, a
     * send that never left the phone. Replaying the newest task for those started a second, fully
     * billed Agent run whose answer the user had not asked for, so the retry is limited to the one
     * case where the last task really is the thing that broke.
     */
    fun retryFromBanner() {
        val last = messages.lastOrNull { it.role == ChatMessage.Role.ASSISTANT && it.taskId != null }
        connectionError = null
        if (last?.status == "failed" || last?.status == "cancelled") retryLastTask()
    }

    fun stop() {
        guarded("停止") {
            // Say what actually happened. Reporting success when the queue was empty — or when a
            // non-interruptible /cc job holds it — left the user believing the cloud agent had
            // stopped, with the task still running and burning tokens.
            val stopped = api.stopTasks(conn())
            if (screen == Screen.Queue) refreshQueue()
            toast = if (stopped.isEmpty()) "当前没有正在执行或排队中的任务可停止" else "已请求停止 ${stopped.size} 条任务"
        }
    }

    /**
     * A Wi-Fi/cellular handover kills every open socket. Without this the stream waited out its
     * read timeout and the poll loop its backoff (up to 15s) before noticing the network was back.
     * When a network becomes available, live tasks reattach immediately and the status refreshes.
     */
    private fun watchNetwork() {
        val manager = appContext.getSystemService(android.net.ConnectivityManager::class.java) ?: return
        val callback = object : android.net.ConnectivityManager.NetworkCallback() {
            // Both fields are only touched on ConnectivityManager's callback thread
            private var current: android.net.Network? = null
            private var dropped = false

            override fun onAvailable(network: android.net.Network) {
                // registerDefaultNetworkCallback reports the network already in use right away.
                // Treating that as "the network came back" cancelled and restarted every live
                // stream on each launch, just after init had opened them, and ran a second health
                // check on top of refreshSession. Only a real change or a recovery after a loss counts.
                val changed = (current != null && current != network) || dropped
                current = network
                dropped = false
                if (changed) viewModelScope.launch(Dispatchers.Main) { onNetworkBack() }
            }

            override fun onLost(network: android.net.Network) {
                if (network == current) {
                    current = null
                    dropped = true
                }
            }
        }
        runCatching { manager.registerDefaultNetworkCallback(callback) }
            .onSuccess { networkCallback = callback }
    }

    private fun onNetworkBack() {
        if (settings.connection() == null) return
        refreshConnectionQuietly()
        outboxWake.trySend(Unit)
        // Restart the watchers of tasks still running: their sockets died with the old network
        val live = messages.mapNotNull { m -> m.taskId?.takeIf { m.status == "queued" || m.status == "running" } }
        for (id in live) {
            polls.remove(id)?.cancel()
            pollTask(id)
        }
    }

    override fun onCleared() {
        networkCallback?.let { callback ->
            runCatching {
                appContext.getSystemService(android.net.ConnectivityManager::class.java)?.unregisterNetworkCallback(callback)
            }
        }
        networkCallback = null
        super.onCleared()
    }

    private fun pollTask(id: String) {
        if (polls.containsKey(id)) return
        // Started lazily: under Main.immediate the body could otherwise reach `self` before it exists
        lateinit var self: Job
        self = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                // Preferred path: the SSE stream pushes every progress line and the terminal
                // snapshot with no polling delay. A dropped stream used to end streaming for the
                // rest of the task, leaving a 1.5s poll for minutes; it is now reopened a few times
                // (a handover usually heals in seconds) before polling takes over for good.
                var settled = false
                for (attempt in 0 until STREAM_RECONNECTS) {
                    try {
                        api.streamTask(conn(), id) { task ->
                            withContext(Dispatchers.Main) {
                                applyTaskSnapshot(id, task)
                                if (!task.isRunning) settled = true
                            }
                        }
                        // The stream only ends cleanly on a terminal snapshot
                        settled = true
                    } catch (err: CancellationException) {
                        throw err
                    } catch (err: ApiException) {
                        // A real server answer (404 after a restart, 401): polling words it properly
                        break
                    } catch (err: Exception) {
                        if (attempt < STREAM_RECONNECTS - 1) {
                            updateMessage(id) { it.copy(progress = "连接中断，正在重连…") }
                            delay(STREAM_RECONNECT_DELAYS_MS[attempt])
                        }
                    }
                    if (settled) return@launch
                }
                pollTaskLoop(id)
            } catch (err: CancellationException) {
                // Leaving the Activity cancels this job while the task keeps running server-side.
                // Reporting that as a failure would write "任务查询中断" into the saved chat over
                // a bubble that is still 运行中, and the resume-on-launch only re-attaches to
                // queued/running rows, so the real answer would be lost for good.
                throw err
            } catch (err: Exception) {
                val reason = if (err is ApiException) "任务查询失败：${err.message}" else "任务查询中断：${err.message}"
                updateMessage(id) { it.copy(status = "failed", text = it.text.ifEmpty { reason }) }
            } finally {
                // A network change replaces this watcher with a new one; only drop our own entry
                if (polls[id] === self) polls.remove(id)
                if (screen == Screen.Queue) refreshQueue()
            }
        }
        polls[id] = self
        self.start()
    }

    private fun applyTaskSnapshot(id: String, task: com.agentbot.app.data.Task) {
        updateMessage(id) {
            it.copy(
                status = task.status,
                text = task.reply ?: task.error ?: it.text,
                errorCode = task.errorCode,
                engineNote = task.engineNote,
                progress = task.progress,
                partial = task.partial?.takeIf { task.isRunning || task.isPaused },
                startedAt = task.startedAt ?: it.startedAt,
                media = task.media.ifEmpty { it.media },
                secretRequests = task.secretRequests.ifEmpty { it.secretRequests },
            )
        }
        if (!task.isRunning && !task.isPaused && !AppVisibility.foreground) TaskNotifier.taskSettled(appContext, task)
    }

    private suspend fun pollTaskLoop(id: String) {
        var networkFailures = 0
        while (true) {
            val task = try {
                api.task(conn(), id)
            } catch (err: ApiException) {
                // Task records live in memory, so a bot that restarted has forgotten even a run
                // that finished while the App was away. Nothing more will arrive: settle the
                // bubble as stopped — which offers 重新执行 — instead of inventing a failure.
                if (err.code == 404) {
                    updateMessage(id) {
                        it.copy(
                            status = "cancelled",
                            progress = null,
                            text = it.text.ifEmpty { "服务器已重启，这条任务的结果找不回来了" },
                        )
                    }
                    return
                }
                // A 401 means the saved token stopped matching the server — it regenerates when
                // the token file is missing, i.e. after a reinstall or a wiped data dir, and the
                // bot may also have moved to another host. The task itself is untouched and
                // conn() re-reads the stored settings on every pass, so backing off lets this
                // loop collect the answer as soon as the user re-pairs. Marking the bubble failed
                // would lose it for good: the resume-on-launch only re-attaches to live rows.
                if (err.code == 401) {
                    networkFailures++
                    updateMessage(id) { it.copy(progress = "访问令牌已失效，在「设置」重新配对后这条任务会自动继续…") }
                    delay(minOf(3_000L * networkFailures, 15_000L))
                    continue
                }
                // A bot reached through nginx, a tunnel or a VPN answers 502/503/504 (and a proxy's
                // 429) while it is restarting or briefly unreachable. The task is still running
                // server-side, exactly like a dropped socket, so back off and keep asking instead of
                // painting a proxy error page onto a bubble that will succeed a moment later.
                if (err.code >= 500 || err.code == 408 || err.code == 429) {
                    networkFailures++
                    updateMessage(id) { it.copy(progress = "服务暂不可用，正在重试…") }
                    delay(minOf(3_000L * networkFailures, 15_000L))
                    continue
                }
                // Code 0 is a reply this phone could not read at all (a body that would not
                // decrypt, a 200 that was not the JSON object the endpoint promises). The task is
                // still running server-side, so asking again is right — but bounded, since unlike
                // a proxy hiccup this one does not heal itself and an endless loop would settle
                // nothing while it hammered the server.
                if (err.code == 0 && networkFailures < MAX_LOCAL_POLL_RETRIES) {
                    networkFailures++
                    updateMessage(id) { it.copy(progress = "读取任务状态失败，正在重试…") }
                    delay(minOf(3_000L * networkFailures, 15_000L))
                    continue
                }
                throw err
            } catch (err: IOException) {
                // Wi-Fi handovers and server restarts are transient: the task keeps
                // running server-side, so retry with backoff instead of failing it.
                networkFailures++
                updateMessage(id) { it.copy(progress = "连接中断，正在重试…") }
                delay(minOf(3_000L * networkFailures, 15_000L))
                continue
            }
            networkFailures = 0
            applyTaskSnapshot(id, task)
            if (!task.isRunning) break
            delay(1_500)
        }
    }

    private fun updateMessage(taskId: String, transform: (ChatMessage) -> ChatMessage) {
        messages = messages.map { if (it.taskId == taskId) transform(it) else it }
        persistMessages()
    }

    private fun persistMessages() {
        // Called from Main on every SSE progress frame; encoding the whole chat there is how a
        // long history starts janking the bubble list, and a SharedPreferences commit rewrites the
        // file with it, so the newest snapshot goes to the writer and returns immediately.
        historyWrites.trySend(messages)
    }

    /** Downloads and decodes one reply image; the bubble calls this from LaunchedEffect. */
    fun loadMediaImage(taskId: String, media: TaskMedia, retry: Boolean = false) {
        val key = "$taskId/${media.index}"
        if (retry) {
            mediaErrors = mediaErrors - key
            mediaErrorDetails = mediaErrorDetails - key
        }
        if (mediaImages.containsKey(key) || mediaErrors.contains(key) || !mediaLoads.add(key)) return
        viewModelScope.launch {
            try {
                val file = mediaFile(taskId, media)
                val bitmap = withContext(Dispatchers.IO) { decodeMediaFile(file) }
                if (bitmap != null) {
                    mediaErrors = mediaErrors - key
                    mediaErrorDetails = mediaErrorDetails - key
                    // A decoded image costs ~10MB of heap, so only the newest few stay cached;
                    // scrolling back re-decodes the ones that left.
                    mediaImages = (mediaImages + (key to bitmap)).let { cached ->
                        if (cached.size <= MAX_MEDIA_IMAGES) cached
                        else cached.entries.drop(cached.size - MAX_MEDIA_IMAGES).associate { it.key to it.value }
                    }
                } else {
                    mediaErrors = mediaErrors + key
                    mediaErrorDetails = mediaErrorDetails + (key to "图片格式无法识别或文件已损坏")
                }
            } catch (err: Exception) {
                mediaErrors = mediaErrors + key
                mediaErrorDetails = mediaErrorDetails + (key to (err.message ?: "下载失败"))
            } finally {
                mediaLoads.remove(key)
            }
        }
    }

    /** 把每日报告文本交给系统分享面板（发给联系人、邮件或剪贴板均可）。 */
    fun shareReport() {
        val report = dailyReport ?: run {
            toast = "报告尚未加载，请先打开状态页"
            return
        }
        val text = report.text.ifBlank {
            listOf(
                "每日报告 · ${report.day}",
                "今日任务：${report.totals.tasks} 次",
                "近 7 天合计：${report.trendTasks} 次",
            ).joinToString("\n")
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, "Agent Bot 每日报告")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        appContext.startActivity(
            ShareIntents.chooser(appContext, send, "分享每日报告").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }

    /** 下载服务端数据备份（data 目录各 JSON 状态的 tar.gz）并交给系统分享面板保存。 */
    fun shareBackup() {
        viewModelScope.launch {
            try {
                val bytes = api.backupData(conn())
                val file = withContext(Dispatchers.IO) {
                    val stamp = java.text.SimpleDateFormat("yyyyMMdd-HHmmssSSS", java.util.Locale.US).format(java.util.Date())
                    val dir = java.io.File(appContext.cacheDir, "backup").apply { mkdirs() }
                    val target = java.io.File(dir, "agentbot-backup-$stamp.tar.gz")
                    target.writeBytes(bytes)
                    // 分享面板只读最新一份；旧归档留给系统回收，最多保留 3 份防止缓存膨胀
                    dir.listFiles { f -> f.name.startsWith("agentbot-backup-") }
                        ?.sortedByDescending { it.name }
                        ?.drop(3)
                        ?.forEach { it.delete() }
                    target
                }
                val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.files", file)
                val share = Intent(Intent.ACTION_SEND).setType("application/gzip")
                    .putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                appContext.startActivity(
                    ShareIntents.chooser(appContext, share, "数据备份").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
                toast = "备份已生成（${bytes.size / 1024} KB），请在分享面板选择保存位置"
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                connectionError = "备份失败：${err.message}"
            }
        }
    }

    /** Hands one reply media item to an external viewer; falls back to the share sheet. */
    fun openMedia(taskId: String, media: TaskMedia) {
        viewModelScope.launch {
            try {
                val file = mediaFile(taskId, media)
                val uri = FileProvider.getUriForFile(appContext, "${appContext.packageName}.files", file)
                val byName = mediaMime(media.name)
                val mime = when {
                    byName != "application/octet-stream" -> byName
                    media.kind == "voice" || media.kind == "audio" -> "audio/mp4"
                    media.kind == "video" -> "video/mp4"
                    else -> byName
                }
                val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK
                try {
                    appContext.startActivity(
                        Intent(Intent.ACTION_VIEW).setDataAndType(uri, mime).addFlags(flags),
                    )
                } catch (_: ActivityNotFoundException) {
                    val share = Intent(Intent.ACTION_SEND).setType(mime)
                        .putExtra(Intent.EXTRA_STREAM, uri)
                        .addFlags(flags)
                    appContext.startActivity(
                        ShareIntents.chooser(appContext, share, media.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                }
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                connectionError = "无法打开 ${media.name}：${err.message}"
            }
        }
    }

    /** Downloads reply media for the in-app player without handing it to an external app. */
    /**
     * Copies a reply media item into the shared gallery. From Android 10 on MediaStore needs no
     * permission for files the app itself creates; older releases fall back to opening it.
     */
    fun exportMedia(taskId: String, media: TaskMedia) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            toast = "系统版本过低，请先打开文件再另存"
            return
        }
        val key = "$taskId/${media.index}"
        // A download can take seconds; the card shows a spinner for this entry until it lands
        if (key in mediaExporting) return
        mediaExporting = mediaExporting + key
        viewModelScope.launch {
            try {
                val file = mediaFile(taskId, media)
                val mime = mediaMimeType(media)
                withContext(Dispatchers.IO) {
                    val (collection, folder) = when {
                        mime.startsWith("video/") ->
                            MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_MOVIES
                        mime.startsWith("image/") ->
                            MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_PICTURES
                        else ->
                            MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to Environment.DIRECTORY_DOWNLOADS
                    }
                    val resolver = appContext.contentResolver
                    val values = ContentValues().apply {
                        put(MediaStore.MediaColumns.DISPLAY_NAME, media.name)
                        put(MediaStore.MediaColumns.MIME_TYPE, mime)
                        put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/AgentBot")
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                    val uri = resolver.insert(collection, values) ?: error("无法创建媒体条目")
                    try {
                        resolver.openOutputStream(uri)?.use { out ->
                            file.inputStream().use { it.copyTo(out) }
                        } ?: error("无法写入媒体文件")
                        // IS_PENDING=0 publishes it; until then the gallery ignores the entry
                        resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                    } catch (err: Exception) {
                        resolver.delete(uri, null, null)
                        throw err
                    }
                }
                toast = "已保存到相册：${media.name.ifBlank { media.label }}"
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                toast = "保存失败：${err.message}"
            } finally {
                mediaExporting = mediaExporting - key
            }
        }
    }

    /** Entries whose download is in flight, so the card can show progress instead of silence. */
    var mediaExporting by mutableStateOf<Set<String>>(emptySet())
        internal set

    private fun mediaMimeType(media: TaskMedia): String = when (media.kind) {
        "video" -> "video/mp4"
        "voice", "audio" -> "audio/mp4"
        else -> when (media.name.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "gif" -> "image/gif"
            "webp" -> "image/webp"
            "mp4" -> "video/mp4"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
    }

    fun withMediaFile(
        taskId: String,
        media: TaskMedia,
        onReady: (File) -> Unit,
        onFailure: () -> Unit = {},
    ) {
        viewModelScope.launch {
            try {
                val file = mediaFile(taskId, media)
                onReady(file)
            } catch (err: Exception) {
                connectionError = "无法加载 ${media.name}：${err.message}"
                onFailure()
            }
        }
    }

    /** Reply media on disk, downloaded once and reused after a restart; nothing is held in the heap. */
    private suspend fun mediaFile(taskId: String, media: TaskMedia): File {
        val file = MediaCache.file(appContext, taskId, media.index, media.name)
        if (file.isFile && file.length() > 0) return file
        return api.taskMediaTo(conn(), taskId, media.index, file)
    }

    fun clearQueue() {
        guarded("清空队列", onError = { queueActionError = "清空队列失败：${it.message}" }) {
            val cleared = api.clearQueue(conn())
            queueActionError = null
            refreshQueue()
            toast = if (cleared.isEmpty()) "队列已经是空的" else "已取消 ${cleared.size} 条排队任务"
        }
    }

    fun consumeToast() {
        toast = null
    }

    /** One-off message raised by screens that own a local interaction (e.g. voice recording). */
    fun showToast(message: String) {
        toast = message
    }

    companion object {
        /** Decoded reply images kept in memory at once; each one costs roughly 10MB of heap. */
        private const val MAX_MEDIA_IMAGES = 8

        /**
         * How often a running App re-reads the release manifest. The App is often left open
         * on a desk for hours, and a published build should not wait for someone to open
         * Settings; six hours keeps it cheap without hiding an update for long.
         */
        private const val APP_UPDATE_CHECK_INTERVAL_MS = 6 * 60 * 60 * 1000L

        /**
         * Minimum spacing between two history writes. A running task pushes a progress frame every
         * few tens of milliseconds, and the stored chat only has to be recent enough to survive a
         * process death — re-encoding it per frame buys nothing.
         */
        private const val HISTORY_WRITE_DELAY_MS = 250L

        /** Drafts pace themselves the same way, looser because typing is a burst of one field. */
        private const val DRAFT_WRITE_DELAY_MS = 400L

        /** How long a live task keeps being asked about after replies this phone cannot read. */
        private const val MAX_LOCAL_POLL_RETRIES = 8

        /** Longest quoted reply carried into a follow-up. */
        private const val MAX_QUOTE_CHARS = 1_500

        /** Stream reopen attempts before a task falls back to polling. */
        private const val STREAM_RECONNECTS = 4
        private val STREAM_RECONNECT_DELAYS_MS = longArrayOf(1_000L, 3_000L, 6_000L)

        fun formatTime(ms: Long): String =
            SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(ms))

        /** Matches Telegram's formatDuration: rounds to seconds, then 分/小时/天. */
        fun formatDuration(ms: Long): String {
            val seconds = ((ms.coerceAtLeast(0) + 500) / 1000).toInt()
            if (seconds < 60) return "$seconds 秒"
            val minutes = seconds / 60
            if (minutes < 60) return "$minutes 分 ${seconds % 60} 秒"
            val hours = minutes / 60
            if (hours < 24) return "$hours 小时 ${minutes % 60} 分"
            return "${hours / 24} 天 ${hours % 24} 小时"
        }
    }
}
