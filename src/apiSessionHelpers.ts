import type { IncomingMessage, ServerResponse } from "node:http"
import { gzipSync } from "node:zlib"
import type { AgentCliService } from "./agentCli.js"
import type { AgentCustomModelStore } from "./agentCustomModels.js"
import type { AgentModelCatalog } from "./agentModelCatalog.js"
import { ApiError } from "./apiCore.js"
import { decryptPayload, encryptPayload, ENC_HEADER, ENC_VERSION } from "./apiCrypto.js"
import { mergeCustomModels } from "./apiPersonal.js"
import type { ApiTaskManager } from "./apiTasks.js"
import type { BotConfig } from "./config.js"
import { resolveOpencodeModel } from "./engineCall.js"
import type { FreezeController } from "./freeze.js"
import type { ModelAdmin } from "./modelAdmin.js"
import { isModelResetWord, resolveModelKey, type ModelInfo } from "./models.js"
import type { Opencode } from "./opencode.js"
import type { OpsService } from "./ops.js"
import type { SessionStore } from "./store.js"
import type { UsageStore } from "./usage.js"

/** Base64 inflates by 4/3; the extra megabyte covers the prompt text and JSON framing. */
export function defaultJsonBodyLimit(maxMediaBytes: number): number {
  return Math.ceil((maxMediaBytes * 4 * 4) / 3) + 1024 * 1024
}

export interface ApiSessionHelperDeps {
  appKey: string
  cfg: BotConfig
  store: SessionStore
  agents: AgentCliService
  oc: Opencode
  models: ModelAdmin
  agentModels: AgentModelCatalog
  customModels: AgentCustomModelStore
  usage: UsageStore
  taskManager: ApiTaskManager
  ops?: OpsService
  freeze?: FreezeController
  version?: string
  timezone: () => string
  ownerChatId: () => number | undefined
  ownerUserId: () => number | undefined
  requireIdle: (what: string) => void
}

export function resetAllCliSessions(deps: Pick<ApiSessionHelperDeps, "appKey" | "agents" | "store">): void {
  for (const profile of deps.agents.registry.list()) {
    deps.store.clearCliSession(deps.appKey, profile.id)
  }
}

/** Copies engine, model and working directory from another session onto `appKey`. */
export function adoptSessionState(
  deps: Pick<ApiSessionHelperDeps, "appKey" | "agents" | "store">,
  from: string,
): string[] {
  const { store, appKey } = deps
  const changed: string[] = []
  const engine = store.getEngine(from)
  if (store.getEngine(appKey) !== engine) {
    store.setEngine(appKey, engine)
    changed.push(`引擎切换为 ${deps.agents.registry.label(engine)}`)
  }
  if (engine === "opencode") {
    const model = store.getModel(from)
    const own = store.getModel(appKey)
    if (model?.modelID !== own?.modelID || model?.providerID !== own?.providerID) {
      if (model) store.setModel(appKey, model)
      else store.clearModel(appKey)
      changed.push(model ? `模型 ${model.label}` : "清除模型选择")
    }
  } else {
    const model = store.getCliModel(from, engine) ?? ""
    if (model !== (store.getCliModel(appKey, engine) ?? "")) {
      store.setCliModel(appKey, engine, model)
      changed.push(model ? `模型 ${deps.agents.registry.modelLabel(engine, model)}` : "清除该引擎的模型选择")
    }
  }
  const sourceDir = deps.agents.workDir(from)
  if (sourceDir !== deps.agents.workDir(appKey)) {
    store.setDir(appKey, sourceDir)
    resetAllCliSessions(deps)
    changed.push(`工作目录 ${sourceDir}`)
  }
  return changed
}

/** Like `adoptSessionState`, plus carries over the live engine session id and title. */
export function handoffSessionState(
  deps: Pick<ApiSessionHelperDeps, "appKey" | "agents" | "store">,
  from: string,
): string[] {
  const changed = adoptSessionState(deps, from)
  const { store, appKey } = deps
  const engine = store.getEngine(from)
  if (engine === "opencode") {
    const sid = store.get(from)
    if (sid && store.get(appKey) !== sid) {
      store.set(appKey, sid)
      changed.push("延续 OpenCode 上下文")
    }
  } else {
    const sid = store.getCliSession(from, engine)
    if (sid && store.getCliSession(appKey, engine) !== sid) {
      store.setCliSession(appKey, engine, sid)
      changed.push(`延续 ${deps.agents.registry.label(engine)} 上下文`)
    }
  }
  const title = store.getTitle(from)
  if (title && !store.getTitle(appKey)) store.setTitle(appKey, title)
  return changed
}

/** Session state for any key, so the App can also read the Telegram side. */
export function buildSessionView(
  deps: Pick<ApiSessionHelperDeps, "appKey" | "agents" | "store" | "timezone">,
  key = deps.appKey,
): Record<string, unknown> {
  const engine = deps.store.getEngine(key)
  const profile = deps.agents.registry.get(engine)
  const view: Record<string, unknown> = {
    key,
    engine,
    engineLabel: deps.agents.registry.label(engine),
    engineInstalled: engine === "opencode" ? true : Boolean(profile && deps.agents.registry.binPath(profile)),
    timezone: deps.timezone(),
  }
  if (engine === "opencode") {
    const model = resolveOpencodeModel(deps.store, key)
    view.model = model?.label
    view.modelRef = model
    view.hasSession = Boolean(deps.store.get(key))
  } else {
    const model = deps.store.getCliModel(key, engine)
    view.model = model
      ? deps.agents.registry.modelLabel(engine, model)
      : profile?.supportsModel
        ? "由 CLI 决定"
        : "CLI 固定"
    view.hasSession = Boolean(deps.store.getCliSession(key, engine))
    view.workDir = deps.agents.workDir(key)
  }
  return view
}

async function resetActiveSession(deps: Pick<ApiSessionHelperDeps, "appKey" | "store" | "oc">): Promise<void> {
  const engine = deps.store.getEngine(deps.appKey)
  if (engine === "opencode") {
    const old = deps.store.get(deps.appKey)
    if (old) {
      await deps.oc.deleteSession(old).catch(() => {})
      deps.store.clearSession(deps.appKey)
    }
  } else {
    deps.store.clearCliSession(deps.appKey, engine)
  }
}

export async function applySessionModel(
  deps: ApiSessionHelperDeps,
  raw: string,
  forceReset = false,
): Promise<string> {
  deps.requireIdle("切换模型")
  const engine = deps.store.getEngine(deps.appKey)
  const word = raw.trim().toLowerCase()
  let catalog: Awaited<ReturnType<AgentModelCatalog["list"]>> | undefined
  if (engine !== "opencode") {
    const live = await deps.agentModels.list(engine)
    catalog = { ...live, models: mergeCustomModels(live.models, deps.customModels.list(engine)) }
  }
  const declared =
    engine === "opencode"
      ? resolveModelKey(word) !== undefined
      : deps.agentModels.declares(engine, word) ||
        Boolean(deps.agents.registry.get(engine)?.models?.some((m) =>
          [m.id, m.label, ...(m.aliases ?? [])].some((value) => value.toLowerCase() === word),
        ))
  if (forceReset || (!declared && isModelResetWord(word))) {
    if (engine === "opencode") {
      if (!deps.store.clearModel(deps.appKey)) return "本会话没有独立的模型选择，当前由 OpenCode 自身配置决定"
      await resetActiveSession(deps)
      return "已取消本会话的模型选择，之后由 OpenCode 自身配置决定模型（会话上下文已重置）"
    }
    const label = deps.agents.registry.label(engine)
    if (!deps.store.getCliModel(deps.appKey, engine)) {
      return `本会话没有独立的模型选择，当前由 ${label} 自身配置决定`
    }
    deps.store.setCliModel(deps.appKey, engine, "")
    deps.store.clearCliSession(deps.appKey, engine)
    return `已取消本会话的模型选择，之后由 ${label} 自身配置决定模型（会话上下文已重置）`
  }
  if (engine === "opencode") {
    let info: ModelInfo
    try {
      info = deps.models.resolveModel(raw)
    } catch (err) {
      throw new ApiError(400, err instanceof Error ? err.message : "无法识别的模型")
    }
    const current = resolveOpencodeModel(deps.store, deps.appKey)
    if (current?.providerID === info.providerID && current.modelID === info.modelID) {
      return `当前已经是 ${info.label}，无需切换，会话上下文保持不变`
    }
    deps.store.setModel(deps.appKey, { providerID: info.providerID, modelID: info.modelID, label: info.label })
    await resetActiveSession(deps)
    return `模型已切换为 ${info.label}（会话上下文已重置）`
  }
  const resolved =
    deps.agentModels.resolve(engine, raw) ??
    catalog?.models.find((model) =>
      [model.id, model.label, ...(model.aliases ?? [])].some((value) => value.toLowerCase() === word),
    )?.id
  if (!resolved) {
    const detail = catalog?.hint ? `（${catalog.hint}）` : ""
    throw new ApiError(400, `未知的模型：${raw}${detail}。可直接发送 /model <模型ID>。`)
  }
  const label =
    catalog?.models.find((model) => model.id === resolved)?.label ??
    deps.agents.registry.get(engine)?.models?.find((model) => model.id === resolved)?.label ??
    deps.agentModels.label(engine, resolved)
  const current = deps.store.getCliModel(deps.appKey, engine)
  if (current === resolved) {
    return `当前已经是 ${label}，无需切换，会话上下文保持不变`
  }
  deps.store.setCliModel(deps.appKey, engine, resolved)
  deps.store.clearCliSession(deps.appKey, engine)
  return `模型已切换为 ${label}（会话上下文已重置）`
}

export function buildInfoView(deps: ApiSessionHelperDeps): Record<string, unknown> {
  const engine = deps.store.getEngine(deps.appKey)
  const session = buildSessionView(deps)
  const ownerChatId = deps.ownerChatId()
  return {
    version: deps.version ?? null,
    timezone: deps.timezone(),
    engine,
    engineLabel: deps.agents.registry.label(engine),
    model: session.model ?? null,
    sessionId: engine === "opencode" ? (deps.store.get(deps.appKey) ?? null) : null,
    cliSessionId: engine === "opencode" ? null : (deps.store.getCliSession(deps.appKey, engine) ?? null),
    workDir: deps.agents.workDir(deps.appKey),
    chatId: ownerChatId ?? null,
    userId: deps.ownerUserId() ?? ownerChatId ?? null,
    automation: {
      available: Boolean(ownerChatId) || deps.cfg.api.enabled,
      reason: Boolean(ownerChatId) || deps.cfg.api.enabled
        ? null
        : "提醒和定时任务需要一个推送目标：请先在 Telegram 或飞书私聊 Bot 发送 /start，或开启 API_ENABLED 供 App 收取。",
    },
    api: {
      enabled: deps.cfg.api.enabled,
      bind: deps.cfg.api.bind,
      port: deps.cfg.api.port,
      tokenConfigured: true,
    },
  }
}

export async function buildStatusView(deps: ApiSessionHelperDeps): Promise<Record<string, unknown>> {
  const usage = deps.usage.summary(deps.appKey)
  const pending = deps.taskManager.activeTasks()
  return {
    uptimeMs: Math.round(process.uptime() * 1000),
    version: deps.version,
    timezone: deps.timezone(),
    engine: deps.store.getEngine(deps.appKey),
    usageToday: usage.today,
    opencodeReachable: await deps.oc.health(),
    activeTask: pending[0] ? deps.taskManager.view(pending[0]) : undefined,
    tasksTotal: deps.taskManager.total,
    tasksActive: pending.length,
    freeze: deps.freeze?.status,
  }
}

export async function readApiJsonBody(
  req: IncomingMessage,
  opts: {
    encKey?: Buffer
    limit: number
    onKeyMismatch: (req: IncomingMessage) => void
  },
): Promise<Record<string, unknown>> {
  const { encKey, limit } = opts
  const tooLarge = (): ApiError =>
    new ApiError(413, `请求体超过 ${Math.round(limit / 1024 / 1024)}MB 上限；大文件请用 multipart 上传`)
  const declared = Number(req.headers["content-length"])
  if (Number.isFinite(declared) && declared > limit) {
    throw tooLarge()
  }
  const chunks: Buffer[] = []
  let size = 0
  for await (const chunk of req) {
    const data = chunk as Buffer
    size += data.byteLength
    if (size > limit) {
      req.pause()
      throw tooLarge()
    }
    chunks.push(data)
  }
  if (chunks.length === 0) return {}
  const raw = Buffer.concat(chunks)

  const parseObject = (text: string): Record<string, unknown> => {
    try {
      const parsed: unknown = JSON.parse(text)
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) return parsed as Record<string, unknown>
      throw new ApiError(400, "请求体必须是 JSON 对象")
    } catch (err) {
      if (err instanceof ApiError) throw err
      throw new ApiError(400, "请求体不是合法的 JSON")
    }
  }
  if (encKey) {
    let inner: string
    try {
      inner = decryptPayload(encKey, raw.toString("utf8"))
    } catch (err) {
      opts.onKeyMismatch(req)
      throw new ApiError(400, `解密请求体失败：${(err as Error).message}。若服务器刚更换过加密密钥，请在 App 设置里清空密钥或重新扫码。`)
    }
    return parseObject(inner)
  }
  return parseObject(raw.toString("utf8"))
}

export function writeApiJsonResponse(
  res: ServerResponse,
  status: number,
  body: unknown,
  opts: {
    encKey?: Buffer
    gzip: boolean
    extraHeaders?: Record<string, string>
  },
): void {
  let payload = JSON.stringify(body)
  const headers: Record<string, string | number> = {
    "content-type": "application/json; charset=utf-8",
    "cache-control": "no-store",
    "x-content-type-options": "nosniff",
    "x-frame-options": "DENY",
    "referrer-policy": "no-referrer",
    "content-security-policy": "default-src 'none'; frame-ancestors 'none'",
    ...(status === 413 ? { connection: "close" } : {}),
    ...opts.extraHeaders,
  }
  if (opts.encKey) {
    payload = encryptPayload(opts.encKey, payload)
    headers[ENC_HEADER] = ENC_VERSION
  }
  let bytes = Buffer.from(payload)
  if (opts.gzip && bytes.byteLength >= 1024) {
    bytes = gzipSync(bytes)
    headers["content-encoding"] = "gzip"
    headers["vary"] = "Accept-Encoding"
  }
  headers["content-length"] = bytes.byteLength
  res.writeHead(status, headers)
  res.end(bytes)
}
