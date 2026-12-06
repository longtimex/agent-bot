import { existsSync, mkdirSync, readdirSync, readFileSync, realpathSync, statSync, unlinkSync, writeFileSync } from "node:fs"
import { isAbsolute, join, resolve, sep } from "node:path"
import { decryptPayload, encryptPayload } from "./apiCrypto.js"
import { BrowserError, type BrowserProfileInfo } from "./browserTypes.js"
import { writePrivateAtomic } from "./jsonStore.js"
import type { Logger } from "./logger.js"
import { loadOrCreateSecretKey } from "./secretKey.js"

export const SAFE_BROWSER_PROFILE_RE = /^[a-zA-Z0-9_-]{1,32}$/
const PROFILE_EXT = ".enc"
const MAX_PROFILE_STATE_BYTES = 8 * 1024 * 1024
const MAX_UPLOAD_FILES = 4

interface EncryptedProfileDisk {
  version: 1
  name: string
  updatedAt: number
  payload: string
}

export function validateBrowserProfileName(raw: string): string {
  const trimmed = raw.trim()
  if (!SAFE_BROWSER_PROFILE_RE.test(trimmed)) {
    throw new BrowserError(400, "登录态档案名仅支持 1–32 位字母、数字、下划线或连字符（如 default、work、github）")
  }
  return trimmed
}

/**
 * Stores named Chromium `storageState` snapshots (cookies + localStorage) encrypted at rest
 * with `data/accounts.key` (AES-256-GCM) under `data/browser-profiles/<name>.enc`.
 */
export class BrowserProfileStore {
  readonly #dir: string
  readonly #keyPath: string
  readonly #log: Logger
  #key?: Buffer

  constructor(dataDir: string, log: Logger) {
    this.#dir = resolve(dataDir, "browser-profiles")
    this.#keyPath = resolve(dataDir, "accounts.key")
    this.#log = log
  }

  #secretKey(): Buffer {
    if (!this.#key) {
      this.#key = loadOrCreateSecretKey(this.#keyPath)
    }
    return this.#key
  }

  #filePath(name: string): string {
    return join(this.#dir, `${name}${PROFILE_EXT}`)
  }

  list(): BrowserProfileInfo[] {
    if (!existsSync(this.#dir)) return []
    const items: BrowserProfileInfo[] = []
    for (const entry of readdirSync(this.#dir)) {
      if (!entry.endsWith(PROFILE_EXT)) continue
      const stem = entry.slice(0, -PROFILE_EXT.length)
      if (!SAFE_BROWSER_PROFILE_RE.test(stem)) continue
      const fullPath = join(this.#dir, entry)
      try {
        const stat = statSync(fullPath)
        if (!stat.isFile()) continue
        const parsed = JSON.parse(readFileSync(fullPath, "utf8")) as Partial<EncryptedProfileDisk>
        const updatedAt = typeof parsed.updatedAt === "number" && Number.isFinite(parsed.updatedAt)
          ? parsed.updatedAt
          : Math.round(stat.mtimeMs)
        items.push({ name: stem, updatedAt, bytes: stat.size })
      } catch (err) {
        this.#log.warn(`skipping unreadable browser profile ${entry}:`, err instanceof Error ? err.message : String(err))
      }
    }
    return items.sort((a, b) => b.updatedAt - a.updatedAt || a.name.localeCompare(b.name))
  }

  load(rawName: string): unknown | undefined {
    const name = validateBrowserProfileName(rawName)
    const path = this.#filePath(name)
    if (!existsSync(path)) return undefined
    try {
      const disk = JSON.parse(readFileSync(path, "utf8")) as Partial<EncryptedProfileDisk>
      if (typeof disk.payload !== "string" || !disk.payload) return undefined
      const plain = decryptPayload(this.#secretKey(), disk.payload)
      return JSON.parse(plain) as unknown
    } catch (err) {
      this.#log.warn(`failed to decrypt browser profile "${name}":`, err instanceof Error ? err.message : String(err))
      throw new BrowserError(500, `读取浏览器登录态档案 "${name}" 失败（密钥不匹配或档案已损坏）`)
    }
  }

  save(rawName: string, state: unknown): BrowserProfileInfo {
    const name = validateBrowserProfileName(rawName)
    const serialized = JSON.stringify(state ?? {})
    const byteLen = Buffer.byteLength(serialized, "utf8")
    if (byteLen > MAX_PROFILE_STATE_BYTES) {
      throw new BrowserError(413, `浏览器登录态数据过大（超过 ${Math.round(MAX_PROFILE_STATE_BYTES / (1024 * 1024))}MB 上限）`)
    }
    mkdirSync(this.#dir, { recursive: true })
    const updatedAt = Date.now()
    const payload = encryptPayload(this.#secretKey(), serialized)
    const record: EncryptedProfileDisk = { version: 1, name, updatedAt, payload }
    const path = this.#filePath(name)
    writePrivateAtomic(path, `${JSON.stringify(record)}\n`)
    const bytes = statSync(path).size
    return { name, updatedAt, bytes }
  }

  remove(rawName: string): boolean {
    const name = validateBrowserProfileName(rawName)
    const path = this.#filePath(name)
    if (!existsSync(path)) return false
    unlinkSync(path)
    return true
  }
}

function isWithinRealRoot(candidateReal: string, rootDir: string): boolean {
  if (!existsSync(rootDir)) return false
  try {
    const rootReal = realpathSync(rootDir)
    const prefix = rootReal.endsWith(sep) ? rootReal : `${rootReal}${sep}`
    return candidateReal.startsWith(prefix)
  } catch {
    return false
  }
}

/**
 * Resolves upload file arguments strictly inside `inboxDir` or `outboxDir` (blocking symlinks
 * that escape to `.env`, `data/*.key`, `/etc`, etc.).
 */
export function resolveBrowserUploadFiles(
  rawFiles: string[],
  dirs: { inboxDir?: string; outboxDir?: string },
): string[] {
  if (!Array.isArray(rawFiles) || rawFiles.length === 0 || rawFiles.length > MAX_UPLOAD_FILES) {
    throw new BrowserError(400, `单次上传文件数量需为 1–${MAX_UPLOAD_FILES} 个`)
  }
  const roots = [dirs.inboxDir, dirs.outboxDir].filter((d): d is string => Boolean(d?.trim())).map((d) => resolve(d))
  if (roots.length === 0) {
    throw new BrowserError(400, "当前浏览器未配置允许上传的收发件目录（inbox/outbox）")
  }

  const resolved: string[] = []
  for (const raw of rawFiles) {
    const trimmed = typeof raw === "string" ? raw.trim() : ""
    if (!trimmed || trimmed.includes("\0")) {
      throw new BrowserError(400, "上传文件路径不能为空")
    }
    const candidates: string[] = []
    if (isAbsolute(trimmed)) {
      candidates.push(resolve(trimmed))
    } else {
      const normalized = trimmed.replace(/\\/g, "/").replace(/^\.\//, "")
      if (normalized.startsWith("inbox/") && dirs.inboxDir) {
        candidates.push(resolve(dirs.inboxDir, normalized.slice("inbox/".length)))
      } else if (normalized.startsWith("outbox/") && dirs.outboxDir) {
        candidates.push(resolve(dirs.outboxDir, normalized.slice("outbox/".length)))
      } else {
        for (const root of roots) candidates.push(resolve(root, trimmed))
      }
    }

    const found = candidates.find((c) => existsSync(c))
    if (!found) {
      throw new BrowserError(400, `找不到待上传文件：${trimmed}（仅支持 inbox/ 或 outbox/ 目录下的文件）`)
    }
    let real: string
    try {
      real = realpathSync(found)
    } catch {
      throw new BrowserError(400, `无法读取上传文件：${trimmed}`)
    }
    if (!roots.some((root) => isWithinRealRoot(real, root))) {
      throw new BrowserError(403, `禁止上传收发件沙箱目录以外的文件：${trimmed}`)
    }
    const st = statSync(real)
    if (!st.isFile()) {
      throw new BrowserError(400, `上传目标不是普通文件：${trimmed}`)
    }
    if (st.size === 0) {
      throw new BrowserError(400, `不能上传空文件（0 字节）：${trimmed}`)
    }
    resolved.push(real)
  }
  return resolved
}

const MAX_CLIENT_UPLOAD_BYTES = 20 * 1024 * 1024

/** Stages a base64 file uploaded by the mobile viewer into `inboxDir` and returns its relative path. */
export function stageBrowserUploadBytes(inboxDir: string | undefined, rawName: string, base64Data: string): string {
  if (!inboxDir?.trim()) {
    throw new BrowserError(400, "当前未配置浏览器上传暂存目录（inbox）")
  }
  const trimmedData = base64Data.trim()
  if (!trimmedData) throw new BrowserError(400, "上传文件内容不能为空")
  const bytes = Buffer.from(trimmedData, "base64")
  if (bytes.byteLength === 0 || bytes.byteLength > MAX_CLIENT_UPLOAD_BYTES) {
    throw new BrowserError(400, `单次上传文件大小需在 1B–20MB 之间`)
  }
  const safeName =
    rawName
      .replace(/[\0-\x1f/\\:*?"<>|]+/g, "_")
      .replace(/^\.+/, "")
      .trim()
      .slice(0, 96) || "upload.bin"
  mkdirSync(inboxDir, { recursive: true })
  const fileName = `browser-upload-${Date.now()}-${safeName}`
  const fullPath = join(inboxDir, fileName)
  writeFileSync(fullPath, bytes, { mode: 0o600 })
  return `inbox/${fileName}`
}

/** Verifies that a recorded download still resides strictly inside `outboxDir` before streaming. */
export function resolveBrowserDownloadPath(outboxDir: string | undefined, relPath: string): string {
  if (!outboxDir?.trim()) {
    throw new BrowserError(404, "当前未启用浏览器下载目录（outbox）")
  }
  const root = resolve(outboxDir)
  const normalized = relPath.replace(/\\/g, "/").replace(/^\.\//, "")
  const candidate = normalized.startsWith("outbox/")
    ? resolve(root, normalized.slice("outbox/".length))
    : resolve(root, normalized)
  if (!existsSync(candidate)) {
    throw new BrowserError(404, "下载文件已不存在或已被清理")
  }
  let real: string
  try {
    real = realpathSync(candidate)
  } catch {
    throw new BrowserError(404, "无法读取下载文件")
  }
  if (!isWithinRealRoot(real, root) || !statSync(real).isFile()) {
    throw new BrowserError(403, "禁止读取下载沙箱目录以外的文件")
  }
  return real
}
