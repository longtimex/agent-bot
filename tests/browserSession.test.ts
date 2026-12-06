import assert from "node:assert/strict"
import test from "node:test"
import { mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import { BrowserError, BrowserSessionManager, normalizeBrowserUrl, type BrowserPage, type BrowserRuntimeFactory, type BrowserStreamEvent } from "../src/browserSession.js"
import { BrowserProfileStore } from "../src/browserProfiles.js"
import { createCoalescedJsonWriter, flushAllPendingWritesSync, readJsonObject } from "../src/jsonStore.js"
import { findChromeExecutable, toPlaywrightProxy } from "../src/browserRuntime.js"
import { AgentCliRegistry, AgentCliService } from "../src/agentCli.js"
import { BUILTIN_AGENT_PROFILES } from "../src/agentProfiles.js"
import { configureBrowserCliBridge } from "../src/browserCliHint.js"
import { SessionStore } from "../src/store.js"

const log = { debug() {}, info() {}, warn() {}, error() {} }

class FakePage implements BrowserPage {
  urlValue = "about:blank"
  titleValue = "blank"
  closed = false
  actions: string[] = []

  async goto(url: string): Promise<void> {
    this.urlValue = url
    this.titleValue = "Example"
    this.actions.push(`goto:${url}`)
  }
  url(): string { return this.urlValue }
  async title(): Promise<string> { return this.titleValue }
  async screenshot(): Promise<Buffer> { return Buffer.from([0xff, 0xd8, 0xff, 0xd9]) }
  async click(x: number, y: number): Promise<void> { this.actions.push(`click:${x}:${y}`) }
  async type(text: string): Promise<void> { this.actions.push(`type:${text}`) }
  async press(key: string): Promise<void> { this.actions.push(`key:${key}`) }
  async scroll(deltaX: number, deltaY: number): Promise<void> { this.actions.push(`scroll:${deltaX}:${deltaY}`) }
  async goBack(): Promise<void> { this.actions.push("back") }
  async goForward(): Promise<void> { this.actions.push("forward") }
  async reload(): Promise<void> { this.actions.push("reload") }
  async close(): Promise<void> { this.closed = true }
}

/** Tracks overlapping calls so a regression that bypasses the per-session FIFO is visible. */
class SlowPage extends FakePage {
  active = 0
  maxActive = 0

  async click(x: number, y: number): Promise<void> {
    await this.work(() => this.actions.push(`click:${x}:${y}`))
  }

  async screenshot(): Promise<Buffer> {
    return this.work(() => {
      this.actions.push("screenshot")
      return Buffer.from([0xff, 0xd8, 0xff, 0xd9])
    })
  }

  private async work<T>(action: () => T): Promise<T> {
    this.active += 1
    this.maxActive = Math.max(this.maxActive, this.active)
    try {
      await wait(30)
      return action()
    } finally {
      this.active -= 1
    }
  }
}

class SlowClosePage extends FakePage {
  async close(): Promise<void> {
    await wait(40)
    this.closed = true
  }
}

const factory = (page: FakePage): BrowserRuntimeFactory => ({ launch: async () => page })
const wait = (ms: number): Promise<void> => new Promise((resolve) => setTimeout(resolve, ms))

test("browser runtime keeps legacy browser-path environment variables compatible", () => {
  const dir = mkdtempSync(join(tmpdir(), "browser-path-"))
  const executable = join(dir, "chrome")
  writeFileSync(executable, "stub")
  const previous = process.env.CHROME_PATH
  const previousBrowserPath = process.env.BROWSER_CHROME_PATH
  try {
    delete process.env.BROWSER_CHROME_PATH
    process.env.CHROME_PATH = executable
    assert.equal(findChromeExecutable(), executable)
  } finally {
    if (previous === undefined) delete process.env.CHROME_PATH
    else process.env.CHROME_PATH = previous
    if (previousBrowserPath === undefined) delete process.env.BROWSER_CHROME_PATH
    else process.env.BROWSER_CHROME_PATH = previousBrowserPath
    rmSync(dir, { recursive: true, force: true })
  }
})


test("browser runtime honors existing Playwright cache directories and path aliases", () => {
  const envNames = [
    "BROWSER_CHROME_PATH",
    "CHROME_PATH",
    "CHROMIUM_PATH",
    "CHROME_EXECUTABLE",
    "CHROMIUM_EXECUTABLE",
    "PUPPETEER_EXECUTABLE_PATH",
    "BROWSER_EXECUTABLE_PATH",
    "PLAYWRIGHT_CHROMIUM_EXECUTABLE_PATH",
    "PLAYWRIGHT_BROWSERS_PATH",
  ]
  const previous = new Map(envNames.map((name) => [name, process.env[name]]))
  const dir = mkdtempSync(join(tmpdir(), "browser-path-matrix-"))
  try {
    for (const name of envNames) delete process.env[name]
    const preferred = join(dir, "preferred-chrome")
    const fallback = join(dir, "fallback-chrome")
    writeFileSync(preferred, "stub")
    writeFileSync(fallback, "stub")
    process.env.BROWSER_CHROME_PATH = preferred
    process.env.CHROME_PATH = fallback
    assert.equal(findChromeExecutable(), preferred)

    delete process.env.BROWSER_CHROME_PATH
    delete process.env.CHROME_PATH
    process.env.PLAYWRIGHT_BROWSERS_PATH = fallback
    assert.equal(findChromeExecutable(), fallback, "a legacy executable path must stay supported")

    const cache = join(dir, "ms-playwright")
    const cachedChrome = join(cache, "chromium-9999", "chrome-linux", "chrome")
    mkdirSync(join(cache, "chromium-9999", "chrome-linux"), { recursive: true })
    writeFileSync(cachedChrome, "stub")
    process.env.PLAYWRIGHT_BROWSERS_PATH = cache
    assert.equal(findChromeExecutable(), cachedChrome, "an existing Playwright cache directory must stay supported")
  } finally {
    for (const name of envNames) {
      const value = previous.get(name)
      if (value === undefined) delete process.env[name]
      else process.env[name] = value
    }
    rmSync(dir, { recursive: true, force: true })
  }
})



test("browser manager opens a page, streams frames, and routes input", async () => {
  const page = new FakePage()
  const manager = new BrowserSessionManager({
    factory: factory(page),
    log,
    viewport: { width: 412, height: 915 },
    frameIntervalMs: 100,
    idleMs: 30_000,
    allowPrivateNetwork: true,
  })
  try {
    const view = await manager.open("api:app", "https://example.com/")
    assert.equal(view.status, "ready")
    assert.equal(view.url, "https://example.com/")
    const events: BrowserStreamEvent[] = []
    const unsubscribe = manager.subscribe(view.id, "api:app", (event) => events.push(event))
    await wait(150)
    assert.ok(events.some((event) => event.type === "frame"), "a rendered frame must be emitted")
    await manager.navigate(view.id, "api:app", "https://example.com/second")
    await manager.input(view.id, "api:app", { type: "click", x: 10, y: 20, button: "left" })
    await manager.input(view.id, "api:app", { type: "type", text: "hello" })
    await manager.input(view.id, "api:app", { type: "key", key: "Enter" })
    await manager.input(view.id, "api:app", { type: "scroll", deltaX: 0, deltaY: 240 })
    assert.equal((await manager.setFrameRate(view.id, "api:app", 10)).fps, 10)
    assert.deepEqual(page.actions, ["goto:https://example.com/", "goto:https://example.com/second", "click:10:20", "type:hello", "key:Enter", "scroll:0:240"])
    unsubscribe()
    await manager.close(view.id, "api:app")
    assert.equal(page.closed, true)
  } finally {
    await manager.dispose()
  }
})

test("browser manager blocks frozen sessions, private URLs, and extra owners", async () => {
  const page = new FakePage()
  const manager = new BrowserSessionManager({
    factory: factory(page),
    log,
    allowPrivateNetwork: false,
    maxSessions: 1,
    idleMs: 30_000,
  })
  try {
    await assert.rejects(() => manager.open("api:app", "http://127.0.0.1/private"), /不允许访问本机或内网/)
    const first = await manager.open("api:app")
    assert.equal(first.status, "ready")
    await assert.rejects(() => manager.open("api:other"), /浏览器会话过多/)
  } finally {
    await manager.dispose()
  }

  const frozen = new BrowserSessionManager({
    factory: factory(new FakePage()),
    log,
    freeze: {
      isFrozen: true,
      status: { active: true, reason: "测试" },
      assertCanRun: () => { throw new Error("系统已全局冻结") },
    } as never,
    idleMs: 30_000,
  })
  await assert.rejects(() => frozen.open("api:app"), /全局冻结|系统已全局冻结/)
  await frozen.dispose()
})

test("closing a browser stream sends a closed event", async () => {
  const page = new FakePage()
  const manager = new BrowserSessionManager({ factory: factory(page), log, idleMs: 30_000, allowPrivateNetwork: true })
  try {
    const view = await manager.open("api:app")
    const events: BrowserStreamEvent[] = []
    manager.subscribe(view.id, "api:app", (event) => events.push(event))
    await manager.close(view.id, "api:app")
    assert.ok(events.some((event) => event.type === "closed"))
  } finally {
    await manager.dispose()
  }
})

test("concurrent opens share an owner session and reserve the global capacity atomically", async () => {
  let launches = 0
  const page = new FakePage()
  const shared = new BrowserSessionManager({
    factory: {
      launch: async () => {
        launches += 1
        await wait(30)
        return page
      },
    },
    log,
    idleMs: 30_000,
    maxSessions: 2,
  })
  try {
    const [first, second] = await Promise.all([shared.open("api:same"), shared.open("api:same")])
    assert.equal(second.id, first.id, "one owner must not start two Chromium processes")
    assert.equal(launches, 1)
  } finally {
    await shared.dispose()
  }

  let limitedLaunches = 0
  const limited = new BrowserSessionManager({
    factory: {
      launch: async () => {
        limitedLaunches += 1
        await wait(30)
        return new FakePage()
      },
    },
    log,
    idleMs: 30_000,
    maxSessions: 1,
  })
  try {
    const results = await Promise.allSettled([limited.open("api:one"), limited.open("api:two")])
    assert.equal(results.filter((result) => result.status === "fulfilled").length, 1)
    const rejected = results.find((result): result is PromiseRejectedResult => result.status === "rejected")
    assert.ok(rejected)
    assert.ok(rejected.reason instanceof BrowserError)
    assert.equal(rejected.reason.status, 429)
    assert.equal(limitedLaunches, 1, "the last slot must not be handed to two concurrent owners")
  } finally {
    await limited.dispose()
  }
})

test("closing browser processes still count toward the session cap", async () => {
  const manager = new BrowserSessionManager({ factory: factory(new SlowClosePage()), log, idleMs: 30_000, maxSessions: 1 })
  try {
    const first = await manager.open("api:first")
    const closing = manager.close(first.id, "api:first")
    await assert.rejects(() => manager.open("api:second"), /浏览器会话过多/)
    await closing
    const second = await manager.open("api:second")
    assert.equal(second.status, "ready")
  } finally {
    await manager.dispose()
  }
})

test("browser actions and screenshots are serialized per session", async () => {
  const page = new SlowPage()
  const manager = new BrowserSessionManager({ factory: factory(page), log, idleMs: 30_000 })
  try {
    const view = await manager.open("api:app")
    const [, shot] = await Promise.all([
      manager.input(view.id, "api:app", { type: "click", x: 10, y: 20, button: "left" }),
      manager.screenshot(view.id, "api:app"),
    ])
    assert.ok(shot.byteLength > 0)
    assert.equal(page.maxActive, 1, "Playwright calls must not overlap")
    assert.deepEqual(page.actions, ["click:10:20", "screenshot"])
    await assert.rejects(() => manager.setFrameRate(view.id, "api:app", 0), /1–10/)
    await assert.rejects(() => manager.setFrameRate(view.id, "api:app", 11), /1–10/)
  } finally {
    await manager.dispose()
  }
})

test("control transfers reject the non-holder and notify stream viewers", async () => {
  const page = new FakePage()
  const manager = new BrowserSessionManager({ factory: factory(page), log, idleMs: 30_000 })
  try {
    const view = await manager.open("api:app", undefined, "agent")
    assert.equal(view.control, "agent")
    const events: BrowserStreamEvent[] = []
    const unsubscribe = manager.subscribe(view.id, "api:app", (event) => events.push(event))
    await assert.rejects(
      () => manager.input(view.id, "api:app", { type: "key", key: "Enter" }, "user"),
      /Agent.*接管/,
    )
    const claimed = await manager.claimControl(view.id, "api:app", "user")
    assert.equal(claimed.control, "user")
    await wait(20)
    assert.ok(events.some((event) => event.type === "state" && event.browser.control === "user"))
    await manager.input(view.id, "api:app", { type: "key", key: "Enter" }, "user")
    await assert.rejects(
      () => manager.input(view.id, "api:app", { type: "key", key: "Tab" }, "agent"),
      /用户.*接管/,
    )
    unsubscribe()
  } finally {
    await manager.dispose()
  }
})

test("failed navigation keeps session usable, normalizes bare URLs, clamps edge clicks, and transfers lease on open", async () => {
  class FlakyNavPage extends FakePage {
    failNext = false
    override async goto(url: string): Promise<void> {
      if (this.failNext) {
        this.failNext = false
        throw new Error("Navigation timeout of 30000 ms exceeded")
      }
      await super.goto(url)
    }
    async snapshot() {
      return {
        url: this.urlValue,
        title: this.titleValue,
        text: "Welcome to Example",
        meta: {
          scrollX: 0,
          scrollY: 0,
          scrollWidth: 412,
          scrollHeight: 915,
          viewportWidth: 412,
          viewportHeight: 915,
        },
        headings: [{ level: 1, text: "Welcome" }],
        elements: [
          {
            index: 1,
            tag: "button",
            label: "Sign in",
            selector: "#sign-in",
            x: 120,
            y: 260,
            width: 88,
            height: 36,
            inViewport: true,
          },
        ],
      }
    }
  }
  const page = new FlakyNavPage()
  const manager = new BrowserSessionManager({
    factory: factory(page),
    log,
    viewport: { width: 412, height: 915 },
    idleMs: 30_000,
    allowPrivateNetwork: true,
  })
  try {
    const blank = await manager.open("api:app")
    assert.equal(blank.url, undefined, "about:blank should not pollute the initial URL field")

    const events: BrowserStreamEvent[] = []
    const unsubscribe = manager.subscribe(blank.id, "api:app", (ev) => events.push(ev))

    // Bare domain auto-prepends https://
    const normalized = await manager.navigate(blank.id, "api:app", "example.com", "user")
    assert.equal(normalized.url, "https://example.com")

    // Failed navigation records error but keeps status === "ready" so input and streaming still work
    page.failNext = true
    await assert.rejects(() => manager.navigate(blank.id, "api:app", "https://slow.example.com", "user"), /打开页面失败/)
    const afterFail = manager.view(blank.id, "api:app")
    assert.equal(afterFail.status, "ready", "session must remain interactive after a navigation failure")
    assert.match(afterFail.error ?? "", /打开页面失败/)

    // Edge click at (width, height) clamps to (width - 1, height - 1) and clears stale error
    const afterClick = await manager.input(blank.id, "api:app", { type: "click", x: 412, y: 915, button: "left" }, "user")
    assert.equal(afterClick.error, undefined)
    assert.ok(page.actions.includes("click:411:914"))

    // Punctuation key ("/") and Backspace are accepted
    await manager.input(blank.id, "api:app", { type: "key", key: "/" }, "user")
    await manager.input(blank.id, "api:app", { type: "key", key: "Backspace" }, "user")

    // Snapshot returns page text and interactive element coordinates
    const snap = await manager.snapshot(blank.id, "api:app")
    assert.equal(snap.text, "Welcome to Example")
    assert.equal(snap.elements[0]?.label, "Sign in")

    // Agent calling open() on a user-held session cleanly claims the agent lease and notifies viewers
    const reopenedByAgent = await manager.open("api:app", "localhost:8080/app", "agent")
    assert.equal(reopenedByAgent.control, "agent")
    assert.equal(reopenedByAgent.url, "http://localhost:8080/app")
    assert.ok(events.some((ev) => ev.type === "state" && ev.browser.control === "agent"))

    unsubscribe()
  } finally {
    await manager.dispose()
  }
})

test("toPlaywrightProxy converts HTTP and authenticated SOCKS5 proxy URLs", () => {
  assert.equal(toPlaywrightProxy(undefined), undefined)
  assert.deepEqual(toPlaywrightProxy("http://127.0.0.1:7890"), {
    server: "http://127.0.0.1:7890",
    bypass: "localhost,127.0.0.1,::1",
  })
  assert.deepEqual(toPlaywrightProxy("socks5h://alice:p%40ss@10.0.0.2:1080"), {
    server: "socks5://10.0.0.2:1080",
    username: "alice",
    password: "p@ss",
    bypass: "localhost,127.0.0.1,::1",
  })
})

test("multi-tab lifecycle, popup observer, dialog notice, DOM ref actions, and live /proxy hot-swap", async () => {
  class RichTabPage extends FakePage {
    openTabs: Array<{ url: string; title: string }> = [{ url: "about:blank", title: "blank" }]
    activeIdx = 0
    observer?: () => void
    dialogNotice?: string
    cookieToken = "cookie-v1"
    restoredState?: unknown
    launchedWithProxy?: string
    lastSnapshotOpts?: { selector?: string; maxChars?: number }

    constructor(proxyUrl?: string, storageState?: unknown) {
      super()
      this.launchedWithProxy = proxyUrl
      this.restoredState = storageState
    }

    override async goto(url: string): Promise<void> {
      this.openTabs[this.activeIdx] = { url, title: `Title:${url}` }
      this.actions.push(`goto:${url}`)
    }
    override url(): string {
      return this.openTabs[this.activeIdx]?.url ?? "about:blank"
    }
    override async title(): Promise<string> {
      return this.openTabs[this.activeIdx]?.title ?? "blank"
    }
    async tabs() {
      return this.openTabs.map((t, i) => ({
        index: i,
        ...(t.url !== "about:blank" ? { url: t.url } : {}),
        ...(t.title !== "blank" ? { title: t.title } : {}),
        active: i === this.activeIdx,
      }))
    }
    activeTabIndex(): number {
      return this.activeIdx
    }
    async newTab(url?: string): Promise<void> {
      const u = url ?? "about:blank"
      this.openTabs.push({ url: u, title: u === "about:blank" ? "blank" : `Title:${u}` })
      this.activeIdx = this.openTabs.length - 1
      this.actions.push(`newTab:${u}`)
    }
    async selectTab(index: number): Promise<void> {
      if (index < 0 || index >= this.openTabs.length) throw new Error("tab index out of bounds")
      this.activeIdx = index
      this.actions.push(`selectTab:${index}`)
    }
    async closeTab(index?: number): Promise<{ remaining: number }> {
      const target = index ?? this.activeIdx
      if (target < 0 || target >= this.openTabs.length) throw new Error("tab index out of bounds")
      if (this.openTabs.length <= 1) return { remaining: 0 }
      this.openTabs.splice(target, 1)
      this.activeIdx = Math.min(this.activeIdx, this.openTabs.length - 1)
      this.actions.push(`closeTab:${target}`)
      return { remaining: this.openTabs.length }
    }
    async clickElement(ref: { index?: number; selector?: string; button?: string }): Promise<void> {
      this.actions.push(`clickRef:${ref.index ?? ref.selector}:${ref.button ?? "left"}`)
    }
    async fillElement(ref: { index?: number; selector?: string; text: string; submit?: boolean }): Promise<void> {
      this.actions.push(`fillRef:${ref.index ?? ref.selector}:${ref.text}:${Boolean(ref.submit)}`)
    }
    async exportState(): Promise<unknown> {
      return { cookies: [{ name: "sid", value: this.cookieToken }] }
    }
    setObserver(fn: (() => void) | undefined): void {
      this.observer = fn
    }
    lastDialog(): string | undefined {
      return this.dialogNotice
    }
    async snapshot(opts?: { selector?: string; maxChars?: number }) {
      this.lastSnapshotOpts = opts
      return {
        url: this.url(),
        title: await this.title(),
        text: "Scoped Body Text",
        meta: { scrollX: 0, scrollY: 40, scrollWidth: 412, scrollHeight: 1200, viewportWidth: 412, viewportHeight: 915 },
        headings: [{ level: 2, text: "Section" }],
        elements: [
          {
            index: 1,
            tag: "input",
            inputType: "email",
            label: "邮箱",
            selector: "#email",
            x: 100,
            y: 150,
            width: 220,
            height: 36,
            inViewport: true,
          },
        ],
      }
    }
  }

  let activeProxy: string | undefined = "socks5://alice:secret@10.0.0.2:1080"
  const launchedPages: RichTabPage[] = []
  const manager = new BrowserSessionManager({
    factory: {
      launch: async (opts) => {
        const p = new RichTabPage(opts?.proxyUrl, opts?.storageState)
        launchedPages.push(p)
        return p
      },
    },
    log,
    idleMs: 30_000,
    allowPrivateNetwork: true,
    proxyUrl: () => activeProxy,
  })

  try {
    const opened = await manager.open("api:app", "https://example.com/a", "user")
    assert.equal(opened.proxy, "socks5://alice:***@10.0.0.2:1080", "credentials in /proxy URL must be masked")
    assert.equal(launchedPages[0]?.launchedWithProxy, "socks5://alice:secret@10.0.0.2:1080")
    assert.equal(opened.tabs.length, 1)
    assert.equal(opened.activeTab, 0)

    const streamEvents: BrowserStreamEvent[] = []
    const unsub = manager.subscribe(opened.id, "api:app", (e) => streamEvents.push(e))

    // Simulate a window.open popup + JS confirm dialog firing inside Chromium
    const firstPage = launchedPages[0]!
    firstPage.openTabs.push({ url: "https://example.com/popup", title: "OAuth Popup" })
    firstPage.activeIdx = 1
    firstPage.dialogNotice = "[confirm] 确认登录？"
    firstPage.observer?.()
    await wait(120)
    const afterPopup = manager.view(opened.id, "api:app")
    assert.equal(afterPopup.tabs.length, 2)
    assert.equal(afterPopup.activeTab, 1)
    assert.equal(afterPopup.url, "https://example.com/popup")
    assert.equal(afterPopup.lastDialog, "[confirm] 确认登录？")
    assert.ok(streamEvents.some((e) => e.type === "state" && e.browser.activeTab === 1))

    // Manage tabs explicitly: open a 3rd tab and switch back to tab 0
    const third = await manager.manageTab(opened.id, "api:app", { action: "new", url: "example.org/docs" }, "user")
    assert.equal(third.closed, false)
    assert.equal(third.browser?.tabs.length, 3)
    assert.equal(third.browser?.activeTab, 2)
    assert.equal(third.browser?.url, "https://example.org/docs")

    const switched = await manager.manageTab(opened.id, "api:app", { action: "select", index: 1 }, "user")
    assert.equal(switched.browser?.activeTab, 1)

    // DOM snapshot options + click_ref & fill_ref
    const snap = await manager.snapshot(opened.id, "api:app", { selector: "article", maxChars: 1200 })
    assert.equal(snap.text, "Scoped Body Text")
    assert.deepEqual(firstPage.lastSnapshotOpts, { selector: "article", maxChars: 1200 })
    await manager.input(opened.id, "api:app", { type: "fill_ref", index: 1, text: "a@b.com", submit: true }, "user")
    await manager.input(opened.id, "api:app", { type: "click_ref", selector: "#next", button: "left" }, "user")
    assert.ok(firstPage.actions.includes("fillRef:1:a@b.com:true"))
    assert.ok(firstPage.actions.includes("clickRef:#next:left"))

    // Switch `/proxy` live -> reload hot-swaps Chromium context under the SAME session id, preserving cookies & tabs!
    activeProxy = "http://127.0.0.1:7890"
    const reloaded = await manager.reload(opened.id, "api:app", "user")
    assert.equal(reloaded.id, opened.id, "session id must stay unchanged across live proxy switch")
    assert.equal(reloaded.proxy, "http://127.0.0.1:7890")
    assert.equal(launchedPages.length, 2)
    assert.equal(firstPage.closed, true, "previous browser context must be closed on proxy switch")
    assert.deepEqual(launchedPages[1]?.restoredState, { cookies: [{ name: "sid", value: "cookie-v1" }] })
    assert.equal(reloaded.tabs.length, 3, "all open tabs must be restored into the new proxy context")
    assert.equal(reloaded.activeTab, 1, "active tab selection must survive proxy switch")

    // Disable `/proxy` live -> proxy badge disappears cleanly
    activeProxy = undefined
    const direct = await manager.reload(opened.id, "api:app", "user")
    assert.equal(direct.proxy, undefined)
    assert.equal(launchedPages.length, 3)

    // Closing tabs one by one until the last tab closes the whole session
    await manager.manageTab(opened.id, "api:app", { action: "close", index: 2 }, "user")
    await manager.manageTab(opened.id, "api:app", { action: "close", index: 1 }, "user")
    const closedLast = await manager.manageTab(opened.id, "api:app", { action: "close", index: 0 }, "user")
    assert.equal(closedLast.closed, true)
    assert.equal(manager.current("api:app"), undefined)

    unsub()
  } finally {
    await manager.dispose()
  }
})

test("all 10 built-in local Agent CLIs receive the shared browser tool instruction and scoped env", async () => {
  assert.equal(BUILTIN_AGENT_PROFILES.length, 10)
  const dir = mkdtempSync(join(tmpdir(), "agent-cli-browser-"))
  const binDir = join(dir, "bin")
  const workDir = join(dir, "other-repo")
  const dataDir = join(dir, "data")
  mkdirSync(binDir, { recursive: true })
  mkdirSync(workDir, { recursive: true })
  mkdirSync(dataDir, { recursive: true })

  const helperJs = join(dir, "capture.mjs")
  writeFileSync(
    helperJs,
    [
      'import { writeFileSync } from "node:fs";',
      'const out = process.env.CAPTURE_OUT;',
      'const payload = { argv: process.argv.slice(2), env: {',
      '  helper: process.env.AGENT_BOT_BROWSER_HELPER ?? null,',
      '  url: process.env.BROWSER_API_URL ?? null,',
      '  token: process.env.BROWSER_AGENT_TOKEN ?? null,',
      '  rootApiToken: process.env.API_TOKEN ?? null,',
      '} };',
      'if (out) writeFileSync(out, JSON.stringify(payload));',
      'const mode = process.env.CAPTURE_PARSE ?? "text";',
      'if (mode === "claude-json" || mode === "json-result") process.stdout.write(JSON.stringify({ session_id: "s-1", result: "done" }) + "\\n");',
      'else if (mode === "codex-jsonl") process.stdout.write(JSON.stringify({ type: "thread.started", thread_id: "s-1" }) + "\\n" + JSON.stringify({ type: "item.completed", item: { type: "agent_message", text: "done" } }) + "\\n");',
      'else if (mode === "gemini-stream") process.stdout.write(JSON.stringify({ type: "init", session_id: "s-1" }) + "\\n" + JSON.stringify({ type: "message", role: "assistant", content: "done" }) + "\\n");',
      'else process.stdout.write("done\\n");',
    ].join("\n"),
  )

  for (const profile of BUILTIN_AGENT_PROFILES) {
    if (process.platform === "win32") {
      writeFileSync(
        join(binDir, `${profile.bin}.cmd`),
        `@echo off\r\n"${process.execPath}" "${helperJs}" %*\r\n`,
      )
    } else {
      const sh = join(binDir, profile.bin)
      writeFileSync(sh, `#!/bin/sh\nexec "${process.execPath}" "${helperJs}" "$@"\n`, { mode: 0o755 })
    }
  }

  const prevPath = process.env.PATH
  const prevApiToken = process.env.API_TOKEN
  process.env.PATH = `${binDir}${process.platform === "win32" ? ";" : ":"}${prevPath ?? ""}`
  process.env.API_TOKEN = "root-secret-token-must-not-leak"

  configureBrowserCliBridge({
    projectDir: dir,
    dataDir,
    helperPath: join(dir, "scripts", "browser-agent.mjs"),
    apiUrl: () => "http://127.0.0.1:3080/api/v1",
    token: () => "scoped-browser-token-1234567890",
  })

  try {
    const store = new SessionStore(join(dataDir, "sessions.json"), log, () => "opencode")
    store.setDir("chat:1", workDir)
    const registry = new AgentCliRegistry({ path: join(dataDir, "no-custom-agents.json"), log })
    const service = new AgentCliService(dir, store, log, 15_000, 30_000, undefined, registry)

    for (const profile of BUILTIN_AGENT_PROFILES) {
      const captureFile = join(dir, `cap-${profile.id}.json`)
      process.env.CAPTURE_OUT = captureFile
      process.env.CAPTURE_PARSE = profile.parse ?? "text"
      const reply = await service.prompt("chat:1", profile.id, "帮我查看任务状态")
      assert.equal(reply, "done", `CLI ${profile.id} should succeed`)
      const captured = JSON.parse(
        (await import("node:fs")).readFileSync(captureFile, "utf8"),
      ) as { argv: string[]; env: Record<string, string | null> }
      const joinedArgs = captured.argv.join("\n")
      assert.match(joinedArgs, /\[系统工具：实时共享浏览器\]/, `${profile.id} must receive browser instruction`)
      assert.match(joinedArgs, /browser-agent\.mjs/, `${profile.id} must see helper script path`)
      assert.match(joinedArgs, /snapshot/, `${profile.id} must know snapshot command`)
      assert.equal(captured.env.url, "http://127.0.0.1:3080/api/v1", `${profile.id} must get BROWSER_API_URL`)
      assert.equal(captured.env.token, "scoped-browser-token-1234567890", `${profile.id} must get scoped token`)
      assert.equal(captured.env.rootApiToken, null, `${profile.id} must NOT receive root API_TOKEN`)
    }
  } finally {
    configureBrowserCliBridge(undefined)
    delete process.env.CAPTURE_OUT
    delete process.env.CAPTURE_PARSE
    if (prevPath === undefined) delete process.env.PATH
    else process.env.PATH = prevPath
    if (prevApiToken === undefined) delete process.env.API_TOKEN
    else process.env.API_TOKEN = prevApiToken
    rmSync(dir, { recursive: true, force: true })
  }
})

test("CDP startScreencast pushes frames on demand without screenshot polling and restarts on fps change", async () => {
  let screenshotCalls = 0
  let screencastStarts = 0
  let screencastStops = 0
  let lastFps = 0
  let pushFrame: ((jpeg: Buffer) => void) | undefined

  class ScreencastPage extends FakePage {
    override async screenshot(): Promise<Buffer> {
      screenshotCalls += 1
      return Buffer.from([0xff, 0xd8, 0x01, 0xff, 0xd9])
    }
    async startScreencast(fps: number, onFrame: (jpeg: Buffer) => void): Promise<() => void> {
      screencastStarts += 1
      lastFps = fps
      pushFrame = onFrame
      return () => {
        screencastStops += 1
      }
    }
  }

  const page = new ScreencastPage()
  const manager = new BrowserSessionManager({ factory: factory(page), log, idleMs: 30_000, frameIntervalMs: 200 })
  try {
    const view = await manager.open("api:app", "http://93.184.216.34/")
    const frames: string[] = []
    const unsub = manager.subscribe(view.id, "api:app", (event) => {
      if (event.type === "frame") frames.push(event.frame.data)
    })
    await wait(30)
    assert.equal(screencastStarts, 1, "subscribing should start CDP screencast instead of interval polling")
    assert.equal(lastFps, 5)
    const shotsAfterSubscribe = screenshotCalls

    pushFrame?.(Buffer.from([0xff, 0xd8, 0xaa, 0xff, 0xd9]))
    await wait(250)
    assert.equal(screenshotCalls, shotsAfterSubscribe, "idle page with CDP screencast must not poll screenshot() on interval")
    assert.ok(frames.length >= 1)

    await manager.setFrameRate(view.id, "api:app", 10)
    await wait(30)
    assert.equal(screencastStarts, 2, "changing fps must restart screencast with new throttle")
    assert.equal(lastFps, 10)

    unsub()
    await wait(20)
    assert.ok(screencastStops >= 2, "unsubscribing last viewer must stop CDP screencast")
  } finally {
    await manager.dispose()
  }
})

test("encrypted browser profiles persist cookies across sessions without storing plaintext on disk", async () => {
  const dir = mkdtempSync(join(tmpdir(), "browser-profiles-"))
  const store = new BrowserProfileStore(dir, log)
  const launchedStates: unknown[] = []
  let liveCookieValue = "initial-secret-cookie-9988"

  class ProfilePage extends FakePage {
    async exportState(): Promise<Record<string, unknown>> {
      return {
        cookies: [{ name: "session_token", value: liveCookieValue, domain: ".example.com" }],
        origins: [{ origin: "https://example.com" }],
      }
    }
  }

  const manager = new BrowserSessionManager({
    factory: {
      launch: async (opts) => {
        launchedStates.push(opts?.storageState)
        return new ProfilePage()
      },
    },
    log,
    profiles: store,
    idleMs: 30_000,
  })

  try {
    const opened = await manager.open("api:app", "http://93.184.216.34/", "user", "work-account")
    assert.equal(opened.profile, "work-account")
    assert.equal(launchedStates[0], undefined, "brand-new profile starts clean")

    const saved = await manager.saveProfile(opened.id, "api:app", "work-account")
    assert.equal(saved.profile.name, "work-account")
    assert.ok(saved.profile.bytes > 0)

    const encPath = join(dir, "browser-profiles", "work-account.enc")
    const rawDisk = readFileSync(encPath, "utf8")
    assert.doesNotMatch(rawDisk, /initial-secret-cookie-9988/, "disk file must be AES-256-GCM ciphertext")

    // Mutate live cookie and close: close() auto-persists bound profile!
    liveCookieValue = "rotated-cookie-after-login-7766"
    await manager.close(opened.id, "api:app")

    const reopened = await manager.open("api:app", "http://93.184.216.34/dashboard", "user", "work-account")
    assert.equal(reopened.profile, "work-account")
    const restored = launchedStates[1] as { cookies?: Array<{ value?: string }> } | undefined
    assert.equal(restored?.cookies?.[0]?.value, "rotated-cookie-after-login-7766", "reopen must decrypt latest saved state")

    assert.equal(manager.listProfiles().length, 1)
    assert.equal(manager.deleteProfile("work-account"), true)
    assert.equal(manager.listProfiles().length, 0)
  } finally {
    await manager.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test("upload_ref enforces inbox/outbox sandbox and session exposes completed downloads", async () => {
  const dir = mkdtempSync(join(tmpdir(), "browser-upload-"))
  const inboxDir = join(dir, "inbox")
  const outboxDir = join(dir, "outbox")
  mkdirSync(inboxDir, { recursive: true })
  mkdirSync(outboxDir, { recursive: true })
  const safeFile = join(inboxDir, "resume.pdf")
  const secretFile = join(dir, ".env")
  writeFileSync(safeFile, "PDF-DATA")
  writeFileSync(secretFile, "API_TOKEN=top-secret")

  const uploaded: Array<{ files: string[]; index?: number; selector?: string }> = []
  class UploadDownloadPage extends FakePage {
    async uploadElement(opts: { index?: number; selector?: string; files: string[] }): Promise<void> {
      uploaded.push(opts)
    }
    downloads() {
      return [
        {
          name: "invoice.csv",
          path: "outbox/browser-123-invoice.csv",
          url: "http://93.184.216.34/invoice.csv",
          bytes: 512,
          completedAt: 1_700_000_000_000,
        },
      ]
    }
  }

  const manager = new BrowserSessionManager({
    factory: factory(new UploadDownloadPage()),
    log,
    inboxDir,
    outboxDir,
    idleMs: 30_000,
  })

  try {
    const view = await manager.open("api:app", "http://93.184.216.34/upload", "agent")
    assert.equal(view.downloads?.length, 1)
    assert.equal(view.downloads?.[0]?.name, "invoice.csv")

    await manager.input(
      view.id,
      "api:app",
      { type: "upload_ref", index: 1, files: ["inbox/resume.pdf"] },
      "agent",
    )
    assert.equal(uploaded.length, 1)
    assert.equal(uploaded[0]?.index, 1)

    await assert.rejects(
      () => manager.input(view.id, "api:app", { type: "upload_ref", index: 1, files: ["../.env"] }, "agent"),
      /禁止上传收发件沙箱目录以外的文件/,
    )
    await assert.rejects(
      () => manager.input(view.id, "api:app", { type: "upload_ref", index: 1, files: [secretFile] }, "agent"),
      /禁止上传收发件沙箱目录以外的文件/,
    )
  } finally {
    await manager.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test("createCoalescedJsonWriter coalesces burst updates and flushes synchronously before reads or shutdown", async () => {
  const dir = mkdtempSync(join(tmpdir(), "coalesced-json-"))
  const target = join(dir, "store.json")
  let serializations = 0
  let counter = 0
  const writer = createCoalescedJsonWriter(
    target,
    () => {
      serializations += 1
      return JSON.stringify({ counter })
    },
    { delayMs: 60 },
  )
  try {
    for (let i = 1; i <= 20; i += 1) {
      counter = i
      writer.schedule()
    }
    assert.equal(serializations, 0, "burst updates within debounce window should not serialize synchronously")

    await wait(120)
    assert.equal(serializations, 1, "20 rapid updates must coalesce into a single serialization + disk write")
    assert.equal((JSON.parse(readFileSync(target, "utf8")) as { counter: number }).counter, 20)

    // Schedule another delayed write, then read immediately via readJsonObject -> must auto-flush!
    counter = 99
    writer.schedule()
    const immediateRead = readJsonObject(target, () => undefined)
    assert.equal(immediateRead?.counter, 99, "readJsonObject must flush pending coalesced writes before reading")

    counter = 123
    writer.schedule()
    flushAllPendingWritesSync()
    assert.equal((JSON.parse(readFileSync(target, "utf8")) as { counter: number }).counter, 123)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test("dynamic setViewport resizes in-place or recreates context when mobile/dpr toggles", async () => {
  const launches: Array<{ width?: number; height?: number; dpr?: number; mobile?: boolean }> = []
  const inPlaceResizes: Array<{ width: number; height: number }> = []

  class ViewportPage extends FakePage {
    async setViewport(vp: { width: number; height: number }): Promise<void> {
      inPlaceResizes.push({ width: vp.width, height: vp.height })
    }
    async exportState() {
      return { cookies: [{ name: "sid", value: "keep-me" }] }
    }
  }

  const manager = new BrowserSessionManager({
    factory: {
      launch: async (opts) => {
        launches.push({ ...opts?.viewport })
        return new ViewportPage()
      },
    },
    log,
    viewport: { width: 412, height: 915, dpr: 2, mobile: true },
    idleMs: 30_000,
    allowPrivateNetwork: true,
  })

  try {
    const opened = await manager.open("api:app", "https://example.com/app", "user")
    assert.equal(launches.length, 1)
    assert.deepEqual(opened.viewport, { width: 412, height: 915, dpr: 2, mobile: true })

    // Changing width/height only should resize in-place without relaunching Chromium context
    const resized = await manager.setViewport(opened.id, "api:app", { width: 412, height: 740, dpr: 2, mobile: true })
    assert.equal(launches.length, 1, "dimension-only change must resize in-place")
    assert.deepEqual(inPlaceResizes, [{ width: 412, height: 740 }])
    assert.deepEqual(resized.viewport, { width: 412, height: 740, dpr: 2, mobile: true })

    // Toggling mobile -> desktop (1280x800, mobile=false) swaps context while preserving URL/cookies
    const desktop = await manager.setViewport(opened.id, "api:app", { width: 1280, height: 800, dpr: 2, mobile: false })
    assert.equal(launches.length, 2, "mobile/desktop mode switch must recreate context with new UA/DPR")
    assert.deepEqual(desktop.viewport, { width: 1280, height: 800, dpr: 2, mobile: false })
    assert.equal(desktop.url, "https://example.com/app")
  } finally {
    await manager.dispose()
  }
})

test("focusedElement probing, fill_focused, select_option, password trace masking, and scroll coalescing", async () => {
  let activePassword = false
  let screenshotCalls = 0
  const scrollCalls: Array<[number, number]> = []
  const filledFocused: Array<{ text: string; submit?: boolean }> = []
  const selectedOptions: Array<{ value: string; selector?: string }> = []

  class InteractivePage extends FakePage {
    async screenshot(): Promise<Buffer> {
      screenshotCalls += 1
      return Buffer.from([0xff, 0xd8, 0xff, 0xd9])
    }
    async startScreencast(_fps: number, onFrame: (jpeg: Buffer) => void): Promise<() => void> {
      onFrame(Buffer.from([0xff, 0xd8, 0xff, 0xd9]))
      return () => {}
    }
    async click(x: number, y: number): Promise<void> {
      await wait(25)
      this.actions.push(`click:${x}:${y}`)
    }
    async scroll(dx: number, dy: number): Promise<void> {
      scrollCalls.push([dx, dy])
    }
    async focusedElement() {
      return {
        tag: "input",
        inputType: activePassword ? "password" : "text",
        label: activePassword ? "密码" : "用户名",
        value: activePassword ? "" : "alice",
        isEditable: true,
        isPassword: activePassword,
        isFile: false,
        multiline: false,
        selector: activePassword ? "#pwd" : "#user",
        x: 100,
        y: 200,
        options: [],
      }
    }
    async fillFocused(text: string, submit?: boolean): Promise<void> {
      filledFocused.push({ text, submit })
    }
    async selectOption(ref: { value: string; selector?: string }): Promise<void> {
      selectedOptions.push(ref)
    }
  }

  const page = new InteractivePage()
  const manager = new BrowserSessionManager({
    factory: factory(page),
    log,
    idleMs: 30_000,
    allowPrivateNetwork: true,
  })

  try {
    const view = await manager.open("api:app", "https://example.com/login", "user")
    const unsub = manager.subscribe(view.id, "api:app", () => {})
    await wait(20)
    const baselineScreenshots = screenshotCalls

    // Burst 4 scrolls behind a slow click: the queued scrolls must coalesce into ONE Playwright scroll
    const clickP = manager.input(view.id, "api:app", { type: "click", x: 100, y: 200, button: "left" }, "user")
    const s1 = manager.input(view.id, "api:app", { type: "scroll", deltaX: 0, deltaY: 120 }, "user")
    const s2 = manager.input(view.id, "api:app", { type: "scroll", deltaX: 0, deltaY: 180 }, "user")
    const s3 = manager.input(view.id, "api:app", { type: "scroll", deltaX: 10, deltaY: 200 }, "user")
    await Promise.all([clickP, s1, s2, s3])

    assert.equal(scrollCalls.length, 1, "concurrent queued scrolls must coalesce into a single page.scroll call")
    assert.deepEqual(scrollCalls[0], [10, 500])
    assert.equal(screenshotCalls, baselineScreenshots, "active CDP screencast must skip redundant synchronous screenshot() on input")

    // Verify focusedElement & password masking in lastAction
    activePassword = true
    const afterClickPwd = await manager.input(view.id, "api:app", { type: "click", x: 100, y: 240, button: "left" }, "user")
    assert.equal(afterClickPwd.focusedElement?.isPassword, true)
    assert.equal(afterClickPwd.focusedElement?.value, "")

    const afterFillPwd = await manager.input(
      view.id,
      "api:app",
      { type: "fill_focused", text: "my-super-secret-pass", submit: true },
      "user",
    )
    assert.equal(filledFocused.length, 1)
    assert.equal(filledFocused[0]?.submit, true)
    assert.doesNotMatch(afterFillPwd.lastAction?.summary ?? "", /my-super-secret-pass/, "password text must be masked in lastAction trace")
    assert.match(afterFillPwd.lastAction?.summary ?? "", /•••/)

    await manager.input(view.id, "api:app", { type: "select_option", selector: "#role", value: "admin" }, "user")
    assert.equal(selectedOptions.length, 1)
    assert.equal(selectedOptions[0]?.value, "admin")

    unsub()
  } finally {
    await manager.dispose()
  }
})

test("uploadClientFile stages base64 to inbox and resolveDownload blocks outbox traversal", async () => {
  const dir = mkdtempSync(join(tmpdir(), "browser-client-files-"))
  const inboxDir = join(dir, "inbox")
  const outboxDir = join(dir, "outbox")
  mkdirSync(inboxDir, { recursive: true })
  mkdirSync(outboxDir, { recursive: true })
  writeFileSync(join(outboxDir, "safe-report.pdf"), "SAFE-PDF")
  writeFileSync(join(dir, "outside.secret"), "TOP-SECRET")

  const uploadedPaths: string[] = []
  class ClientFilePage extends FakePage {
    async uploadElement(ref: { files: string[] }): Promise<void> {
      uploadedPaths.push(...ref.files)
    }
    downloads() {
      return [
        { name: "safe-report.pdf", path: "outbox/safe-report.pdf", bytes: 8, completedAt: 1 },
        { name: "evil.txt", path: "outbox/../outside.secret", bytes: 10, completedAt: 2 },
      ]
    }
  }

  const manager = new BrowserSessionManager({
    factory: factory(new ClientFilePage()),
    log,
    inboxDir,
    outboxDir,
    idleMs: 30_000,
    allowPrivateNetwork: true,
  })

  try {
    const view = await manager.open("api:app", "https://example.com/files", "user")
    await manager.uploadClientFile(
      view.id,
      "api:app",
      { name: "../my doc.txt", data: Buffer.from("hello mobile upload").toString("base64"), selector: "#file" },
      "user",
    )
    assert.equal(uploadedPaths.length, 1)
    assert.equal(readFileSync(uploadedPaths[0]!, "utf8"), "hello mobile upload")

    const resolved = manager.resolveDownload(view.id, "api:app", 0)
    assert.equal(resolved.name, "safe-report.pdf")
    assert.equal(readFileSync(resolved.filePath, "utf8"), "SAFE-PDF")

    assert.throws(() => manager.resolveDownload(view.id, "api:app", 1), /禁止读取下载沙箱目录以外的文件/)
  } finally {
    await manager.dispose()
    rmSync(dir, { recursive: true, force: true })
  }
})

test("Omnibox search normalization, page scroll/history metrics, inspectAt, and findInPage", async () => {
  // Bare domains & localhost stay direct URLs; search phrases & keywords become search URLs
  assert.equal(normalizeBrowserUrl("github.com/org/repo"), "https://github.com/org/repo")
  assert.equal(normalizeBrowserUrl("localhost:3000/test", true), "http://localhost:3000/test")
  assert.equal(normalizeBrowserUrl("localhost:3000/test", false), "https://localhost:3000/test")
  assert.equal(
    normalizeBrowserUrl("playwright screencast docs"),
    "https://www.bing.com/search?q=playwright%20screencast%20docs",
  )
  assert.equal(normalizeBrowserUrl("知乎"), "https://www.bing.com/search?q=%E7%9F%A5%E4%B9%8E")

  const prevTpl = process.env.BROWSER_SEARCH_URL
  try {
    process.env.BROWSER_SEARCH_URL = "https://duckduckgo.com/?q={query}"
    assert.equal(normalizeBrowserUrl("agent bot"), "https://duckduckgo.com/?q=agent%20bot")
  } finally {
    if (prevTpl === undefined) delete process.env.BROWSER_SEARCH_URL
    else process.env.BROWSER_SEARCH_URL = prevTpl
  }

  let scrollY = 0
  let findIdx = 0
  class RichInspectPage extends FakePage {
    override async scroll(_dx: number, dy: number): Promise<void> {
      scrollY = Math.max(0, scrollY + Math.round(dy))
    }
    async pageMetrics() {
      return {
        scrollY,
        scrollHeight: 2_400,
        canGoBack: this.urlValue !== "about:blank",
        canGoForward: false,
      }
    }
    async inspectAt(x: number, y: number) {
      return {
        tag: "a",
        text: "Documentation",
        href: "https://example.com/docs",
        isEditable: false,
        selector: "#docs-link",
        x,
        y,
      }
    }
    async findInPage(query: string, action = "find") {
      if (action === "clear" || !query.trim()) {
        findIdx = 0
        return { query: "", activeMatch: 0, totalMatches: 0 }
      }
      const total = 3
      if (action === "next") findIdx = (findIdx + 1) % total
      else if (action === "prev") findIdx = (findIdx - 1 + total) % total
      else findIdx = 0
      return { query: query.trim(), activeMatch: findIdx + 1, totalMatches: total }
    }
  }

  const manager = new BrowserSessionManager({
    factory: factory(new RichInspectPage()),
    log,
    viewport: { width: 412, height: 800 },
    idleMs: 30_000,
    allowPrivateNetwork: true,
  })

  try {
    const opened = await manager.open("api:app", "https://example.com/", "user")
    assert.equal(opened.canGoBack, true)
    assert.equal(opened.scrollHeight, 2_400)

    const scrolled = await manager.input(opened.id, "api:app", { type: "scroll", deltaX: 0, deltaY: 360 }, "user")
    assert.equal(scrolled.scrollY, 360)

    const hit = await manager.inspectAt(opened.id, "api:app", 500, 900)
    assert.equal(hit?.href, "https://example.com/docs")
    assert.equal(hit?.x, 411, "inspectAt coordinates clamp within viewport")
    assert.equal(hit?.y, 799)

    const f1 = await manager.findInPage(opened.id, "api:app", "Example", "find")
    assert.deepEqual(f1.result, { query: "Example", activeMatch: 1, totalMatches: 3 })
    const f2 = await manager.findInPage(opened.id, "api:app", "Example", "next")
    assert.equal(f2.result.activeMatch, 2)
    const cleared = await manager.findInPage(opened.id, "api:app", "", "clear")
    assert.equal(cleared.result.totalMatches, 0)
  } finally {
    await manager.dispose()
  }
})


