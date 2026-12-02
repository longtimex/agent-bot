import { existsSync, readFileSync, unlinkSync } from "node:fs"
import { dirname, isAbsolute, resolve } from "node:path"
import process from "node:process"
import { writePrivateAtomic } from "./jsonStore.js"

export const BROWSER_AUTH_FILE = "browser-agent.auth"

export interface BrowserCliBridgeConfig {
  projectDir: string
  dataDir: string
  helperPath?: string
  apiUrl?: () => string | undefined
  token?: () => string | undefined
}

let activeBridge: BrowserCliBridgeConfig | undefined

const BROWSER_INTENT_RE =
  /(?:https?:\/\/|浏览器|网页|网站|页面|登录|验证码|填表|表单|抓包|爬取|抓取|截图|点击|打开.{0,20}\.(?:com|cn|org|net|io|dev|app|ai)\b|\b(?:browser|webpage|website|playwright|chromium)\b)/i

/** Formats a loopback/local URL that local child processes on the same host can dial. */
export function localBrowserApiBase(address: string, port: number, configuredBind: string): string {
  const bind = configuredBind.trim().toLowerCase()
  const addr = address.trim().toLowerCase()
  if (!bind || bind === "0.0.0.0" || bind === "127.0.0.1" || bind === "localhost" || addr === "0.0.0.0") {
    return `http://127.0.0.1:${port}/api/v1`
  }
  if (bind === "::" || bind === "::1" || addr === "::" || addr === "::1") {
    return `http://[::1]:${port}/api/v1`
  }
  const host = address.includes(":") && !address.startsWith("[") ? `[${address}]` : address
  return `http://${host}:${port}/api/v1`
}

export function writeBrowserAgentAuth(dataDir: string, url: string, token: string): void {
  const path = resolve(dataDir, BROWSER_AUTH_FILE)
  writePrivateAtomic(path, `${JSON.stringify({ url, token, updatedAt: new Date().toISOString() }, null, 2)}\n`)
}

export function removeBrowserAgentAuth(dataDir: string): void {
  try {
    unlinkSync(resolve(dataDir, BROWSER_AUTH_FILE))
  } catch {
    // Best-effort cleanup on stop.
  }
}

export function configureBrowserCliBridge(config: BrowserCliBridgeConfig | undefined): void {
  activeBridge = config
}

/** Scoped environment variables so Agent CLIs and OpenCode locate the shared browser helper from any `/dir`. */
export function browserCliEnv(): Record<string, string> {
  if (!activeBridge) return {}
  const helperPath = activeBridge.helperPath ?? resolve(activeBridge.projectDir, "scripts", "browser-agent.mjs")
  const url = activeBridge.apiUrl?.()
  const token = activeBridge.token?.()
  return {
    AGENT_BOT_HOME: activeBridge.projectDir,
    DATA_DIR: activeBridge.dataDir,
    AGENT_BOT_BROWSER_HELPER: helperPath,
    ...(url ? { BROWSER_API_URL: url } : {}),
    ...(token ? { BROWSER_AGENT_TOKEN: token } : {}),
  }
}

export function browserCliInstruction(helperPath: string): string {
  const quoted = helperPath.includes(" ") ? `"${helperPath}"` : helperPath
  return (
    `[系统工具：实时共享浏览器]\n` +
    `当任务需要打开网页、点击、输入、提取网页 DOM 正文/元素、切换多标签/弹窗、登录，或让用户在 Android App「浏览器」页实时观看/接管时，请优先使用内置浏览器工具（不要自行启动独立 Chromium/Playwright；该会话会自动继承 /proxy 网络代理）：\n` +
    `node ${quoted} <命令>\n` +
    `命令：open [--profile <name>] [url] | profiles | profile save [name] | profile delete <name> | snapshot [selector] [--max N]（读取页面正文、标题大纲与带 index 编号的可交互元素） | elements [selector] | text [selector] | click-ref <index|selector> | fill <index|selector> "<文本>" [--submit] | upload <index|selector> <inbox/文件名...> | downloads（查看浏览器自动落盘到 outbox/ 的下载文件） | click <x> <y> | type "<文本>" | key <Enter|Backspace|Tab|Escape|...> | scroll <deltaY> [deltaX] | tabs | tab new [url] | tab <序号> | tab close [序号] | navigate <url> | back | forward | reload | frame-rate <1-10> | takeover | screenshot（保存到 outbox/，回复末尾附 [[image:outbox/文件名.jpg]] 可发图） | close\n` +
    `规则：优先通过 snapshot 获取元素 index 后用 click-ref / fill 精准操作；若返回 409 提示由用户控制，仅在用户要求继续时执行 takeover；遇到登录密码或验证码请让用户在手机端点击「接管」完成。`
  )
}

/** Appends the shared browser tool instruction for all local Agent CLIs without polluting stored user turns. */
export function withBrowserCliHint(
  prompt: string,
  opts: { isNew: boolean; stateless: boolean },
): string {
  if (!activeBridge) return prompt
  // Only advertise when the local HTTP API is reachable.
  if (activeBridge.apiUrl && !activeBridge.apiUrl()) return prompt
  if (!opts.stateless && !opts.isNew && !BROWSER_INTENT_RE.test(prompt)) return prompt
  const helperPath = activeBridge.helperPath ?? resolve(activeBridge.projectDir, "scripts", "browser-agent.mjs")
  return `${prompt}\n\n${browserCliInstruction(helperPath)}`
}

/**
 * Unwraps npm/Node `.cmd` shims on Windows into `(process.execPath, [script, ...args])` so Node 20.12+
 * never throws `EINVAL` and never falls back to `cmd.exe` shell interpolation.
 */
export function resolveCliSpawn(binPath: string, args: string[]): { command: string; args: string[] } {
  if (process.platform === "win32" && /\.(?:cmd|bat)$/i.test(binPath)) {
    try {
      const content = readFileSync(binPath, "utf8").slice(0, 8_192)
      const dir = dirname(binPath)
      const dp0 = /%~?dp0%[\\/]([^\r\n"]+?\.c?m?js)\b/i.exec(content)
      if (dp0?.[1]) {
        const script = resolve(dir, dp0[1])
        if (existsSync(script)) return { command: process.execPath, args: [script, ...args] }
      }
      for (const match of content.matchAll(/"([^"\r\n]+?\.c?m?js)"/gi)) {
        const raw = match[1]!
        const script = isAbsolute(raw) ? raw : resolve(dir, raw)
        if (existsSync(script)) return { command: process.execPath, args: [script, ...args] }
      }
    } catch {
      // Fall through to direct spawn.
    }
  }
  return { command: binPath, args }
}
