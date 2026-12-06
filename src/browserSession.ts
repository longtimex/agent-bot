import {
  describeInputTrace,
  executeBrowserInput,
  executeBrowserTabAction,
  normalizeViewportSpec,
  prepareBrowserInput,
  validateBrowserTargetUrl,
} from "./browserActions.js"
import {
  buildBrowserSessionView,
  buildEmptyBrowserSnapshot,
  captureBrowserFallbackFrame,
  executeBrowserFind,
  probeBrowserHitTarget,
  refreshBrowserSessionMeta,
  startBrowserCapture,
  stopBrowserCapture,
  swapBrowserSessionContext,
  type BrowserCaptureHooks,
} from "./browserCapture.js"
import {
  BrowserProfileStore,
  resolveBrowserDownloadPath,
  stageBrowserUploadBytes,
  validateBrowserProfileName,
} from "./browserProfiles.js"
import {
  BrowserError,
  normalizeBrowserUrl,
  type BrowserControl,
  type BrowserFindAction,
  type BrowserFindResult,
  type BrowserHitTarget,
  type BrowserInput,
  type BrowserLaunchOptions,
  type BrowserPage,
  type BrowserPageSnapshot,
  type BrowserProfileInfo,
  type BrowserRuntimeFactory,
  type BrowserSessionView,
  type BrowserSnapshotOptions,
  type BrowserStreamEvent,
  type BrowserTabAction,
  type BrowserViewport,
} from "./browserTypes.js"
import type { FreezeController } from "./freeze.js"
import type { Logger } from "./logger.js"
import { maskProxyUrl } from "./proxy.js"

export * from "./browserTypes.js"
export { BrowserProfileStore, SAFE_BROWSER_PROFILE_RE, validateBrowserProfileName } from "./browserProfiles.js"

export interface BrowserSessionManagerDeps {
  factory: BrowserRuntimeFactory
  log: Logger
  freeze?: FreezeController
  viewport?: BrowserViewport
  frameIntervalMs?: number
  idleMs?: number
  maxSessions?: number
  allowPrivateNetwork?: boolean
  /** Live outbound proxy URL getter from `ProxyService` (`/proxy`). */
  proxyUrl?: () => string | undefined
  /** Legacy test seam when no URL string is needed. */
  hasProxy?: () => boolean
  /** Encrypted persistent storage profile store (`data/browser-profiles`). */
  profiles?: BrowserProfileStore
  inboxDir?: string
  outboxDir?: string
}

interface BrowserSession extends BrowserSessionView {
  ownerKey: string
  page: BrowserPage
  launchedProxyUrl?: string
  frameIntervalMs: number
  captureTimer?: NodeJS.Timeout
  stopScreencast?: () => void
  screencastStarting?: boolean
  observerTimer?: NodeJS.Timeout
  capturing: boolean
  pendingScroll?: { deltaX: number; deltaY: number; promise?: Promise<BrowserSessionView> }
  /** Every Playwright call and control transfer runs through this FIFO. */
  actionTail: Promise<void>
}

const DEFAULT_VIEWPORT: BrowserViewport = { width: 412, height: 915, dpr: 2, mobile: true }
const DEFAULT_FRAME_INTERVAL_MS = 200
const DEFAULT_IDLE_MS = 10 * 60_000
const DEFAULT_MAX_SESSIONS = 2

export class BrowserSessionManager {
  readonly #factory: BrowserRuntimeFactory
  readonly #log: Logger
  readonly #freeze?: FreezeController
  readonly #viewport: BrowserViewport
  readonly #frameIntervalMs: number
  readonly #idleMs: number
  readonly #maxSessions: number
  readonly #allowPrivateNetwork: boolean
  readonly #proxyUrl?: () => string | undefined
  readonly #hasProxy?: () => boolean
  readonly #profiles?: BrowserProfileStore
  readonly #inboxDir?: string
  readonly #outboxDir?: string
  readonly #sessions = new Map<string, BrowserSession>()
  readonly #opening = new Map<string, Promise<void>>()
  readonly #listeners = new Map<string, Set<(event: BrowserStreamEvent) => void>>()
  readonly #closingTasks = new Set<Promise<void>>()
  readonly #cleanupTimer: NodeJS.Timeout
  #sequence = 0
  #launching = 0
  #closing = 0
  #disposed = false

  constructor(deps: BrowserSessionManagerDeps) {
    this.#factory = deps.factory
    this.#log = deps.log
    this.#freeze = deps.freeze
    this.#viewport = normalizeViewportSpec(deps.viewport ?? DEFAULT_VIEWPORT, DEFAULT_VIEWPORT)
    this.#frameIntervalMs = Math.min(Math.max(deps.frameIntervalMs ?? DEFAULT_FRAME_INTERVAL_MS, 100), 5_000)
    this.#idleMs = Math.max(deps.idleMs ?? DEFAULT_IDLE_MS, 30_000)
    this.#maxSessions = Math.max(deps.maxSessions ?? DEFAULT_MAX_SESSIONS, 1)
    this.#allowPrivateNetwork = deps.allowPrivateNetwork ?? false
    this.#proxyUrl = deps.proxyUrl
    this.#hasProxy = deps.hasProxy
    this.#profiles = deps.profiles
    this.#inboxDir = deps.inboxDir
    this.#outboxDir = deps.outboxDir
    this.#cleanupTimer = setInterval(() => this.#cleanupIdle(), Math.min(this.#idleMs, 60_000))
    this.#cleanupTimer.unref()
  }

  #currentProxyUrl(): string | undefined {
    const raw = this.#proxyUrl?.()?.trim()
    return raw || undefined
  }

  #usingProxy(): boolean {
    return Boolean(this.#currentProxyUrl()) || Boolean(this.#hasProxy?.())
  }

  listProfiles(): BrowserProfileInfo[] {
    return this.#profiles?.list() ?? []
  }

  deleteProfile(rawName: string): boolean {
    if (!this.#profiles) throw new BrowserError(400, "当前未启用浏览器登录态持久化存储")
    return this.#profiles.remove(rawName)
  }

  async saveProfile(
    id: string,
    ownerKey: string,
    rawName?: string,
  ): Promise<{ profile: BrowserProfileInfo; browser: BrowserSessionView }> {
    this.#guard()
    if (!this.#profiles) throw new BrowserError(400, "当前未启用浏览器登录态持久化存储")
    const session = this.#getOwner(id, ownerKey)
    const targetName = validateBrowserProfileName(rawName?.trim() || session.profile || "")
    let info!: BrowserProfileInfo
    await this.#withSessionAction(session, async () => {
      this.#guard()
      if (session.status === "closed") throw new BrowserError(409, "浏览器会话正在关闭")
      const state = session.page.exportState ? await session.page.exportState() : {}
      info = this.#profiles!.save(targetName, state)
      session.profile = targetName
      this.#touch(session)
      this.#emitState(session)
    })
    return { profile: info, browser: this.view(session) }
  }

  async #persistBoundProfile(session: BrowserSession): Promise<void> {
    if (!session.profile || !this.#profiles || !session.page.exportState) return
    try {
      const state = await session.page.exportState()
      this.#profiles.save(session.profile, state)
    } catch (err) {
      this.#log.warn(`failed to auto-save browser profile "${session.profile}":`, err instanceof Error ? err.message : String(err))
    }
  }

  async open(ownerKey: string, url?: string, control?: BrowserControl, rawProfile?: string): Promise<BrowserSessionView> {
    return this.#withOpenLock(ownerKey, async () => {
      this.#guard()
      const requestedProfile = rawProfile?.trim() ? validateBrowserProfileName(rawProfile) : undefined
      if (requestedProfile && !this.#profiles) {
        throw new BrowserError(400, "当前未启用浏览器登录态持久化存储")
      }
      const existing = this.#findByOwner(ownerKey)
      if (existing) {
        await this.#withSessionAction(existing, async () => {
          this.#guard()
          if (existing.status === "closed") throw new BrowserError(409, "浏览器会话正在关闭")
          if (control !== undefined && existing.control !== control) {
            existing.control = control
            this.#emitState(existing)
          }
          if (requestedProfile && requestedProfile !== existing.profile) {
            await this.#persistBoundProfile(existing)
            await this.#swapContext(existing, {
              proxyUrl: this.#currentProxyUrl(),
              storageState: this.#profiles?.load(requestedProfile),
              profile: requestedProfile,
              skipUrlRestore: Boolean(url?.trim()),
            })
          } else {
            await this.#syncProxyIfChanged(existing, Boolean(url?.trim()))
          }
          if (url?.trim()) await this.#navigatePage(existing, url)
          else {
            await this.#refreshMeta(existing)
            this.#emitState(existing)
          }
        })
        void this.#capture(existing)
        return this.view(existing)
      }

      const initialControl: BrowserControl = control ?? "user"
      const initialProxy = this.#currentProxyUrl()
      const initialState = requestedProfile ? this.#profiles?.load(requestedProfile) : undefined
      const session = await this.#launchPage(
        {
          proxyUrl: initialProxy,
          viewport: this.#viewport,
          ...(initialState !== undefined ? { storageState: initialState } : {}),
        },
        async (page) => {
          if (this.#disposed) {
            await page.close().catch(() => undefined)
            throw new BrowserError(503, "浏览器服务正在关闭")
          }
          const now = Date.now()
          const created: BrowserSession = {
            id: `b${now.toString(36)}${++this.#sequence}`,
            ownerKey,
            status: "ready",
            viewport: { ...this.#viewport },
            createdAt: now,
            lastActiveAt: now,
            fps: Math.max(1, Math.round(1_000 / this.#frameIntervalMs)),
            control: initialControl,
            tabs: [{ index: 0, active: true }],
            activeTab: 0,
            scrollY: 0,
            scrollHeight: 0,
            canGoBack: false,
            canGoForward: false,
            downloads: [],
            ...(requestedProfile ? { profile: requestedProfile } : {}),
            ...(initialProxy ? { proxy: maskProxyUrl(initialProxy) } : {}),
            launchedProxyUrl: initialProxy,
            frameIntervalMs: this.#frameIntervalMs,
            page,
            capturing: false,
            actionTail: Promise.resolve(),
          }
          this.#bindObserver(created, page)
          this.#sessions.set(created.id, created)
          return created
        },
      )
      try {
        await this.#withSessionAction(session, async () => {
          this.#guard()
          await this.#refreshMeta(session)
          if (url?.trim()) await this.#navigatePage(session, url)
        })
        return this.view(session)
      } catch (err) {
        await this.#disposeSession(session)
        throw err
      }
    })
  }

  current(ownerKey: string): BrowserSessionView | undefined {
    const session = this.#findByOwner(ownerKey)
    return session ? this.view(session) : undefined
  }

  view(sessionOrId: BrowserSession | string, ownerKey?: string): BrowserSessionView {
    const session = typeof sessionOrId === "string" ? this.#getOwner(sessionOrId, ownerKey) : sessionOrId
    return buildBrowserSessionView(session)
  }

  async setViewport(
    id: string,
    ownerKey: string,
    rawViewport: Partial<BrowserViewport>,
    control?: BrowserControl,
  ): Promise<BrowserSessionView> {
    this.#guard()
    const session = this.#getOwner(id, ownerKey)
    const next = normalizeViewportSpec(rawViewport, session.viewport)
    await this.#withSessionAction(session, async () => {
      this.#guard()
      if (control !== undefined) this.#assertControl(session, control)
      if (session.status === "closed") throw new BrowserError(409, "浏览器会话正在关闭")
      const modeChanged =
        (next.dpr ?? 2) !== (session.viewport.dpr ?? 2) ||
        (next.mobile !== false) !== (session.viewport.mobile !== false)
      session.viewport = next
      if (modeChanged) {
        const storageState = await session.page.exportState?.().catch(() => undefined)
        await this.#swapContext(session, {
          proxyUrl: session.launchedProxyUrl,
          storageState,
          viewport: next,
          skipUrlRestore: false,
        })
      } else {
        await session.page.setViewport?.(next)
        await this.#refreshMeta(session)
        this.#emitState(session)
      }
    })
    this.#triggerCapture(session)
    return this.view(session)
  }

  resolveDownload(id: string, ownerKey: string, index: number): { filePath: string; name: string } {
    const session = this.#getOwner(id, ownerKey)
    const dl = session.downloads[index]
    if (!dl) throw new BrowserError(404, "找不到对应的浏览器下载条目")
    return {
      filePath: resolveBrowserDownloadPath(this.#outboxDir, dl.path),
      name: dl.name || "download.bin",
    }
  }

  async uploadClientFile(
    id: string,
    ownerKey: string,
    payload: { name: string; data: string; index?: number; selector?: string },
    control?: BrowserControl,
  ): Promise<BrowserSessionView> {
    this.#guard()
    const session = this.#getOwner(id, ownerKey)
    this.#assertControl(session, control)
    const stagedRel = stageBrowserUploadBytes(this.#inboxDir, payload.name, payload.data)
    const selector =
      payload.selector?.trim() || (payload.index ? undefined : session.focusedElement?.selector || ":focus")
    return this.input(
      id,
      ownerKey,
      {
        type: "upload_ref",
        ...(payload.index ? { index: payload.index } : {}),
        ...(selector ? { selector } : {}),
        files: [stagedRel],
      },
      control,
    )
  }

  async navigate(id: string, ownerKey: string, rawUrl: string, control?: BrowserControl): Promise<BrowserSessionView> {
    this.#guard()
    const session = this.#getOwner(id, ownerKey)
    await this.#withSessionAction(session, async () => {
      this.#guard()
      this.#assertControl(session, control)
      await this.#syncProxyIfChanged(session, true)
      await this.#navigatePage(session, rawUrl)
    })
    void this.#capture(session)
    return this.view(session)
  }

  async back(id: string, ownerKey: string, control?: BrowserControl): Promise<BrowserSessionView> {
    return this.#controlledLoading(id, ownerKey, control, (session) => session.page.goBack())
  }

  async forward(id: string, ownerKey: string, control?: BrowserControl): Promise<BrowserSessionView> {
    return this.#controlledLoading(id, ownerKey, control, (session) => session.page.goForward())
  }

  async reload(id: string, ownerKey: string, control?: BrowserControl): Promise<BrowserSessionView> {
    this.#guard()
    const session = this.#getOwner(id, ownerKey)
    await this.#withSessionAction(session, async () => {
      this.#guard()
      this.#assertControl(session, control)
      if (session.status === "closed") throw new BrowserError(409, "浏览器会话正在关闭")
      const swapped = await this.#syncProxyIfChanged(session, false)
      if (!swapped) {
        await this.#runLoading(session, () => session.page.reload())
      }
      await this.#persistBoundProfile(session)
    })
    void this.#capture(session)
    return this.view(session)
  }

  async manageTab(
    id: string,
    ownerKey: string,
    tabAction: BrowserTabAction,
    control?: BrowserControl,
  ): Promise<{ closed: boolean; browser?: BrowserSessionView }> {
    this.#guard()
    const session = this.#getOwner(id, ownerKey)
    let closeWholeSession = false
    await this.#withSessionAction(session, async () => {
      this.#guard()
      this.#assertControl(session, control)
      if (session.status === "closed") throw new BrowserError(409, "浏览器会话正在关闭")
      const out = await executeBrowserTabAction(session.page, tabAction, {
        allowPrivateNetwork: this.#allowPrivateNetwork,
        usingProxy: this.#usingProxy(),
        syncProxy: async () => {
          await this.#syncProxyIfChanged(session, false)
        },
        runLoading: (fn) => this.#runLoading(session, fn),
      })
      closeWholeSession = out.closeWholeSession
      if (!closeWholeSession && tabAction.action !== "new") {
        session.error = undefined
        await this.#refreshMeta(session)
        this.#emitState(session)
      }
    })
    if (closeWholeSession) {
      await this.#disposeSession(session, true)
      return { closed: true }
    }
    void this.#capture(session)
    return { closed: false, browser: this.view(session) }
  }

  async screenshot(id: string, ownerKey: string): Promise<Buffer> {
    const session = this.#getOwner(id, ownerKey)
    this.#touch(session)
    try {
      return await this.#withSessionAction(session, () => session.page.screenshot())
    } catch (err) {
      if (err instanceof BrowserError) throw err
      throw new BrowserError(502, `浏览器截图失败：${err instanceof Error ? err.message : String(err)}`)
    }
  }

  async snapshot(id: string, ownerKey: string, options?: BrowserSnapshotOptions): Promise<BrowserPageSnapshot> {
    const session = this.#getOwner(id, ownerKey)
    this.#touch(session)
    try {
      return await this.#withSessionAction(session, async () => {
        await this.#refreshMeta(session)
        if (session.page.snapshot) return await session.page.snapshot(options)
        return buildEmptyBrowserSnapshot(session)
      })
    } catch (err) {
      if (err instanceof BrowserError) throw err
      throw new BrowserError(502, `读取页面内容失败：${err instanceof Error ? err.message : String(err)}`)
    }
  }

  async inspectAt(id: string, ownerKey: string, x: number, y: number): Promise<BrowserHitTarget | undefined> {
    const session = this.#getOwner(id, ownerKey)
    this.#touch(session)
    return this.#withSessionAction(session, () => probeBrowserHitTarget(session, x, y))
  }

  async findInPage(
    id: string,
    ownerKey: string,
    query: string,
    action: BrowserFindAction = "find",
  ): Promise<{ browser: BrowserSessionView; result: BrowserFindResult }> {
    this.#guard()
    const session = this.#getOwner(id, ownerKey)
    this.#touch(session)
    const result = await this.#withSessionAction(session, async () => {
      const out = await executeBrowserFind(session, query, action)
      this.#emitState(session)
      return out
    })
    this.#triggerCapture(session)
    return { browser: this.view(session), result }
  }

  /** Hands the mutation lease to one actor; the transfer itself is FIFO-ordered with page actions. */
  async claimControl(id: string, ownerKey: string, control: BrowserControl): Promise<BrowserSessionView> {
    this.#guard()
    const session = this.#getOwner(id, ownerKey)
    await this.#withSessionAction(session, async () => {
      this.#guard()
      if (session.status === "closed") throw new BrowserError(409, "浏览器会话正在关闭")
      session.control = control
      this.#touch(session)
      this.#emitState(session)
    })
    return this.view(session)
  }

  async setFrameRate(id: string, ownerKey: string, fps: number): Promise<BrowserSessionView> {
    this.#guard()
    if (!Number.isInteger(fps) || fps < 1 || fps > 10) throw new BrowserError(400, "浏览器帧率必须是 1–10 FPS")
    const session = this.#getOwner(id, ownerKey)
    session.fps = fps
    session.frameIntervalMs = Math.round(1_000 / fps)
    this.#touch(session)
    this.#emitState(session)
    if ((this.#listeners.get(session.id)?.size ?? 0) > 0) {
      this.#stopCapture(session)
      this.#startCapture(session)
      void this.#capture(session)
    }
    return this.view(session)
  }

  async input(id: string, ownerKey: string, input: BrowserInput, control?: BrowserControl): Promise<BrowserSessionView> {
    this.#guard()
    const session = this.#getOwner(id, ownerKey)
    const actor: BrowserControl = control ?? session.control
    if (input.type === "scroll") {
      this.#assertControl(session, control)
      const dx = Number.isFinite(input.deltaX) ? input.deltaX : 0
      const dy = Number.isFinite(input.deltaY) ? input.deltaY : 0
      if (session.pendingScroll?.promise) {
        session.pendingScroll.deltaX += dx
        session.pendingScroll.deltaY += dy
        return session.pendingScroll.promise
      }
      const bucket: { deltaX: number; deltaY: number; promise?: Promise<BrowserSessionView> } = {
        deltaX: dx,
        deltaY: dy,
      }
      session.pendingScroll = bucket
      bucket.promise = this.#withSessionAction(session, async () => {
        session.pendingScroll = undefined
        this.#guard()
        this.#assertControl(session, control)
        if (session.status === "closed") throw new BrowserError(409, "浏览器会话正在关闭")
        this.#touch(session)
        session.page.notifyInteraction?.()
        await session.page.scroll(bucket.deltaX, bucket.deltaY)
        const metrics = await session.page.pageMetrics?.().catch(() => undefined)
        const scrollChanged = metrics !== undefined && Math.abs(metrics.scrollY - session.scrollY) >= 4
        if (metrics) {
          session.scrollY = Math.max(0, Math.round(metrics.scrollY))
          session.scrollHeight = Math.max(0, Math.round(metrics.scrollHeight))
          session.canGoBack = Boolean(metrics.canGoBack)
          session.canGoForward = Boolean(metrics.canGoForward)
        }
        if (actor === "agent") {
          session.lastAction = describeInputTrace(actor, { type: "scroll", deltaX: bucket.deltaX, deltaY: bucket.deltaY }, {})
        }
        if (actor === "agent" || scrollChanged) {
          this.#emitState(session)
        }
        return this.view(session)
      })
      return bucket.promise.finally(() => {
        this.#triggerCapture(session)
      })
    }

    const prepared = prepareBrowserInput(input, session.viewport, {
      inboxDir: this.#inboxDir,
      outboxDir: this.#outboxDir,
    })
    try {
      await this.#withSessionAction(session, async () => {
        this.#guard()
        this.#assertControl(session, control)
        if (session.status === "closed") throw new BrowserError(409, "浏览器会话正在关闭")
        if (session.status === "loading") throw new BrowserError(409, "浏览器页面正在加载中，请稍候")
        session.error = undefined
        this.#touch(session)
        session.page.notifyInteraction?.()
        const wasPassword = Boolean(session.focusedElement?.isPassword)
        const metaChanged = await executeBrowserInput(session.page, input, prepared)
        session.lastAction = describeInputTrace(actor, input, prepared, wasPassword)
        if (metaChanged) {
          await this.#refreshMeta(session, true)
          this.#emitState(session)
        } else if (actor === "agent") {
          this.#emitState(session)
        }
        session.status = "ready"
      })
    } catch (err) {
      if (err instanceof BrowserError) throw err
      throw new BrowserError(502, `浏览器输入失败：${err instanceof Error ? err.message : String(err)}`)
    }
    this.#triggerCapture(session)
    return this.view(session)
  }

  subscribe(id: string, ownerKey: string, listener: (event: BrowserStreamEvent) => void): () => void {
    const session = this.#getOwner(id, ownerKey)
    const listeners = this.#listeners.get(id) ?? new Set<(event: BrowserStreamEvent) => void>()
    listeners.add(listener)
    this.#listeners.set(id, listeners)
    this.#touch(session)
    this.#startCapture(session)
    void this.#capture(session)
    return () => {
      const current = this.#listeners.get(id)
      current?.delete(listener)
      if (current && current.size > 0) return
      this.#listeners.delete(id)
      this.#stopCapture(session)
    }
  }

  async close(id: string, ownerKey: string): Promise<void> {
    const session = this.#getOwner(id, ownerKey)
    await this.#disposeSession(session, true)
  }

  async dispose(): Promise<void> {
    this.#disposed = true
    clearInterval(this.#cleanupTimer)
    await Promise.allSettled(this.#opening.values())
    await Promise.allSettled(this.#closingTasks)
    const sessions = [...this.#sessions.values()]
    await Promise.all(sessions.map((session) => this.#disposeSession(session, true)))
    await Promise.allSettled(this.#closingTasks)
  }

  #bindObserver(session: BrowserSession, page: BrowserPage): void {
    page.setObserver?.(() => {
      if (session.status === "closed" || !this.#sessions.has(session.id)) return
      if (session.observerTimer) clearTimeout(session.observerTimer)
      session.observerTimer = setTimeout(() => {
        session.observerTimer = undefined
        if (session.status === "closed" || !this.#sessions.has(session.id)) return
        void this.#withSessionAction(session, async () => {
          if (session.status === "closed" || !this.#sessions.has(session.id)) return
          await this.#refreshMeta(session)
          this.#emitState(session)
        })
          .then(() => this.#capture(session))
          .catch(() => undefined)
      }, 60)
      session.observerTimer.unref?.()
    })
  }

  async #swapContext(
    session: BrowserSession,
    opts: {
      proxyUrl?: string
      storageState?: unknown
      profile?: string
      viewport?: BrowserViewport
      skipUrlRestore: boolean
    },
  ): Promise<void> {
    await swapBrowserSessionContext(session, this.#factory, this.#captureHooks(), (s, p) => this.#bindObserver(s, p), opts)
  }

  async #syncProxyIfChanged(session: BrowserSession, skipUrlRestore: boolean): Promise<boolean> {
    if (!this.#proxyUrl) return false
    const desired = this.#currentProxyUrl()
    if (desired === session.launchedProxyUrl) return false
    const storageState = await session.page.exportState?.().catch(() => undefined)
    await this.#swapContext(session, { proxyUrl: desired, storageState, skipUrlRestore })
    return true
  }

  async #validateUrl(url: string): Promise<void> {
    await validateBrowserTargetUrl(url, this.#allowPrivateNetwork, this.#usingProxy())
  }

  async #navigatePage(session: BrowserSession, rawUrl: string): Promise<void> {
    if (session.status === "closed") throw new BrowserError(409, "浏览器会话正在关闭")
    const url = normalizeBrowserUrl(rawUrl, this.#allowPrivateNetwork)
    try {
      await this.#validateUrl(url)
    } catch (err) {
      throw new BrowserError(400, (err instanceof Error ? err.message : "浏览器地址不可用").replaceAll("媒体", "浏览器"))
    }
    session.status = "loading"
    session.error = undefined
    session.focusedElement = undefined
    session.lastAction = { actor: session.control, kind: "navigate", summary: `打开 ${url.slice(0, 48)}`, at: Date.now() }
    this.#touch(session)
    this.#emitState(session)
    try {
      await session.page.goto(url)
      await this.#refreshMeta(session)
      await this.#persistBoundProfile(session)
      session.status = "ready"
      this.#emitState(session)
    } catch (err) {
      await this.#refreshMeta(session).catch(() => undefined)
      session.status = "ready"
      session.error = `打开页面失败：${err instanceof Error ? err.message : String(err)}`
      this.#emitState(session)
      throw new BrowserError(502, session.error)
    }
  }

  async #controlledLoading(
    id: string,
    ownerKey: string,
    control: BrowserControl | undefined,
    action: (session: BrowserSession) => Promise<void>,
  ): Promise<BrowserSessionView> {
    this.#guard()
    const session = this.#getOwner(id, ownerKey)
    await this.#withSessionAction(session, async () => {
      this.#guard()
      this.#assertControl(session, control)
      if (session.status === "closed") throw new BrowserError(409, "浏览器会话正在关闭")
      await this.#runLoading(session, () => action(session))
    })
    this.#triggerCapture(session)
    return this.view(session)
  }

  async #runLoading(session: BrowserSession, action: () => Promise<void>): Promise<void> {
    if (session.status === "closed") throw new BrowserError(409, "浏览器会话正在关闭")
    session.status = "loading"
    session.error = undefined
    session.focusedElement = undefined
    this.#touch(session)
    this.#emitState(session)
    try {
      await action()
      await this.#refreshMeta(session)
      session.status = "ready"
      this.#emitState(session)
    } catch (err) {
      await this.#refreshMeta(session).catch(() => undefined)
      session.status = "ready"
      session.error = `浏览器操作失败：${err instanceof Error ? err.message : String(err)}`
      this.#emitState(session)
      throw new BrowserError(502, session.error)
    }
  }

  #refreshMeta = (session: BrowserSession, probeFocus = false): Promise<void> => refreshBrowserSessionMeta(session, probeFocus)

  /** Captures a fallback frame only when CDP screencast is not actively pushing frames. */
  #triggerCapture(session: BrowserSession): void {
    if (!session.stopScreencast && !session.screencastStarting) void this.#capture(session)
  }

  #emitState = (session: BrowserSession): void => this.#emit(session.id, { type: "state", browser: this.view(session) })

  #captureHooks = (): BrowserCaptureHooks<BrowserSession> => ({
    isAlive: (s) => this.#sessions.has(s.id),
    hasListeners: (s) => (this.#listeners.get(s.id)?.size ?? 0) > 0,
    nextSeq: () => ++this.#sequence,
    emit: (id, ev) => this.#emit(id, ev),
    emitState: (s) => this.#emitState(s),
    refreshMeta: (s) => this.#refreshMeta(s),
    withSessionAction: (s, fn) => this.#withSessionAction(s, fn),
    log: this.#log,
  })

  #startCapture = (session: BrowserSession): void => startBrowserCapture(session, this.#captureHooks())
  #stopCapture = (session: BrowserSession): void => stopBrowserCapture(session)
  #capture = (session: BrowserSession): Promise<void> => captureBrowserFallbackFrame(session, this.#captureHooks())

  #emit(id: string, event: BrowserStreamEvent): void {
    for (const listener of this.#listeners.get(id) ?? []) {
      try {
        listener(event)
      } catch {
        // The stream close handler unsubscribes a broken listener.
      }
    }
  }

  async #disposeSession(session: BrowserSession, notify = false): Promise<void> {
    const registered = this.#sessions.delete(session.id)
    if (!registered && session.status === "closed") return
    this.#stopCapture(session)
    if (session.observerTimer) {
      clearTimeout(session.observerTimer)
      session.observerTimer = undefined
    }
    session.page.setObserver?.(undefined)
    session.status = "closed"
    if (notify) this.#emit(session.id, { type: "closed" })
    this.#listeners.delete(session.id)
    this.#closing += 1
    try {
      const closingTask = this.#withSessionAction(session, async () => {
        await this.#persistBoundProfile(session)
        await session.page.close().catch((err: unknown) => {
          this.#log.warn(`browser close failed [${session.id}]:`, err instanceof Error ? err.message : String(err))
        })
      }).then(() => undefined, () => undefined)
      this.#closingTasks.add(closingTask)
      try {
        await closingTask
      } finally {
        this.#closingTasks.delete(closingTask)
      }
    } finally {
      this.#closing = Math.max(0, this.#closing - 1)
    }
  }

  #cleanupIdle(): void {
    const now = Date.now()
    for (const session of this.#sessions.values()) {
      if ((this.#listeners.get(session.id)?.size ?? 0) > 0) continue
      if (now - session.lastActiveAt < this.#idleMs) continue
      void this.#disposeSession(session, true)
    }
  }

  #touch(session: BrowserSession): void {
    session.lastActiveAt = Date.now()
  }

  #reserveLaunchSlot(): void {
    if (this.#sessions.size + this.#launching + this.#closing >= this.#maxSessions) {
      throw new BrowserError(429, `浏览器会话过多（最多 ${this.#maxSessions} 个），请先关闭一个会话。`)
    }
    this.#launching += 1
  }

  async #launchPage<T>(launchOpts: BrowserLaunchOptions, afterLaunch: (page: BrowserPage) => Promise<T>): Promise<T> {
    this.#reserveLaunchSlot()
    try {
      let page: BrowserPage
      try {
        page = await this.#factory.launch(launchOpts)
      } catch (err) {
        throw new BrowserError(503, `浏览器启动失败：${err instanceof Error ? err.message : String(err)}`)
      }
      return await afterLaunch(page)
    } finally {
      this.#launching = Math.max(0, this.#launching - 1)
    }
  }

  async #withSessionAction<T>(session: BrowserSession, action: () => Promise<T>): Promise<T> {
    const previous = session.actionTail
    let release!: () => void
    const gate = new Promise<void>((resolveGate) => { release = resolveGate })
    const tail = previous.then(() => gate)
    session.actionTail = tail
    await previous
    try {
      return await action()
    } finally {
      release()
      if (session.actionTail === tail) session.actionTail = Promise.resolve()
    }
  }

  #assertControl(session: BrowserSession, control: BrowserControl | undefined): void {
    if (control === undefined || session.control === control) return
    const holder = session.control === "agent" ? "Agent" : "用户"
    throw new BrowserError(409, `浏览器当前由${holder}控制，请先接管控制权`)
  }

  async #withOpenLock<T>(ownerKey: string, fn: () => Promise<T>): Promise<T> {
    const previous = this.#opening.get(ownerKey) ?? Promise.resolve()
    let release!: () => void
    const gate = new Promise<void>((resolveGate) => { release = resolveGate })
    const tail = previous.then(() => gate)
    this.#opening.set(ownerKey, tail)
    await previous
    try {
      return await fn()
    } finally {
      release()
      if (this.#opening.get(ownerKey) === tail) this.#opening.delete(ownerKey)
    }
  }

  #guard(): void {
    if (this.#disposed) throw new BrowserError(503, "浏览器服务正在关闭")
    if (!this.#freeze?.isFrozen) return
    try {
      this.#freeze.assertCanRun("浏览器操作")
    } catch (err) {
      throw new BrowserError(409, err instanceof Error ? err.message : "系统已全局冻结")
    }
  }

  #findByOwner(ownerKey: string): BrowserSession | undefined {
    return [...this.#sessions.values()].find((session) => session.ownerKey === ownerKey)
  }

  #getOwner(id: string, ownerKey: string | undefined): BrowserSession {
    const session = this.#sessions.get(id)
    if (!session || (ownerKey !== undefined && session.ownerKey !== ownerKey)) {
      throw new BrowserError(404, "浏览器会话不存在或已关闭")
    }
    return session
  }
}
