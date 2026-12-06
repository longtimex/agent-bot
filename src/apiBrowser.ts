import { createReadStream, statSync } from "node:fs"
import { ApiError, type ApiRequestContext } from "./apiCore.js"
import {
  BrowserError,
  SAFE_BROWSER_KEY_RE,
  type BrowserControl,
  type BrowserFindAction,
  type BrowserInput,
  type BrowserSessionManager,
  type BrowserSessionView,
} from "./browserSession.js"

export interface BrowserRouteDeps {
  browser: BrowserSessionManager
  appKey: string
  readJsonBody: (req: ApiRequestContext["req"]) => Promise<Record<string, unknown>>
  json: (res: ApiRequestContext["res"], status: number, body: unknown) => void
  /** Encrypts SSE event payloads when the client connected with `x-enc: v1`. */
  encryptStream?: (plaintext: string) => string
}

export async function routeBrowser(
  deps: BrowserRouteDeps,
  ctx: ApiRequestContext,
  id: string | undefined,
  action: string | undefined,
): Promise<boolean> {
  try {
    return await routeBrowserInner(deps, ctx, id, action)
  } catch (err) {
    if (err instanceof BrowserError) throw new ApiError(err.status, err.message)
    throw err
  }
}

async function routeBrowserInner(
  deps: BrowserRouteDeps,
  ctx: ApiRequestContext,
  id: string | undefined,
  action: string | undefined,
): Promise<boolean> {
  if (ctx.segments.length > 4) return false
  if (ctx.segments.length === 4 && action !== "media") return false
  const method = ctx.method

  if (!id) {
    if (method === "POST") {
      const body = await deps.readJsonBody(ctx.req)
      const rawUrl = body.url
      const rawControl = body.control
      const rawProfile = body.profile
      const url = typeof rawUrl === "string" ? rawUrl : undefined
      const profile = typeof rawProfile === "string" && rawProfile.trim() ? rawProfile.trim() : undefined
      const session = await deps.browser.open(
        deps.appKey,
        url,
        optionalControl(rawControl) ?? "user",
        profile,
      )
      deps.json(ctx.res, 202, { browser: session })
      return true
    }
    if (method === "GET") {
      deps.json(ctx.res, 200, { browser: deps.browser.current(deps.appKey) ?? null })
      return true
    }
    return false
  }

  if (id === "profiles") {
    if (method === "GET" && !action) {
      deps.json(ctx.res, 200, { profiles: deps.browser.listProfiles() })
      return true
    }
    if (method === "DELETE" && action) {
      let decoded = action
      try {
        decoded = decodeURIComponent(action)
      } catch {
        // Validate raw segment below.
      }
      const removed = deps.browser.deleteProfile(decoded)
      deps.json(ctx.res, 200, { ok: true, removed })
      return true
    }
    return false
  }

  if (method === "GET" && !action) {
    deps.json(ctx.res, 200, { browser: deps.browser.view(id, deps.appKey) })
    return true
  }

  if (method === "GET" && action === "snapshot") {
    const selector = ctx.url.searchParams.get("selector")?.trim() || undefined
    const rawMax = ctx.url.searchParams.get("maxChars")
    const maxChars = rawMax !== null ? finiteNumber(rawMax) : undefined
    const snapshot = await deps.browser.snapshot(id, deps.appKey, {
      ...(selector ? { selector } : {}),
      ...(maxChars !== undefined ? { maxChars: Math.floor(maxChars) } : {}),
    })
    deps.json(ctx.res, 200, { browser: deps.browser.view(id, deps.appKey), snapshot })
    return true
  }

  if (method === "GET" && action === "tabs") {
    const view = deps.browser.view(id, deps.appKey)
    deps.json(ctx.res, 200, { browser: view, tabs: view.tabs, activeTab: view.activeTab })
    return true
  }

  if (method === "GET" && action === "screenshot") {
    const bytes = await deps.browser.screenshot(id, deps.appKey)
    ctx.res.writeHead(200, {
      "content-type": "image/jpeg",
      "content-length": String(bytes.byteLength),
      "cache-control": "no-store",
      "x-content-type-options": "nosniff",
    })
    ctx.res.end(bytes)
    return true
  }

  if (method === "GET" && action === "events") {
    streamBrowser(deps, ctx, id)
    return true
  }

  if (method === "GET" && action === "media") {
    const rawIdx = ctx.segments[3]
    const index = finiteNumber(rawIdx)
    if (index === undefined || !Number.isInteger(index) || index < 0) {
      throw new ApiError(400, "下载文件序号无效")
    }
    const resolved = deps.browser.resolveDownload(id, deps.appKey, index)
    const size = statSync(resolved.filePath).size
    const encodedName = encodeURIComponent(resolved.name)
    ctx.res.writeHead(200, {
      "content-type": "application/octet-stream",
      "content-length": String(size),
      "content-disposition": `attachment; filename*=UTF-8''${encodedName}`,
      "content-security-policy": "sandbox",
      "x-content-type-options": "nosniff",
      "cache-control": "no-store",
    })
    const stream = createReadStream(resolved.filePath)
    stream.on("error", () => ctx.res.destroy())
    stream.pipe(ctx.res)
    return true
  }

  if (method !== "POST") return false

  switch (action) {
    case "navigate": {
      const body = await deps.readJsonBody(ctx.req)
      const url = typeof body.url === "string" ? body.url : ""
      deps.json(ctx.res, 200, { browser: await deps.browser.navigate(id, deps.appKey, url, optionalControl(body.control)) })
      return true
    }
    case "input": {
      const body = await deps.readJsonBody(ctx.req)
      const view = deps.browser.view(id, deps.appKey)
      deps.json(ctx.res, 200, {
        browser: await deps.browser.input(id, deps.appKey, parseInput(body, view), optionalControl(body.control)),
      })
      return true
    }
    case "back": {
      const body = await deps.readJsonBody(ctx.req)
      deps.json(ctx.res, 200, { browser: await deps.browser.back(id, deps.appKey, optionalControl(body.control)) })
      return true
    }
    case "forward": {
      const body = await deps.readJsonBody(ctx.req)
      deps.json(ctx.res, 200, { browser: await deps.browser.forward(id, deps.appKey, optionalControl(body.control)) })
      return true
    }
    case "reload": {
      const body = await deps.readJsonBody(ctx.req)
      deps.json(ctx.res, 200, { browser: await deps.browser.reload(id, deps.appKey, optionalControl(body.control)) })
      return true
    }
    case "tabs": {
      const body = await deps.readJsonBody(ctx.req)
      const tabAction = body.action
      const rawIndex = body.index
      const rawUrl = body.url
      const control = optionalControl(body.control)
      if (tabAction === "new") {
        const url = typeof rawUrl === "string" && rawUrl.trim() ? rawUrl : undefined
        const result = await deps.browser.manageTab(id, deps.appKey, { action: "new", url }, control)
        deps.json(ctx.res, 200, { closed: result.closed, browser: result.browser ?? null })
        return true
      }
      if (tabAction === "select") {
        const index = finiteNumber(rawIndex)
        if (index === undefined || !Number.isInteger(index) || index < 0) {
          throw new ApiError(400, "标签页序号必须是非负整数")
        }
        const result = await deps.browser.manageTab(id, deps.appKey, { action: "select", index }, control)
        deps.json(ctx.res, 200, { closed: result.closed, browser: result.browser ?? null })
        return true
      }
      if (tabAction === "close") {
        const index = rawIndex === undefined || rawIndex === null ? undefined : finiteNumber(rawIndex)
        if (rawIndex !== undefined && rawIndex !== null && (index === undefined || !Number.isInteger(index) || index < 0)) {
          throw new ApiError(400, "标签页序号必须是非负整数")
        }
        const result = await deps.browser.manageTab(id, deps.appKey, { action: "close", index }, control)
        deps.json(ctx.res, 200, { closed: result.closed, browser: result.browser ?? null })
        return true
      }
      throw new ApiError(400, "不支持的标签页操作（支持 new / select / close）")
    }
    case "profile": {
      const body = await deps.readJsonBody(ctx.req)
      const rawName = body.name
      void optionalControl(body.control)
      const name = typeof rawName === "string" ? rawName : undefined
      const saved = await deps.browser.saveProfile(id, deps.appKey, name)
      deps.json(ctx.res, 200, { profile: saved.profile, browser: saved.browser })
      return true
    }
    case "control": {
      const body = await deps.readJsonBody(ctx.req)
      const control = requiredControl(body.control)
      deps.json(ctx.res, 200, { browser: await deps.browser.claimControl(id, deps.appKey, control) })
      return true
    }
    case "frame-rate": {
      const body = await deps.readJsonBody(ctx.req)
      const fps = Number(body.fps)
      if (!Number.isInteger(fps)) throw new ApiError(400, "fps 必须是 1–10 的整数")
      deps.json(ctx.res, 200, { browser: await deps.browser.setFrameRate(id, deps.appKey, fps) })
      return true
    }
    case "viewport": {
      const body = await deps.readJsonBody(ctx.req)
      const width = finiteNumber(body.width)
      const height = finiteNumber(body.height)
      const dpr = finiteNumber(body.dpr)
      const mobile = typeof body.mobile === "boolean" ? body.mobile : undefined
      const control = optionalControl(body.control)
      deps.json(ctx.res, 200, {
        browser: await deps.browser.setViewport(
          id,
          deps.appKey,
          {
            ...(width !== undefined ? { width } : {}),
            ...(height !== undefined ? { height } : {}),
            ...(dpr !== undefined ? { dpr } : {}),
            ...(mobile !== undefined ? { mobile } : {}),
          },
          control,
        ),
      })
      return true
    }
    case "upload": {
      const body = await deps.readJsonBody(ctx.req)
      const rawName = body.name
      const rawData = body.data
      const rawIndex = body.index
      const rawSelector = body.selector
      const control = optionalControl(body.control)
      const name = typeof rawName === "string" && rawName.trim() ? rawName.trim() : "upload.bin"
      const data = typeof rawData === "string" ? rawData : ""
      const index = rawIndex === undefined || rawIndex === null ? undefined : finiteNumber(rawIndex)
      const selector = typeof rawSelector === "string" && rawSelector.trim() ? rawSelector.trim() : undefined
      deps.json(ctx.res, 200, {
        browser: await deps.browser.uploadClientFile(id, deps.appKey, { name, data, index, selector }, control),
      })
      return true
    }
    case "inspect": {
      const body = await deps.readJsonBody(ctx.req)
      const x = finiteNumber(body.x)
      const y = finiteNumber(body.y)
      if (x === undefined || y === undefined) throw new ApiError(400, "缺少元素探测坐标 x/y")
      const target = await deps.browser.inspectAt(id, deps.appKey, x, y)
      deps.json(ctx.res, 200, { browser: deps.browser.view(id, deps.appKey), target: target ?? null })
      return true
    }
    case "find": {
      const body = await deps.readJsonBody(ctx.req)
      const query = typeof body.query === "string" ? body.query : ""
      const rawFindAction = body.action
      const findAction: BrowserFindAction =
        rawFindAction === "next" || rawFindAction === "prev" || rawFindAction === "clear" ? rawFindAction : "find"
      const found = await deps.browser.findInPage(id, deps.appKey, query, findAction)
      deps.json(ctx.res, 200, { browser: found.browser, result: found.result })
      return true
    }
    case "close":
      await deps.browser.close(id, deps.appKey)
      deps.json(ctx.res, 200, { ok: true })
      return true
    default:
      return false
  }
}

function parseInput(body: Record<string, unknown>, view: BrowserSessionView): BrowserInput {
  const type = body.type
  if (type === "click") {
    const x = finiteNumber(body.x)
    const y = finiteNumber(body.y)
    if (x === undefined || y === undefined || x < 0 || y < 0 || x > view.viewport.width || y > view.viewport.height) {
      throw new ApiError(400, "点击坐标超出浏览器视口")
    }
    const rawButton = body.button
    const button = rawButton === "right" || rawButton === "middle" ? rawButton : "left"
    return {
      type,
      x: Math.min(x, view.viewport.width - 1),
      y: Math.min(y, view.viewport.height - 1),
      button,
    }
  }
  if (type === "click_ref") {
    const rawIndex = body.index
    const rawSelector = body.selector
    const rawButton = body.button
    const index = rawIndex === undefined || rawIndex === null ? undefined : finiteNumber(rawIndex)
    const selector = typeof rawSelector === "string" && rawSelector.trim() ? rawSelector.trim() : undefined
    if (!selector && (index === undefined || !Number.isInteger(index) || index < 1)) {
      throw new ApiError(400, "请指定目标元素编号 index（≥1）或 CSS selector")
    }
    const button = rawButton === "right" || rawButton === "middle" ? rawButton : "left"
    return {
      type,
      ...(index !== undefined ? { index } : {}),
      ...(selector ? { selector } : {}),
      button,
    }
  }
  if (type === "fill_ref") {
    const rawIndex = body.index
    const rawSelector = body.selector
    const rawText = body.text
    const rawSubmit = body.submit
    const index = rawIndex === undefined || rawIndex === null ? undefined : finiteNumber(rawIndex)
    const selector = typeof rawSelector === "string" && rawSelector.trim() ? rawSelector.trim() : undefined
    if (!selector && (index === undefined || !Number.isInteger(index) || index < 1)) {
      throw new ApiError(400, "请指定目标元素编号 index（≥1）或 CSS selector")
    }
    if (typeof rawText !== "string" || rawText.length > 4_000) {
      throw new ApiError(400, "填充文本必须是长度不超过 4000 的字符串")
    }
    const submit = rawSubmit === true
    return {
      type,
      ...(index !== undefined ? { index } : {}),
      ...(selector ? { selector } : {}),
      text: rawText,
      submit,
    }
  }
  if (type === "fill_focused") {
    const rawText = body.text
    const rawSubmit = body.submit
    if (typeof rawText !== "string" || rawText.length > 4_000) {
      throw new ApiError(400, "填充文本必须是长度不超过 4000 的字符串")
    }
    return { type, text: rawText, submit: rawSubmit === true }
  }
  if (type === "select_option") {
    const rawIndex = body.index
    const rawSelector = body.selector
    const rawValue = body.value
    const index = rawIndex === undefined || rawIndex === null ? undefined : finiteNumber(rawIndex)
    const selector = typeof rawSelector === "string" && rawSelector.trim() ? rawSelector.trim() : undefined
    if (typeof rawValue !== "string") {
      throw new ApiError(400, "value 必须是字符串")
    }
    return {
      type,
      ...(index !== undefined ? { index } : {}),
      ...(selector ? { selector } : {}),
      value: rawValue,
    }
  }
  if (type === "upload_ref") {
    const rawIndex = body.index
    const rawSelector = body.selector
    const rawFiles = body.files
    const index = rawIndex === undefined || rawIndex === null ? undefined : finiteNumber(rawIndex)
    const selector = typeof rawSelector === "string" && rawSelector.trim() ? rawSelector.trim() : undefined
    if (!selector && (index === undefined || !Number.isInteger(index) || index < 1)) {
      throw new ApiError(400, "请指定目标元素编号 index（≥1）或 CSS selector")
    }
    if (!Array.isArray(rawFiles) || rawFiles.length === 0 || !rawFiles.every((f) => typeof f === "string" && f.trim())) {
      throw new ApiError(400, "files 必须是非空文件路径数组")
    }
    return {
      type,
      ...(index !== undefined ? { index } : {}),
      ...(selector ? { selector } : {}),
      files: rawFiles.map((f) => String(f).trim()),
    }
  }
  if (type === "type") {
    const text = typeof body.text === "string" ? body.text : ""
    if (!text || text.length > 4_000) throw new ApiError(400, "输入文本不能为空且不能超过 4000 字符")
    return { type, text }
  }
  if (type === "key") {
    const key = typeof body.key === "string" ? body.key : ""
    if (!SAFE_BROWSER_KEY_RE.test(key)) throw new ApiError(400, "不支持的键盘按键")
    return { type, key }
  }
  if (type === "scroll") {
    const deltaY = finiteNumber(body.deltaY)
    if (deltaY === undefined) throw new ApiError(400, "滚动 deltaY 必须是数字")
    return {
      type,
      deltaX: finiteNumber(body.deltaX) ?? 0,
      deltaY: Math.max(-5_000, Math.min(5_000, deltaY)),
    }
  }
  throw new ApiError(400, "不支持的浏览器输入类型")
}

function finiteNumber(value: unknown): number | undefined {
  const number = typeof value === "number" ? value : typeof value === "string" && value.trim() ? Number(value) : Number.NaN
  return Number.isFinite(number) ? number : undefined
}

/** Missing control keeps older clients compatible; an explicit invalid value is rejected. */
function optionalControl(value: unknown): BrowserControl | undefined {
  if (value === undefined) return undefined
  if (value === "agent" || value === "user") return value
  throw new ApiError(400, "control 必须是 agent 或 user")
}

function requiredControl(value: unknown): BrowserControl {
  const control = optionalControl(value)
  if (!control) throw new ApiError(400, "control 必须是 agent 或 user")
  return control
}

function streamBrowser(deps: BrowserRouteDeps, ctx: ApiRequestContext, id: string): void {
  const { req, res } = ctx
  const view = deps.browser.view(id, deps.appKey)
  const encrypt = ctx.encrypted ? deps.encryptStream : undefined
  res.writeHead(200, {
    "content-type": "text/event-stream; charset=utf-8",
    "cache-control": "no-cache, no-transform",
    "x-content-type-options": "nosniff",
    connection: "keep-alive",
    "x-accel-buffering": "no",
    ...(encrypt ? { "x-enc": "v1" } : {}),
  })

  let closed = false
  let blocked = false
  let latestFrame: string | undefined
  let latestNotice: string | undefined
  let endAfterDrain = false
  let unsubscribe = (): void => {}

  const writeChunk = (chunk: string, kind: "frame" | "notice" | "ping"): void => {
    if (closed) return
    if (blocked) {
      if (kind === "ping") return
      if (kind === "frame") latestFrame = chunk
      else latestNotice = chunk
      return
    }
    if (!res.write(chunk)) blocked = true
  }
  const send = (payload: string, kind: "frame" | "notice"): void => {
    const encoded = encrypt ? encrypt(payload) : payload
    writeChunk(`data: ${encoded}\n\n`, kind)
  }
  const cleanup = (): void => {
    if (closed) return
    closed = true
    latestFrame = undefined
    latestNotice = undefined
    clearInterval(heartbeat)
    res.off("drain", onDrain)
    unsubscribe()
    if (!res.writableEnded && !res.destroyed) res.end()
  }
  const onDrain = (): void => {
    blocked = false
    const notice = latestNotice
    latestNotice = undefined
    if (notice !== undefined) writeChunk(notice, "notice")
    const frame = latestFrame
    latestFrame = undefined
    if (frame !== undefined) writeChunk(frame, "frame")
    if (!blocked && endAfterDrain) cleanup()
  }
  const heartbeat = setInterval(() => writeChunk(": ping\n\n", "ping"), 15_000)

  unsubscribe = deps.browser.subscribe(id, deps.appKey, (event) => {
    if (event.type === "closed") {
      send('{"closed":true}', "notice")
      if (blocked) endAfterDrain = true
      else cleanup()
      return
    }
    if (event.type === "state") {
      send(JSON.stringify({ browser: event.browser }), "notice")
      return
    }
    send(JSON.stringify({ frame: event.frame }), "frame")
  })
  res.on("drain", onDrain)
  req.on("close", cleanup)
  req.on("error", cleanup)
  res.on("close", cleanup)
  res.on("error", cleanup)
  send(JSON.stringify({ browser: view }), "notice")
}
