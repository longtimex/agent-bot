#!/usr/bin/env node
/**
 * Local browser-control helper for OpenCode and all 10 local Agent CLIs.
 *
 * Talks directly to the running Bot HTTP API (bypassing any outbound HTTP_PROXY env var
 * and preferring the scoped `browser-agent.auth` credential written by ApiServer) so the
 * Android App's「浏览器」screen views and shares the exact same multi-tab Chromium session.
 */
import { existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs"
import { dirname, isAbsolute, join, resolve } from "node:path"
import { fileURLToPath } from "node:url"
import { Agent, fetch as undiciFetch } from "undici"

const scriptRoot = resolve(dirname(fileURLToPath(import.meta.url)), "..")
const projectRoot = resolve(process.env.AGENT_BOT_HOME || scriptRoot)
const configuredDataDir = process.env.DATA_DIR?.trim()
const dataDir = configuredDataDir
  ? (isAbsolute(configuredDataDir) ? configuredDataDir : resolve(projectRoot, configuredDataDir))
  : join(projectRoot, "data")

// Always talk directly to the local Bot HTTP API even when `/proxy` sets HTTP_PROXY in child env.
const directAgent = new Agent({ connect: { timeout: 10_000 } })

function envValue(key) {
  const direct = process.env[key]?.trim()
  if (direct) return direct
  const envPath = join(projectRoot, ".env")
  if (!existsSync(envPath)) return ""
  try {
    const re = new RegExp(`^\\s*(?:export\\s+)?${key}\\s*=(.*)$`)
    for (const line of readFileSync(envPath, "utf8").split(/\r?\n/)) {
      const m = re.exec(line)
      if (!m) continue
      return m[1].trim().replace(/^(['"])(.*)\1$/, "$2")
    }
  } catch {
    // Optional fallback when running outside Bot child env.
  }
  return ""
}

function readScopedAuth() {
  const authPath = join(dataDir, "browser-agent.auth")
  if (!existsSync(authPath)) return undefined
  try {
    const parsed = JSON.parse(readFileSync(authPath, "utf8"))
    if (
      parsed &&
      typeof parsed.url === "string" &&
      parsed.url.trim() &&
      typeof parsed.token === "string" &&
      parsed.token.length >= 16
    ) {
      return { url: parsed.url.trim(), token: parsed.token.trim() }
    }
  } catch {
    // Fall back to explicit env / api-token.json below.
  }
  return undefined
}

const scopedAuth = readScopedAuth()

function resolveApiBase() {
  const explicit = process.env.API_LOCAL_URL?.trim() || process.env.BROWSER_API_URL?.trim()
  if (explicit) {
    const clean = explicit.replace(/\/$/, "")
    return clean.endsWith("/api/v1") ? clean : `${clean}/api/v1`
  }
  if (scopedAuth?.url) {
    const clean = scopedAuth.url.replace(/\/$/, "")
    return clean.endsWith("/api/v1") ? clean : `${clean}/api/v1`
  }
  const port = envValue("API_PORT") || "3080"
  const bind = (envValue("API_BIND") || "127.0.0.1").trim().toLowerCase()
  let host = "127.0.0.1"
  if (bind === "::" || bind === "::1") host = "[::1]"
  else if (bind && bind !== "0.0.0.0" && bind !== "127.0.0.1" && bind !== "localhost") {
    host = bind.includes(":") && !bind.startsWith("[") ? `[${bind}]` : bind
  }
  return `http://${host}:${port}/api/v1`
}

function apiToken() {
  const explicit = process.env.BROWSER_AGENT_TOKEN?.trim() || process.env.API_TOKEN?.trim()
  if (explicit) return explicit
  if (scopedAuth?.token) return scopedAuth.token
  const fromDotEnv = envValue("API_TOKEN")
  if (fromDotEnv) return fromDotEnv
  const tokenPath = join(dataDir, "api-token.json")
  try {
    const parsed = JSON.parse(readFileSync(tokenPath, "utf8"))
    if (parsed && typeof parsed.token === "string" && parsed.token.length >= 16) return parsed.token
  } catch {
    // Actionable error thrown below.
  }
  throw new Error(
    `找不到浏览器访问凭据；请确认 Bot 的 HTTP API（API_ENABLED=1）正在运行，或检查 ${join(dataDir, "browser-agent.auth")}。`,
  )
}

const apiBase = resolveApiBase()

async function request(method, path, body, raw = false) {
  const headers = { Authorization: `Bearer ${apiToken()}` }
  // Every mutation declares the Agent lease; close and DELETE carry no body.
  const payload = method === "POST" && !path.endsWith("/close")
    ? { ...(body && typeof body === "object" ? body : {}), control: "agent" }
    : body
  if (payload !== undefined) headers["content-type"] = "application/json"
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), 35_000)
  try {
    const response = await undiciFetch(`${apiBase}${path}`, {
      method,
      headers,
      dispatcher: directAgent,
      signal: controller.signal,
      ...(payload === undefined ? {} : { body: JSON.stringify(payload) }),
    })
    const bytes = Buffer.from(await response.arrayBuffer())
    if (!response.ok) {
      const detail = bytes.toString("utf8").slice(0, 500)
      throw new Error(`浏览器 API ${response.status}: ${detail}`)
    }
    if (raw) return { bytes, contentType: response.headers.get("content-type") || "" }
    const text = bytes.toString("utf8")
    return text ? JSON.parse(text) : {}
  } finally {
    clearTimeout(timer)
  }
}

async function currentSession() {
  const body = await request("GET", "/browser")
  if (!body?.browser?.id) throw new Error("当前没有浏览器会话；先运行 open <url>。")
  return body.browser
}

function print(value) {
  process.stdout.write(`${JSON.stringify(value)}\n`)
}

function numberArg(value, name) {
  const parsed = Number(value)
  if (!Number.isFinite(parsed)) throw new Error(`${name} 必须是数字`)
  return parsed
}

function parseOpenArgs(rawArgs) {
  let profile
  const urlParts = []
  for (let i = 0; i < rawArgs.length; i += 1) {
    const token = rawArgs[i]
    if ((token === "--profile" || token === "-p") && rawArgs[i + 1] !== undefined) {
      profile = rawArgs[++i].trim()
    } else if (token.startsWith("--profile=")) {
      profile = token.slice("--profile=".length).trim()
    } else {
      urlParts.push(token)
    }
  }
  const url = urlParts.join(" ").trim() || undefined
  return { ...(url ? { url } : {}), ...(profile ? { profile } : {}) }
}

function snapshotQuery(rawArgs) {
  const selectorParts = []
  let maxChars
  for (let i = 0; i < rawArgs.length; i += 1) {
    const token = rawArgs[i]
    if (token === "--max" && rawArgs[i + 1] !== undefined) {
      maxChars = numberArg(rawArgs[++i], "max")
    } else if (token.startsWith("--max=")) {
      maxChars = numberArg(token.slice(6), "max")
    } else {
      selectorParts.push(token)
    }
  }
  const params = new URLSearchParams()
  const selector = selectorParts.join(" ").trim()
  if (selector) params.set("selector", selector)
  if (maxChars !== undefined) params.set("maxChars", String(Math.floor(maxChars)))
  const qs = params.toString()
  return qs ? `?${qs}` : ""
}

function elementTarget(raw) {
  const trimmed = raw?.trim() || ""
  if (!trimmed) throw new Error("请提供元素编号（如 1）或 CSS 选择器（如 #submit）")
  if (/^\d+$/.test(trimmed)) {
    const index = Number(trimmed)
    if (index < 1) throw new Error("元素编号从 1 开始")
    return { index }
  }
  return { selector: trimmed }
}

const [command = "help", ...args] = process.argv.slice(2)
try {
  switch (command) {
    case "open": {
      const body = await request("POST", "/browser", parseOpenArgs(args))
      print(body.browser)
      break
    }
    case "state": {
      print(await currentSession())
      break
    }
    case "profiles": {
      print(await request("GET", "/browser/profiles"))
      break
    }
    case "profile": {
      const sub = args[0] || "list"
      if (sub === "list") {
        print(await request("GET", "/browser/profiles"))
        break
      }
      if (sub === "save") {
        const session = await currentSession()
        const name = args[1]?.trim() || session.profile
        if (!name) throw new Error("请指定档案名称，例如 profile save default")
        print(await request("POST", `/browser/${session.id}/profile`, { name }))
        break
      }
      if (sub === "delete" || sub === "rm" || sub === "del") {
        const name = args[1]?.trim()
        if (!name) throw new Error("请指定要删除的档案名称，例如 profile delete default")
        print(await request("DELETE", `/browser/profiles/${encodeURIComponent(name)}`))
        break
      }
      throw new Error("profile 子命令支持：list | save [name] | delete <name>")
    }
    case "downloads": {
      const session = await currentSession()
      print({ downloads: session.downloads ?? [] })
      break
    }
    case "snapshot": {
      const session = await currentSession()
      print(await request("GET", `/browser/${session.id}/snapshot${snapshotQuery(args)}`))
      break
    }
    case "elements": {
      const session = await currentSession()
      const res = await request("GET", `/browser/${session.id}/snapshot${snapshotQuery(args)}`)
      print({
        url: res.snapshot?.url,
        title: res.snapshot?.title,
        meta: res.snapshot?.meta,
        elements: res.snapshot?.elements ?? [],
      })
      break
    }
    case "text": {
      const session = await currentSession()
      const res = await request("GET", `/browser/${session.id}/snapshot${snapshotQuery(args)}`)
      print({
        url: res.snapshot?.url,
        title: res.snapshot?.title,
        headings: res.snapshot?.headings ?? [],
        text: res.snapshot?.text ?? "",
      })
      break
    }
    case "navigate": {
      const session = await currentSession()
      print((await request("POST", `/browser/${session.id}/navigate`, { url: args.join(" ").trim() })).browser)
      break
    }
    case "click": {
      const session = await currentSession()
      const x = numberArg(args[0], "x")
      const y = numberArg(args[1], "y")
      const button = args[2] === "right" || args[2] === "middle" ? args[2] : "left"
      print((await request("POST", `/browser/${session.id}/input`, { type: "click", x, y, button })).browser)
      break
    }
    case "click-ref": {
      const session = await currentSession()
      const target = elementTarget(args[0])
      const button = args[1] === "right" || args[1] === "middle" ? args[1] : "left"
      print((await request("POST", `/browser/${session.id}/input`, { type: "click_ref", ...target, button })).browser)
      break
    }
    case "fill": {
      const session = await currentSession()
      const target = elementTarget(args[0])
      const rest = args.slice(1)
      let submit = false
      const textParts = []
      for (const part of rest) {
        if (part === "--submit") submit = true
        else textParts.push(part)
      }
      if (rest.length === 0) throw new Error("fill 需要目标元素与文本，例如 fill 2 \"搜索词\" [--submit]")
      const text = textParts.join(" ")
      print((await request("POST", `/browser/${session.id}/input`, { type: "fill_ref", ...target, text, submit })).browser)
      break
    }
    case "upload": {
      const session = await currentSession()
      const target = elementTarget(args[0])
      const files = args.slice(1).map((f) => f.trim()).filter(Boolean)
      if (files.length === 0) throw new Error("upload 需要目标元素与文件路径（位于 inbox/ 或 outbox/）")
      print((await request("POST", `/browser/${session.id}/input`, { type: "upload_ref", ...target, files })).browser)
      break
    }
    case "type": {
      const session = await currentSession()
      const text = args.join(" ")
      if (!text) throw new Error("type 需要文本")
      print((await request("POST", `/browser/${session.id}/input`, { type: "type", text })).browser)
      break
    }
    case "key": {
      const session = await currentSession()
      if (!args[0]) throw new Error("key 需要按键名，例如 Enter、Backspace、Tab 或 ArrowDown")
      print((await request("POST", `/browser/${session.id}/input`, { type: "key", key: args[0] })).browser)
      break
    }
    case "scroll": {
      const session = await currentSession()
      const deltaY = numberArg(args[0], "deltaY")
      const deltaX = args[1] === undefined ? 0 : numberArg(args[1], "deltaX")
      print((await request("POST", `/browser/${session.id}/input`, { type: "scroll", deltaX, deltaY })).browser)
      break
    }
    case "tabs": {
      const session = await currentSession()
      const res = await request("GET", `/browser/${session.id}/tabs`)
      print({ activeTab: res.activeTab, tabs: res.tabs })
      break
    }
    case "tab": {
      const session = await currentSession()
      const sub = args[0]
      if (!sub || sub === "list") {
        const res = await request("GET", `/browser/${session.id}/tabs`)
        print({ activeTab: res.activeTab, tabs: res.tabs })
        break
      }
      if (sub === "new") {
        const url = args.slice(1).join(" ").trim() || undefined
        const res = await request("POST", `/browser/${session.id}/tabs`, { action: "new", ...(url ? { url } : {}) })
        print(res.browser ?? res)
        break
      }
      if (sub === "close") {
        const index = args[1] === undefined ? undefined : numberArg(args[1], "index")
        const res = await request("POST", `/browser/${session.id}/tabs`, {
          action: "close",
          ...(index !== undefined ? { index } : {}),
        })
        print(res)
        break
      }
      const index = sub === "select" ? numberArg(args[1], "index") : numberArg(sub, "index")
      const res = await request("POST", `/browser/${session.id}/tabs`, { action: "select", index })
      print(res.browser ?? res)
      break
    }
    case "frame-rate": {
      const session = await currentSession()
      const fps = numberArg(args[0], "fps")
      print((await request("POST", `/browser/${session.id}/frame-rate`, { fps })).browser)
      break
    }
    case "takeover": {
      const session = await currentSession()
      print((await request("POST", `/browser/${session.id}/control`, { control: "agent" })).browser)
      break
    }
    case "find": {
      const session = await currentSession()
      const sub = (args[0] || "").trim()
      if (sub === "clear" && args.length === 1) {
        print((await request("POST", `/browser/${session.id}/find`, { query: "", action: "clear" })).result)
        break
      }
      const tail = args.length > 1 ? args[args.length - 1] : ""
      const hasDir = tail === "next" || tail === "prev"
      const query = (hasDir ? args.slice(0, -1) : args).join(" ").trim()
      const findAction = hasDir ? tail : "find"
      print((await request("POST", `/browser/${session.id}/find`, { query, action: findAction })).result)
      break
    }
    case "back":
    case "forward":
    case "reload": {
      const session = await currentSession()
      print((await request("POST", `/browser/${session.id}/${command}`)).browser)
      break
    }
    case "screenshot": {
      const session = await currentSession()
      const { bytes } = await request("GET", `/browser/${session.id}/screenshot`, undefined, true)
      const outbox = join(dataDir, "outbox")
      mkdirSync(outbox, { recursive: true })
      const file = join(outbox, `browser-${Date.now()}.jpg`)
      writeFileSync(file, bytes)
      print({ path: `outbox/${file.split(/[\\/]/).pop()}`, bytes: bytes.length })
      break
    }
    case "close": {
      const session = await currentSession()
      await request("POST", `/browser/${session.id}/close`)
      print({ closed: session.id })
      break
    }
    case "help":
    default:
      print({
        usage: [
          "open [--profile <name>] [url]",
          "state | downloads",
          "profiles | profile save [name] | profile delete <name>",
          "snapshot [selector] [--max N] | elements [selector] | text [selector] [--max N]",
          "navigate <url>",
          "click-ref <index|selector> [left|right|middle]",
          "fill <index|selector> <text> [--submit]",
          "upload <index|selector> <inbox/file...>",
          "click <x> <y> [left|right|middle]",
          "type <text>",
          "key <Enter|Backspace|Tab|Escape|ArrowDown|...>",
          "scroll <deltaY> [deltaX]",
          "tabs | tab new [url] | tab <index> | tab close [index]",
          "back | forward | reload",
          "frame-rate <1-10>",
          "find <query> [next|prev] | find clear",
          "takeover",
          "screenshot",
          "close",
        ],
      })
      if (command !== "help") process.exitCode = 2
  }
} catch (err) {
  console.error(`browser-agent: ${err instanceof Error ? err.message : String(err)}`)
  process.exitCode = 1
} finally {
  await directAgent.close().catch(() => undefined)
}
