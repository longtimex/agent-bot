import { createServer, type IncomingMessage, type Server, type ServerResponse } from "node:http"
import { randomBytes, timingSafeEqual } from "node:crypto"
import { readFileSync } from "node:fs"
import { resolve } from "node:path"
import { writePrivateAtomic } from "./jsonStore.js"
import type { AgentCliInstaller } from "./agentInstaller.js"
import { decodeEncKey, encryptPayload, ENC_HEADER, ENC_VERSION, randomEncKey } from "./apiCrypto.js"
import type { ModelAdmin } from "./modelAdmin.js"
import { CcSwitchBusyError, redactSecrets, type CcSwitchService } from "./ccswitch.js"
import {
  adoptSessionState,
  applySessionModel,
  buildInfoView,
  buildSessionView,
  buildStatusView,
  defaultJsonBodyLimit,
  handoffSessionState,
  readApiJsonBody,
  resetAllCliSessions,
  writeApiJsonResponse,
  type ApiSessionHelperDeps,
} from "./apiSessionHelpers.js"
import { API_PREFIX, ApiError, type ApiRequestContext } from "./apiCore.js"
import { ApiTaskManager } from "./apiTasks.js"
import { AuthFailureLimiter } from "./apiRateLimit.js"
import { routeCc } from "./apiCc.js"
import { routeMagpie } from "./apiMagpie.js"
import { MagpieBusyError, type MagpieService } from "./magpie.js"
import { runFailFastLock } from "./writeLock.js"
import type { Logger } from "./logger.js"
import type { ReminderService } from "./reminders.js"
import type { ScheduleService } from "./scheduler.js"
import {
  routeAccess as routeAccessApi,
  routeAliases as routeAliasesApi,
  routeConfig as routeConfigApi,
  routeDir as routeDirApi,
  routePeers,
  routeProxy as routeProxyApi,
  routeReminders as routeRemindersApi,
  routeSchedules as routeSchedulesApi,
  routeTimezone as routeTimezoneApi,
  routeUsageHistory as routeUsageHistoryApi,
  agentView,
  agentsView,
  modelsView,
  type PersonalRouteDeps,
} from "./apiPersonal.js"
import { routeAccounts as routeAccountsApi, routeNotices as routeNoticesApi, routeSettings as routeSettingsApi } from "./apiAccounts.js"
import type { SessionStore } from "./store.js"
import type { UsageStore } from "./usage.js"
import type { TaskHistoryStore } from "./history.js"
import { BOT_COMMAND_ALIASES, BOT_MENU_COMMANDS, helpSections } from "./help.js"
import type { AgentCliService } from "./agentCli.js"
import { AgentModelCatalog } from "./agentModelCatalog.js"
import type { BotConfig } from "./config.js"
import type { ChannelIdResolver } from "./channelRegistry.js"
import type { Opencode } from "./opencode.js"
import { type OpsResult, type OpsService } from "./ops.js"
import type { AccountStore } from "./accounts.js"
import type { NoticeStore } from "./appNotices.js"
import type { SettingsStore } from "./settings.js"
import type { AgentCustomModelStore } from "./agentCustomModels.js"
import type { AgentProviderStore } from "./agentProviders.js"
import type { AliasStore } from "./aliases.js"
import type { ProxyService } from "./proxy.js"
import { routeTasks, type TaskRouteDeps } from "./apiTaskRoutes.js"
import { OpsActionJobs, routeOps } from "./apiOpsRoutes.js"
import { AndroidReleaseService, routeAndroidRelease } from "./androidRelease.js"
import { routeAgentModels, routeAgentProvider, routeCustomModels, routeModelTest, type ModelRouteDeps } from "./apiModelRoutes.js"
import { ApiAgentActions } from "./apiAgentRoutes.js"
import { archiveCurrentSession, routeSessions, type SessionRouteDeps } from "./apiSessions.js"
import { SessionArchiveStore } from "./sessionArchive.js"
import { routeWorkspace } from "./apiWorkspace.js"
import { routeSync } from "./apiSync.js"
import { routeBudget } from "./apiBudget.js"
import { routeApprovals } from "./apiApprovals.js"
import { handleInboundWebhookTrigger, routeWebhooks } from "./apiWebhooks.js"
import type { ChatTranscriptStore } from "./chatTranscript.js"
import { UsageBudgetStore } from "./usageBudget.js"
import { ApprovalManager } from "./approvals.js"
import { WebhookStore } from "./webhooks.js"
import { FreezeController } from "./freeze.js"
import { routeFreeze } from "./apiFreeze.js"
import { routeBrowser } from "./apiBrowser.js"
import { BrowserSessionManager } from "./browserSession.js"
import { createDefaultBrowserSessionManager } from "./browserRuntime.js"
import { localBrowserApiBase, removeBrowserAgentAuth, writeBrowserAgentAuth } from "./browserCliHint.js"

// Attachment uploads are base64 on the same endpoint. There is deliberately no
// fixed application-level ceiling: the JSON body is still bounded by available
// memory, which is what a single-process Node server can actually honor.

/** HTTP helpers live in apiHttp.ts so the route split can grow without re-plumbing. */

/** Session search text is free-form, so it gets a looser check than an ID. */
export interface ApiServerOptions {
  cfg: BotConfig
  oc: Opencode
  agents: AgentCliService
  store: SessionStore
  log: Logger
  usage: UsageStore
  history: TaskHistoryStore
  reminders: ReminderService
  schedules: ScheduleService
  models: ModelAdmin
  /** Live timezone (changes via /timezone must be reflected without a restart). */
  timezone: () => string
  /** Live owner chat that receives reminders/schedules created from the app. */
  ownerChatId?: number | (() => number | undefined)
  /** Live owner user id used for access checks; differs from chatId on Feishu. */
  ownerUserId?: number | (() => number | undefined)
  /** Resolver for the owner chat's channel, so Feishu-only peers use `fs:` keys. */
  channel?: ChannelIdResolver
  /** Session key used by app-initiated prompts; independent from Telegram chats. */
  appKey?: string
  /** Applies a timezone change (persists `.env` and updates reminders/schedules/usage live). */
  setTimezone?: (zone: string) => { ok: boolean; message: string }
  /** Ops surface for diagnostics and log tails. */
  ops?: OpsService
  /** Agent CLI installer; enables /agents install/update/uninstall from the app. */
  installer?: AgentCliInstaller
  /** App self-update feed; absent means the operator did not configure one. */
  androidRelease?: AndroidReleaseService
  /** Proxy store shared with the bot so enabling a proxy takes effect for outbound downloads. */
  proxies?: ProxyService
  /** Per-chat shortcuts; the app shares the owner chat's list when one is paired. */
  aliases?: AliasStore
  accounts?: AccountStore
  notices?: NoticeStore
  settings?: SettingsStore
  /** The OpenCode address this process dials; saved settings apply on the next start. */
  opencodeUrlEffective?: string
  customModels: AgentCustomModelStore
  providers: AgentProviderStore
  /** Telegram access whitelist, mutated with the same lockout guards as `/access`. */
  access?: {
    list: () => { users: string[]; allowAll: boolean }
    add: (ids: string[]) => { ok: boolean; message: string }
    remove: (ids: string[]) => { ok: boolean; message: string }
  }
  /** cc-switch console shared with `/cc`; only allowlisted, non-interactive actions are exposed. */
  ccswitch?: CcSwitchService
  /** magpie gateway console shared with `/magpie`; same allowlist discipline as cc-switch. */
  magpie?: MagpieService
  /** Fetches remote media (Telegram's guarded downloader) so the app can receive it too. */
  fetchMedia?: (target: string) => Promise<Buffer>
  version?: string
  /** Cap on a JSON request body; defaults to what four base64 attachments at MAX_MEDIA_MB need. */
  maxJsonBodyBytes?: number
  /** Where 新建会话 parks the old session; defaults to data/session-archive.json. */
  sessionArchive?: SessionArchiveStore
  /** Cross-client conversation transcript shared with Telegram/Feishu. */
  transcripts?: ChatTranscriptStore
  /** Daily/monthly USD budget limits and alert state. */
  budget?: UsageBudgetStore
  /** Interactive high-risk approval manager shared with Telegram/Feishu. */
  approvals?: ApprovalManager
  /** Inbound webhook store shared with Telegram/Feishu. */
  webhooks?: WebhookStore
  /** Sends a completion/alert notice to the paired owner chat when enabled. */
  notifyOwner?: (text: string) => Promise<void>
  /** Shared emergency-stop controller. */
  freeze?: FreezeController
  /** Optional browser manager for tests or an embedding that owns the runtime. */
  browser?: BrowserSessionManager
}

export { defaultJsonBodyLimit } from "./apiSessionHelpers.js"
export { ApiError, type ApiRequestContext } from "./apiCore.js"
export { CC_EXEC_COMMANDS, CC_VIEWS } from "./apiCcSpecs.js"

/**
 * The API token comes from API_TOKEN when set; otherwise it is generated once,
 * stored next to the other state files (mode 600) and reused across restarts.
 */
export function resolveApiToken(cfg: BotConfig): string {
  if (cfg.api.token) return cfg.api.token
  const path = resolve(cfg.dataDir, "api-token.json")
  try {
    const parsed: unknown = JSON.parse(readFileSync(path, "utf8"))
    const token = parsed && typeof parsed === "object" ? (parsed as { token?: unknown }).token : undefined
    if (typeof token === "string" && token.length >= 16) return token
  } catch {
    // Missing or unreadable file: generate a fresh token below.
  }
  const token = randomBytes(24).toString("hex")
  writePrivateAtomic(path, `${JSON.stringify({ token, createdAt: new Date().toISOString() }, null, 2)}\n`)
  return token
}

/**
 * The address the App should dial, or nothing when there is no honest one to hand out.
 * `bind` alone is not enough: a container listens on 0.0.0.0 while the phone needs the host's
 * address, so API_PUBLIC_URL is the operator's answer and the QR stays away when it is unset.
 */
export function resolvePairingUrl(cfg: BotConfig): string | undefined {
  if (cfg.api.publicUrl) return cfg.api.publicUrl
  const { bind, port } = cfg.api
  if (bind === "0.0.0.0" || bind === "::" || bind === "127.0.0.1" || bind === "localhost" || bind === "::1") {
    return undefined
  }
  return `http://${bind.includes(":") ? `[${bind}]` : bind}:${port}`
}

/**
 * The JSON inside the /api pairing QR. The App's 扫码配对 reads `url`, `token` and `enc`, so the
 * names are checked against that screen by tests/appParity.test.ts rather than by eye.
 */
export function pairingQrPayload(url: string, token: string, encKey?: string): Record<string, string> {
  return { url, token, ...(encKey ? { enc: encKey } : {}) }
}

/**
 * Pairing key for message-level encryption, created on first start when
 * API_ENCRYPTION=1. It deliberately never appears in chat output — the App
 * receives it through the /api QR code alongside the address and token.
 */
export function resolveEncKey(cfg: BotConfig): Buffer | undefined {
  if (!cfg.encryption?.enabled) return undefined
  const path = resolve(cfg.dataDir, "api-enc-key.json")
  try {
    const parsed: unknown = JSON.parse(readFileSync(path, "utf8"))
    const key = decodeEncKey((parsed as { key?: unknown } | undefined)?.key)
    if (key) return key
  } catch {
    // Missing or unreadable file: generate a fresh key below.
  }
  const key = decodeEncKey(randomEncKey()) ?? randomBytes(32)
  writePrivateAtomic(path, `${JSON.stringify({ key: key.toString("base64"), createdAt: new Date().toISOString() }, null, 2)}\n`)
  return key
}

/** HTTP control surface for the companion Android app. Telegram keeps working in parallel. */
export class ApiServer {
  readonly #opts: ApiServerOptions
  readonly #log: Logger
  readonly #token: string
  /** Scoped token accepted solely on `/api/v1/browser*` so Agent CLIs never need the root API token. */
  readonly #browserToken = randomBytes(24).toString("hex")
  readonly #encKey?: Buffer
  #server?: Server
  /** Update/check can run npm for minutes; one at a time keeps the repo files sane. */
  #opsActionRunning = false
  readonly #opsJobs = new OpsActionJobs()
  #ccActionRunning = false
  #magpieActionRunning = false
  readonly #taskManager: ApiTaskManager
  readonly #agentActions: ApiAgentActions
  readonly #archive: SessionArchiveStore
  readonly #budget: UsageBudgetStore
  readonly #approvals: ApprovalManager
  readonly #webhooks: WebhookStore
  readonly #freeze?: FreezeController
  readonly #browser: BrowserSessionManager
  readonly #agentModels: AgentModelCatalog
  /** Per-request encryption keys, stashed at dispatch so #readJsonBody/#json need no new params. */
  readonly #bodyKeys = new WeakMap<IncomingMessage, Buffer>()
  readonly #resKeys = new WeakMap<ServerResponse, Buffer>()
  /** Requests whose body could not be decrypted: the peer lacks the current key, so its answer must stay readable. */
  readonly #keyMismatch = new WeakSet<IncomingMessage>()
  /** Responses that may be gzipped, decided once from the request's Accept-Encoding. */
  readonly #gzipResponses = new WeakSet<ServerResponse>()
  /** Failed bearer attempts are counted per client address so a static token cannot be brute-forced. */
  readonly #authLimit = new AuthFailureLimiter()

  /** Owner and task routes must see a Feishu chat that is mapped after startup. */
  private get ownerChatId(): number | undefined {
    const owner = this.#opts.ownerChatId
    return typeof owner === "function" ? owner() : owner
  }

  private get ownerUserId(): number | undefined {
    const owner = this.#opts.ownerUserId
    return typeof owner === "function" ? owner() : owner
  }

  constructor(options: ApiServerOptions, token: string, encKey?: Buffer) {
    this.#opts = options
    this.#log = options.log
    this.#token = token
    this.#encKey = encKey
    this.#agentModels = new AgentModelCatalog(options.agents.registry, { log: options.log })
    this.#archive =
      options.sessionArchive ?? new SessionArchiveStore(resolve(options.cfg.dataDir, "session-archive.json"), options.log)
    this.#budget = options.budget ?? new UsageBudgetStore(resolve(options.cfg.dataDir, "budget.json"), options.log)
    this.#approvals = options.approvals ?? new ApprovalManager(resolve(options.cfg.dataDir, "approvals.json"), options.log)
    this.#webhooks = options.webhooks ?? new WebhookStore(resolve(options.cfg.dataDir, "webhooks.json"), options.log)
    this.#freeze = options.freeze ?? new FreezeController(resolve(options.cfg.dataDir, "freeze.json"), options.log)
    this.#browser =
      options.browser ??
      createDefaultBrowserSessionManager(options.log, this.#freeze, () => options.proxies?.active()?.url, {
        dataDir: options.cfg.dataDir,
        inboxDir: options.cfg.inboxDir,
        outboxDir: options.cfg.outboxDir,
      })
    this.#taskManager = new ApiTaskManager({
      cfg: options.cfg,
      oc: options.oc,
      agents: options.agents,
      store: options.store,
      log: options.log,
      usage: options.usage,
      history: options.history,
      models: options.models,
      ownerChatId: () => this.ownerChatId,
      fetchMedia: options.fetchMedia,
      appKey: options.appKey ?? "api:app",
      agentModels: this.#agentModels,
      transcripts: options.transcripts,
      settings: options.settings,
      notifyOwner: options.notifyOwner,
      freeze: this.#freeze,
    })
    this.#agentActions = new ApiAgentActions({
      agents: options.agents,
      installer: options.installer,
      store: options.store,
      log: options.log,
      appKey: options.appKey ?? "api:app",
      agentView: (profile) => agentView(this.#personalDeps(), profile),
      json: (res, status, body) => this.#json(res, status, body),
    })
  }

  get appKey(): string {
    return this.#opts.appKey ?? "api:app"
  }

  /** The bound base URL without the /api/v1 prefix; undefined while stopped. */
  get endpoint(): string | undefined {
    const addr = this.#server?.address()
    if (!addr || typeof addr === "string") return undefined
    return `http://${addr.address}:${addr.port}`
  }

  get browserAgentEndpoint(): string | undefined {
    const addr = this.#server?.address()
    if (!addr || typeof addr === "string") return undefined
    return localBrowserApiBase(addr.address, addr.port, this.#opts.cfg.api.bind)
  }

  get browserAgentToken(): string {
    return this.#browserToken
  }

  async start(): Promise<void> {
    const server = createServer((req, res) => {
      void this.#handle(req, res).catch((err: unknown) => {
        this.#log.error("api request crashed:", err instanceof Error ? err.stack : String(err))
        if (!res.headersSent) this.#json(res, 500, { error: "服务器内部错误" })
        else res.end()
      })
    })
    // Attachment uploads are long bodies; Node's socket idle timeout still closes stalled peers.
    server.requestTimeout = 0
    server.headersTimeout = 30_000
    server.keepAliveTimeout = 5_000
    server.on("clientError", (err, socket) => {
      if (socket.writable) socket.end("HTTP/1.1 400 Bad Request\r\n\r\n")
      void err
    })
    this.#server = server
    await new Promise<void>((resolve, reject) => {
      const onError = (err: Error): void => reject(err)
      server.once("error", onError)
      server.listen(this.#opts.cfg.api.port, this.#opts.cfg.api.bind, () => {
        server.removeListener("error", onError)
        resolve()
      })
    })
    // Without a listener here any later 'error' event would be thrown at the process.
    server.on("error", (err: Error) => {
      this.#log.error("api server error:", err.message)
    })
    const browserUrl = this.browserAgentEndpoint
    if (browserUrl) {
      try {
        writeBrowserAgentAuth(this.#opts.cfg.dataDir, browserUrl, this.#browserToken)
      } catch (err) {
        this.#log.warn("failed to persist browser-agent auth:", (err as Error).message)
      }
    }
    this.#log.info(`api listening on http://${this.#opts.cfg.api.bind}:${this.#opts.cfg.api.port}${API_PREFIX}`)
  }

  /** Open task event streams; a test seam for proving disconnected clients are released. */
  get taskStreamSubscribers(): number {
    return this.#taskManager.streamSubscribers
  }

  async stop(): Promise<void> {
    const server = this.#server
    if (!server) return
    this.#server = undefined
    removeBrowserAgentAuth(this.#opts.cfg.dataDir)
    await this.#browser.dispose()
    this.#taskManager.stopAll()
    const closing = new Promise<void>((resolve) => server.close(() => resolve()))
    // Cut held SSE connections after a short grace period so shutdown never hangs.
    const grace = setTimeout(() => server.closeAllConnections(), 1_000)
    grace.unref()
    await closing
    clearTimeout(grace)
  }

  async #handle(req: IncomingMessage, res: ServerResponse): Promise<void> {
    let url: URL
    try {
      url = new URL(req.url ?? "/", "http://localhost")
    } catch {
      this.#json(res, 400, { error: "请求路径格式不合法" })
      return
    }
    const client = req.socket.remoteAddress ?? "unknown"
    if (url.pathname !== API_PREFIX && !url.pathname.startsWith(`${API_PREFIX}/`)) {
      this.#json(res, 404, { error: "未知的 API 路径" })
      return
    }
    // Authorize before consulting the failure budget so shared reverse-proxy IPs stay reachable.
    const rawSegments = url.pathname.slice(API_PREFIX.length).split("/").filter(Boolean)
    if ((req.method ?? "").toUpperCase() === "POST" && rawSegments[0] === "hooks" && rawSegments[1] && rawSegments[2] === "trigger" && rawSegments.length === 3) {
      await handleInboundWebhookTrigger({ ...this.#webhookDeps(), authLimit: this.#authLimit, json: (r, s, b, h) => this.#json(r, s, b, h) }, req, res, rawSegments[1], client)
      return
    }
    if (this.#authorized(req, rawSegments[0] === "browser")) {
      this.#authLimit.recordSuccess(client)
    } else {
      const limit = this.#authLimit.check(client)
      if (!limit.allowed) {
        this.#json(
          res,
          429,
          { error: `认证失败次数过多，请在 ${limit.retryAfterSec} 秒后重试` },
          { "retry-after": String(limit.retryAfterSec) },
        )
        return
      }
      const failed = this.#authLimit.recordFailure(client)
      if (!failed.allowed) {
        this.#log.warn(`api auth blocked for ${client} after repeated failures`)
      }
      this.#json(res, 401, { error: "未授权：请在请求头携带 Authorization: Bearer <token>" })
      return
    }
    if (/\bgzip\b/i.test(req.headers["accept-encoding"] ?? "")) this.#gzipResponses.add(res)

    const segments = url.pathname.slice(API_PREFIX.length).split("/").filter(Boolean)
    // Message-level encryption is opt-in per request via the x-enc header; the server
    // answers in kind only when API_ENCRYPTION enabled a pairing key.
    const requestedEncrypted = req.headers[ENC_HEADER] === ENC_VERSION
    if (requestedEncrypted && !this.#encKey) {
      this.#json(res, 400, { error: "服务器未启用消息加密（API_ENCRYPTION=0），请去掉 x-enc 请求头后重试" })
      return
    }
    if (requestedEncrypted && this.#encKey) {
      this.#bodyKeys.set(req, this.#encKey)
      this.#resKeys.set(res, this.#encKey)
    }
    const ctx: ApiRequestContext = {
      req,
      res,
      url,
      method: (req.method ?? "GET").toUpperCase(),
      segments,
      encrypted: requestedEncrypted && this.#encKey !== undefined,
    }
    try {
      await this.#route(ctx)
    } catch (err) {
      if (err instanceof ApiError) {
        this.#json(res, err.status, { error: err.message })
        return
      }
      throw err
    }
  }

  #authorized(req: IncomingMessage, allowBrowserToken = false): boolean {
    const header = req.headers.authorization
    if (!header?.startsWith("Bearer ")) return false
    const provided = Buffer.from(header.slice("Bearer ".length).trim())
    const expected = Buffer.from(this.#token)
    if (provided.length === expected.length && timingSafeEqual(provided, expected)) return true
    if (!allowBrowserToken) return false
    const scoped = Buffer.from(this.#browserToken)
    return provided.length === scoped.length && timingSafeEqual(provided, scoped)
  }

  async #route(ctx: ApiRequestContext): Promise<void> {
    const { method, segments } = ctx
    const [resource, id, action] = segments

    if (resource === "health" && method === "GET") {
      const engine = this.#opts.store.getEngine(this.appKey)
      const release = this.#opts.ops?.releaseState?.().current
      this.#json(ctx.res, 200, {
        ok: true,
        name: "agent-bot",
        version: this.#opts.version,
        pid: process.pid,
        uptimeMs: Math.round(process.uptime() * 1000),
        engine,
        timezone: this.#opts.timezone(),
        encryption: this.#encKey !== undefined,
        ...(release ? { commit: release.commit, release: release.id } : {}),
      })
      return
    }

    if (resource === "help" && method === "GET") {
      // The command list rides along so the app's "/" palette and its argument
      // handling follow the bot's real surface instead of a hardcoded copy
      this.#json(ctx.res, 200, {
        sections: helpSections(),
        commands: BOT_MENU_COMMANDS,
        aliases: BOT_COMMAND_ALIASES,
      })
      return
    }

    if (resource === "info" && method === "GET") {
      this.#json(ctx.res, 200, buildInfoView(this.#helperDeps()))
      return
    }

    if (resource === "session" && method === "GET") {
      this.#json(ctx.res, 200, this.#sessionView())
      return
    }

    if (resource === "new" && method === "POST") {
      this.#requireIdle("开启新会话")
      // Parked, not deleted: 历史会话 can switch back to it with its context intact
      const body = await this.#readJsonBody(ctx.req)
      const title = typeof body.title === "string" ? body.title : undefined
      this.#approvals.clearSessionAllows(this.appKey)
      const archived = await archiveCurrentSession(this.#sessionRouteDeps(), title)
      this.#json(ctx.res, 200, {
        ok: true,
        message: archived ? "已开启新会话，原会话已存入历史，可随时切回。" : "已开启新会话，上下文已清空。",
        ...(archived ? { archivedId: archived.id } : {}),
      })
      return
    }

    if (resource === "sessions") {
      await routeSessions(ctx, this.#sessionRouteDeps(), id, action)
      return
    }

    if (resource === "diff" || resource === "undo" || resource === "commit") {
      await routeWorkspace(ctx, { appKey: this.appKey, workDir: () => this.#opts.agents.workDir(this.appKey), requireIdle: (w) => this.#requireIdle(w), readJsonBody: (r) => this.#readJsonBody(r), json: (r, s, b) => this.#json(r, s, b) }, resource)
      return
    }

    if (resource === "task" || resource === "tasks" || resource === "stop" || resource === "queue") {
      if (await routeTasks(this.#taskRouteDeps(), ctx, resource, id, action, segments)) return
    }

    if (resource === "dir") { await this.#routeDir(ctx, id); return }
    if (resource === "timezone") { await this.#routeTimezone(ctx); return }
    if (resource === "proxy") { await this.#routeProxy(ctx, id, action); return }
    if (resource === "aliases") { await this.#routeAliases(ctx, id); return }
    if (resource === "settings") { await routeSettingsApi(this.#personalDeps(), ctx); return }
    if (resource === "notices") { await routeNoticesApi(this.#personalDeps(), ctx); return }
    if (resource === "accounts") { await routeAccountsApi(this.#personalDeps(), ctx, id, action); return }
    if (resource === "access") { await this.#routeAccess(ctx, id); return }
    if (resource === "cc") { await this.#routeCc(ctx, id, action); return }
    if (resource === "magpie") { await this.#routeMagpie(ctx, id, action); return }
    if (resource === "config") { await this.#routeConfig(ctx, id); return }
    if (resource === "peers") { await this.#routePeers(ctx, id); return }
    if (resource === "sync") {
      await routeSync({ ...this.#personalDeps(), transcripts: this.#opts.transcripts, handoffSession: (from) => this.#handoffSession(from) }, ctx, id)
      return
    }
    if (resource === "budget") {
      await routeBudget({ usage: this.#opts.usage, budget: this.#budget, timezone: () => this.#opts.timezone(), readJsonBody: (r) => this.#readJsonBody(r), json: (r, s, b) => this.#json(r, s, b) }, ctx)
      return
    }

    if (resource === "agents" && method === "GET") {
      this.#json(ctx.res, 200, { agents: agentsView(this.#personalDeps()) })
      return
    }

    if (resource === "agent" && method === "POST") {
      const body = await this.#readJsonBody(ctx.req)
      // resolveEngine (not resolve): the literal "opencode" must select the
      // server engine, not the opencode CLI whose bin is also called opencode
      const resolved = this.#opts.agents.registry.resolveEngine(typeof body.engine === "string" ? body.engine : "")
      if (!resolved) throw new ApiError(400, `未知的 Agent 引擎，可用：opencode, ${this.#opts.agents.registry.list().map((p) => p.id).join(", ")}`)
      // Telegram answers "已经是当前引擎" instead of rewriting the same value, and warns when
      // the CLI it just selected is not on PATH — the App's toast carries both notes.
      const label = this.#opts.agents.registry.label(resolved)
      if (this.#opts.store.getEngine(this.appKey) === resolved) {
        this.#json(ctx.res, 200, { ok: true, message: `当前已经是 ${label}，无需切换`, session: this.#sessionView() })
        return
      }
      // No session reset and running tasks already captured their engine, so this is safe
      // mid-flight — unlike Telegram's queued /agent it applies at once for the next task.
      this.#opts.store.setEngine(this.appKey, resolved)
      const profile = resolved === "opencode" ? undefined : this.#opts.agents.registry.get(resolved)
      const missing = profile && !this.#opts.agents.registry.binPath(profile)
      this.#json(ctx.res, 200, {
        ok: true,
        message: missing ? `已切换至 ${label}，但未检测到命令 ${profile.bin}，任务可能失败` : `已切换至 ${label}`,
        session: this.#sessionView(),
      })
      return
    }

    if (resource === "models" && id === "assign" && method === "POST") {
      const body = await this.#readJsonBody(ctx.req)
      const agent = typeof body.agent === "string" ? body.agent.trim() : ""
      const selection = typeof body.model === "string" ? body.model.trim() : ""
      if (!agent || !selection) throw new ApiError(400, "缺少 agent 或 model 字段")
      let result
      try {
        result = this.#opts.models.assignAgent(agent, selection)
      } catch (err) {
        throw new ApiError(400, err instanceof Error ? err.message : "无法绑定 Agent 模型")
      }
      // Mirrors `/cc model assign`: assigning the bot's own opencode agent also switches
      // the app session, but a failure there must not undo the file write that succeeded.
      let sessionMessage: string | undefined
      if (result.agent === (this.#opts.cfg.opencode.agent ?? "assistant") && this.#opts.store.getEngine(this.appKey) === "opencode") {
        try {
          sessionMessage = await this.#applyModel(result.model)
        } catch (err) {
          // The catalog write already succeeded, so still answer 200 but say the session did not follow
          sessionMessage = `会话模型未切换：${err instanceof Error ? err.message : "未知错误"}`
        }
      }
      this.#json(ctx.res, 200, {
        ok: true,
        message: `已将 Agent ${result.agent} 的模型设置为 ${result.label}。`,
        result,
        sessionMessage: sessionMessage ?? null,
        session: this.#sessionView(),
      })
      return
    }

    if (resource === "models" && id === "provider") { await routeAgentProvider(this.#modelRouteDeps(), ctx); return }
    if (resource === "models" && id === "test") { await routeModelTest(this.#modelRouteDeps(), ctx); return }
    if (resource === "models" && id === "agent") { await routeAgentModels(this.#modelRouteDeps(), ctx); return }
    if (resource === "models" && id === "custom") { await this.#routeCustomModels(ctx, action); return }
    if (resource === "models" && method === "GET") {
      const refresh = ctx.url.searchParams.get("refresh") === "1"
      this.#json(ctx.res, 200, { models: await modelsView(this.#personalDeps(), ctx.url.searchParams.get("engine") ?? undefined, refresh) })
      return
    }
    if (resource === "model" && method === "POST") {
      const body = await this.#readJsonBody(ctx.req)
      const raw = typeof body.model === "string" ? body.model.trim() : ""
      if (!raw) throw new ApiError(400, "缺少 model 字段")
      const message = await this.#applyModel(raw, body.reset === true)
      this.#json(ctx.res, 200, { ok: true, message, session: this.#sessionView() })
      return
    }
    if (resource === "agents" && id && method === "POST") { await this.#routeAgentAction(ctx, id, action); return }
    if (resource === "ops") { if (await routeOps(this.#opsRouteDeps(), ctx, id, action)) return }
    if (resource === "android" && this.#opts.androidRelease) {
      if (routeAndroidRelease(this.#opts.androidRelease, ctx, id, action, (res, status, body) => this.#json(res, status, body))) return
    }
    if (resource === "usage" || resource === "history" || resource === "export") { await routeUsageHistoryApi(this.#personalDeps(), ctx, resource, id); return }
    if (resource === "reminders") { await this.#routeReminders(ctx, id, action); return }
    if (resource === "schedules") { await this.#routeSchedules(ctx, id, action); return }
    if (resource === "approvals") { await routeApprovals({ approvals: this.#approvals, readJsonBody: (r) => this.#readJsonBody(r), json: (r, s, b) => this.#json(r, s, b) }, ctx, id, action); return }
    if (resource === "hooks") { await routeWebhooks({ ...this.#webhookDeps(), readJsonBody: (r) => this.#readJsonBody(r), json: (r, s, b) => this.#json(r, s, b) }, ctx, id, action); return }
    if (resource === "freeze") { await routeFreeze(this.#freeze, ctx, (r) => this.#readJsonBody(r), (r, s, b) => this.#json(r, s, b)); return }
    if (
      resource === "browser" &&
      (await routeBrowser(
        {
          browser: this.#browser,
          appKey: this.appKey,
          readJsonBody: (r) => this.#readJsonBody(r),
          json: (r, s, b) => this.#json(r, s, b),
          encryptStream: this.#encKey ? (plain) => encryptPayload(this.#encKey!, plain) : undefined,
        },
        ctx,
        id,
        action,
      ))
    ) {
      return
    }
    if (resource === "status" && method === "GET") { this.#json(ctx.res, 200, await this.#statusView()); return }

    this.#json(ctx.res, 404, { error: "未知的 API 路径" })
  }

  #webhookDeps() {
    return {
      webhooks: this.#webhooks,
      engineDeps: {
        oc: this.#opts.oc,
        agents: this.#opts.agents,
        store: this.#opts.store,
        log: this.#log,
        opencodeAgent: this.#opts.cfg.opencode.agent ?? "assistant",
        taskTimeoutMs: this.#opts.cfg.taskTimeoutMs,
        taskMaxTimeoutMs: this.#opts.cfg.taskMaxTimeoutMs,
      },
      store: this.#opts.store,
      log: this.#log,
      notices: this.#opts.notices,
      notifyOwner: this.#opts.notifyOwner,
      triggerBaseUrl: () => resolvePairingUrl(this.#opts.cfg),
    }
  }

  async #routeCustomModels(ctx: ApiRequestContext, key: string | undefined): Promise<void> {
    await routeCustomModels(this.#modelRouteDeps(), ctx, key)
  }

  async #runOpsAction(run: () => Promise<OpsResult>): Promise<Record<string, unknown>> {
    if (this.#opsActionRunning) throw new ApiError(409, "已有运维操作在执行，请稍后再试")
    this.#opsActionRunning = true
    try {
      const result = await run()
      return {
        ok: result.ok,
        message: redactSecrets(result.message),
        // Install/build output can be long; the app only shows the tail
        steps: result.steps.map((step) => ({
          label: step.label,
          ok: step.ok,
          code: step.code,
          output: redactSecrets(step.output).slice(-20_000),
        })),
      }
    } finally {
      this.#opsActionRunning = false
    }
  }

  /** cc-switch reads only: a CLI failure is a 502, not a client error. */
  async #ccQuery<T>(run: () => Promise<T>): Promise<T> {
    try {
      return await run()
    } catch (err) {
      // A route can reject the input from inside the closure (ccTargetId does); that stays
      // the client error it was raised as instead of blaming cc-switch for it
      if (err instanceof ApiError) throw err
      throw new ApiError(502, redactSecrets(err instanceof Error ? err.message : String(err)))
    }
  }

  /** cc-switch writes run one at a time and report CLI failures as 502. */
  async #runCcAction<T>(run: () => Promise<T>): Promise<T> {
    return this.#withCcLock(async () => {
      try {
        return await run()
      } catch (err) {
        if (err instanceof ApiError) throw err
        throw new ApiError(502, redactSecrets(err instanceof Error ? err.message : String(err)))
      }
    })
  }

  #withCcLock<T>(run: () => Promise<T>): Promise<T> {
    return runFailFastLock(
      this.#opts.ccswitch,
      (msg) => new ApiError(409, msg ?? "已有 cc-switch 操作在执行，请稍后再试"),
      (err) => err instanceof CcSwitchBusyError,
      () => this.#ccActionRunning, (v) => { this.#ccActionRunning = v }, run,
    )
  }

  async #routeCc(ctx: ApiRequestContext, id: string | undefined, action: string | undefined): Promise<void> {
    await routeCc(
      {
        cc: this.#opts.ccswitch,
        json: (res, status, body) => this.#json(res, status, body),
        readJsonBody: (req) => this.#readJsonBody(req),
        ccQuery: (run) => this.#ccQuery(run),
        runCcAction: (run) => this.#runCcAction(run),
        withCcLock: (run) => this.#withCcLock(run),
      },
      ctx, id, action,
    )
  }

  #withMagpieLock<T>(run: () => Promise<T>): Promise<T> {
    return runFailFastLock(
      this.#opts.magpie,
      (msg) => new ApiError(409, msg ?? "已有 magpie 操作在执行，请稍后再试"),
      (err) => err instanceof MagpieBusyError,
      () => this.#magpieActionRunning, (v) => { this.#magpieActionRunning = v }, run,
    )
  }

  async #routeMagpie(ctx: ApiRequestContext, id: string | undefined, action: string | undefined): Promise<void> {
    await routeMagpie(
      {
        magpie: this.#opts.magpie,
        json: (res, status, body) => this.#json(res, status, body),
        readJsonBody: (req) => this.#readJsonBody(req),
        magpieQuery: (run) => this.#withMagpieLock(run),
        magpieRead: (run) => run(),
      },
      ctx, id, action,
    )
  }

  async #routeConfig(ctx: ApiRequestContext, key: string | undefined): Promise<void> {
    await routeConfigApi(this.#personalDeps(), ctx, key)
  }

  async #routeAccess(ctx: ApiRequestContext, id: string | undefined): Promise<void> {
    await routeAccessApi(this.#personalDeps(), ctx, id)
  }

  #expandAlias(text: string): string {
    const aliases = this.#opts.aliases
    const chatId = this.ownerChatId ?? this.appKey
    if (!aliases) return text
    let current = text
    for (let depth = 0; depth < 3; depth++) {
      const first = current.split(/\s+/, 1)[0] ?? ""
      if (!/^\/[a-z][a-z0-9_]*$/i.test(first)) break
      const expansion = aliases.expand(chatId, first.slice(1))
      if (!expansion) break
      const rest = current.slice(first.length).trim()
      current = rest ? `${expansion} ${rest}` : expansion
    }
    return current
  }

  async #routeAliases(ctx: ApiRequestContext, id: string | undefined): Promise<void> {
    await routeAliasesApi(this.#personalDeps(), ctx, id)
  }

  async #routeProxy(ctx: ApiRequestContext, id: string | undefined, action: string | undefined): Promise<void> {
    await routeProxyApi(this.#personalDeps(), ctx, id, action)
  }

  async #routeReminders(ctx: ApiRequestContext, id: string | undefined, action?: string): Promise<void> {
    await routeRemindersApi(this.#personalDeps(), ctx, id, action)
  }

  async #routeSchedules(ctx: ApiRequestContext, id: string | undefined, action: string | undefined): Promise<void> {
    await routeSchedulesApi(this.#personalDeps(), ctx, id, action)
  }

  /** `/dir` equivalent: the working directory CLI engines start in for the app session. */
  async #routeDir(ctx: ApiRequestContext, sub?: string): Promise<void> {
    await routeDirApi(this.#personalDeps(), ctx, sub)
  }

  async #routeTimezone(ctx: ApiRequestContext): Promise<void> {
    await routeTimezoneApi(this.#personalDeps(), ctx)
  }

  #hasActiveTask(): boolean {
    return this.#taskManager.hasActiveTask()
  }

  /** Telegram answers "任务执行中，请先停止" instead of rewriting session state under a job. */
  #requireIdle(what: string): void {
    this.#taskManager.requireIdle(what)
  }

  #sessionRouteDeps(): SessionRouteDeps {
    return {
      store: this.#opts.store,
      archive: this.#archive,
      oc: this.#opts.oc,
      appKey: this.appKey,
      engineLabel: (engine) => this.#opts.agents.registry.label(engine),
      modelLabel: (engine, model) => this.#opts.agents.registry.modelLabel(engine, model),
      requireIdle: (what) => this.#requireIdle(what),
      sessionView: () => this.#sessionView(),
      readJsonBody: (req) => this.#readJsonBody(req),
      json: (res, status, body) => this.#json(res, status, body),
    }
  }

  /** Task routes only need the manager plus the transport helpers. */
  #taskRouteDeps(): TaskRouteDeps {
    return {
      tasks: this.#taskManager,
      readJsonBody: (req) => this.#readJsonBody(req),
      json: (res, status, body) => this.#json(res, status, body),
      expandAlias: (text) => this.#expandAlias(text),
      appKey: this.appKey,
    }
  }

  #modelRouteDeps(): ModelRouteDeps {
    return {
      models: this.#opts.models,
      registry: this.#opts.agents.registry,
      customModels: this.#opts.customModels,
      providers: this.#opts.providers,
      json: (res, status, body) => this.#json(res, status, body),
      readJsonBody: (req) => this.#readJsonBody(req),
    }
  }

  #opsRouteDeps() {
    return {
      ops: this.#opts.ops,
      json: (res: ServerResponse, status: number, body: unknown) => this.#json(res, status, body),
      runOpsAction: (run: () => Promise<OpsResult>) => this.#runOpsAction(run),
      isOpsActionRunning: () => this.#opsActionRunning,
      asyncOps: this.#opsJobs,
      hasActiveTask: () => this.#taskManager.hasActiveTask(),
    }
  }

  /** Everything the personal-data route modules need from this class, in one object. */
  #personalDeps(): PersonalRouteDeps {
    return {
      appKey: this.appKey,
      ownerChatId: this.ownerChatId,
      ownerUserId: this.ownerUserId,
      channel: this.#opts.channel,
      store: this.#opts.store,
      cfg: this.#opts.cfg,
      registry: this.#opts.agents.registry,
      agentModels: this.#agentModels,
      reminders: this.#opts.reminders,
      schedules: this.#opts.schedules,
      usage: this.#opts.usage,
      models: this.#opts.models,
      installer: this.#opts.installer,
      json: (res, status, body) => this.#json(res, status, body),
      readJsonBody: (req) => this.#readJsonBody(req),
      sessionView: (key) => this.#sessionView(key),
      adoptSession: (from) => this.#adoptSession(from),
      workDir: (key) => this.#opts.agents.workDir(key),
      defaultWorkDir: this.#opts.agents.defaultWorkDir,
      resetCliSessions: () => this.#resetCliSessions(),
      hasActiveTask: () => this.#hasActiveTask(),
      timezone: () => this.#opts.timezone(),
      setTimezone: this.#opts.setTimezone,
      aliases: this.#opts.aliases,
      accounts: this.#opts.accounts,
      notices: this.#opts.notices,
      settings: this.#opts.settings,
      opencodeUrlEffective: this.#opts.opencodeUrlEffective,
      oc: this.#opts.oc,
      customModels: this.#opts.customModels,
      ops: this.#opts.ops,
      proxies: this.#opts.proxies,
      history: this.#opts.history,
      access: this.#opts.access,
    }
  }

  async #routePeers(ctx: ApiRequestContext, id: string | undefined): Promise<void> {
    await routePeers(this.#personalDeps(), ctx, id)
  }

  #helperDeps(): ApiSessionHelperDeps {
    return {
      appKey: this.appKey,
      cfg: this.#opts.cfg,
      store: this.#opts.store,
      agents: this.#opts.agents,
      oc: this.#opts.oc,
      models: this.#opts.models,
      agentModels: this.#agentModels,
      customModels: this.#opts.customModels,
      usage: this.#opts.usage,
      taskManager: this.#taskManager,
      ops: this.#opts.ops,
      freeze: this.#freeze,
      version: this.#opts.version,
      timezone: () => this.#opts.timezone(),
      ownerChatId: () => this.ownerChatId,
      ownerUserId: () => this.ownerUserId,
      requireIdle: (what) => this.#requireIdle(what),
    }
  }

  #adoptSession(from: string): string[] {
    return adoptSessionState(this.#helperDeps(), from)
  }

  #handoffSession(from: string): string[] {
    return handoffSessionState(this.#helperDeps(), from)
  }

  #resetCliSessions(): void {
    resetAllCliSessions(this.#helperDeps())
  }

  #sessionView(key = this.appKey): Record<string, unknown> {
    return buildSessionView(this.#helperDeps(), key)
  }

  async #routeAgentAction(ctx: ApiRequestContext, rawId: string, action: string | undefined): Promise<void> {
    return this.#agentActions.route(ctx, rawId, action)
  }

  async #applyModel(raw: string, forceReset = false): Promise<string> {
    return applySessionModel(this.#helperDeps(), raw, forceReset)
  }

  async #statusView(): Promise<Record<string, unknown>> {
    return buildStatusView(this.#helperDeps())
  }

  async #readJsonBody(req: IncomingMessage): Promise<Record<string, unknown>> {
    return readApiJsonBody(req, {
      encKey: this.#bodyKeys.get(req),
      limit: this.#opts.maxJsonBodyBytes ?? defaultJsonBodyLimit(this.#opts.cfg.maxMediaBytes),
      onKeyMismatch: (r) => {
        this.#keyMismatch.add(r)
      },
    })
  }

  #json(
    res: ServerResponse,
    status: number,
    body: unknown,
    extraHeaders: Record<string, string> = {},
  ): void {
    const encKey = res.req && this.#keyMismatch.has(res.req) ? undefined : this.#resKeys.get(res)
    writeApiJsonResponse(res, status, body, {
      encKey,
      gzip: this.#gzipResponses.has(res),
      extraHeaders,
    })
  }
}
