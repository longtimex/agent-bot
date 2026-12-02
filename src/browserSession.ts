import {
  executeBrowserInput,
  executeBrowserTabAction,
  prepareBrowserInput,
  validateBrowserTargetUrl,
} from "./browserActions.js"
import {
  BrowserProfileStore,
  validateBrowserProfileName,
} from "./browserProfiles.js"
import {
  BrowserError,
  normalizeBrowserUrl,
  type BrowserControl,
  type BrowserFrame,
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
  /** Every Playwright call and control transfer runs through this FIFO. */
  actionTail: Promise<void>
}

const DEFAULT_VIEWPORT: BrowserViewport = { width: 412, height: 915 }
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
    this.#viewport = deps.viewport ?? DEFAULT_VIEWPORT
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
        { proxyUrl: initialProxy, ...(initialState !== undefined ? { storageState: initialState } : {}) },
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
    return {
      id: session.id,
      status: session.status,
      viewport: { ...session.viewport },
      ...(session.url ? { url: session.url } : {}),
      ...(session.title ? { title: session.title } : {}),
      createdAt: session.createdAt,
      lastActiveAt: session.lastActiveAt,
      fps: session.fps,
      control: session.control,
      tabs: session.tabs.map((tab) => ({ ...tab })),
      activeTab: session.activeTab,
      downloads: session.downloads.map((dl) => ({ ...dl })),
      ...(session.profile ? { profile: session.profile } : {}),
      ...(session.proxy ? { proxy: session.proxy } : {}),
      ...(session.lastDialog ? { lastDialog: session.lastDialog } : {}),
      ...(session.error ? { error: session.error } : {}),
    }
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
        return {
          ...(session.url ? { url: session.url } : {}),
          ...(session.title ? { title: session.title } : {}),
          text: "",
          meta: {
            scrollX: 0,
            scrollY: 0,
            scrollWidth: session.viewport.width,
            scrollHeight: session.viewport.height,
            viewportWidth: session.viewport.width,
            viewportHeight: session.viewport.height,
          },
          headings: [],
          elements: [],
        }
      })
    } catch (err) {
      if (err instanceof BrowserError) throw err
      throw new BrowserError(502, `读取页面内容失败：${err instanceof Error ? err.message : String(err)}`)
    }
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
        const metaChanged = await executeBrowserInput(session.page, input, prepared)
        if (metaChanged) {
          await this.#refreshMeta(session)
          this.#emitState(session)
        }
        session.status = "ready"
      })
    } catch (err) {
      if (err instanceof BrowserError) throw err
      throw new BrowserError(502, `浏览器输入失败：${err instanceof Error ? err.message : String(err)}`)
    }
    void this.#capture(session)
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
    opts: { proxyUrl?: string; storageState?: unknown; profile?: string; skipUrlRestore: boolean },
  ): Promise<void> {
    const prevTabs = session.page.tabs ? await session.page.tabs().catch(() => session.tabs) : session.tabs
    const prevActive = session.page.activeTabIndex?.() ?? session.activeTab
    const hadStream = (this.#listeners.get(session.id)?.size ?? 0) > 0

    let replacement: BrowserPage
    try {
      replacement = await this.#factory.launch({
        proxyUrl: opts.proxyUrl,
        ...(opts.storageState !== undefined ? { storageState: opts.storageState } : {}),
      })
    } catch (err) {
      throw new BrowserError(503, `切换浏览器运行上下文失败：${err instanceof Error ? err.message : String(err)}`)
    }

    this.#stopCapture(session)
    const oldPage = session.page
    oldPage.setObserver?.(undefined)
    session.page = replacement
    session.launchedProxyUrl = opts.proxyUrl
    session.proxy = opts.proxyUrl ? maskProxyUrl(opts.proxyUrl) : undefined
    if (opts.profile !== undefined) session.profile = opts.profile
    this.#bindObserver(session, replacement)
    await oldPage.close().catch(() => undefined)

    if (!opts.skipUrlRestore) {
      const urls = prevTabs.map((t) => t.url).filter((u): u is string => Boolean(u))
      if (urls.length > 0) {
        session.status = "loading"
        this.#emitState(session)
        await replacement.goto(urls[0]!).catch(() => undefined)
        for (let i = 1; i < urls.length; i += 1) {
          if (replacement.newTab) await replacement.newTab(urls[i]).catch(() => undefined)
        }
        if (replacement.selectTab && prevActive > 0 && prevActive < urls.length) {
          await replacement.selectTab(prevActive).catch(() => undefined)
        }
        session.status = "ready"
      }
      await this.#refreshMeta(session)
      this.#emitState(session)
    }
    if (hadStream) this.#startCapture(session)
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
    void this.#capture(session)
    return this.view(session)
  }

  async #runLoading(session: BrowserSession, action: () => Promise<void>): Promise<void> {
    if (session.status === "closed") throw new BrowserError(409, "浏览器会话正在关闭")
    session.status = "loading"
    session.error = undefined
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

  async #refreshMeta(session: BrowserSession): Promise<void> {
    const rawUrl = session.page.url()
    session.url = rawUrl && rawUrl !== "about:blank" ? rawUrl : undefined
    const title = await session.page.title().catch(() => undefined)
    session.title = title && title !== "about:blank" ? title : undefined
    if (session.page.tabs) {
      const tabs = await session.page.tabs().catch(() => undefined)
      if (tabs && tabs.length > 0) {
        session.tabs = tabs
        session.activeTab = session.page.activeTabIndex?.() ?? Math.max(0, tabs.findIndex((t) => t.active))
      }
    } else {
      session.tabs = [
        {
          index: 0,
          ...(session.url ? { url: session.url } : {}),
          ...(session.title ? { title: session.title } : {}),
          active: true,
        },
      ]
      session.activeTab = 0
    }
    session.downloads = session.page.downloads?.() ?? session.downloads
    session.lastDialog = session.page.lastDialog?.()
    this.#touch(session)
  }

  #emitState(session: BrowserSession): void {
    this.#emit(session.id, { type: "state", browser: this.view(session) })
  }

  #emitFrameBytes(session: BrowserSession, bytes: Buffer): void {
    if (!this.#sessions.has(session.id) || session.status === "closed") return
    if ((this.#listeners.get(session.id)?.size ?? 0) === 0) {
      this.#stopCapture(session)
      return
    }
    const frame: BrowserFrame = {
      seq: ++this.#sequence,
      mime: "image/jpeg",
      width: session.viewport.width,
      height: session.viewport.height,
      data: bytes.toString("base64"),
    }
    this.#emit(session.id, { type: "frame", frame })
  }

  #startCapture(session: BrowserSession): void {
    if (session.captureTimer || session.stopScreencast || session.screencastStarting) return
    if (session.page.startScreencast) {
      session.screencastStarting = true
      void session.page
        .startScreencast(session.fps, (bytes) => this.#emitFrameBytes(session, bytes))
        .then((stop) => {
          session.screencastStarting = false
          if (!this.#sessions.has(session.id) || (this.#listeners.get(session.id)?.size ?? 0) === 0) {
            stop()
            return
          }
          session.stopScreencast = stop
        })
        .catch(() => {
          session.screencastStarting = false
          if (this.#sessions.has(session.id) && (this.#listeners.get(session.id)?.size ?? 0) > 0 && !session.captureTimer) {
            session.captureTimer = setInterval(() => void this.#capture(session), session.frameIntervalMs)
            session.captureTimer.unref()
          }
        })
      return
    }
    session.captureTimer = setInterval(() => void this.#capture(session), session.frameIntervalMs)
    session.captureTimer.unref()
  }

  #stopCapture(session: BrowserSession): void {
    if (session.captureTimer) {
      clearInterval(session.captureTimer)
      session.captureTimer = undefined
    }
    if (session.stopScreencast) {
      const stop = session.stopScreencast
      session.stopScreencast = undefined
      stop()
    }
  }

  async #capture(session: BrowserSession): Promise<void> {
    if (session.capturing || session.status === "closed" || session.status === "loading") return
    const listeners = this.#listeners.get(session.id)
    if (!listeners || listeners.size === 0) {
      this.#stopCapture(session)
      return
    }
    session.capturing = true
    try {
      await this.#withSessionAction(session, async () => {
        if (!this.#sessions.has(session.id) || session.status === "closed" || session.status === "loading") return
        if ((this.#listeners.get(session.id)?.size ?? 0) === 0) return
        const bytes = await session.page.screenshot()
        if (!this.#sessions.has(session.id)) return
        if ((this.#listeners.get(session.id)?.size ?? 0) === 0) return
        const prevUrl = session.url
        const prevTabCount = session.tabs.length
        const prevActive = session.activeTab
        const prevDlCount = session.downloads.length
        await this.#refreshMeta(session)
        if (
          session.url !== prevUrl ||
          session.tabs.length !== prevTabCount ||
          session.activeTab !== prevActive ||
          session.downloads.length !== prevDlCount
        ) {
          this.#emitState(session)
        }
        this.#emitFrameBytes(session, bytes)
      })
    } catch (err) {
      session.error = `浏览器画面捕获失败：${err instanceof Error ? err.message : String(err)}`
      this.#log.warn(`browser frame capture failed [${session.id}]:`, session.error)
    } finally {
      session.capturing = false
    }
  }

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
