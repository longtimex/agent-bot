import { randomBytes } from "node:crypto"
import {
  chmodSync,
  closeSync,
  existsSync,
  fsyncSync,
  mkdirSync,
  openSync,
  readFileSync,
  renameSync,
  unlinkSync,
  writeSync,
} from "node:fs"
import { chmod, mkdir, open, rename, unlink } from "node:fs/promises"
import { dirname, resolve } from "node:path"
import process from "node:process"

export interface CoalescedJsonWriter {
  /** Schedules a coalesced background write (or writes immediately when `delayMs <= 0`). */
  schedule(): void
  /** Synchronously flushes any pending state to disk immediately. */
  flushSync(): void
}

export interface CoalescedWriterOptions {
  /** Coalescing window in ms. Defaults to 250ms in production and 0ms under `node --test`. */
  delayMs?: number
  onError?: (err: unknown) => void
}

interface PendingWriterEntry {
  dirty: boolean
  writing: boolean
  timer?: NodeJS.Timeout
  flushSync: () => void
}

const pendingWriters = new Map<string, PendingWriterEntry>()
let exitHookRegistered = false

function ensureExitFlushHook(): void {
  if (exitHookRegistered) return
  exitHookRegistered = true
  process.once("exit", () => {
    flushAllPendingWritesSync()
  })
}

/** Synchronously flushes a pending coalesced write for `path` (if any) before reading or archiving. */
export function flushPendingWritesSync(path: string): void {
  const entry = pendingWriters.get(resolve(path))
  if (entry?.dirty) entry.flushSync()
}

/** Synchronously flushes all pending coalesced JSON stores (called on graceful shutdown and backup). */
export function flushAllPendingWritesSync(): void {
  for (const entry of pendingWriters.values()) {
    if (entry.dirty) {
      try {
        entry.flushSync()
      } catch {
        // Individual writer error callback already logged the failure.
      }
    }
  }
}

/**
 * Reads a JSON object store. Returns undefined when the file is absent.
 *
 * Automatically flushes any in-process coalesced writer targeting `path` first so reloads
 * never observe a stale file. A file that exists but cannot be parsed is quarantined aside.
 */
export function readJsonObject(path: string, warn: (message: string) => void): Record<string, unknown> | undefined {
  flushPendingWritesSync(path)
  if (!existsSync(path)) return undefined
  let problem: string
  try {
    const parsed: unknown = JSON.parse(readFileSync(path, "utf8"))
    if (parsed !== null && typeof parsed === "object" && !Array.isArray(parsed)) {
      return parsed as Record<string, unknown>
    }
    problem = "root is not a JSON object"
  } catch (error) {
    problem = (error as Error).message
  }
  const aside = `${path}.corrupt-${Date.now()}`
  try {
    renameSync(path, aside)
    warn(`store ${path} is unreadable (${problem}); moved it to ${aside} and started empty`)
  } catch (error) {
    warn(`store ${path} is unreadable (${problem}) and could not be moved aside: ${(error as Error).message}`)
  }
  return undefined
}

/**
 * Publishes `content` to `path` synchronously so a reader never sees a half-written store.
 */
export function writePrivateAtomic(
  path: string,
  content: string,
  tempPath = `${path}.${process.pid}.${randomBytes(4).toString("hex")}.tmp`,
): void {
  mkdirSync(dirname(path), { recursive: true })
  try {
    const fd = openSync(tempPath, "w", 0o600)
    try {
      writeSync(fd, content)
      fsyncSync(fd)
    } finally {
      closeSync(fd)
    }
    chmodSync(tempPath, 0o600)
    renameSync(tempPath, path)
    chmodSync(path, 0o600)
  } catch (err) {
    try {
      unlinkSync(tempPath)
    } catch {
      // A temp file we cannot remove is not the failure worth reporting
    }
    throw err
  }
}

/**
 * Non-blocking counterpart to `writePrivateAtomic`: performs `open` -> `writeFile` -> `datasync`
 * -> `rename` off the main event loop thread while preserving crash-atomic 0600 semantics.
 */
export async function writePrivateAtomicAsync(
  path: string,
  content: string,
  tempPath = `${path}.${process.pid}.${randomBytes(4).toString("hex")}.tmp`,
): Promise<void> {
  await mkdir(dirname(path), { recursive: true })
  try {
    const fh = await open(tempPath, "w", 0o600)
    try {
      await fh.writeFile(content, "utf8")
      await fh.datasync()
    } finally {
      await fh.close()
    }
    await chmod(tempPath, 0o600)
    await rename(tempPath, path)
    await chmod(path, 0o600)
  } catch (err) {
    await unlink(tempPath).catch(() => undefined)
    throw err
  }
}

/**
 * Coalesces rapid in-memory store mutations (`usage.json`, `history.json`, `transcripts.json`)
 * into a single background atomic write, eliminating main-thread `fsyncSync` stalls under load.
 */
export function createCoalescedJsonWriter(
  path: string,
  serialize: () => string,
  options: CoalescedWriterOptions = {},
): CoalescedJsonWriter {
  const key = resolve(path)
  const delayMs = options.delayMs ?? (process.env.NODE_TEST_CONTEXT ? 0 : 250)
  ensureExitFlushHook()

  const entry: PendingWriterEntry = {
    dirty: false,
    writing: false,
    flushSync(): void {
      if (entry.timer) {
        clearTimeout(entry.timer)
        entry.timer = undefined
      }
      if (!entry.dirty) return
      entry.dirty = false
      if (!entry.writing) pendingWriters.delete(key)
      try {
        writePrivateAtomic(path, serialize())
      } catch (err) {
        options.onError?.(err)
      }
    },
  }

  const runAsyncLoop = async (): Promise<void> => {
    if (entry.writing) return
    entry.writing = true
    try {
      while (entry.dirty) {
        entry.dirty = false
        const snapshot = serialize()
        await writePrivateAtomicAsync(path, snapshot)
      }
    } catch (err) {
      options.onError?.(err)
    } finally {
      entry.writing = false
      if (!entry.dirty && !entry.timer) {
        pendingWriters.delete(key)
      }
    }
  }

  return {
    schedule(): void {
      if (delayMs <= 0) {
        try {
          writePrivateAtomic(path, serialize())
        } catch (err) {
          options.onError?.(err)
        }
        return
      }
      entry.dirty = true
      pendingWriters.set(key, entry)
      if (entry.timer || entry.writing) return
      entry.timer = setTimeout(() => {
        entry.timer = undefined
        void runAsyncLoop()
      }, delayMs)
      entry.timer.unref?.()
    },
    flushSync(): void {
      entry.flushSync()
    },
  }
}
