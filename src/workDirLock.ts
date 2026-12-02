import { realpathSync } from "node:fs"
import { resolve } from "node:path"

const tails = new Map<string, Promise<void>>()

/** Canonicalise synchronously so symlinked paths cannot bypass the workspace lock. */
export function workDirLockKey(workDir: string): string {
  let key = resolve(workDir)
  try {
    key = realpathSync.native(key)
  } catch {
    // A missing/unmounted directory still gets a stable path-based key.
  }
  return process.platform === "win32" ? key.toLowerCase() : key
}

/**
 * Serialises engine runs that share a filesystem workspace, even when they belong to
 * different clients, sessions or scheduled jobs. FIFO ordering is intentional: a task
 * accepted while another is running waits instead of failing with a transient 409.
 */
export async function withWorkDirLock<T>(workDir: string, fn: () => Promise<T>): Promise<T> {
  const key = workDirLockKey(workDir)
  const previous = tails.get(key) ?? Promise.resolve()
  let release!: () => void
  const gate = new Promise<void>((resolveGate) => {
    release = resolveGate
  })
  tails.set(key, gate)
  await previous
  try {
    return await fn()
  } finally {
    release()
    if (tails.get(key) === gate) tails.delete(key)
  }
}