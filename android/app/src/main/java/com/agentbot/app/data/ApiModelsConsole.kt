package com.agentbot.app.data

import kotlinx.serialization.Serializable

@Serializable
data class PendingApproval(
    val id: String,
    val key: String = "",
    val source: String = "guard",
    val title: String,
    val detail: String = "",
    val patternKey: String = "",
    val createdAt: Long = 0,
    val expiresAt: Long = 0,
)

@Serializable
data class ApprovalsView(
    val ok: Boolean = true,
    val message: String? = null,
    val mode: String = "auto",
    val pending: List<PendingApproval> = emptyList(),
)

@Serializable
data class WebhookEntry(
    val id: String,
    val name: String,
    val secret: String = "",
    val enabled: Boolean = true,
    val engine: String? = null,
    val model: String? = null,
    val promptTemplate: String = "",
    val silentToken: String? = null,
    val createdAt: Long = 0,
    val lastTriggeredAt: Long? = null,
    val triggerCount: Int = 0,
    val lastStatus: String? = null,
    val lastSummary: String? = null,
)

@Serializable
data class WebhooksView(
    val hooks: List<WebhookEntry> = emptyList(),
    val triggerBaseUrl: String? = null,
)

@Serializable
data class WebhookActionResult(
    val ok: Boolean = false,
    val status: String? = null,
    val message: String? = null,
    val reply: String? = null,
    val hook: WebhookEntry? = null,
    val hooks: List<WebhookEntry> = emptyList(),
    val triggerBaseUrl: String? = null,
)

/** One chat's slice of the cross-chat daily report (`source` is the display label). */
@Serializable
data class DailyReportSource(
    val source: String,
    val usage: UsageDay = UsageDay(),
    val key: String = "",
)

/** `GET /usage/report`: today summed over every chat, plus the 7-day trend. */
@Serializable
data class DailyReport(
    val day: String,
    val text: String = "",
    val totals: UsageDay = UsageDay(),
    val byChat: List<DailyReportSource> = emptyList(),
    val trend: List<UsageTrendDay> = emptyList(),
) {
    val trendTasks: Int
        get() = trend.sumOf { it.tasks }
}

@Serializable
data class Reminder(
    val id: Long,
    val text: String,
    val dueAt: Long,
    val repeat: Repeat? = null,
)

@Serializable
data class Repeat(val type: String? = null, val ms: Long? = null, val hour: Int? = null, val minute: Int? = null) {
    fun describe(): String? = when (type) {
        "interval" -> "每 ${formatDuration(ms ?: 0)}"
        "daily" -> "每天 %02d:%02d".format(hour ?: 0, minute ?: 0)
        else -> null
    }

    private fun formatDuration(ms: Long): String {
        val minutes = ms / 60_000
        return when {
            minutes >= 1440 -> "${minutes / 1440} 天"
            minutes >= 60 -> "${minutes / 60} 小时"
            minutes >= 1 -> "$minutes 分钟"
            else -> "${ms / 1000} 秒"
        }
    }
}

@Serializable
data class Schedule(
    val id: Long,
    val prompt: String,
    val dueAt: Long,
    val engine: String? = null,
    /** "引擎 / 模型" line from the server, honouring `--engine/--model` flags. */
    val target: String? = null,
    val repeat: Repeat? = null,
    val paused: Boolean = false,
    val lastRunAt: Long? = null,
    val lastStatus: String? = null,
)

@Serializable
data class Status(
    val uptimeMs: Long = 0,
    val version: String? = null,
    val timezone: String? = null,
    val engine: String? = null,
    val usageToday: UsageDay? = null,
    val opencodeReachable: Boolean? = null,
    /** Queued or running right now, as Telegram's /status names it. */
    val activeTask: Task? = null,
    /** Live task rows the server still tracks, including finished ones kept for retry. */
    val tasksTotal: Int = 0,
    val tasksActive: Int = 0,
    /** Emergency freeze state, mirrored from GET /freeze. */
    val freeze: FreezeStatus = FreezeStatus(),
)

@Serializable
data class CcProvider(val id: String, val name: String = "", val current: Boolean = false)

@Serializable
data class CcStatus(
    val available: Boolean = false,
    val app: String = "opencode",
    val bin: String? = null,
    val version: String? = null,
    val providers: List<CcProvider> = emptyList(),
    val current: String? = null,
    val error: String? = null,
)

@Serializable
data class CcTestResult(
    val ok: Boolean = false,
    val id: String,
    val latencyMs: Long? = null,
    val status: String? = null,
    val text: String = "",
)

@Serializable
data class CcText(val mode: String? = null, val text: String = "")

@Serializable
data class CcActionResult(val ok: Boolean = false, val message: String = "", val text: String = "")

/** cc-switch's allowed values for the provider form, plus its field limits. */
@Serializable
data class CcProviderMeta(
    val app: String = "",
    /** False when cc-switch only accepts raw settings JSON for this app. */
    val fieldMode: Boolean = true,
    val templates: List<String> = emptyList(),
    val apiFormats: List<String> = emptyList(),
    val nameMaxLength: Int = 80,
    val configMaxLength: Int = 20_000,
)

/** A new provider as typed on the app; blank fields stay out of the request. */
data class CcProviderDraft(
    val name: String,
    val id: String? = null,
    val template: String? = null,
    val baseUrl: String? = null,
    val apiKey: String? = null,
    val model: String? = null,
    val apiFormat: String? = null,
    val config: String? = null,
)

/** One allowlisted mutating `/cc` command; the server sends the list so the app never hardcodes it. */
@Serializable
data class CcExecCommand(
    val name: String,
    val label: String,
    val group: String = "其他",
    val needsTarget: Boolean = false,
    val targetLabel: String = "目标 ID",
    val confirm: Boolean = false,
    /** Word runs the chat may type for this command, aliases included (`provider rm`). */
    val tokens: List<String> = emptyList(),
)

/** One read-only `/cc` view; also server-listed, so targets and labels stay in sync. */
@Serializable
data class CcViewSpec(
    val name: String,
    val label: String,
    val needsTarget: Boolean = false,
    val targetLabel: String = "目标 ID",
    /** Word runs the chat may type for this view, so no command word is hardcoded here. */
    val tokens: List<String> = emptyList(),
)

@Serializable
data class CcExecResult(
    val ok: Boolean = false,
    val name: String = "",
    val code: Int = 0,
    val message: String = "",
    val text: String = "",
)

/** Answer to the raw cc-switch passthrough; `command` is the redacted words that ran. */
@Serializable
data class CcRunResult(
    val ok: Boolean = false,
    val code: Int = 0,
    val command: String = "",
    val message: String = "",
    val text: String = "",
)

/** One magpie view or command, as the server's own tables describe it. */
@Serializable
data class MagpieSpec(
    val name: String,
    val label: String,
    val needsTarget: Boolean = false,
    val targetLabel: String = "目标（可选）",
    val confirm: Boolean = false,
    val long: Boolean = false,
)

/** `/magpie` overview: whether the CLI is installed, its version and gateway health. */
@Serializable
data class MagpieOverview(
    val available: Boolean = false,
    val bin: String? = null,
    val version: String? = null,
    val gatewayUrl: String = "",
    val healthy: Boolean = false,
    val error: String? = null,
    val views: List<MagpieSpec> = emptyList(),
    val commands: List<MagpieSpec> = emptyList(),
)

/** One read-only magpie command's output. */
@Serializable
data class MagpieViewResult(
    val name: String = "",
    val label: String = "",
    val text: String = "",
)

/** Answer to one allowlisted magpie command from the server's console catalog. */
@Serializable
data class MagpieExecResult(
    val ok: Boolean = false,
    val name: String = "",
    val label: String = "",
    val text: String = "",
)

/** Answer to a magpie command (or passthrough); `text` is already redacted by the server. */
@Serializable
data class MagpieRunResult(
    val ok: Boolean = false,
    val text: String = "",
)

/**
 * Hermes' two memory blobs with cc-switch's limits summary. The enable flags are read out
 * of that summary's wording, so a cc-switch change leaves them null instead of wrong.
 */
@Serializable
data class HermesMemory(
    val limits: String = "",
    val memory: String = "",
    val user: String = "",
    val memoryEnabled: Boolean? = null,
    val userEnabled: Boolean? = null,
)

/**
 * POST /cc/hermes answers with the state as stored, so the editor never shows local text.
 * A refresh that cc-switch could not serve leaves [refreshed] false and the state fields
 * absent, which means the previous read stays on screen.
 */
@Serializable
data class HermesResult(
    val ok: Boolean = false,
    val kind: String = "",
    val action: String = "",
    val refreshed: Boolean = true,
    val message: String = "",
    val limits: String = "",
    val memory: String = "",
    val user: String = "",
    val memoryEnabled: Boolean? = null,
    val userEnabled: Boolean? = null,
)

@Serializable
data class ConfigEntry(
    val key: String,
    val value: String? = null,
    val secret: Boolean = false,
    val editable: Boolean = false,
)

@Serializable
data class ConfigView(
    val exists: Boolean = true,
    val entries: List<ConfigEntry> = emptyList(),
    val editableKeys: List<String> = emptyList(),
)

@Serializable
data class ConfigResult(
    val ok: Boolean = false,
    val message: String = "",
    val config: ConfigView = ConfigView(),
)

@Serializable
data class AgentAssignInfo(
    val agent: String,
    val model: String,
    val label: String = "",
)

@Serializable
data class AgentAssignment(
    val ok: Boolean = false,
    val message: String = "",
    val result: AgentAssignInfo? = null,
    val sessionMessage: String? = null,
)

@Serializable
data class ApiEndpointInfo(
    val enabled: Boolean = false,
    val bind: String = "",
    val port: Int = 0,
    val tokenConfigured: Boolean = false,
)

/** Why reminders and schedules can or cannot run: both deliver through a chat channel. */
@Serializable
data class AutomationInfo(
    val available: Boolean = false,
    val reason: String? = null,
)

@Serializable
data class ServerInfo(
    val version: String? = null,
    val timezone: String? = null,
    val engine: String? = null,
    val engineLabel: String? = null,
    val model: String? = null,
    val sessionId: String? = null,
    val cliSessionId: String? = null,
    val workDir: String? = null,
    val chatId: Long? = null,
    val userId: Long? = null,
    val automation: AutomationInfo = AutomationInfo(),
    val api: ApiEndpointInfo = ApiEndpointInfo(),
)

@Serializable
data class HelpSection(
    val id: String,
    val title: String,
    val text: String,
)

/** One command word the bot answers; the server sends the list the App must follow. */
@Serializable
data class BotCommand(
    val command: String,
    val description: String = "",
)

@Serializable
data class HelpView(
    val sections: List<HelpSection> = emptyList(),
    /** The bot's full "/" surface, so the palette and command routing never drift from it. */
    val commands: List<BotCommand> = emptyList(),
    /** Extra words that run a listed command, e.g. tz for timezone. */
    val aliases: Map<String, String> = emptyMap(),
)

@Serializable
data class WorkspaceFileDiff(
    val path: String,
    val status: String = "modified",
    val added: Int = 0,
    val removed: Int = 0,
    val patch: String = "",
)

@Serializable
data class WorkspaceHistoryEntry(
    val id: String,
    val root: String = "",
    val createdAt: Long = 0,
    val files: Int = 0,
    val added: Int = 0,
    val removed: Int = 0,
    val engine: String? = null,
    val undoable: Boolean = false,
)

@Serializable
data class WorkspaceDiff(
    val ok: Boolean = true,
    val message: String? = null,
    val root: String? = null,
    val head: String? = null,
    val count: Int = 0,
    val added: Int = 0,
    val removed: Int = 0,
    val files: List<WorkspaceFileDiff> = emptyList(),
    val truncated: Boolean = false,
    val undoable: Boolean = false,
    val recordsCount: Int = 0,
    val history: List<WorkspaceHistoryEntry> = emptyList(),
)

@Serializable
data class CommitResult(
    val ok: Boolean = false,
    val message: String = "",
    val commitHash: String? = null,
    val filesCount: Int? = null,
)
