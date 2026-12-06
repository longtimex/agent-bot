import {
  BrowserError,
  type BrowserFindAction,
  type BrowserFindResult,
  type BrowserFrame,
  type BrowserHitTarget,
  type BrowserPage,
  type BrowserPageSnapshot,
  type BrowserRuntimeFactory,
  type BrowserSessionView,
  type BrowserStreamEvent,
  type BrowserViewport,
} from "./browserTypes.js"
import type { Logger } from "./logger.js"
import { maskProxyUrl } from "./proxy.js"

export interface CapturableBrowserSession extends BrowserSessionView {
  page: BrowserPage
  launchedProxyUrl?: string
  frameIntervalMs: number
  captureTimer?: NodeJS.Timeout
  stopScreencast?: () => void
  screencastStarting?: boolean
  capturing: boolean
}

export interface BrowserCaptureHooks<S extends CapturableBrowserSession> {
  isAlive: (session: S) => boolean
  hasListeners: (session: S) => boolean
  nextSeq: () => number
  emit: (id: string, event: BrowserStreamEvent) => void
  emitState: (session: S) => void
  refreshMeta: (session: S) => Promise<void>
  withSessionAction: <T>(session: S, fn: () => Promise<T>) => Promise<T>
  log: Logger
}

export function emitBrowserFrameBytes<S extends CapturableBrowserSession>(
  session: S,
  bytes: Buffer,
  hooks: BrowserCaptureHooks<S>,
): void {
  if (!hooks.isAlive(session) || session.status === "closed") return
  if (!hooks.hasListeners(session)) {
    stopBrowserCapture(session)
    return
  }
  const dpr = Math.min(Math.max(session.viewport.dpr ?? 2, 1), 2)
  const frame: BrowserFrame = {
    seq: hooks.nextSeq(),
    mime: "image/jpeg",
    width: session.viewport.width * dpr,
    height: session.viewport.height * dpr,
    data: bytes.toString("base64"),
  }
  hooks.emit(session.id, { type: "frame", frame })
}

export function startBrowserCapture<S extends CapturableBrowserSession>(
  session: S,
  hooks: BrowserCaptureHooks<S>,
): void {
  if (session.captureTimer || session.stopScreencast || session.screencastStarting) return
  if (session.page.startScreencast) {
    session.screencastStarting = true
    void session.page
      .startScreencast(session.fps, (bytes) => emitBrowserFrameBytes(session, bytes, hooks))
      .then((stop) => {
        session.screencastStarting = false
        if (!hooks.isAlive(session) || !hooks.hasListeners(session)) {
          stop()
          return
        }
        session.stopScreencast = stop
      })
      .catch(() => {
        session.screencastStarting = false
        if (hooks.isAlive(session) && hooks.hasListeners(session) && !session.captureTimer) {
          session.captureTimer = setInterval(() => void captureBrowserFallbackFrame(session, hooks), session.frameIntervalMs)
          session.captureTimer.unref()
        }
      })
    return
  }
  session.captureTimer = setInterval(() => void captureBrowserFallbackFrame(session, hooks), session.frameIntervalMs)
  session.captureTimer.unref()
}

export function stopBrowserCapture(session: CapturableBrowserSession): void {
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

export async function captureBrowserFallbackFrame<S extends CapturableBrowserSession>(
  session: S,
  hooks: BrowserCaptureHooks<S>,
): Promise<void> {
  if (session.capturing || session.status === "closed" || session.status === "loading") return
  if (!hooks.hasListeners(session)) {
    stopBrowserCapture(session)
    return
  }
  session.capturing = true
  try {
    await hooks.withSessionAction(session, async () => {
      if (!hooks.isAlive(session) || session.status === "closed" || session.status === "loading") return
      if (!hooks.hasListeners(session)) return
      const bytes = await session.page.screenshot()
      if (!hooks.isAlive(session) || !hooks.hasListeners(session)) return
      const prevUrl = session.url
      const prevTabCount = session.tabs.length
      const prevActive = session.activeTab
      const prevDlCount = session.downloads.length
      await hooks.refreshMeta(session)
      if (
        session.url !== prevUrl ||
        session.tabs.length !== prevTabCount ||
        session.activeTab !== prevActive ||
        session.downloads.length !== prevDlCount
      ) {
        hooks.emitState(session)
      }
      emitBrowserFrameBytes(session, bytes, hooks)
    })
  } catch (err) {
    session.error = `浏览器画面捕获失败：${err instanceof Error ? err.message : String(err)}`
    hooks.log.warn(`browser frame capture failed [${session.id}]:`, session.error)
  } finally {
    session.capturing = false
  }
}

export async function restoreReplacementTabs(
  replacement: BrowserPage,
  urls: string[],
  prevActive: number,
  viewport?: BrowserViewport,
): Promise<void> {
  if (viewport && replacement.setViewport) {
    await replacement.setViewport(viewport).catch(() => undefined)
  }
  if (urls.length === 0) return
  await replacement.goto(urls[0]!).catch(() => undefined)
  for (let i = 1; i < urls.length; i += 1) {
    if (replacement.newTab) await replacement.newTab(urls[i]).catch(() => undefined)
  }
  if (replacement.selectTab && prevActive > 0 && prevActive < urls.length) {
    await replacement.selectTab(prevActive).catch(() => undefined)
  }
}

export function buildBrowserSessionView(session: BrowserSessionView): BrowserSessionView {
  return {
    id: session.id,
    status: session.status,
    viewport: {
      width: session.viewport.width,
      height: session.viewport.height,
      dpr: session.viewport.dpr ?? 2,
      mobile: session.viewport.mobile !== false,
    },
    ...(session.url ? { url: session.url } : {}),
    ...(session.title ? { title: session.title } : {}),
    createdAt: session.createdAt,
    lastActiveAt: session.lastActiveAt,
    fps: session.fps,
    control: session.control,
    tabs: session.tabs.map((tab) => ({ ...tab })),
    activeTab: session.activeTab,
    scrollY: Math.max(0, Math.round(session.scrollY ?? 0)),
    scrollHeight: Math.max(0, Math.round(session.scrollHeight ?? 0)),
    canGoBack: Boolean(session.canGoBack),
    canGoForward: Boolean(session.canGoForward),
    downloads: session.downloads.map((dl) => ({ ...dl })),
    ...(session.profile ? { profile: session.profile } : {}),
    ...(session.proxy ? { proxy: session.proxy } : {}),
    ...(session.lastDialog ? { lastDialog: session.lastDialog } : {}),
    ...(session.focusedElement
      ? {
          focusedElement: {
            ...session.focusedElement,
            options: session.focusedElement.options.map((o) => ({ ...o })),
          },
        }
      : {}),
    ...(session.lastAction ? { lastAction: { ...session.lastAction } } : {}),
    ...(session.error ? { error: session.error } : {}),
  }
}

export async function refreshBrowserSessionMeta(session: CapturableBrowserSession, probeFocus = false): Promise<void> {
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
  if (session.page.pageMetrics) {
    const metrics = await session.page.pageMetrics().catch(() => undefined)
    if (metrics) {
      session.scrollY = Math.max(0, Math.round(metrics.scrollY))
      session.scrollHeight = Math.max(0, Math.round(metrics.scrollHeight))
      session.canGoBack = Boolean(metrics.canGoBack)
      session.canGoForward = Boolean(metrics.canGoForward)
    }
  }
  if (probeFocus && session.page.focusedElement) {
    session.focusedElement = await session.page.focusedElement().catch(() => undefined)
  }
  session.lastActiveAt = Date.now()
}

export async function probeBrowserHitTarget(
  session: CapturableBrowserSession,
  x: number,
  y: number,
): Promise<BrowserHitTarget | undefined> {
  const clampedX = Math.max(0, Math.min(Math.round(x), session.viewport.width - 1))
  const clampedY = Math.max(0, Math.min(Math.round(y), session.viewport.height - 1))
  if (!session.page.inspectAt) return undefined
  return session.page.inspectAt(clampedX, clampedY)
}

export async function executeBrowserFind(
  session: CapturableBrowserSession,
  query: string,
  action: BrowserFindAction = "find",
): Promise<BrowserFindResult> {
  if (!session.page.findInPage) {
    return { query: query.trim(), activeMatch: 0, totalMatches: 0 }
  }
  const result = await session.page.findInPage(query, action)
  await refreshBrowserSessionMeta(session, false)
  return result
}

export async function swapBrowserSessionContext<S extends CapturableBrowserSession>(
  session: S,
  factory: BrowserRuntimeFactory,
  hooks: BrowserCaptureHooks<S>,
  bindObserver: (session: S, page: BrowserPage) => void,
  opts: {
    proxyUrl?: string
    storageState?: unknown
    profile?: string
    viewport?: BrowserViewport
    skipUrlRestore: boolean
  },
): Promise<void> {
  const prevTabs = session.page.tabs ? await session.page.tabs().catch(() => session.tabs) : session.tabs
  const prevActive = session.page.activeTabIndex?.() ?? session.activeTab
  const hadStream = hooks.hasListeners(session)

  let replacement: BrowserPage
  try {
    replacement = await factory.launch({
      proxyUrl: opts.proxyUrl,
      viewport: opts.viewport ?? session.viewport,
      ...(opts.storageState !== undefined ? { storageState: opts.storageState } : {}),
    })
  } catch (err) {
    throw new BrowserError(503, `切换浏览器运行上下文失败：${err instanceof Error ? err.message : String(err)}`)
  }

  stopBrowserCapture(session)
  const oldPage = session.page
  oldPage.setObserver?.(undefined)
  session.page = replacement
  session.launchedProxyUrl = opts.proxyUrl
  session.proxy = opts.proxyUrl ? maskProxyUrl(opts.proxyUrl) : undefined
  if (opts.profile !== undefined) session.profile = opts.profile
  bindObserver(session, replacement)
  await oldPage.close().catch(() => undefined)

  if (!opts.skipUrlRestore) {
    const urls = prevTabs.map((t) => t.url).filter((u): u is string => Boolean(u))
    if (urls.length > 0) {
      session.status = "loading"
      hooks.emitState(session)
      await restoreReplacementTabs(replacement, urls, prevActive)
      session.status = "ready"
    }
    await hooks.refreshMeta(session)
    hooks.emitState(session)
  }
  if (hadStream) startBrowserCapture(session, hooks)
}

export function buildEmptyBrowserSnapshot(session: BrowserSessionView): BrowserPageSnapshot {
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
}
