import { existsSync, mkdirSync, readdirSync, statSync, unlinkSync } from "node:fs"
import { homedir } from "node:os"
import { join } from "node:path"
import { chromium, type Browser, type BrowserContext, type CDPSession, type Download, type Page } from "playwright-core"
import {
  clickPageElement,
  extractPageSnapshot,
  fillFocusedElement,
  fillPageElement,
  findInBrowserPage,
  inspectFocusedElement,
  inspectPagePoint,
  readPageMetrics,
  selectPageOption,
  uploadPageElement,
} from "./browserDom.js"
import { BrowserProfileStore } from "./browserProfiles.js"
import { assertNotCloudMetadataUrl, assertUrlAllowed, isPrivateAddress } from "./media.js"
import {
  BrowserSessionManager,
  type BrowserDownloadView,
  type BrowserLaunchOptions,
  type BrowserPage,
  type BrowserRuntimeFactory,
  type BrowserTabView,
  type BrowserViewport,
} from "./browserSession.js"
import type { FreezeController } from "./freeze.js"
import type { Logger } from "./logger.js"

export interface PlaywrightBrowserOptions {
  viewport: BrowserViewport
  allowPrivateNetwork: boolean
  headless: boolean
  /** Default outbound proxy URL provider (from `/proxy`), overridable per launch. */
  proxyUrl?: () => string | undefined
  /** Directory where browser-initiated file downloads are saved (`data/outbox`). */
  outboxDir?: string
  /** Max size per browser download (defaults to 100 MB). */
  maxDownloadBytes?: number
}

interface CachedHost {
  at: number
  allowed: boolean
}

const HOST_CACHE_TTL_MS = 5_000
const HOST_CACHE_MAX = 256
const MAX_TABS_PER_SESSION = 8
const MAX_RECENT_DOWNLOADS = 10
const DEFAULT_MAX_DOWNLOAD_BYTES = 100 * 1024 * 1024
const SAFE_NON_HTTP_PROTOCOLS = new Set(["about:", "data:", "blob:"])
const DESKTOP_USER_AGENT =
  "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

/** Playwright-core does not ship a browser; locate the common install locations too. */
export function findChromeExecutable(): string | undefined {
  const explicitCandidates = [
    process.env.BROWSER_CHROME_PATH,
    process.env.CHROME_PATH,
    process.env.CHROMIUM_PATH,
    process.env.CHROME_EXECUTABLE,
    process.env.CHROMIUM_EXECUTABLE,
    process.env.PUPPETEER_EXECUTABLE_PATH,
    process.env.BROWSER_EXECUTABLE_PATH,
    process.env.PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH,
  ]
    .map((value) => value?.trim())
    .filter((value): value is string => Boolean(value))
  for (const explicit of explicitCandidates) {
    if (existsSync(explicit)) return explicit
  }
  const playwrightPath = process.env.PLAYWRIGHT_BROWSERS_PATH?.trim()
  if (playwrightPath && existsSync(playwrightPath) && statSync(playwrightPath).isFile()) return playwrightPath
  const candidates: string[] = []
  const cacheRoots = [
    process.env.PLAYWRIGHT_BROWSERS_PATH,
    join(homedir(), ".cache", "ms-playwright"),
    "/data/home/.cache/ms-playwright",
    "/root/.cache/ms-playwright",
  ].filter((value): value is string => Boolean(value))
  for (const root of cacheRoots) {
    try {
      for (const name of readdirSync(root).filter((item) => item.startsWith("chromium-")).sort().reverse()) {
        candidates.push(join(root, name, "chrome-linux64", "chrome"))
        candidates.push(join(root, name, "chrome-linux", "chrome"))
        candidates.push(join(root, name, "chrome-mac", "Chromium.app", "Contents", "MacOS", "Chromium"))
        candidates.push(join(root, name, "chrome-win", "chrome.exe"))
      }
    } catch {
      // This cache location is optional.
    }
  }
  candidates.push(
    "/usr/bin/chromium",
    "/usr/bin/chromium-browser",
    "/usr/bin/google-chrome",
    "/usr/bin/google-chrome-stable",
    "C:\\Program Files\\Google\\Chrome\\Application\\chrome.exe",
    "C:\\Program Files (x86)\\Google\\Chrome\\Application\\chrome.exe",
    "/Applications/Google Chrome.app/Contents/MacOS/Google Chrome",
  )
  return candidates.find((candidate) => existsSync(candidate))
}

function envInt(name: string, fallback: number, min: number, max: number): number {
  const raw = process.env[name]?.trim()
  if (!raw) return fallback
  const value = Number(raw)
  return Number.isFinite(value) ? Math.min(Math.max(Math.floor(value), min), max) : fallback
}

function decodePart(raw: string): string | undefined {
  if (!raw) return undefined
  try {
    return decodeURIComponent(raw)
  } catch {
    return raw
  }
}

function sanitizeDownloadName(suggested: string): string {
  const cleaned = suggested
    .replace(/[\0-\x1f/\\:*?"<>|]+/g, "_")
    .replace(/^\.+/, "")
    .trim()
    .slice(0, 120)
  return cleaned || "download.bin"
}

export function toPlaywrightProxy(
  rawUrl: string | undefined,
): { server: string; username?: string; password?: string; bypass: string } | undefined {
  const trimmed = rawUrl?.trim()
  if (!trimmed) return undefined
  try {
    const parsed = new URL(trimmed)
    const proto = parsed.protocol.toLowerCase().replace("socks5h:", "socks5:").replace("socks4a:", "socks4:")
    const server = `${proto}//${parsed.host}`
    const username = decodePart(parsed.username)
    const password = decodePart(parsed.password)
    return {
      server,
      ...(username ? { username } : {}),
      ...(password ? { password } : {}),
      bypass: "localhost,127.0.0.1,::1",
    }
  } catch {
    return undefined
  }
}

export function createDefaultBrowserSessionManager(
  log: Logger,
  freeze?: FreezeController,
  proxyUrl?: () => string | undefined,
  dirs?: { dataDir?: string; inboxDir?: string; outboxDir?: string },
): BrowserSessionManager {
  const viewport: BrowserViewport = {
    width: envInt("BROWSER_VIEWPORT_WIDTH", 412, 240, 1_920),
    height: envInt("BROWSER_VIEWPORT_HEIGHT", 915, 320, 2_400),
    dpr: envInt("BROWSER_DEVICE_SCALE_FACTOR", 2, 1, 2),
    mobile: process.env.BROWSER_MOBILE !== "0",
  }
  const allowPrivateNetwork = process.env.BROWSER_ALLOW_PRIVATE_NETWORK === "1"
  const profiles = dirs?.dataDir ? new BrowserProfileStore(dirs.dataDir, log) : undefined
  return new BrowserSessionManager({
    factory: createPlaywrightBrowserRuntimeFactory({
      viewport,
      allowPrivateNetwork,
      headless: process.env.BROWSER_HEADLESS !== "0",
      proxyUrl,
      outboxDir: dirs?.outboxDir,
    }),
    log,
    freeze,
    viewport,
    frameIntervalMs: envInt("BROWSER_FRAME_INTERVAL_MS", 200, 100, 5_000),
    idleMs: envInt("BROWSER_IDLE_MS", 600_000, 30_000, 3_600_000),
    maxSessions: envInt("BROWSER_MAX_SESSIONS", 2, 1, 4),
    allowPrivateNetwork,
    proxyUrl,
    profiles,
    inboxDir: dirs?.inboxDir,
    outboxDir: dirs?.outboxDir,
  })
}

function browserLaunchError(err: unknown): Error {
  const detail = err instanceof Error ? err.message : String(err)
  if (/Executable doesn't exist|Failed to launch|browserType\.launch/i.test(detail)) {
    return new Error(
      `未找到可用的 Chromium。请设置 BROWSER_CHROME_PATH，或安装 Chromium/Google Chrome。原始错误：${detail.slice(0, 500)}`,
    )
  }
  return err instanceof Error ? err : new Error(detail)
}

function setBoundedCache(cache: Map<string, CachedHost>, key: string, entry: CachedHost): void {
  if (cache.has(key)) cache.delete(key)
  else if (cache.size >= HOST_CACHE_MAX) {
    const oldest = cache.keys().next().value
    if (oldest !== undefined) cache.delete(oldest)
  }
  cache.set(key, entry)
}

async function checkBrowserTargetAllowed(
  requestUrl: string,
  allowPrivateNetwork: boolean,
  usingProxy: boolean,
): Promise<void> {
  if (usingProxy) {
    const url = await assertNotCloudMetadataUrl(requestUrl)
    if (!allowPrivateNetwork) {
      const host = url.hostname.replace(/^\[|\]$/g, "").toLowerCase()
      if (host === "localhost" || host.endsWith(".localhost") || isPrivateAddress(host)) {
        throw new Error("不允许访问本机或内网地址的浏览器链接")
      }
    }
    return
  }
  await assertUrlAllowed(requestUrl, allowPrivateNetwork)
}

function playwrightPage(
  initialPage: Page,
  context: BrowserContext,
  browser: Browser,
  initialViewport: BrowserViewport,
  outboxDir?: string,
  maxDownloadBytes = DEFAULT_MAX_DOWNLOAD_BYTES,
): BrowserPage {
  const pages: Page[] = []
  const recentDownloads: BrowserDownloadView[] = []
  let currentViewport: BrowserViewport = { ...initialViewport }
  let activePage: Page = initialPage
  let lastDialog: string | undefined
  let observer: (() => void) | undefined

  interface ScreencastState {
    fps: number
    onFrame: (jpeg: Buffer) => void
    cdp?: CDPSession
    boundPage?: Page
    ackTimer?: NodeJS.Timeout
    stillTimer?: NodeJS.Timeout
    lastAckAt: number
    stopped: boolean
  }
  let screencast: ScreencastState | undefined

  const notify = (): void => {
    try {
      observer?.()
    } catch {
      // Observer errors must never crash Playwright event callbacks.
    }
  }

  const scheduleStillKeyframe = (state: ScreencastState | undefined): void => {
    if (!state || state.stopped) return
    if (state.stillTimer) clearTimeout(state.stillTimer)
    state.stillTimer = setTimeout(() => {
      state.stillTimer = undefined
      if (state.stopped || screencast !== state) return
      const page = current()
      if (page.isClosed()) return
      void page
        .screenshot({ type: "jpeg", quality: 82, animations: "disabled" })
        .then((bytes) => {
          if (!state.stopped && screencast === state) state.onFrame(bytes)
        })
        .catch(() => undefined)
    }, 260)
    state.stillTimer.unref?.()
  }

  const detachCdp = (state: ScreencastState | undefined): void => {
    if (!state) return
    if (state.ackTimer) {
      clearTimeout(state.ackTimer)
      state.ackTimer = undefined
    }
    if (state.stillTimer) {
      clearTimeout(state.stillTimer)
      state.stillTimer = undefined
    }
    const cdp = state.cdp
    state.cdp = undefined
    state.boundPage = undefined
    if (cdp) {
      void cdp.send("Page.stopScreencast").catch(() => undefined).finally(() => {
        void cdp.detach().catch(() => undefined)
      })
    }
  }

  const pruneClosed = (): void => {
    for (let i = pages.length - 1; i >= 0; i -= 1) {
      if (pages[i]!.isClosed()) pages.splice(i, 1)
    }
    if (pages.length > 0 && !pages.includes(activePage)) {
      activePage = pages[pages.length - 1]!
    }
  }

  const current = (): Page => {
    pruneClosed()
    return activePage
  }

  const bindCdpToActivePage = async (): Promise<void> => {
    const state = screencast
    if (!state || state.stopped) return
    const target = current()
    if (state.boundPage === target && state.cdp) return
    detachCdp(state)
    const cdp = await context.newCDPSession(target)
    if (state.stopped || screencast !== state || current() !== target) {
      await cdp.detach().catch(() => undefined)
      return
    }
    state.cdp = cdp
    state.boundPage = target
    cdp.on("Page.screencastFrame", (payload: { data: string; sessionId: number }) => {
      if (state.stopped || screencast !== state || state.cdp !== cdp) return
      try {
        state.onFrame(Buffer.from(payload.data, "base64"))
      } catch {
        // Frame consumer errors must not drop the CDP session.
      }
      scheduleStillKeyframe(state)
      const minInterval = Math.max(100, Math.round(1_000 / Math.max(1, state.fps)))
      const elapsed = Date.now() - state.lastAckAt
      const sendAck = (): void => {
        state.ackTimer = undefined
        state.lastAckAt = Date.now()
        if (!state.stopped && state.cdp === cdp) {
          void cdp.send("Page.screencastFrameAck", { sessionId: payload.sessionId }).catch(() => undefined)
        }
      }
      if (elapsed >= minInterval) {
        sendAck()
      } else if (!state.ackTimer) {
        state.ackTimer = setTimeout(sendAck, minInterval - elapsed)
        state.ackTimer.unref?.()
      }
    })
    const dpr = Math.min(Math.max(currentViewport.dpr ?? 2, 1), 2)
    await cdp.send("Page.startScreencast", {
      format: "jpeg",
      quality: 52,
      maxWidth: Math.min(currentViewport.width * dpr, 2_560),
      maxHeight: Math.min(currentViewport.height * dpr, 2_560),
      everyNthFrame: 1,
    })
    scheduleStillKeyframe(state)
  }

  const saveDownload = async (dl: Download): Promise<void> => {
    if (!outboxDir) {
      await dl.cancel().catch(() => undefined)
      return
    }
    mkdirSync(outboxDir, { recursive: true })
    const cleanName = sanitizeDownloadName(dl.suggestedFilename())
    const fileName = `browser-${Date.now()}-${cleanName}`
    const dest = join(outboxDir, fileName)
    try {
      await dl.saveAs(dest)
      const size = statSync(dest).size
      if (size <= 0 || size > maxDownloadBytes) {
        try { unlinkSync(dest) } catch { /* ignore */ }
        return
      }
      const rawUrl = dl.url()
      recentDownloads.push({
        name: cleanName,
        path: `outbox/${fileName}`,
        bytes: size,
        ...(rawUrl && /^https?:/i.test(rawUrl) ? { url: rawUrl.slice(0, 240) } : {}),
        completedAt: Date.now(),
      })
      if (recentDownloads.length > MAX_RECENT_DOWNLOADS) {
        recentDownloads.splice(0, recentDownloads.length - MAX_RECENT_DOWNLOADS)
      }
      notify()
    } catch {
      try { unlinkSync(dest) } catch { /* ignore */ }
    }
  }

  const trackPage = (target: Page): void => {
    pruneClosed()
    // `context.newPage()` also emits the context's "page" event, so a tab opened through
    // `newTab()` arrives here twice. Binding the listeners twice would save every download
    // twice and accept every dialog twice, so the second call only makes it active.
    if (pages.includes(target)) {
      activePage = target
      if (screencast && !screencast.stopped) {
        void bindCdpToActivePage().catch(() => undefined)
      }
      return
    }
    if (pages.length >= MAX_TABS_PER_SESSION) {
      void target.close().catch(() => undefined)
      return
    }
    pages.push(target)
    activePage = target
    if (screencast && !screencast.stopped) {
      void bindCdpToActivePage().catch(() => undefined)
    }

    target.on("dialog", (dialog) => {
      const type = dialog.type()
      const msg = dialog.message().replace(/\s+/g, " ").trim().slice(0, 200)
      lastDialog = `[${type}] ${msg || "(空提示)"}`
      const action = type === "prompt" ? dialog.dismiss() : dialog.accept()
      void action.catch(() => undefined).finally(notify)
    })

    target.on("download", (dl) => {
      void saveDownload(dl)
    })

    target.on("domcontentloaded", () => notify())
    target.on("framenavigated", (frame) => {
      if (frame === target.mainFrame()) notify()
    })
    target.on("close", () => {
      const idx = pages.indexOf(target)
      if (idx >= 0) pages.splice(idx, 1)
      if (activePage === target && pages.length > 0) {
        activePage = pages[Math.min(idx, pages.length - 1)]!
        if (screencast && !screencast.stopped) {
          void bindCdpToActivePage().catch(() => undefined)
        }
      }
      notify()
    })
  }

  trackPage(initialPage)
  context.on("page", (popup) => {
    trackPage(popup)
    notify()
  })

  return {
    setObserver(fn: (() => void) | undefined): void {
      observer = fn
    },
    lastDialog: () => lastDialog,
    clearLastDialog(): void {
      lastDialog = undefined
    },
    downloads: () => recentDownloads.map((item) => ({ ...item })),
    async goto(url: string): Promise<void> {
      await current().goto(url, { waitUntil: "domcontentloaded", timeout: 30_000 })
    },
    url: () => current().url(),
    title: () => current().title(),
    screenshot: () => current().screenshot({ type: "jpeg", quality: 78, animations: "disabled" }),
    notifyInteraction(): void {
      scheduleStillKeyframe(screencast)
    },
    async setViewport(next: BrowserViewport): Promise<void> {
      currentViewport = { ...next }
      pruneClosed()
      await Promise.all(
        pages.map((p) => p.setViewportSize({ width: next.width, height: next.height }).catch(() => undefined)),
      )
      if (screencast && !screencast.stopped) {
        screencast.boundPage = undefined
        await bindCdpToActivePage().catch(() => undefined)
      }
    },
    focusedElement: () => inspectFocusedElement(current()),
    fillFocused: (text, submit) => fillFocusedElement(current(), text, submit),
    selectOption: (ref) => selectPageOption(current(), ref),
    pageMetrics: () => readPageMetrics(current()),
    inspectAt: (x, y) => inspectPagePoint(current(), x, y),
    findInPage: async (query, action) => {
      const res = await findInBrowserPage(current(), query, action)
      scheduleStillKeyframe(screencast)
      return res
    },
    async startScreencast(fps: number, onFrame: (jpeg: Buffer) => void): Promise<() => void> {
      detachCdp(screencast)
      const state: ScreencastState = {
        fps,
        onFrame,
        lastAckAt: 0,
        stopped: false,
      }
      screencast = state
      await bindCdpToActivePage()
      return () => {
        state.stopped = true
        if (screencast === state) screencast = undefined
        detachCdp(state)
      }
    },
    async click(x: number, y: number, button): Promise<void> {
      await current().mouse.click(x, y, { button })
    },
    async clickElement(ref): Promise<void> {
      await clickPageElement(current(), ref)
    },
    async fillElement(ref): Promise<void> {
      await fillPageElement(current(), ref)
    },
    async uploadElement(ref): Promise<void> {
      await uploadPageElement(current(), ref)
    },
    async type(text: string): Promise<void> {
      if (text.length <= 80) await current().keyboard.type(text, { delay: 5 })
      else await current().keyboard.insertText(text)
    },
    press: (key: string) => current().keyboard.press(key),
    scroll: (deltaX: number, deltaY: number) => current().mouse.wheel(deltaX, deltaY),
    async goBack(): Promise<void> {
      const page = current()
      const res = await page.goBack({ waitUntil: "domcontentloaded", timeout: 30_000 })
      if (res === null && pages.length > 1) {
        await page.close().catch(() => undefined)
      }
    },
    async goForward(): Promise<void> {
      await current().goForward({ waitUntil: "domcontentloaded", timeout: 30_000 })
    },
    async reload(): Promise<void> {
      await current().reload({ waitUntil: "domcontentloaded", timeout: 30_000 })
    },
    async tabs(): Promise<BrowserTabView[]> {
      pruneClosed()
      const currentTab = current()
      const out: BrowserTabView[] = []
      for (let i = 0; i < pages.length; i += 1) {
        const p = pages[i]!
        const rawUrl = p.url()
        const url = rawUrl && rawUrl !== "about:blank" ? rawUrl : undefined
        const rawTitle = await p.title().catch(() => undefined)
        const title = rawTitle && rawTitle !== "about:blank" ? rawTitle : undefined
        out.push({
          index: i,
          ...(url ? { url } : {}),
          ...(title ? { title } : {}),
          active: p === currentTab,
        })
      }
      return out
    },
    activeTabIndex(): number {
      pruneClosed()
      const idx = pages.indexOf(activePage)
      return idx >= 0 ? idx : 0
    },
    async newTab(url?: string): Promise<void> {
      pruneClosed()
      if (pages.length >= MAX_TABS_PER_SESSION) {
        throw new Error(`单会话标签页已达上限（最多 ${MAX_TABS_PER_SESSION} 个），请先关闭部分标签页`)
      }
      const created = await context.newPage()
      trackPage(created)
      if (url) await created.goto(url, { waitUntil: "domcontentloaded", timeout: 30_000 })
    },
    async selectTab(index: number): Promise<void> {
      pruneClosed()
      if (!Number.isInteger(index) || index < 0 || index >= pages.length) {
        throw new Error(`标签页序号超出范围（当前共 ${pages.length} 个标签页，序号 0–${Math.max(0, pages.length - 1)}）`)
      }
      activePage = pages[index]!
      await activePage.bringToFront().catch(() => undefined)
      if (screencast && !screencast.stopped) {
        await bindCdpToActivePage().catch(() => undefined)
      }
    },
    async closeTab(index?: number): Promise<{ remaining: number }> {
      pruneClosed()
      const targetIndex = index === undefined ? pages.indexOf(activePage) : index
      if (!Number.isInteger(targetIndex) || targetIndex < 0 || targetIndex >= pages.length) {
        throw new Error(`标签页序号超出范围（当前共 ${pages.length} 个标签页）`)
      }
      if (pages.length <= 1) {
        return { remaining: 0 }
      }
      const target = pages[targetIndex]!
      await target.close().catch(() => undefined)
      pruneClosed()
      return { remaining: pages.length }
    },
    exportState: () => context.storageState(),
    snapshot: (opts) => extractPageSnapshot(current(), opts),
    async close(): Promise<void> {
      observer = undefined
      if (screencast) {
        screencast.stopped = true
        detachCdp(screencast)
        screencast = undefined
      }
      await context.close().catch(() => undefined)
      await browser.close().catch(() => undefined)
    },
  }
}

/**
 * Creates one isolated browser context per session. Supports outbound proxy inheritance,
 * storageState carry-over across live proxy switches & encrypted profiles, CDP screencasting,
 * download capture, popup/new-tab tracking, and SSRF route guards.
 */
export function createPlaywrightBrowserRuntimeFactory(options: PlaywrightBrowserOptions): BrowserRuntimeFactory {
  return {
    async launch(launchOpts?: BrowserLaunchOptions): Promise<BrowserPage> {
      let browser: Browser | undefined
      let context: BrowserContext | undefined
      try {
        const executablePath = findChromeExecutable()
        const rawProxy = launchOpts && "proxyUrl" in launchOpts ? launchOpts.proxyUrl : options.proxyUrl?.()
        const proxy = toPlaywrightProxy(rawProxy)
        const launchArgs = [
          "--disable-dev-shm-usage",
          "--disable-background-networking",
          "--disable-component-update",
          "--no-first-run",
          ...(process.platform === "linux" ? ["--no-sandbox", "--disable-setuid-sandbox"] : []),
        ]
        browser = await chromium.launch({
          ...(executablePath ? { executablePath } : {}),
          ...(proxy ? { proxy } : {}),
          headless: options.headless,
          args: launchArgs,
        })
        const effectiveViewport = launchOpts?.viewport ?? options.viewport
        const dpr = Math.min(Math.max(effectiveViewport.dpr ?? 2, 1), 2)
        const isMobile = effectiveViewport.mobile !== false
        context = await browser.newContext({
          viewport: { width: effectiveViewport.width, height: effectiveViewport.height },
          isMobile,
          hasTouch: isMobile,
          deviceScaleFactor: dpr,
          ...(!isMobile ? { userAgent: DESKTOP_USER_AGENT } : {}),
          acceptDownloads: Boolean(options.outboxDir),
          ...(launchOpts?.storageState
            ? { storageState: launchOpts.storageState as Parameters<Browser["newContext"]>[0] extends { storageState?: infer S } ? S : never }
            : {}),
        })
        const page = await context.newPage()
        const hostCache = new Map<string, CachedHost>()
        const inflightHosts = new Map<string, Promise<boolean>>()

        const checkHost = async (parsed: URL, fullUrl: string): Promise<boolean> => {
          if (parsed.username || parsed.password) return false
          const key = parsed.hostname.toLowerCase()
          const now = Date.now()
          const cached = hostCache.get(key)
          if (cached && now - cached.at < HOST_CACHE_TTL_MS) return cached.allowed
          let pending = inflightHosts.get(key)
          if (!pending) {
            pending = checkBrowserTargetAllowed(fullUrl, options.allowPrivateNetwork, Boolean(proxy))
              .then(() => true, () => false)
              .finally(() => inflightHosts.delete(key))
            inflightHosts.set(key, pending)
          }
          const allowed = await pending
          setBoundedCache(hostCache, key, { at: Date.now(), allowed })
          return allowed
        }

        if (typeof context.routeWebSocket === "function") {
          await context.routeWebSocket("**/*", async (ws) => {
            try {
              const parsed = new URL(ws.url())
              const httpEquiv = `${parsed.protocol === "wss:" ? "https:" : "http:"}//${parsed.host}${parsed.pathname}`
              if (await checkHost(parsed, httpEquiv)) ws.connectToServer()
              else await ws.close({ code: 1008, reason: "Blocked by host policy" })
            } catch {
              await ws.close({ code: 1008, reason: "Blocked by host policy" })
            }
          })
        }

        await context.route("**/*", async (route) => {
          const requestUrl = route.request().url()
          let parsed: URL
          try {
            parsed = new URL(requestUrl)
          } catch {
            await route.abort("blockedbyclient")
            return
          }
          const protocol = parsed.protocol.toLowerCase()
          if (SAFE_NON_HTTP_PROTOCOLS.has(protocol)) {
            await route.continue()
            return
          }
          if (protocol !== "http:" && protocol !== "https:") {
            await route.abort("blockedbyclient")
            return
          }
          if (await checkHost(parsed, requestUrl)) await route.continue()
          else await route.abort("blockedbyclient")
        })
        return playwrightPage(
          page,
          context,
          browser,
          effectiveViewport,
          options.outboxDir,
          options.maxDownloadBytes ?? DEFAULT_MAX_DOWNLOAD_BYTES,
        )
      } catch (err) {
        if (context) await context.close().catch(() => undefined)
        if (browser) await browser.close().catch(() => undefined)
        throw browserLaunchError(err)
      }
    },
  }
}
