package com.agentbot.app.data

import kotlinx.serialization.Serializable

@Serializable
data class Task(
    val id: String,
    val status: String,
    val text: String,
    val engine: String? = null,
    val model: String? = null,
    val progress: String? = null,
    /** The answer so far while OpenCode is still writing it. */
    val partial: String? = null,
    val reply: String? = null,
    val error: String? = null,
    /** Stable server-side failure class, e.g. ENGINE_UNAVAILABLE. */
    val errorCode: String? = null,
    val mode: String = "run",
    val pausedAt: Long? = null,
    val canResume: Boolean = false,
    val resumeCount: Int = 0,
    val checkpoint: TaskCheckpoint? = null,
    /** Why the implicit OpenCode default was replaced for this task. */
    val engineNote: String? = null,
    val createdAt: Long = 0,
    val startedAt: Long? = null,
    val finishedAt: Long? = null,
    val attachmentCount: Int? = null,
    /** Files the agent produced, mirroring what Telegram receives. */
    val media: List<TaskMedia> = emptyList(),
    /** Secrets the Agent asked for; each becomes a 安全输入 card under the reply. */
    val secretRequests: List<SecretRequest> = emptyList(),
) {
    val isRunning: Boolean get() = status == "queued" || status == "running"
    val isPaused: Boolean get() = status == "paused"
    val isDryRun: Boolean get() = mode == "dry-run"
}

@Serializable
data class TaskCheckpoint(
    val pausedAt: Long = 0,
    val reason: String = "",
    val progress: String? = null,
    val partial: String? = null,
    val workspace: String? = null,
)

@Serializable
data class FreezeStatus(
    val active: Boolean = false,
    val reason: String? = null,
    val frozenAt: Long? = null,
)

@Serializable
data class FreezeResponse(
    val freeze: FreezeStatus = FreezeStatus(),
)

/** One `[[secret: NAME | 用途]]` request. The value itself never comes back from the server. */
@Serializable
data class SecretRequest(
    val name: String,
    val purpose: String? = null,
    val provided: Boolean = false,
)

/** What `POST /task/:id/secret` answers: the names still missing, and the continuation once none are. */
@Serializable
data class SecretProvideResult(
    val remaining: List<String> = emptyList(),
    val task: Task? = null,
)

@Serializable
data class SecretInfo(
    val name: String,
    val purpose: String? = null,
    val expiresAt: Long = 0,
)

/** One media item attached to a task reply; bytes are fetched from /task/:id/media/:index. */
@Serializable
data class TaskMedia(
    val index: Int,
    val kind: String,
    val label: String = "",
    val name: String = "",
    val size: Long = 0,
    val remote: Boolean = false,
) {
    val sizeLabel: String get() = formatFileSize(size)
}

@Serializable
data class ModelRef(
    val providerID: String,
    val modelID: String,
    val label: String,
) {
    /** How Telegram names the same model: `provider/modelID`. */
    val address: String get() = "$providerID/$modelID"
}

@Serializable
data class Session(
    val key: String? = null,
    val engine: String? = null,
    val engineLabel: String? = null,
    val engineInstalled: Boolean? = null,
    val model: String? = null,
    /** Only OpenCode sessions resolve to a provider pair; CLI engines report a bare id. */
    val modelRef: ModelRef? = null,
    val hasSession: Boolean? = null,
    val workDir: String? = null,
    val timezone: String? = null,
) {
    /** The model line Telegram's /session shows: the label, with its address underneath. */
    val modelLine: String
        get() = model?.let { name -> modelRef?.let { "$name（${it.address}）" } ?: name } ?: "由引擎决定"
}

/**
 * One parked conversation from 历史会话. The id names the archive entry only: the engine's own
 * session id never leaves the server.
 */
@Serializable
data class ArchivedSession(
    val id: String,
    val engine: String,
    val engineLabel: String? = null,
    val title: String? = null,
    val model: String? = null,
    val archivedAt: Long = 0,
    /** The conversation open right now; it stays listed instead of vanishing on resume. */
    val current: Boolean = false,
    /** No engine context was saved: resuming brings the bubbles back, the Agent starts fresh. */
    val stateless: Boolean = false,
    /** Listed first and never evicted by the server's 20-entry cap. */
    val pinned: Boolean = false,
)

/** `POST /sessions/:id/resume`: the restored session, plus the entry the old one became. */
@Serializable
data class SessionResume(
    val ok: Boolean = false,
    val message: String? = null,
    val session: Session = Session(),
    val archived: ArchivedSession? = null,
)

/**
 * `POST /agent` answers with the new session plus the note Telegram shows: pointing at the
 * engine already in use, or at a CLI whose binary is missing, both say so here.
 */
@Serializable
data class EngineSwitch(
    val ok: Boolean = false,
    val session: Session = Session(),
    val message: String? = null,
)

/**
 * What a session has really run. The server reads this from the usage store both ends write
 * to, so the other end's numbers are not guessed. Prompt text never travels — only counts
 * and the last activity timestamp.
 */
@Serializable
data class PeerActivity(
    val lastAt: Long = 0,
    val lastEngine: String? = null,
    val lastModel: String? = null,
    val todayTasks: Int = 0,
    val todayOk: Int = 0,
    val totalTasks: Int = 0,
)

/**
 * Another live session the Bot knows about — normally the Telegram chat the App shadows.
 * The server never sends the session key, because for Telegram that key is the chat id.
 */
@Serializable
data class Peer(
    val scope: String,
    val label: String,
    val current: Boolean = false,
    val session: Session? = null,
    val activity: PeerActivity? = null,
)

@Serializable
data class AgentInfo(
    val id: String,
    val label: String,
    val desc: String? = null,
    /** Extra words that select this engine, exactly as Telegram's `/engine` accepts them. */
    val aliases: List<String> = emptyList(),
    /** The command the CLI runs as; the built-in OpenCode engine has none. */
    val bin: String? = null,
    val installed: Boolean = false,
    val install: String? = null,
    /** "session" / "preassign" / "capture" / "stateless": whether context carries over. */
    val sessionMode: String? = null,
    val supportsModel: Boolean? = null,
    /** For engines that pick the model in a config file: the one it names, read-only. */
    val configuredModel: String? = null,
    /** True when this engine reads its endpoint from an env var, so a relay can be set here. */
    val relaySupported: Boolean = false,
    /** Where the binary was found; null when it is not installed. */
    val binPath: String? = null,
    val experimental: Boolean? = null,
    /** True when this CLI runs tools without asking; the engine list warns about it. */
    val skipPermissions: Boolean = false,
    /** True when `AGENT_CLI_SAFE_MODE=1` stripped those flags on the server. */
    val safeMode: Boolean = false,
    val managed: Boolean = false,
    val installable: Boolean = false,
    val updateable: Boolean = false,
    val uninstallable: Boolean = false,
    val installCommand: String? = null,
    val updateCommand: String? = null,
    val uninstallCommand: String? = null,
) {
    /** Telegram treats every mode except "stateless" as keeping context between messages. */
    val stateless: Boolean get() = sessionMode == "stateless"
}

@Serializable
data class AgentActionResult(
    val ok: Boolean = false,
    val message: String? = null,
    val output: String? = null,
)

@Serializable
data class Diagnostics(
    val node: String? = null,
    val platform: String? = null,
    val pid: Int? = null,
    val systemd: Boolean? = null,
    val projectDir: String? = null,
    val uptimeSec: Long = 0,
    val git: GitInfo? = null,
    val opencode: OpencodeInfo? = null,
    val ccSwitch: CcSwitchInfo? = null,
    val log: FileInfo? = null,
    val opencodeLog: FileInfo? = null,
    val disk: DiskInfo? = null,
    val memory: MemoryInfo? = null,
    val lastBackupAt: Long = 0,
    val release: ReleaseInfo? = null,
    val update: UpdateTarget? = null,
    val startup: StartupCheck? = null,
)

/** Managed release pointers on the server, mirrored from `/ops/diag` and `/ops/release`. */
@Serializable
data class ReleaseInfo(
    val label: String = "",
    val current: String? = null,
    val previous: String? = null,
    val pending: String? = null,
    val lastUpdateAt: String? = null,
    val lastUpdateStatus: String? = null,
    val lastUpdateMessage: String? = null,
)

/** The branch an update follows (`stable` or `beta`). */
@Serializable
data class UpdateTarget(
    val channel: String = "stable",
    val ref: String = "origin/main",
)

@Serializable
data class StartupMigration(
    val ok: Boolean = true,
    val fromVersion: Int? = null,
    val toVersion: Int? = null,
    val message: String? = null,
    val warning: String? = null,
)

@Serializable
data class StartupApi(
    val requested: Boolean = false,
    val reachable: Boolean? = null,
    val error: String? = null,
)

/** Last startup self-check written by the bot; a failure here explains a half-started process. */
@Serializable
data class StartupCheck(
    val at: String? = null,
    val version: String? = null,
    val pid: Int? = null,
    val commit: String? = null,
    val release: String? = null,
    val previousRelease: String? = null,
    val migration: StartupMigration? = null,
    val api: StartupApi? = null,
    val engine: String? = null,
    val failure: String? = null,
    val notes: List<String> = emptyList(),
)

/** Server-hosted Android APK metadata; bytes are fetched from the authenticated download URL. */
@Serializable
data class AndroidReleaseInfo(
    val configured: Boolean = false,
    val versionName: String? = null,
    val versionCode: Int? = null,
    val size: Long = 0,
    val sha256: String? = null,
    val notes: String = "",
    val publishedAt: String = "",
    val downloadUrl: String? = null,
    val message: String? = null,
    val updateAvailable: Boolean? = null,
)

@Serializable
data class GitInfo(val branch: String? = null, val commit: String? = null, val dirty: Boolean? = null)

@Serializable
data class OpencodeInfo(
    val url: String? = null,
    val reachable: Boolean? = null,
    val managed: Boolean? = null,
    val pid: Int? = null,
)

@Serializable
data class CcSwitchInfo(val bin: String? = null, val version: String? = null)

@Serializable
data class FileInfo(val path: String? = null, val bytes: Long = 0)

@Serializable
data class DiskInfo(val freeBytes: Long = 0, val totalBytes: Long = 0)

@Serializable
data class MemoryInfo(val freeBytes: Long = 0, val totalBytes: Long = 0)

@Serializable
data class AccessInfo(
    val users: List<String> = emptyList(),
    val allowAll: Boolean = false,
)

@Serializable
data class AccessResult(
    val ok: Boolean = false,
    val message: String? = null,
    val users: List<String> = emptyList(),
    val allowAll: Boolean = false,
)

@Serializable
data class AliasEntry(
    val name: String,
    val expansion: String,
    val createdAt: Long = 0,
)

@Serializable
data class AccountEntry(
    val id: String,
    val name: String,
    val category: String = "未分类",
    val username: String = "",
    /** True when a password is stored; the ciphertext never leaves the server. */
    val hasPassword: Boolean = false,
    val url: String? = null,
    val notes: String? = null,
    /** One entry can belong to several groups at once: 小红书 / 美妆 / A组. */
    val tags: List<String> = emptyList(),
    /** Per-entry custom fields, e.g. 绑定邮箱 / 负责人. */
    val extras: Map<String, String> = emptyMap(),
    val updatedAt: Long = 0,
)

@Serializable
data class AgentProviderConfig(val baseURL: String = "", val apiKey: String? = null)

@Serializable
data class AgentProviderView(
    val engine: String = "",
    val provider: AgentProviderConfig? = null,
)

@Serializable
data class ModelTestResult(
    val ok: Boolean = false,
    val message: String = "",
    val models: List<String> = emptyList(),
)

@Serializable
data class AgentCustomModel(val value: String, val label: String = "")

@Serializable
data class AgentCustomModelList(
    val engine: String = "",
    val models: List<AgentCustomModel> = emptyList(),
)

@Serializable
data class SettingsView(
    /** What the operator picked; null means "first installed". */
    val defaultEngine: String? = null,
    /** The engine an unset key actually runs on. */
    val effective: String = "",
    /** Saved OpenCode address; null means "whatever OPENCODE_URL says". */
    val opencodeUrl: String? = null,
    /** What the running server dials — a saved value only lands after a restart. */
    val opencodeUrlEffective: String = "",
    /** Push a summary to the paired Telegram/Feishu chat when an App task settles. */
    val notifyChatOnAppTask: Boolean = false,
)

@Serializable
data class TranscriptMessage(
    val id: String = "",
    val role: String = "user",
    val text: String = "",
    val at: Long = 0,
    val engine: String? = null,
    val model: String? = null,
    val source: String? = null,
)

@Serializable
data class TranscriptView(
    val scope: String = "app",
    val count: Int = 0,
    val messages: List<TranscriptMessage> = emptyList(),
)

@Serializable
data class HandoffResult(
    val ok: Boolean = false,
    val scope: String = "",
    val message: String = "",
    val session: Session = Session(),
    val messages: List<TranscriptMessage> = emptyList(),
)

@Serializable
data class AppNotice(
    val id: String,
    /** "reminder" / "schedule" / "system"; the text already carries the icon. */
    val kind: String = "system",
    val text: String = "",
    val at: Long = 0,
)

@Serializable
data class NoticeList(val notices: List<AppNotice> = emptyList())

@Serializable
data class AccountCategory(val name: String, val count: Int = 0)

@Serializable
data class AccountList(
    val accounts: List<AccountEntry> = emptyList(),
    val categories: List<AccountCategory> = emptyList(),
    val tags: List<AccountCategory> = emptyList(),
)

@Serializable
data class AccountReveal(val ok: Boolean = false, val password: String = "", val message: String? = null)

@Serializable
data class ProxyInfo(
    val id: Int,
    val name: String,
    /** Already masked by the server; credentials never reach the app. */
    val url: String,
    val protocol: String? = null,
    val active: Boolean = false,
    val createdAt: Long = 0,
)

@Serializable
data class ProxyList(
    val active: Int? = null,
    val proxies: List<ProxyInfo> = emptyList(),
)

@Serializable
data class ProxyActionResult(
    val ok: Boolean = false,
    val message: String? = null,
    val proxy: ProxyInfo? = null,
)

@Serializable
data class ProxyTestResult(
    val ok: Boolean = false,
    val message: String? = null,
    val latencyMs: Long? = null,
)

@Serializable
data class OpsStep(
    val label: String = "",
    val ok: Boolean = false,
    val code: Int? = null,
    val output: String = "",
)

@Serializable
data class OpsResult(
    val ok: Boolean = false,
    val message: String? = null,
    val steps: List<OpsStep> = emptyList(),
)

@Serializable
data class ServiceStatus(
    val reachable: Boolean = false,
    val managed: Boolean = false,
    /** 按需模式：没在运行是常态，第一条 OpenCode 任务会把它拉起来 */
    val onDemand: Boolean = false,
    val pid: Int? = null,
    val url: String? = null,
)

@Serializable
data class LogTail(
    val ok: Boolean = false,
    val missing: Boolean = false,
    val path: String? = null,
    val bytes: Long = 0,
    val text: String = "",
)

@Serializable
data class CustomModel(
    val key: String,
    val providerID: String,
    val modelID: String,
    val label: String,
    val desc: String? = null,
)

@Serializable
data class AgentBinding(
    val name: String,
    val model: String? = null,
    val description: String? = null,
    val mode: String? = null,
)

@Serializable
data class CustomModels(
    val models: List<CustomModel> = emptyList(),
    val agents: List<AgentBinding> = emptyList(),
)

@Serializable
data class CustomModelResult(
    val ok: Boolean = false,
    val message: String? = null,
    val model: CustomModel? = null,
)

@Serializable
data class ModelEntry(
    /** OpenCode models carry a registry key; CLI models carry the raw model id. */
    val key: String? = null,
    val id: String? = null,
    val label: String,
    val desc: String? = null,
    /** Only OpenCode models are addressed as provider/model. */
    val providerID: String? = null,
    val modelID: String? = null,
    /** Short names that resolve to this model, as `/model sonnet` does in Telegram. */
    val aliases: List<String> = emptyList(),
) {
    val value: String get() = key ?: id ?: label
    /** Shown under the label: the raw id OpenCode/CLI receives, or the aliases to type. */
    val detail: String
        get() = providerID?.let { "$it/${modelID ?: ""}" }
            ?: aliases.takeIf { it.isNotEmpty() }?.joinToString("、")
            ?: value
}

@Serializable
data class ModelChoices(
    val engine: String? = null,
    val models: List<ModelEntry> = emptyList(),
    /**
     * Why the list is empty (CLI missing, account without models, probe failure) or where
     * it came from. The CLI's live answer is authoritative; there is no built-in fallback.
     */
    val modelHint: String? = null,
    /** `probe` / `configured` / `none` — nil on servers older than dynamic discovery. */
    val source: String? = null,
    val checkedAt: String? = null,
)

@Serializable
data class DirInfo(
    val engine: String? = null,
    val workDir: String? = null,
    val defaultWorkDir: String? = null,
    /** Set only when this session has a directory other than the bot default. */
    val custom: String? = null,
    val note: String? = null,
)

/** One selectable subdirectory of a server listing. */
@Serializable
data class DirEntry(
    val name: String,
    val path: String,
)

/**
 * One level of the server's directory tree (`GET /dir/browse`). Directories only, and never
 * a change to the session — the listing shows what `POST /dir` would already accept.
 */
@Serializable
data class DirListing(
    val path: String = "",
    val parent: String? = null,
    val home: String = "",
    val cwd: String = "",
    val defaultWorkDir: String = "",
    val sessionDir: String = "",
    val dirs: List<DirEntry> = emptyList(),
    val truncated: Boolean = false,
)

@Serializable
data class Health(
    val ok: Boolean = false,
    val name: String? = null,
    val version: String? = null,
    val engine: String? = null,
    val timezone: String? = null,
    val uptimeMs: Long = 0,
    val encryption: Boolean = false,
    val pid: Int? = null,
    val commit: String? = null,
    val release: String? = null,
)

@Serializable
data class HistoryEntry(
    val at: Long,
    val prompt: String,
    val engine: String? = null,
    val model: String? = null,
    val ms: Long = 0,
    val outcome: String = "failed",
    /** Stable server-side failure class, e.g. ENGINE_UNAVAILABLE. */
    val errorCode: String? = null,
    /** Redacted, single-line failure summary stored with the run. */
    val detail: String? = null,
    val scheduled: Boolean? = null,
)

/** One day's totals as `src/usage.ts` sends them: counts, duration, tokens and estimated cost. */
@Serializable
data class UsageDay(
    val tasks: Int = 0,
    val ok: Int = 0,
    val failed: Int = 0,
    val cancelled: Int = 0,
    val totalMs: Long = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val costUsd: Double = 0.0,
) {
    val avgMs: Long
        get() = if (tasks > 0) totalMs / tasks else 0
    val totalTokens: Long
        get() = inputTokens + outputTokens
}

@Serializable
data class Usage(
    val tasks: Int = 0,
    val ok: Int = 0,
    val failed: Int = 0,
    val cancelled: Int = 0,
    val totalMs: Long = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val costUsd: Double = 0.0,
    val lastAt: Long = 0,
    val lastEngine: String? = null,
    val lastModel: String? = null,
    val today: UsageDay = UsageDay(),
    val engines: Map<String, Int> = emptyMap(),
) {
    val avgMs: Long
        get() = if (tasks > 0) totalMs / tasks else 0
    val totalTokens: Long
        get() = inputTokens + outputTokens
}

@Serializable
data class UsageTrendDay(
    val day: String,
    val tasks: Int = 0,
    val ok: Int = 0,
    val failed: Int = 0,
    val cancelled: Int = 0,
    val totalMs: Long = 0,
    val inputTokens: Long = 0,
    val outputTokens: Long = 0,
    val cacheReadTokens: Long = 0,
    val costUsd: Double = 0.0,
)

@Serializable
data class BudgetStatus(
    val dailyUsd: Double = 0.0,
    val monthlyUsd: Double = 0.0,
    val todayUsd: Double = 0.0,
    val monthUsd: Double = 0.0,
    val todayTokens: Long = 0,
    val monthTokens: Long = 0,
    val dailyPercent: Int = 0,
    val monthlyPercent: Int = 0,
    val alertLevel: String = "ok",
    val ok: Boolean = true,
    val message: String? = null,
)
