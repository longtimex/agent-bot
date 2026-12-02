import { chmodSync, existsSync, mkdirSync, readFileSync, renameSync, writeFileSync } from "node:fs"
import { dirname } from "node:path"
import process from "node:process"
import { CC_SWITCH_APPS, redactSecrets } from "./ccswitch.js"
import { FEISHU_OPEN_ID_RE } from "./config.js"
import { withFileLock } from "./fileLock.js"
import type { Logger } from "./logger.js"

export interface OpsEnvEntry {
  key: string
  value?: string
  secret: boolean
  editable: boolean
}

export interface OpsEnvList {
  exists: boolean
  entries: OpsEnvEntry[]
}

export interface OpsEnvResult {
  ok: boolean
  message: string
}

export interface EnvRule {
  hint: string
  validate: (value: string) => string | undefined
}

function intRule(min: number, max: number): EnvRule {
  return {
    hint: `${min} ~ ${max} 的整数`,
    validate: (value) => {
      const parsed = Number(value)
      return /^-?\d+$/.test(value) && Number.isInteger(parsed) && parsed >= min && parsed <= max
        ? undefined
        : `需要 ${min} ~ ${max} 的整数`
    },
  }
}

function enumRule(values: readonly string[]): EnvRule {
  return {
    hint: values.join(" / "),
    validate: (value) => (values.includes(value) ? undefined : `可选值：${values.join("、")}`),
  }
}

const boolRule: EnvRule = {
  hint: "0 或 1",
  validate: (value) =>
    ["0", "1", "true", "false", "yes", "no", "on", "off"].includes(value.toLowerCase())
      ? undefined
      : "只接受 0 / 1",
}

const pathRule: EnvRule = {
  hint: "文件或目录路径",
  validate: (value) =>
    value.startsWith("-") || value.includes("\0") ? "路径不能以 - 开头或包含空字符" : undefined,
}

function urlRule(optional: boolean): EnvRule {
  return {
    hint: optional ? "http(s) URL，留空表示默认" : "http(s) URL",
    validate: (value) => {
      if (!value) return optional ? undefined : "不能为空"
      try {
        const parsed = new URL(value)
        return parsed.protocol === "http:" || parsed.protocol === "https:" ? undefined : "只支持 http:// 或 https://"
      } catch {
        return "URL 格式无效"
      }
    },
  }
}

function timezoneRule(value: string): string | undefined {
  try {
    new Intl.DateTimeFormat("en-US", { timeZone: value })
    return undefined
  } catch {
    return "需要 IANA 时区名，例如 Asia/Shanghai"
  }
}

function allowUsersRule(value: string): string | undefined {
  const ids = value
    .split(",")
    .map((item) => item.trim())
    .filter(Boolean)
  if (ids.length === 0) return "至少需要 1 个 Telegram 用户 ID"
  if (ids.length > 200) return "白名单最多 200 个 ID"
  const bad = ids.filter((item) => !/^\d{1,20}$/.test(item))
  return bad.length > 0 ? `用户 ID 只能是数字（收到：${bad.join("、")}）` : undefined
}

function allowOpenIdsRule(value: string): string | undefined {
  const ids = value
    .split(",")
    .map((item) => item.trim())
    .filter(Boolean)
  if (ids.length === 0) return "至少需要 1 个飞书 open_id"
  if (ids.length > 200) return "白名单最多 200 个 open_id"
  const bad = ids.filter((item) => !FEISHU_OPEN_ID_RE.test(item))
  return bad.length > 0 ? `open_id 应形如 ou_xxx（收到：${bad.join("、")}）` : undefined
}

const ENV_RULES: Record<string, EnvRule> = {
  TASK_TIMEOUT_MS: intRule(10_000, 86_400_000),
  TASK_MAX_TIMEOUT_MS: intRule(0, 86_400_000),
  MAX_REPLY_LENGTH: intRule(100, 4000),
  MAX_MEDIA_MB: intRule(1, 100),
  MAX_INPUT_MB: intRule(0, 100_000),
  REMINDER_TIMEZONE: { hint: "IANA 时区", validate: timezoneRule },
  LOG_LEVEL: enumRule(["debug", "info", "warn", "error"]),
  STARTUP_NOTICE: boolRule,
  USAGE_DAILY_REPORT: boolRule,
  ENGINE_HEALTH_ALERTS: boolRule,
  USAGE_DAILY_REPORT_TIME: {
    hint: "HH:MM（24 小时制，按 REMINDER_TIMEZONE）",
    validate: (value) => (/^([01]\d|2[0-3]):[0-5]\d$/.test(value) ? undefined : "时间格式无效，应为 HH:MM"),
  },
  STT_BASE_URL: urlRule(true),
  STT_MODEL: {
    hint: "转写模型名（如 whisper-1）",
    validate: (value) => (/^[A-Za-z0-9][A-Za-z0-9._-]*$/.test(value) ? undefined : "模型名格式无效"),
  },
  STT_LANGUAGE: {
    hint: "语言代码（如 zh，可留空）",
    validate: (value) => (/^[A-Za-z]{2,8}(-[A-Za-z0-9]+)*$/.test(value) ? undefined : "语言代码格式无效"),
  },
  MEDIA_ALLOW_PRIVATE_URLS: boolRule,
  API_ENCRYPTION: boolRule,
  TELEGRAM_ALLOW_ALL_USERS: boolRule,
  TELEGRAM_ALLOW_USERS: { hint: "逗号分隔的 Telegram 用户 ID（请用 /access 修改）", validate: allowUsersRule },
  FEISHU_ALLOW_ALL_USERS: boolRule,
  FEISHU_ALLOW_OPEN_IDS: { hint: "逗号分隔的飞书 open_id（请用 /access 修改）", validate: allowOpenIdsRule },
  FEISHU_CALLBACK_ENABLED: boolRule,
  FEISHU_CALLBACK_PORT: intRule(1, 65535),
  FEISHU_CALLBACK_BIND: {
    hint: "回调监听地址（如 0.0.0.0 或 127.0.0.1）",
    validate: (value) => (value.trim() ? undefined : "监听地址不能为空"),
  },
  FEISHU_CALLBACK_PATH: {
    hint: "回调路径（以 / 开头，如 /feishu/card）",
    validate: (value) =>
      /^\/[A-Za-z0-9._~/-]+$/.test(value) && !value.includes("//") ? undefined : "路径无效",
  },
  OPENCODE_URL: urlRule(false),
  OPENCODE_AGENT: {
    hint: "agent 名称（字母、数字、点、下划线、连字符）",
    validate: (value) => (/^[A-Za-z0-9][A-Za-z0-9._-]*$/.test(value) ? undefined : "agent 名称格式无效"),
  },
  CC_SWITCH_APP: enumRule(CC_SWITCH_APPS),
  CC_SWITCH_BIN: pathRule,
  AGENT_CLI_CONFIG: pathRule,
  PROXY_TEST_URL: urlRule(true),
  BROWSER_CHROME_PATH: pathRule,
  BROWSER_HEADLESS: boolRule,
  BROWSER_VIEWPORT_WIDTH: intRule(240, 1920),
  BROWSER_VIEWPORT_HEIGHT: intRule(320, 2400),
  BROWSER_FRAME_INTERVAL_MS: intRule(100, 5000),
  BROWSER_IDLE_MS: intRule(30_000, 3_600_000),
  BROWSER_MAX_SESSIONS: intRule(1, 4),
  BROWSER_ALLOW_PRIVATE_NETWORK: boolRule,
}

export const OPS_ENV_RULES: Readonly<Record<string, EnvRule>> = ENV_RULES
export const OPS_ENV_KEYS = Object.keys(ENV_RULES)

export const OPS_COMMAND_MANAGED_KEYS: ReadonlySet<string> = new Set([
  "TELEGRAM_ALLOW_USERS",
  "FEISHU_ALLOW_OPEN_IDS",
])

export const OPS_HOT_ENV_KEYS: ReadonlySet<string> = new Set([
  "REMINDER_TIMEZONE",
  "TELEGRAM_ALLOW_USERS",
  "FEISHU_ALLOW_OPEN_IDS",
])

const SECRET_KEY_RE = /(TOKEN|SECRET|PASSWORD|PASSWD|PRIVATE_KEY|CREDENTIAL|AUTH|_KEY$|API_KEY)/i
const ENV_LINE_RE = /^\s*(?:export\s+)?([A-Za-z_][A-Za-z0-9_]*)\s*=(.*)$/

function unquoteEnv(value: string): string {
  const trimmed = value.trim()
  if (trimmed.length >= 2) {
    const first = trimmed[0]
    const last = trimmed[trimmed.length - 1]
    if ((first === '"' && last === '"') || (first === "'" && last === "'")) {
      return trimmed.slice(1, -1)
    }
  }
  return trimmed
}

function quoteEnv(value: string): string | undefined {
  if (!value) return ""
  if (/^[A-Za-z0-9_./:@%+,~-]+$/.test(value)) return value
  if (!value.includes("'")) return `'${value}'`
  if (!/["\\]/.test(value)) return `"${value}"`
  return undefined
}

function lineMatchesKey(line: string, key: string): boolean {
  const match = ENV_LINE_RE.exec(line)
  return Boolean(match && match[1] === key)
}

function withEnvLock(envPath: string, fn: () => void): OpsEnvResult | undefined {
  try {
    withFileLock(envPath, fn)
    return undefined
  } catch (err) {
    const message = err instanceof Error ? err.message : String(err)
    if (!/正被另一个进程写入/.test(message)) throw err
    return { ok: false, message: ".env 正被另一个进程修改（可能是 npm run setup），请稍后重试。" }
  }
}

function writeEnvFile(envPath: string, content: string): void {
  mkdirSync(dirname(envPath), { recursive: true })
  const temp = `${envPath}.${process.pid}.tmp`
  writeFileSync(temp, content, { mode: 0o600 })
  chmodSync(temp, 0o600)
  renameSync(temp, envPath)
  chmodSync(envPath, 0o600)
}

export function envListFromFile(envPath: string): OpsEnvList {
  if (!existsSync(envPath)) return { exists: false, entries: [] }
  let content = ""
  try {
    content = readFileSync(envPath, "utf8")
  } catch {
    return { exists: false, entries: [] }
  }
  const entries: OpsEnvEntry[] = []
  for (const line of content.split(/\r?\n/)) {
    const match = ENV_LINE_RE.exec(line)
    if (!match || !match[1]) continue
    const key = match[1]
    const secret = SECRET_KEY_RE.test(key)
    entries.push({
      key,
      value: secret ? undefined : redactSecrets(unquoteEnv(match[2] ?? "")),
      secret,
      editable: Object.hasOwn(ENV_RULES, key) && !OPS_COMMAND_MANAGED_KEYS.has(key),
    })
  }
  return { exists: true, entries }
}

export function envSetInFile(
  envPath: string,
  rawKey: string,
  rawValue: string,
  managed = false,
  log?: Logger,
): OpsEnvResult {
  const key = rawKey.trim().toUpperCase()
  const rule = Object.hasOwn(ENV_RULES, key) ? ENV_RULES[key] : undefined
  if (!rule) {
    return {
      ok: false,
      message: `不支持在聊天中修改 ${key || "该配置"}。可修改：${OPS_ENV_KEYS.join("、")}`,
    }
  }
  if (!managed && OPS_COMMAND_MANAGED_KEYS.has(key)) {
    return { ok: false, message: `${key} 请使用 /access 修改：它会同时更新运行中的白名单，并阻止把自己移出。` }
  }
  const value = rawValue.trim()
  if (value.length > 500) return { ok: false, message: "配置值过长（上限 500 字符）。" }
  if (/[\r\n\0]/.test(value)) return { ok: false, message: "配置值不能包含换行或空字符。" }
  const error = rule.validate(value)
  if (error) return { ok: false, message: `${key} 无效：${error}。` }

  const quoted = quoteEnv(value)
  if (quoted === undefined) {
    return {
      ok: false,
      message: `${key} 同时含有单引号与双引号/反斜杠，无法安全写入 .env；请改用其他路径或值。`,
    }
  }
  const line = `${key}=${quoted}`
  const busy = withEnvLock(envPath, () => {
    const content = existsSync(envPath) ? readFileSync(envPath, "utf8") : ""
    const rows = content ? content.split(/\r?\n/) : []
    const index = rows.findIndex((row) => lineMatchesKey(row, key))
    const filtered = rows.filter((row) => !lineMatchesKey(row, key))
    if (index >= 0) filtered.splice(Math.min(index, filtered.length), 0, line)
    else filtered.push(line)
    while (filtered.length > 0 && filtered[filtered.length - 1] === "") filtered.pop()
    writeEnvFile(envPath, `${filtered.join("\n")}\n`)
  })
  if (busy) return busy
  log?.info(`updated .env key ${key}`)
  return {
    ok: true,
    message: OPS_HOT_ENV_KEYS.has(key)
      ? `已更新 ${key}，立即生效，无需重启。`
      : `已更新 ${key}。重启 Bot 后生效（发送 /restart）；若修改的是 OpenCode 相关配置，还需重启 OpenCode 服务。`,
  }
}

export function envUnsetInFile(envPath: string, rawKey: string, log?: Logger): OpsEnvResult {
  const key = rawKey.trim().toUpperCase()
  if (!Object.hasOwn(ENV_RULES, key)) {
    return { ok: false, message: `不支持在聊天中修改 ${key || "该配置"}。` }
  }
  if (OPS_COMMAND_MANAGED_KEYS.has(key)) {
    return { ok: false, message: `${key} 请使用 /access del <ID> 逐项删除：清空白名单会让所有人都无法使用 Bot。` }
  }
  if (!existsSync(envPath)) return { ok: false, message: "未找到 .env 文件。" }
  let removed = false
  const busy = withEnvLock(envPath, () => {
    const content = existsSync(envPath) ? readFileSync(envPath, "utf8") : ""
    const rows = content.split(/\r?\n/)
    if (!rows.some((row) => lineMatchesKey(row, key))) return
    const filtered = rows.filter((row) => !lineMatchesKey(row, key))
    while (filtered.length > 0 && filtered[filtered.length - 1] === "") filtered.pop()
    writeEnvFile(envPath, `${filtered.join("\n")}\n`)
    removed = true
  })
  if (busy) return busy
  if (!removed) return { ok: false, message: `.env 中没有设置 ${key}。` }
  log?.info(`removed .env key ${key}`)
  return { ok: true, message: `已删除 ${key}，将使用默认值。重启 Bot 后生效。` }
}
