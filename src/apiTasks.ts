import { readFileSync, unlinkSync } from "node:fs"
import { resolve } from "node:path"
import type { IncomingMessage } from "node:http"
import type { ApiRequestContext } from "./apiCore.js"
import { ApiError } from "./apiCore.js"
import type { AgentCliService } from "./agentCli.js"
import type { AgentModelCatalog } from "./agentModelCatalog.js"
import { buildAttachmentSections } from "./attachmentInput.js"
import { drainMultipartPart, multipartParts, readMultipartPart } from "./multipart.js"
import {
  attachmentKind,
  isTextAttachment,
  pruneInbox,
  readTextAttachment,
  saveAttachment,
  saveAttachmentStream,
  type SavedAttachment,
} from "./attachments.js"
import type { BotConfig } from "./config.js"
import { callEngine, resolveOpencodeModel, type EngineCallDeps, type ResolvedModel } from "./engineCall.js"
import { OpencodeHealth, resolveUsableEngine } from "./engineFallback.js"
import type { TaskHistoryStore } from "./history.js"
import type { Logger } from "./logger.js"
import { mediaLabel, parseReply, resolveMedia } from "./media.js"
import type { ModelAdmin } from "./modelAdmin.js"
import type { Opencode, PromptFile } from "./opencode.js"
import { applyStt } from "./stt.js"
import type { SessionStore } from "./store.js"
import type { UsageOutcome, UsageStore } from "./usage.js"
import { redactSecrets } from "./ccswitch.js"
import { mimeForName } from "./apiHttp.js"
import type { ApiAttachment, ApiTask, ApiTaskMedia, ApiTaskView } from "./apiTaskTypes.js"
import { classifyTaskError } from "./taskErrors.js"
import { logApiTaskTerminal } from "./taskTerminalLog.js"
import { JobJournal } from "./jobJournal.js"
import { extractSecretRequests } from "./secretRequests.js"
import { activeSecretVault, maskSecretValues } from "./secretVault.js"
import { maskTaskSecrets as maskTaskSecretsFn } from "./taskSecrets.js"
import { recoveredTasks, storedTask, type StoredApiTask } from "./apiTaskJournal.js"
import { formatAppTaskNotice, type ChatTranscriptStore } from "./chatTranscript.js"
import type { SettingsStore } from "./settings.js"
import { activeFreezeController, type FreezeController } from "./freeze.js"
import { buildResumePrompt, type TaskMode } from "./taskControl.js"
import { workspaceChanges } from "./workspaceChanges.js"

const MAX_API_ATTACHMENTS = 4
const MIME_RE = /^[\w.+-]+\/[\w.+-]+$/
const BASE64_RE = /^[A-Za-z0-9+/]+={0,2}$/
export const MAX_TASK_RECORDS = 200
const MAX_API_QUEUE = 4

export interface TaskManagerDeps {
  cfg: BotConfig
  oc: Opencode
  agents: AgentCliService
  store: SessionStore
  log: Logger
  usage: UsageStore
  history: TaskHistoryStore
  models: ModelAdmin
  agentModels?: AgentModelCatalog
  /** Live owner chat; the API server may learn it after startup (e.g. first Feishu message). */
  ownerChatId?: number | (() => number | undefined)
  fetchMedia?: (target: string) => Promise<Buffer>
  appKey: string
  /** Shared emergency-stop controller; blocking is also enforced centrally in engineCall. */
  freeze?: FreezeController
  transcripts?: ChatTranscriptStore
  settings?: SettingsStore
  notifyOwner?: (text: string) => Promise<void>
}

export class ApiTaskManager {
  readonly #deps: TaskManagerDeps
  readonly #appKey: string
  #sequence = 0
  readonly #tasks = new Map<string, ApiTask>()
  readonly #queues = new Map<string, Promise<void>>()
  /** SSE subscribers per task id; each gets the serialized task view on every update. */
  readonly #taskListeners = new Map<string, Set<(payload: string) => void>>()
  readonly #lastEmit = new Map<string, number>()
  readonly #opencodeHealth: OpencodeHealth
  readonly #freeze?: FreezeController
  /** The queue on disk; see jobJournal.ts. */
  readonly #journal: JobJournal<StoredApiTask>

  constructor(deps: TaskManagerDeps) {
    this.#deps = deps
    this.#appKey = deps.appKey
    this.#opencodeHealth = new OpencodeHealth(() => deps.oc.health())
    this.#journal = new JobJournal<StoredApiTask>(resolve(deps.cfg.dataDir, "app-queued-tasks.json"), deps.log)
    this.#freeze = deps.freeze ?? activeFreezeController()
    this.#freeze?.onFreeze((status) => {
      if (status.active) this.pauseAll(status.reason ?? "全局冻结")
    })
    this.#recover()
  }

  /**
   * Restores what the previous process left. The records keep their ids, so a phone that was
   * following a task finds it again: a recent queued task simply runs now, an interrupted or stale
   * one is shown as ended with the reason and can be retried from its bubble.
   */
  #recover(): void {
    // Paused records must remain in the on-disk previous-generation list: a second
    // restart before the user resumes would otherwise make the checkpoint disappear.
    const plan = this.#journal.peekRecovery()
    const { resume, paused, ended, summary } = recoveredTasks(plan)
    for (const task of ended) this.#tasks.set(task.id, task)
    for (const task of paused) this.#tasks.set(task.id, task)
    for (const task of resume) {
      this.#tasks.set(task.id, task)
      this.#chain(task)
    }
    // Track resumed entries before removing their old records, so a crash during
    // recovery cannot lose work. Paused entries intentionally stay recoverable.
    this.#journal.completeRecovery([
      ...plan.resume,
      ...plan.interrupted,
      ...plan.expired,
    ].map((entry) => entry.id))
    if (summary) this.#deps.log.info(`app queue journal: ${summary}`)
  }

  hasActiveTask(): boolean {
    return [...this.#tasks.values()].some(
      (task) => task.key === this.#appKey && (task.status === "queued" || task.status === "running"),
    )
  }

  /** Telegram answers "任务执行中，请先停止" instead of rewriting session state under a job. */
  requireIdle(what: string): void {
    if (this.hasActiveTask()) throw new ApiError(409, `任务执行中，请先停止当前任务再${what}`)
  }

  /** Queued-but-not-started tasks for this session, the same measure Telegram's cap uses. */
  waitingCount(): number {
    let waiting = 0
    for (const task of this.#tasks.values()) {
      if (task.key === this.#appKey && task.status === "queued") waiting += 1
    }
    return waiting
  }

  /** Accepts the client's attachment list: base64-decodable, sane names/mimes, at most 4 files. */
  parseAttachments(raw: unknown): ApiAttachment[] | undefined {
    if (raw === undefined || raw === null) return undefined
    if (!Array.isArray(raw)) throw new ApiError(400, "attachments 必须是数组")
    if (raw.length > MAX_API_ATTACHMENTS) {
      throw new ApiError(400, `附件最多 ${MAX_API_ATTACHMENTS} 个`)
    }
    const parsed = raw.map((item) => {
      if (!item || typeof item !== "object") throw new ApiError(400, "附件项必须是 {name, mime, data} 对象")
      const record = item as Record<string, unknown>
      const name = typeof record.name === "string" ? record.name.trim().slice(0, 200) : ""
      const mime = typeof record.mime === "string" ? record.mime.trim().slice(0, 100) : ""
      const data = typeof record.data === "string" ? record.data : ""
      if (!name || !data) throw new ApiError(400, "附件缺少 name 或 data")
      if (!MIME_RE.test(mime)) throw new ApiError(400, `附件 ${name} 的 mime 无效`)
      const stripped = data.replace(/\s+/g, "")
      // Unpadded base64 is valid, except that a four-symbol group can never carry one byte.
      // A padded payload must complete a four-symbol group.
      if (
        !BASE64_RE.test(stripped) ||
        stripped.length % 4 === 1 ||
        (stripped.includes("=") && stripped.length % 4 !== 0)
      ) {
        throw new ApiError(400, `附件 ${name} 不是合法的 base64`)
      }
      return { name, mime: mime.toLowerCase(), data: stripped }
    })
    return parsed.length > 0 ? parsed : undefined
  }

  /** Persists API attachments into the same inbox the Telegram flow uses. */
  #saveAttachments(attachments: ApiAttachment[]): { saved: SavedAttachment[]; failed: string[] } {
    const owner = this.#deps.ownerChatId
    const chatId = (typeof owner === "function" ? owner() : owner) ?? 0
    const saved: SavedAttachment[] = []
    const failed: string[] = []
    for (const att of attachments) {
      try {
        const buffer = Buffer.from(att.data, "base64")
        if (buffer.byteLength === 0) {
          failed.push(`${att.name}: 附件为空`)
          continue
        }
        const stored = saveAttachment(this.#deps.cfg.inboxDir, chatId, att.name, buffer)
        const kind = attachmentKind(att.mime, stored.name)
        const record: SavedAttachment = {
          fileId: "",
          kind,
          name: stored.name,
          mime: att.mime,
          path: stored.path,
          bytes: buffer.byteLength,
        }
        if (isTextAttachment(att.mime, stored.name)) {
          try {
            const { text, truncated } = readTextAttachment(stored.path)
            record.text = text
            record.truncated = truncated
          } catch {
            // treat as binary if decoding fails
          }
        }
        saved.push(record)
      } catch (err) {
        failed.push(`${att.name}: ${err instanceof Error ? err.message : String(err)}`)
      }
    }
    pruneInbox(this.#deps.cfg.inboxDir)
    return { saved, failed }
  }

  /**
   * Streams a multipart task request. Text fields stay small; every file part is
   * written to the inbox as it arrives, so neither the request nor a video is ever
   * held in memory as one Buffer.
   */
  async parseMultipartTask(req: IncomingMessage, boundary: string): Promise<{
    text: string
    engine?: string
    model?: string
    mode: TaskMode
    attachments?: SavedAttachment[]
    failed: string[]
  }> {
    const fields = new Map<string, string>()
    const owner = this.#deps.ownerChatId
    const chatId = (typeof owner === "function" ? owner() : owner) ?? 0
    const attachments: SavedAttachment[] = []
    const failed: string[] = []
    let fileCount = 0
    try {
      for await (const part of multipartParts(req, boundary)) {
        if (part.filename === undefined) {
          fields.set(part.name, (await readMultipartPart(part.data)).toString("utf8").trim())
          continue
        }
        const index = /^file(\d+)$/.exec(part.name)?.[1]
        if (index === undefined) {
          await drainMultipartPart(part.data)
          continue
        }
        fileCount += 1
        if (fileCount > MAX_API_ATTACHMENTS) {
          // Drain this part without buffering so the parser reaches the boundary cleanly.
          await drainMultipartPart(part.data)
          throw new ApiError(400, `附件最多 ${MAX_API_ATTACHMENTS} 个`)
        }

        const name = part.filename || `file${index}.bin`
        const mime = part.contentType?.trim() || "application/octet-stream"
        if (!MIME_RE.test(mime)) {
          failed.push(`${name}: mime 无效`)
          await drainMultipartPart(part.data)
          continue
        }
        try {
          const stored = await saveAttachmentStream(this.#deps.cfg.inboxDir, chatId, name, part.data)
          const kind = attachmentKind(mime, stored.name)
          const record: SavedAttachment = {
            fileId: "",
            kind,
            name: stored.name,
            mime: mime.toLowerCase(),
            path: stored.path,
            bytes: stored.bytes,
          }
          if (isTextAttachment(mime, stored.name)) {
            try {
              const { text: inline, truncated } = readTextAttachment(stored.path)
              record.text = inline
              record.truncated = truncated
            } catch {
              // binary fallback
            }
          }
          attachments.push(record)
        } catch (err) {
          failed.push(`${name}: ${err instanceof Error ? err.message : String(err)}`)
        }
      }

      const text = fields.get("text") ?? ""
      const engine = fields.get("engine") || undefined
      const model = fields.get("model") || undefined
      const rawMode = fields.get("mode")
      if (rawMode !== undefined && rawMode !== "run" && rawMode !== "dry-run") {
        throw new ApiError(400, "mode 只能是 run 或 dry-run")
      }
      const mode: TaskMode = rawMode === "dry-run" ? "dry-run" : "run"
      if (text.length > 12_000) {
        throw new ApiError(400, "消息太长（上限 12000 字），请分段发送")
      }
      // A bad engine/model pin must not leave this request's uploads behind.
      await this.#select(engine, model, mode)
      pruneInbox(this.#deps.cfg.inboxDir)
      return {
        text,
        engine,
        model,
        mode,
        attachments: attachments.length > 0 ? attachments : undefined,
        failed,
      }
    } catch (err) {
      this.#discardSaved(attachments)
      throw err
    }
  }

  /** Deletes only this submit's newly-written inbox files after a later rejection. */
  #discardSaved(attachments: SavedAttachment[] | undefined): void {
    for (const item of attachments ?? []) {
      try {
        unlinkSync(item.path)
      } catch {
        // already pruned or never created
      }
    }
  }

  /** Submits already-persisted attachments, used by the multipart and retry paths. */
  async submitSaved(
    text: string,
    engineOverride?: string,
    modelOverride?: string,
    saved?: SavedAttachment[],
    failed: string[] = [],
    discardOnError = true,
    mode: TaskMode = "run",
  ): Promise<ApiTask> {
    try {
      this.#guardNotFrozen()
      if (this.waitingCount() >= MAX_API_QUEUE) {
        throw new ApiError(409, `待处理消息过多（最多排队 ${MAX_API_QUEUE} 条），请等待当前任务完成或发送 /stop 取消。`)
      }
      const selection = await this.#select(engineOverride, modelOverride, mode)
      const promptText = failed.length > 0 ? [text, `[附件处理失败]\n${failed.join("\n")}`].filter(Boolean).join("\n\n") : text
      return this.#submit(text, modelOverride, saved ?? [], promptText, selection, mode)
    } catch (err) {
      if (discardOnError) this.#discardSaved(saved)
      throw err
    }
  }

  async submit(text: string, engineOverride?: string, modelOverride?: string, attachments?: ApiAttachment[], mode: TaskMode = "run"): Promise<ApiTask> {
    this.#guardNotFrozen()
    if (this.waitingCount() >= MAX_API_QUEUE) {
      throw new ApiError(409, `待处理消息过多（最多排队 ${MAX_API_QUEUE} 条），请等待当前任务完成或发送 /stop 取消。`)
    }
    const selection = await this.#select(engineOverride, modelOverride, mode)
    const { saved: savedAttachments, failed: saveFailed } = attachments
      ? this.#saveAttachments(attachments)
      : { saved: [], failed: [] }
    const promptText =
      saveFailed.length > 0 ? [text, `[附件处理失败]\n${saveFailed.join("\n")}`].filter(Boolean).join("\n\n") : text
    return this.#submit(text, modelOverride, savedAttachments, promptText, selection, mode)
  }

  /** Validates the engine and model pin before any upload is persisted. */
  async #select(engineOverride: string | undefined, modelOverride: string | undefined, mode: TaskMode): Promise<{
    engine: string
    autoEngine: boolean
    cliModel?: string
    modelRef?: ResolvedModel
  }> {
    const explicitEngine = engineOverride?.trim() || this.#deps.store.getExplicitEngine(this.#appKey)
    const engine = explicitEngine ?? "opencode"
    const autoEngine = explicitEngine === undefined
    const profile = engine === "opencode" ? undefined : this.#deps.agents.registry.get(engine)
    if (!profile && engine !== "opencode") throw new ApiError(400, `未知的 Agent 引擎：${engine}`)
    if (mode === "dry-run" && engine !== "opencode") {
      throw new ApiError(400, "只读演练目前仅支持 OpenCode 引擎；CLI 引擎无法在服务端强制只读，请先切换到 OpenCode。")
    }
    let modelRef: ResolvedModel | undefined
    let cliModel: string | undefined
    if (modelOverride) {
      if (engine === "opencode") {
        try {
          const info = this.#deps.models.resolveModel(modelOverride)
          modelRef = { providerID: info.providerID, modelID: info.modelID, label: info.label }
        } catch (err) {
          throw new ApiError(400, err instanceof Error ? err.message : `未识别的模型：${modelOverride}`)
        }
      } else {
        const catalog = this.#deps.agentModels
        const resolved = catalog ? await catalog.list(engine) : undefined
        const chosen = catalog
          ? catalog.resolve(engine, modelOverride)
          : this.#deps.agents.registry.resolveModel(engine, modelOverride)
        if (!chosen) {
          const detail = resolved?.hint ? `（${resolved.hint}）` : ""
          throw new ApiError(400, `未知的模型：${modelOverride}${detail}。可直接传模型 ID。`)
        }
        // Persist the catalog's canonical id (including case), not the user's alias. The
        // CLI receives this value verbatim on every retry and scheduled task.
        cliModel = chosen
      }
    }
    return { engine, autoEngine, cliModel, modelRef }
  }

  #submit(
    text: string,
    modelOverride: string | undefined,
    savedAttachments: SavedAttachment[],
    promptText: string,
    selection: { engine: string; autoEngine: boolean; cliModel?: string; modelRef?: ResolvedModel },
    mode: TaskMode,
  ): ApiTask {
    const id = `t${Date.now().toString(36)}${++this.#sequence}`
    // 历史会话 lists a conversation by its first prompt, whichever path later parks it
    if (text.trim()) this.#deps.store.noteTitle(this.#appKey, text)
    const task: ApiTask = {
      id,
      key: this.#appKey,
      status: "queued",
      runGeneration: 0,
      mode,
      text: promptText,
      engine: selection.engine,
      autoEngine: selection.autoEngine,
      model: selection.cliModel ?? modelOverride,
      modelRef: selection.modelRef,
      createdAt: Date.now(),
      savedAttachments: savedAttachments.length > 0 ? savedAttachments : undefined,
    }
    this.#tasks.set(id, task)
    this.#pruneTasks()
    this.#chain(task)
    return task
  }

  /** Puts a task at the end of its session's line, recorded on disk until it ends. */
  #chain(task: ApiTask): void {
    this.#journal.track(task.id, storedTask(task), task.createdAt)
    const chainGeneration = task.runGeneration ?? 0
    const previous = this.#queues.get(task.key) ?? Promise.resolve()
    const run = previous.then(() => this.#runTask(task), () => this.#runTask(task))
    this.#queues.set(task.key, run)
    const cleanup = (): void => {
      if (this.#queues.get(task.key) === run) this.#queues.delete(task.key)
      // A paused task may be resumed before its aborted run reaches cleanup. The old
      // run must not checkpoint or finish the journal entry owned by the new generation.
      if ((task.runGeneration ?? 0) !== chainGeneration) return
      if (task.status === "paused") this.#journal.checkpoint(task.id, storedTask(task), task.pausedAt ?? task.createdAt)
      else this.#journal.finished(task.id)
    }
    run.then(cleanup, cleanup)
  }

  async #runTask(task: ApiTask): Promise<void> {
    if (task.status === "cancelled" || task.status === "paused") return
    const runGeneration = task.runGeneration ?? 0
    if (this.#freeze?.isFrozen) {
      this.#pauseTask(task, `全局冻结：${this.#freeze.status.reason ?? "应急冻结"}`)
      return
    }

    // A brand-new session has no explicit engine and therefore starts on OpenCode. If that
    // engine cannot run (uninstalled, server down, or a CLI whose binary disappeared), every
    // task would fail in milliseconds before any model is reached. Only an implicit choice
    // may be replaced; a user who picked an engine keeps it, so the error stays truthful.
    if (task.autoEngine && !task.model && (task.mode ?? "run") !== "dry-run") {
      const choice = await resolveUsableEngine({
        engine: task.engine,
        explicit: false,
        registry: this.#deps.agents.registry,
        opencodeHealthy: () => this.#opencodeHealth.isHealthy(),
      })
      if (choice.engine !== task.engine) {
        task.engine = choice.engine
        task.engineNote = choice.note
      }
      // The health probe above can take seconds, and /stop or 清空排队 during it marks the task
      // cancelled. Going on would flip it back to running and spend an Agent run nobody wants.
      if (this.#isCancelled(task)) return
    }
    if ((task.runGeneration ?? 0) !== runGeneration || task.pauseRequested || this.#freeze?.isFrozen) {
      if (this.#freeze?.isFrozen) this.#pauseTask(task, `全局冻结：${this.#freeze.status.reason ?? "应急冻结"}`)
      return
    }
    task.status = "running"
    task.startedAt = Date.now()
    this.#journal.started(task.id)
    this.#emitTask(task, true)
    const controller = new AbortController()
    task.controller = controller
    const engine = task.engine
    const isOpencode = engine === "opencode"
    const started = Date.now()
    const taskMode = task.mode ?? "run"
    let staleRun = false
    let dryRunChanged = false
    let outcome: UsageOutcome = "failed"
    let modelLabel: string | undefined
    let failureDetail: string | undefined
    let tokenUsage: import("./tokenUsage.js").TokenUsage | undefined

    try {
      let opencodeModel: ResolvedModel | undefined
      if (!isOpencode) {
        const profile = this.#deps.agents.registry.get(engine)
        if (!profile) throw new Error(`未知的 Agent 引擎：${engine}`)
        const resolvedModel = task.model ?? this.#deps.store.getCliModel(task.key, engine)
        modelLabel = resolvedModel ? this.#deps.agents.registry.modelLabel(engine, resolvedModel) : undefined
        task.model = task.model ?? resolvedModel
      } else {
        opencodeModel = task.modelRef ?? resolveOpencodeModel(this.#deps.store, task.key)
        modelLabel = opencodeModel?.label
      }

      let input: { text: string; files: PromptFile[] } = { text: task.resumeText ?? task.text, files: [] }
      if (task.savedAttachments?.length) {
        const caps = isOpencode ? await this.#deps.oc.inputCapabilities(opencodeModel) : undefined
        const stt = await applyStt(
          task.savedAttachments,
          { stt: this.#deps.cfg.stt, modelCapabilities: caps },
          { signal: controller.signal },
        )
        input = buildAttachmentSections(task.resumeText ?? task.text, { saved: stt.saved, failed: stt.errors, modelCapabilities: caps })
      }

      const reply = await callEngine(this.#engineDeps, {
        key: task.key,
        engine,
        text: input.text,
        files: input.files,
        model: opencodeModel,
        cliModel: isOpencode ? undefined : (task.model ?? undefined),
        mode: taskMode,
        signal: controller.signal,
        onProgress: (summary) => {
          if ((task.runGeneration ?? 0) !== runGeneration) return
          task.progress = maskSecretValues(summary)
          this.#emitTask(task)
        },
        // Pushed through the same throttled SSE frames as progress, so a fast stream costs at
        // most four frames a second
        onDraft: (text) => {
          if ((task.runGeneration ?? 0) !== runGeneration) return
          task.partial = maskSecretValues(text)
          this.#emitTask(task)
        },
        onUsage: (u) => { tokenUsage = u },
        onWorkspaceSnapshot: (snapshot) => {
          if ((task.runGeneration ?? 0) !== runGeneration) return
          task.workspaceSnapshot = snapshot
        },
        onWorkspaceChanges: (summary) => {
          if ((task.runGeneration ?? 0) !== runGeneration) return
          if (taskMode === "dry-run") dryRunChanged = true
          task.checkpoint = task.checkpoint ? { ...task.checkpoint, workspace: summary } : undefined
        },
      })
      if ((task.runGeneration ?? 0) !== runGeneration || task.pauseRequested) {
        staleRun = true
        outcome = "cancelled"
        failureDetail = "任务已暂停；旧执行结果未写入任务状态"
        return
      }
      // `[[secret: NAME]]` becomes a card in the App instead of text the user has to decode
      const asked = extractSecretRequests(reply)
      const settled = this.#settleReply(asked.text)
      const vault = activeSecretVault()
      if (asked.requests.length > 0) {
        task.secretRequests = asked.requests.map((request) => ({ ...request, provided: vault?.has(task.key, request.name) ?? false }))
      }
      task.reply = maskSecretValues(settled.text)
      task.media = settled.media
      if (taskMode === "dry-run" && dryRunChanged) {
        task.status = "failed"
        task.errorCode = "DRY_RUN_NOT_READ_ONLY"
        task.error = "只读演练期间检测到工作区改动；为保护仓库，本次演练标记为失败，请检查 /diff。"
        failureDetail = task.error
        outcome = "failed"
      } else {
        task.status = "done"
        outcome = "ok"
      }
    } catch (err) {
      const detail = err instanceof Error ? err.message : String(err)
      const safeDetail = maskSecretValues(detail)
      staleRun = (task.runGeneration ?? 0) !== runGeneration
      if (staleRun) {
        outcome = "cancelled"
        failureDetail = "任务已暂停；旧执行未覆盖新状态"
      } else if (task.pauseRequested) {
        this.#pauseTask(task, task.checkpoint?.reason ?? "用户暂停")
        outcome = "cancelled"
        failureDetail = "任务已暂停并保存检查点"
      } else if (/已取消当前任务/.test(detail)) {
        task.status = "cancelled"
        task.errorCode = "TASK_CANCELLED"
        failureDetail = redactSecrets(safeDetail).replace(/\s+/g, " ").slice(0, 300)
        outcome = "cancelled"
      } else {
        task.status = "failed"
        task.error = redactSecrets(safeDetail).slice(0, 2000)
        task.errorCode = classifyTaskError(detail)
        failureDetail = task.error
      }
    } finally {
      if (!staleRun && (task.runGeneration ?? 0) === runGeneration) {
        task.finishedAt = Date.now()
        task.controller = undefined
        if (!task.pauseRequested) task.partial = undefined
        task.resumeText = undefined
        task.workspaceSnapshot = undefined
      }
      const promptForLog = maskSecretValues(task.text || this.#attachmentSummary(task.savedAttachments))
      const elapsedMs = Date.now() - started
      this.#deps.usage.record(task.key, { engine, model: modelLabel, ms: elapsedMs, outcome, tokens: tokenUsage })
      this.#deps.history.record(task.key, {
        prompt: promptForLog, engine, model: modelLabel, ms: elapsedMs, outcome,
        errorCode: outcome === "ok" ? undefined : (task.errorCode ?? classifyTaskError(failureDetail ?? "")),
        detail: failureDetail, scheduled: false,
      })
      if (this.#deps.transcripts && outcome === "ok") {
        this.#deps.transcripts.append(task.key, { role: "user", text: promptForLog, engine, model: modelLabel })
        this.#deps.transcripts.append(task.key, { role: "assistant", text: task.reply ?? "", engine, model: modelLabel })
      }
      if (this.#deps.settings?.notifyChatOnAppTask && this.#deps.notifyOwner && outcome !== "cancelled") {
        void this.#deps.notifyOwner(formatAppTaskNotice({ engine, model: modelLabel, ms: elapsedMs, outcome, prompt: promptForLog, reply: task.reply, error: failureDetail })).catch(() => {})
      }
      logApiTaskTerminal(
        {
          log: this.#deps.log,
          mask: maskSecretValues,
          session: (engine) => this.#deps.store.getCliSession(task.key, engine) ?? this.#deps.store.get(task.key),
        },
        task,
        outcome,
        failureDetail,
        started,
      )
      // One terminal snapshot for the execution that still owns the task.
      if (!staleRun && (task.runGeneration ?? 0) === runGeneration) this.#emitTask(task, true)
    }
  }

  /** History label for an attachment-only task, which has no prompt text of its own. */
  #attachmentSummary(attachments?: SavedAttachment[]): string {
    const kinds: string[] = []
    for (const item of attachments ?? []) {
      const kind = item.kind === "image" ? "图片" : item.kind === "audio" ? "语音" : item.kind === "video" ? "视频" : item.mime === "application/pdf" ? "PDF" : "文件"
      if (!kinds.includes(kind)) kinds.push(kind)
    }
    return kinds.length > 0 ? `（${kinds.join("、")}）` : ""
  }

  /**
   * A queued task never entered #runTask, so it has no terminal log and no error code yet.
   * Record both here: otherwise the App shows a bare "已停止" with no diagnosis and an
   * operator grepping bot.log sees nothing at all for the message the user just cancelled.
   */
  /** A call, not an inline comparison: TypeScript keeps an earlier status check narrowed across an await. */
  #isCancelled(task: ApiTask): boolean {
    return task.status === "cancelled"
  }

  #cancelQueued(task: ApiTask): void {
    this.#journal.finished(task.id)
    task.status = "cancelled"
    task.errorCode = "TASK_CANCELLED"
    task.finishedAt = Date.now()
    logApiTaskTerminal(
      {
        log: this.#deps.log,
        session: (engine) => this.#deps.store.getCliSession(task.key, engine) ?? this.#deps.store.get(task.key),
      },
      task,
      "cancelled",
      undefined,
      task.createdAt,
    )
    this.#emitTask(task, true)
  }

  /** Telegram's 「清空排队」: drops queued tasks only, leaving the running one alone. */
  clearQueue(): { cleared: string[] } {
    const cleared: string[] = []
    for (const task of this.#tasks.values()) {
      if (task.key !== this.#appKey || task.status !== "queued") continue
      this.#cancelQueued(task)
      cleared.push(task.id)
    }
    return { cleared }
  }

  stopAll(): { stopped: string[] } {
    const stopped: string[] = []
    for (const task of this.#tasks.values()) {
      if (task.key !== this.#appKey) continue
      if (task.status === "queued") {
        this.#cancelQueued(task)
        stopped.push(task.id)
      } else if (task.status === "running") {
        task.controller?.abort()
        stopped.push(task.id)
      } else if (task.status === "paused") {
        this.#journal.dropPaused((payload) => payload.id === task.id)
        task.status = "cancelled"
        task.errorCode = "TASK_CANCELLED"
        task.finishedAt = Date.now()
        stopped.push(task.id)
      }
    }
    return { stopped }
  }

  get #engineDeps(): EngineCallDeps {
    return {
      oc: this.#deps.oc,
      agents: this.#deps.agents,
      store: this.#deps.store,
      log: this.#deps.log,
      opencodeAgent: this.#deps.cfg.opencode.agent ?? "assistant",
      taskTimeoutMs: this.#deps.cfg.taskTimeoutMs,
      taskMaxTimeoutMs: this.#deps.cfg.taskMaxTimeoutMs,
    }
  }

  /**
   * Pushes a task snapshot to its SSE subscribers. Progress lines can arrive
   * hundreds of times a second for verbose CLI output, so non-terminal updates
   * are throttled; status transitions always go out immediately.
   */
  #emitTask(task: ApiTask, immediate = false): void {
    const listeners = this.#taskListeners.get(task.id)
    if (!listeners || listeners.size === 0) return
    const now = Date.now()
    if (!immediate) {
      const last = this.#lastEmit.get(task.id) ?? 0
      if (now - last < 250) return
    }
    this.#lastEmit.set(task.id, now)
    const payload = JSON.stringify({ task: this.view(task) })
    for (const listener of listeners) {
      try {
        listener(payload)
      } catch {
        // A broken subscriber is dropped by its own close handler
      }
    }
    const terminal = task.status === "done" || task.status === "failed" || task.status === "cancelled" || task.status === "paused"
    if (terminal) {
      this.#taskListeners.delete(task.id)
      this.#lastEmit.delete(task.id)
    }
  }

  /** Renders the task as a server-sent-events response; ends on the terminal state. */
  streamEvents(ctx: ApiRequestContext, task: ApiTask): void {
    const { req, res } = ctx
    res.writeHead(200, {
      "content-type": "text/event-stream; charset=utf-8",
      "cache-control": "no-cache, no-transform",
      "x-content-type-options": "nosniff",
      connection: "keep-alive",
      // nginx and friends must not buffer the stream
      "x-accel-buffering": "no",
    })
    let closed = false
    // Backpressure: every frame is a full task snapshot, so while the socket is not draining
    // (a slow or stalled phone) only the newest frame is kept and older ones are dropped. Writing
    // each one regardless used to queue every progress snapshot in memory for as long as the
    // client stayed connected.
    let blocked = false
    let latest: string | undefined
    let endAfterDrain = false
    const send = (chunk: string): void => {
      if (closed) return
      if (blocked) {
        // A heartbeat is pointless while frames are already waiting to go out
        if (chunk.startsWith("data:")) latest = chunk
        return
      }
      if (!res.write(chunk)) blocked = true
    }
    const onDrain = (): void => {
      blocked = false
      const next = latest
      latest = undefined
      if (next !== undefined) send(next)
      if (!blocked && endAfterDrain) cleanup()
    }
    const listener = (payload: string): void => {
      if (closed) return
      send(`data: ${payload}\n\n`)
      // The emitter drops the listener set on terminal states; end the response so the client
      // sees a clean stream close instead of waiting for a heartbeat. This reads the task's own
      // state rather than pattern-matching the serialized frame: today the frame's escaping keeps
      // a CLI that prints {"status":"done"} from matching, but any change to how the frame is
      // built would turn that coincidence into a live stream cut at its first frame.
      if (task.status === "done" || task.status === "failed" || task.status === "cancelled" || task.status === "paused") {
        // The terminal frame may still be waiting for drain; end only once it is flushed
        if (blocked) endAfterDrain = true
        else cleanup()
      }
    }
    const heartbeat = setInterval(() => send(": ping\n\n"), 15_000)
    const cleanup = (): void => {
      if (closed) return
      closed = true
      latest = undefined
      clearInterval(heartbeat)
      res.off("drain", onDrain)
      const listeners = this.#taskListeners.get(task.id)
      if (listeners) {
        listeners.delete(listener)
        if (listeners.size === 0) this.#taskListeners.delete(task.id)
      }
      if (!res.writableEnded && !res.destroyed) res.end()
    }
    res.on("drain", onDrain)
    // A response can fail or close on its own (socket reset, proxy timeout) without the request
    // emitting anything; without these the listener and heartbeat would outlive the connection.
    req.on("close", cleanup)
    req.on("error", cleanup)
    res.on("close", cleanup)
    res.on("error", cleanup)

    const listeners = this.#taskListeners.get(task.id) ?? new Set()
    listeners.add(listener)
    this.#taskListeners.set(task.id, listeners)
    // Replay the current state first so late subscribers skip the polling round-trip
    send(`data: ${JSON.stringify({ task: this.view(task) })}\n\n`)
  }

  /** Live SSE subscribers across all tasks; lets tests prove a closed stream was released. */
  get streamSubscribers(): number {
    let count = 0
    for (const listeners of this.#taskListeners.values()) count += listeners.size
    return count
  }

  view(task: ApiTask): ApiTaskView {
    const { controller: _controller, key: _key, autoEngine: _autoEngine, savedAttachments, media, pauseRequested: _pauseRequested, runGeneration: _runGeneration, resumeText: _resumeText, workspaceSnapshot: _workspaceSnapshot, ...view } = task
    // A value given through 安全输入 never goes back out, whatever the Agent echoed
    const mask = (text?: string): string | undefined => (text === undefined ? undefined : maskSecretValues(text))
    return {
      ...view,
      reply: mask(view.reply),
      partial: mask(view.partial),
      progress: mask(view.progress),
      error: mask(view.error),
      mode: task.mode ?? "run",
      resumeCount: task.resumeCount ?? 0,
      canResume: task.status === "paused",
      ...(savedAttachments?.length ? { attachmentCount: savedAttachments.length } : {}),
      ...(media?.length
        ? {
            media: media.map((item, index) => ({
              index,
              kind: item.kind,
              label: mediaLabel(item.kind),
              name: item.name,
              size: item.size,
              remote: item.remote,
            })),
          }
        : {}),
    }
  }

  /** Strips media directives from the reply and resolves what Telegram would send. */
  #settleReply(reply: string): { text: string; media: ApiTaskMedia[] } {
    const { parts, dropped } = parseReply(reply)
    let text = parts.filter((part) => part.type === "text").map((part) => part.text).join("\n")
    const media: ApiTaskMedia[] = []
    const warnings: string[] = []
    for (const part of parts) {
      if (part.type !== "media") continue
      try {
        const resolved = resolveMedia(part.kind, part.target, this.#deps.cfg.outboxDir, this.#deps.cfg.maxMediaBytes)
        media.push({
          kind: part.kind,
          name: resolved.name,
          size: resolved.size,
          remote: resolved.isUrl,
          target: resolved.target,
        })
      } catch (err) {
        const detail = redactSecrets(err instanceof Error ? err.message : String(err))
        this.#deps.log.warn(`api media skipped (${part.kind}): ${detail}`)
        // Telegram sends "⚠️ 图片发送失败：…" as its own message. Silence here would leave the
        // App with an answer that just stops short of the attachment the user asked for.
        warnings.push(`⚠️ ${mediaLabel(part.kind)}发送失败：${detail}`)
      }
    }
    if (dropped > 0) warnings.push(`⚠️ 有 ${dropped} 个附件标记无法识别或超出 5 个上限，已忽略`)
    if (warnings.length > 0) text = [text, ...warnings].filter(Boolean).join("\n")
    return { text, media }
  }

  /** Streams one media item produced by a finished task; same auth as every other endpoint. */
  async sendMedia(ctx: ApiRequestContext, id: string, index: number): Promise<void> {
    const task = this.#tasks.get(id)
    if (!task || task.key !== this.#appKey) throw new ApiError(404, "任务不存在或已被清理")
    const item = Number.isInteger(index) ? task.media?.[index] : undefined
    if (!item) throw new ApiError(404, "媒体不存在")

    let data: Buffer
    if (item.remote) {
      const fetchMedia = this.#deps.fetchMedia
      if (!fetchMedia) throw new ApiError(503, "服务端未启用远程媒体下载")
      try {
        data = await fetchMedia(item.target)
      } catch (err) {
        throw new ApiError(
          502,
          `获取远程媒体失败：${redactSecrets(err instanceof Error ? err.message : String(err))}`,
        )
      }
    } else {
      // Re-run containment, type and size checks on current outbox path before reading.
      let resolved: ReturnType<typeof resolveMedia>
      try {
        resolved = resolveMedia(item.kind, item.target, this.#deps.cfg.outboxDir, this.#deps.cfg.maxMediaBytes)
      } catch (err) {
        const detail = err instanceof Error ? err.message : String(err)
        if (detail.includes("不存在")) throw new ApiError(410, "媒体文件已从 outbox 清理")
        if (detail.includes("超过")) throw new ApiError(413, detail)
        throw new ApiError(410, `媒体文件已不可用：${detail}`)
      }
      try {
        data = readFileSync(resolved.hostPath ?? resolved.target)
      } catch (err) {
        const code = (err as NodeJS.ErrnoException).code
        if (code === "ENOENT" || code === "ENOTDIR") throw new ApiError(410, "媒体文件已从 outbox 清理")
        throw err
      }
    }

    const mime = mimeForName(item.name)
    const disposition = mime === "image/svg+xml" || mime === "text/html" ? "attachment" : "inline"
    ctx.res.writeHead(200, {
      "Content-Type": mime,
      "Content-Length": String(data.byteLength),
      "Content-Disposition": `${disposition}; filename*=UTF-8''${encodeURIComponent(item.name)}`,
      "Cache-Control": "private, max-age=300",
      "Content-Security-Policy": "sandbox; default-src 'none'",
      "X-Content-Type-Options": "nosniff",
    })
    ctx.res.end(data)
  }

  #pruneTasks(): void {
    if (this.#tasks.size <= MAX_TASK_RECORDS) return
    const finished = [...this.#tasks.values()]
      .filter((task) => task.status !== "queued" && task.status !== "running")
      .sort((a, b) => (a.finishedAt ?? a.createdAt) - (b.finishedAt ?? b.createdAt))
    for (const task of finished) {
      if (this.#tasks.size <= MAX_TASK_RECORDS) break
      this.#tasks.delete(task.id)
      // Pending SSE subscribers and throttle timestamps are keyed by task id too.
      this.#taskListeners.delete(task.id)
      this.#lastEmit.delete(task.id)
    }
  }


  get(id: string): ApiTask | undefined {
    return this.#tasks.get(id)
  }

  list(limit: number): ApiTask[] {
    return [...this.#tasks.values()].sort((a, b) => b.createdAt - a.createdAt).slice(0, limit)
  }

  queue(): ApiTask[] {
    return [...this.#tasks.values()]
      .filter((task) => task.key === this.#appKey && (task.status === "queued" || task.status === "running"))
      .sort((a, b) => a.createdAt - b.createdAt)
  }

  activeTasks(): ApiTask[] {
    return [...this.#tasks.values()].filter((task) => task.status === "queued" || task.status === "running")
  }

  /** Pauses a queued task immediately, or asks a running task to stop at the next safe boundary. */
  pauseTask(id: string): ApiTask {
    const task = this.#tasks.get(id)
    if (!task || task.key !== this.#appKey) throw new ApiError(404, "任务不存在或已被清理")
    if (task.status === "paused") return task
    if (task.status !== "queued" && task.status !== "running") throw new ApiError(409, "任务已经结束，无法暂停")
    this.#pauseTask(task, "用户暂停")
    return task
  }

  /** Requeues the same task id from its checkpoint. */
  resumeTask(id: string): ApiTask {
    this.#guardNotFrozen()
    const task = this.#tasks.get(id)
    if (!task || task.key !== this.#appKey) throw new ApiError(404, "任务不存在或已被清理")
    if (task.status !== "paused") throw new ApiError(409, "只有已暂停的任务可以继续")
    if (this.waitingCount() >= MAX_API_QUEUE) {
      throw new ApiError(409, `待处理消息过多（最多排队 ${MAX_API_QUEUE} 条），请等待当前任务完成。`)
    }
    const checkpoint = task.checkpoint ?? { pausedAt: Date.now(), reason: "检查点" }
    task.resumeCount = (task.resumeCount ?? 0) + 1
    task.resumeText = buildResumePrompt(task.text, checkpoint, task.resumeCount)
    task.pauseRequested = false
    task.status = "queued"
    task.error = undefined
    task.errorCode = undefined
    task.finishedAt = undefined
    task.pausedAt = undefined
    task.partial = checkpoint.partial
    task.progress = "已从检查点排队，准备继续"
    this.#journal.track(task.id, storedTask(task), task.createdAt)
    this.#journal.completeRecovery([task.id])
    this.#chain(task)
    this.#emitTask(task, true)
    return task
  }

  /** Emergency pause: keep every runnable task as a resumable checkpoint. */
  pauseAll(reason: string): { paused: string[] } {
    const paused: string[] = []
    for (const task of this.#tasks.values()) {
      if (task.key !== this.#appKey) continue
      if (task.status === "queued" || task.status === "running") {
        this.#pauseTask(task, reason)
        paused.push(task.id)
      }
    }
    return { paused }
  }

  #guardNotFrozen(): void {
    if (this.#freeze?.isFrozen) {
      throw new ApiError(409, `系统已全局冻结（${this.#freeze.status.reason ?? "应急冻结"}），请先解除冻结。`)
    }
  }

  #pauseTask(task: ApiTask, reason: string): void {
    if (task.status === "cancelled" || task.status === "done" || task.status === "failed" || task.status === "paused") return
    const now = Date.now()
    let workspace: string | undefined
    if (task.workspaceSnapshot) {
      try {
        workspace = workspaceChanges.finish(task.key, task.workspaceSnapshot, task.engine)
      } catch (err) {
        this.#deps.log.warn("failed to capture paused workspace:", err instanceof Error ? err.message : String(err))
      }
    }
    task.runGeneration = (task.runGeneration ?? 0) + 1
    task.pauseRequested = true
    task.pausedAt = now
    task.checkpoint = {
      pausedAt: now,
      reason,
      ...(task.progress ? { progress: task.progress } : {}),
      ...(task.partial ? { partial: task.partial } : {}),
      ...(workspace ? { workspace } : {}),
    }
    task.status = "paused"
    task.progress = maskSecretValues(reason)
    maskTaskSecretsFn(task)
    task.controller?.abort()
    this.#journal.checkpoint(task.id, storedTask(task), now)
    this.#emitTask(task, true)
  }

  maskTaskSecrets(id: string): void {
    const task = this.#tasks.get(id)
    if (!task || task.key !== this.#appKey) return
    maskTaskSecretsFn(task)
    if (task.status === "paused") this.#journal.checkpoint(task.id, storedTask(task), task.pausedAt ?? task.createdAt)
  }

  get total(): number {
    return this.#tasks.size
  }

  stopTask(id: string): ApiTask {
    const task = this.#tasks.get(id)
    if (!task || task.key !== this.#appKey) throw new ApiError(404, "任务不存在或已被清理")
    if (task.status === "queued") {
      this.#cancelQueued(task)
    } else if (task.status === "running") {
      task.controller?.abort()
    } else if (task.status === "paused") {
      this.#journal.dropPaused((payload) => payload.id === task.id)
      task.status = "cancelled"
      task.errorCode = "TASK_CANCELLED"
      task.finishedAt = Date.now()
      task.pausedAt = undefined
      this.#emitTask(task, true)
    } else {
      throw new ApiError(409, "任务已经结束")
    }
    return task
  }
}
