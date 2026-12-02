import { type Bot, InlineKeyboard } from "grammy"
import { AgentCliService, whichSync } from "./agentCli.js"
import type { AgentModelCatalog } from "./agentModelCatalog.js"
import type { AliasStore } from "./aliases.js"
import type { ApprovalManager } from "./approvals.js"
import { redactSecrets } from "./ccswitch.js"
import type { CcCommands } from "./ccCommands.js"
import type { ChannelIdResolver } from "./channelRegistry.js"
import type { ChatTranscriptStore } from "./chatTranscript.js"
import type { ModelRef } from "./config.js"
import { callEngine, type EngineCallDeps } from "./engineCall.js"
import { type OpencodeHealth, resolveUsableEngine } from "./engineFallback.js"
import { HELP, isBotCommand } from "./help.js"
import type { Logger } from "./logger.js"
import { escapeMarkdown } from "./messages.js"
import type { PromptFile } from "./opencode.js"
import { ProgressTracker } from "./progress.js"
import { maskSecretValues } from "./secretVault.js"
import type { SessionStore } from "./store.js"
import type { Job } from "./telegram.js"
import type { TelegramJobJournal } from "./telegramJobQueue.js"
import type { MagpieCommands } from "./telegramMagpieCommands.js"
import type { TelegramModelCommands } from "./telegramModelCommands.js"
import type { TelegramSecretInput } from "./telegramSecretInput.js"
import type { TelegramSessionCommands } from "./telegramSessionCommands.js"
import { sleep } from "./telegramSupport.js"
import type { ChatTaskOutcomeRecorder } from "./telegramTaskOutcome.js"
import type { TokenUsage } from "./tokenUsage.js"
import type { UsageOutcome } from "./usage.js"

const MAX_INPUT_LENGTH = 12_000

export interface TelegramJobRunnerDeps {
  bot: Bot
  log: Logger
  store: SessionStore
  agents: AgentCliService
  agentModels: AgentModelCatalog
  aliases: AliasStore
  approvals: ApprovalManager
  transcripts: ChatTranscriptStore
  opencodeHealth: OpencodeHealth
  engineDeps: EngineCallDeps
  outcomes: ChatTaskOutcomeRecorder
  jobs: TelegramJobJournal
  secretInput: TelegramSecretInput
  sessionCommands: TelegramSessionCommands
  modelCommands: TelegramModelCommands
  ccCommands: CcCommands
  magpieCommands: MagpieCommands
  channel?: ChannelIdResolver
  timezone: () => string
  frozenReason: () => string | undefined
  generation: (key: string) => number
  lastPrompts: Map<string, { text: string; attachments?: Job["attachments"] }>
  engineFallbackNoted: Set<string>
  activeJobs: Map<string, Job>
  cancels: Map<string, AbortController>
  runningSince: Map<string, number>
  dequeue: (job: Job) => void
  markJobPaused: (job: Job, reason: string, partial?: string, progress?: string) => void
  rememberRetry: (job: Job) => void
  pruneChatState: () => void
  maskToken: (text: string) => string
  welcomeText: (key: string, userId: number) => string
  menuKeyboard: () => InlineKeyboard
  cliModelLabel: (engine: string, model: string | undefined) => string
  buildAttachmentInput: (
    job: Job,
    activeModel: ModelRef | undefined,
    signal: AbortSignal,
    isOpencode: boolean,
  ) => Promise<{ text: string; files: PromptFile[] }>
  sendTextMessage: (chatId: number, text: string, keyboard?: InlineKeyboard) => Promise<void>
  sendReply: (job: Job, reply: string) => Promise<void>
  offLoop: (chatId: number, label: string, run: () => Promise<void>) => void
  handleAgentCommand: (job: Job, target?: string) => Promise<void>
  handleAgentsCommand: (job: Job, arg: string) => Promise<void>
  handleApiInfo: (chatId: number) => Promise<void>
  handleDirCommand: (job: Job, arg?: string) => Promise<void>
  handleModelCommand: (job: Job, arg?: string) => Promise<void>
}

export async function runTelegramJob(deps: TelegramJobRunnerDeps, initialJob: Job): Promise<void> {
  let job = initialJob
  deps.dequeue(job)
  if (job.dropped) {
    deps.log.debug(`dropped queued message [${job.key}] on request`)
    job.onOutcome?.("cancelled")
    return
  }
  if (job.generation !== deps.generation(job.key)) {
    deps.log.debug(`dropped stale message [${job.key}]`)
    job.onOutcome?.("cancelled")
    return
  }
  if (job.paused) {
    deps.log.debug(`paused message skipped [${job.key}]`)
    job.onOutcome?.("cancelled")
    return
  }
  const frozen = deps.frozenReason()
  if (frozen) {
    deps.markJobPaused(job, frozen)
    deps.jobs.finished(job)
    job.onOutcome?.("cancelled")
    if (!job.scheduled) {
      await deps.sendTextMessage(job.chatId, "🧊 全局冻结中，这条任务已暂停；解除后发送 /resume 继续。")
    }
    return
  }
  deps.jobs.started(job)
  const parts = job.scheduled ? [] : job.text.split(/\s+/)
  const rawCommand = parts[0]?.toLowerCase() ?? ""
  const command = rawCommand.split("@")[0]
  const arg = parts.slice(1).join(" ").trim()

  if (command === "/start") {
    await deps.sendTextMessage(job.chatId, deps.welcomeText(job.key, job.userId), deps.menuKeyboard())
    return
  }

  if (command === "/help") {
    await deps.sendTextMessage(job.chatId, HELP, deps.menuKeyboard())
    return
  }

  if (command === "/agent") {
    await deps.handleAgentCommand(job, arg || undefined)
    return
  }

  if (command === "/agents") {
    await deps.handleAgentsCommand(job, arg)
    return
  }

  if (isBotCommand(command, "new")) {
    const title = deps.lastPrompts.get(job.key)?.text.split("\n", 1)[0]?.trim().slice(0, 60)
    deps.approvals.clearSessionAllows(job.key)
    await deps.sendTextMessage(job.chatId, await deps.sessionCommands.newSession(job.key, title || undefined))
    return
  }

  if (command === "/id") {
    const engine = deps.store.getEngine(job.key)
    const chatLabel = deps.channel?.receiveIdForChat?.(job.chatId) ?? String(job.chatId)
    const userLabel = deps.channel?.openIdForUser?.(job.userId) ?? String(job.userId)
    let infoText =
      `🆔 *会话信息*\n• 聊天 ID: \`${chatLabel}\`\n• 用户 ID: \`${userLabel}\`\n` +
      `• 当前 Agent: *${escapeMarkdown(deps.agents.registry.label(engine))}*\n` +
      `• 提醒时区: \`${deps.timezone()}\`\n`

    if (engine === "opencode") {
      const sessionID = deps.store.get(job.key)
      const currentModel = deps.modelCommands.getCurrentModel(job.key)
      infoText += `• OpenCode 模型: *${escapeMarkdown(currentModel?.label ?? "由 OpenCode 决定")}*\n• 会话 ID: \`${sessionID || "暂未创建"}\``
    } else {
      const profile = deps.agents.registry.get(engine)
      const sessionID = deps.store.getCliSession(job.key, engine)
      const model = deps.cliModelLabel(engine, deps.store.getCliModel(job.key, engine))
      const binPath = profile ? deps.agents.registry.binPath(profile) : undefined
      infoText +=
        `• 模型: *${escapeMarkdown(model)}*\n• CLI 会话: \`${sessionID || "暂未创建"}\`\n` +
        `• 可执行文件: ${binPath ? `\`${escapeMarkdown(binPath)}\`` : "_未安装_"}\n` +
        `• 工作目录: \`${escapeMarkdown(deps.agents.workDir(job.key))}\`（\`/dir\` 可修改）`
    }
    await deps.sendTextMessage(job.chatId, infoText)
    return
  }

  if (command === "/api") {
    await deps.handleApiInfo(job.chatId)
    return
  }

  if (command === "/dir") {
    await deps.handleDirCommand(job, arg || undefined)
    return
  }

  if (command === "/model") {
    await deps.handleModelCommand(job, arg || undefined)
    return
  }

  if (command === "/magpie") {
    deps.offLoop(job.chatId, "magpie 操作", () => deps.magpieCommands.handleCommand(job.chatId, job.key, arg))
    return
  }

  if (command === "/cc") {
    await deps.ccCommands.handleCommand(job.chatId, job.key, arg)
    return
  }

  if (command === "/retry") {
    const last = job.retryOf ?? deps.lastPrompts.get(job.key)
    if (!last) {
      await deps.sendTextMessage(job.chatId, "⚠️ 还没有可重试的任务。")
      return
    }
    await deps.sendTextMessage(job.chatId, "🔁 已重新提交上一条任务。")
    await runTelegramJob(deps, { ...job, text: last.text, attachments: last.attachments })
    return
  }

  if (job.text.length > MAX_INPUT_LENGTH) {
    await deps.sendTextMessage(job.chatId, `⚠️ 消息太长了（上限 ${MAX_INPUT_LENGTH} 字），请分段发送。`)
    job.onOutcome?.("failed")
    return
  }

  if (!job.scheduled) {
    for (let depth = 0; depth < 3; depth++) {
      const first = job.text.split(/\s+/, 1)[0] ?? ""
      if (!/^\/[a-z][a-z0-9_]*$/i.test(first)) break
      const expansion = deps.aliases.expand(job.chatId, first.slice(1))
      if (!expansion) break
      const rest = job.text.slice(first.length).trim()
      deps.log.debug(`alias ${first} expanded [${job.key}]`)
      job = { ...job, text: rest ? `${expansion} ${rest}` : expansion }
    }
  }

  if (!job.scheduled) {
    deps.lastPrompts.set(job.key, { text: job.text, attachments: job.attachments })
    deps.store.noteTitle(job.key, job.text)
  }

  const requested = job.engine ?? deps.store.getEngine(job.key)
  const explicitEngine = job.engine !== undefined || deps.store.getExplicitEngine(job.key) !== undefined
  const choice = await resolveUsableEngine({
    engine: requested,
    explicit: explicitEngine,
    registry: deps.agents.registry,
    opencodeHealthy: () => deps.opencodeHealth.isHealthy(),
  })
  if (job.generation !== deps.generation(job.key)) {
    deps.log.debug(`dropped message stopped while choosing its engine [${job.key}]`)
    job.onOutcome?.("cancelled")
    return
  }
  const engine = choice.engine
  const switched = engine !== requested
  const isOpencode = engine === "opencode"
  const activeModel = isOpencode ? (job.model ?? deps.modelCommands.getCurrentModel(job.key)) : undefined
  const cliModel = isOpencode ? undefined : (switched ? undefined : job.cliModel) ?? deps.store.getCliModel(job.key, engine)
  const taskStarted = Date.now()
  let outcome: UsageOutcome = "failed"
  let lastDraft = ""
  let lastProgress = ""
  let dryRunChanged = false
  let failureDetail: string | undefined
  let tokenUsage: TokenUsage | undefined

  const controller = new AbortController()
  deps.activeJobs.set(job.key, job)

  let typingActive = true
  const typingLoop = async () => {
    while (typingActive) {
      await deps.bot.api.sendChatAction(job.chatId, "typing").catch(() => {})
      await sleep(4000)
    }
  }
  const typingPromise = typingLoop()
  const tracker = new ProgressTracker(deps.bot, job.chatId)
  try {
    deps.cancels.set(job.key, controller)
    deps.runningSince.set(job.key, Date.now())
    const input = job.attachments?.length
      ? await deps.buildAttachmentInput(job, activeModel, controller.signal, isOpencode)
      : { text: job.text, files: [] as PromptFile[] }
    const attachmentInfo = job.attachments?.length ? ` attachments=${job.attachments.length}` : ""
    const promptLabel = isOpencode ? `OpenCode: ${activeModel?.label ?? "engine config"}` : deps.agents.registry.label(engine)
    deps.log.info(`prompt [${job.key}] (${promptLabel}) length=${input.text.length}${attachmentInfo}`)
    deps.log.debug(`prompt content: ${input.text.slice(0, 80).replace(/\n/g, " ")}`)

    const reply = await callEngine(deps.engineDeps, {
      key: job.key,
      engine,
      text: input.text,
      files: input.files,
      model: activeModel,
      cliModel,
      mode: job.dryRun ? "dry-run" : "run",
      signal: controller.signal,
      onProgress: (status) => {
        if (job.pauseRequested) return
        lastProgress = maskSecretValues(status)
        tracker.update(lastProgress)
      },
      onDraft: (text) => {
        if (job.pauseRequested) return
        lastDraft = maskSecretValues(text)
        tracker.draft(lastDraft)
      },
      onUsage: (u) => { tokenUsage = u },
      onWorkspaceChanges: () => {
        if (job.pauseRequested) return
        if (job.dryRun) dryRunChanged = true
      },
    })
    if (job.pauseRequested) {
      typingActive = false
      void typingPromise
      await tracker.finish()
      deps.markJobPaused(job, job.checkpoint?.reason ?? "用户暂停", lastDraft, lastProgress)
      outcome = "cancelled"
      failureDetail = "任务已暂停并保存检查点"
      if (!job.scheduled) await deps.sendTextMessage(job.chatId, "⏸ 已保存检查点。发送 /resume 继续。")
      return
    }

    if (job.dryRun && dryRunChanged) {
      typingActive = false
      void typingPromise
      await tracker.finish()
      failureDetail = "只读演练期间检测到工作区改动；为保护仓库，本次演练标记为失败，请检查 /diff。"
      outcome = "failed"
      await deps.sendTextMessage(job.chatId, `⚠️ ${failureDetail}`)
      return
    }

    typingActive = false
    void typingPromise
    await tracker.finish()

    const note = choice.note && !deps.engineFallbackNoted.has(job.key) ? choice.note : undefined
    if (note) deps.engineFallbackNoted.add(job.key)
    const asked = deps.secretInput.fromReply(job, note ? `ℹ️ ${note}\n\n${reply}` : reply)
    await deps.sendReply(job, asked.text)
    if (!job.scheduled) {
      const modelLabel = isOpencode ? activeModel?.label : (cliModel ? deps.agentModels.label(engine, cliModel) : undefined)
      deps.transcripts.append(job.key, { role: "user", text: job.text, engine, model: modelLabel })
      deps.transcripts.append(job.key, { role: "assistant", text: asked.text, engine, model: modelLabel })
    }
    await asked.ask()
    outcome = "ok"
  } catch (err) {
    typingActive = false
    void typingPromise
    await tracker.finish()
    const detail = err instanceof Error ? err.message : String(err)
    if (job.pauseRequested) {
      deps.markJobPaused(job, job.checkpoint?.reason ?? "用户暂停", lastDraft, lastProgress)
      outcome = "cancelled"
      failureDetail = "任务已暂停并保存检查点"
      if (!job.scheduled) await deps.sendTextMessage(job.chatId, "⏸ 已保存检查点。发送 /resume 继续。")
      return
    }
    if (controller.signal.aborted || /已取消当前任务/.test(detail)) {
      outcome = "cancelled"
      failureDetail = redactSecrets(deps.maskToken(detail)).replace(/\s+/g, " ").slice(0, 300)
      return
    }
    failureDetail = redactSecrets(deps.maskToken(detail)).replace(/\s+/g, " ").slice(0, 300)
    const hint =
      engine === "opencode" && /ECONNREFUSED|UND_ERR_SOCKET|fetch failed/i.test(detail)
        ? whichSync("opencode")
          ? "\n\n请确认 opencode serve 已启动（npm run serve）。"
          : "\n\n未检测到 opencode CLI：安装用 `npm install -g opencode-ai`，或发送 /agent 切换到已安装的引擎。"
        : ""
    deps.rememberRetry(job)
    await deps.sendTextMessage(
      job.chatId,
      `抱歉，处理这条消息时出错了：\n${escapeMarkdown(deps.maskToken(redactSecrets(detail)))}${hint}`,
      !job.scheduled && job.id ? new InlineKeyboard().text("🔁 重试", `retry:${job.id}`) : undefined,
    )
  } finally {
    const modelLabel = isOpencode
      ? activeModel?.label
      : cliModel
        ? deps.agentModels.label(engine, cliModel)
        : undefined
    const ms = Date.now() - taskStarted
    deps.outcomes.record({ task: job, engine, model: modelLabel, outcome, detail: failureDetail, ms, startedAt: taskStarted, tokens: tokenUsage })
    if (deps.cancels.get(job.key) === controller) deps.cancels.delete(job.key)
    if (deps.activeJobs.get(job.key) === job) deps.activeJobs.delete(job.key)
    deps.runningSince.delete(job.key)
    deps.pruneChatState()
    job.onOutcome?.(outcome)
  }
}
