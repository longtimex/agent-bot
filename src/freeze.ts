import { readJsonObject, writePrivateAtomic } from "./jsonStore.js"
import type { Logger } from "./logger.js"

/** A process-wide emergency stop, persisted so a restart cannot silently resume work. */
export interface FreezeStatus {
  active: boolean
  reason?: string
  frozenAt?: number
}

type FreezeListener = (status: Readonly<FreezeStatus>) => void

export class FreezeController {
  readonly #path: string
  readonly #log: Logger
  readonly #listeners = new Set<FreezeListener>()
  #status: FreezeStatus

  constructor(path: string, log: Logger) {
    this.#path = path
    this.#log = log
    this.#status = this.#load()
  }

  get status(): FreezeStatus {
    return { ...this.#status }
  }

  get isFrozen(): boolean {
    return this.#status.active
  }

  freeze(reason = "手动应急冻结"): FreezeStatus {
    const clean = reason.trim().replace(/[\r\n]+/g, " ").slice(0, 200) || "手动应急冻结"
    const next: FreezeStatus = { active: true, reason: clean, frozenAt: Date.now() }
    this.#save(next)
    this.#status = next
    this.#notify()
    this.#log.warn(`global freeze enabled: ${clean}`)
    return this.status
  }

  unfreeze(): FreezeStatus {
    const next: FreezeStatus = { active: false }
    this.#save(next)
    this.#status = next
    this.#notify()
    this.#log.info("global freeze disabled")
    return this.status
  }

  /** Throws before an engine or external side-effect starts while frozen. */
  assertCanRun(action = "任务"): void {
    if (!this.#status.active) return
    const reason = this.#status.reason ? `（${this.#status.reason}）` : ""
    throw new Error(`系统已全局冻结${reason}，${action}未启动。请先解除冻结。`)
  }

  /** Listeners run synchronously so a freeze can abort already-running tasks immediately. */
  onFreeze(listener: FreezeListener): () => void {
    this.#listeners.add(listener)
    return () => this.#listeners.delete(listener)
  }

  #notify(): void {
    const status = this.status
    for (const listener of this.#listeners) {
      try {
        listener(status)
      } catch (err) {
        this.#log.warn("freeze listener failed:", err instanceof Error ? err.message : String(err))
      }
    }
  }

  #load(): FreezeStatus {
    const parsed = readJsonObject(this.#path, (message) => this.#log.warn(message))
    if (!parsed?.active) return { active: false }
    const reason = typeof parsed.reason === "string" && parsed.reason.trim() ? parsed.reason.trim().slice(0, 200) : undefined
    const frozenAt = typeof parsed.frozenAt === "number" && Number.isFinite(parsed.frozenAt) ? parsed.frozenAt : undefined
    return { active: true, ...(reason ? { reason } : {}), ...(frozenAt ? { frozenAt } : {}) }
  }

  #save(status: FreezeStatus): void {
    writePrivateAtomic(this.#path, `${JSON.stringify({ version: 1, ...status }, null, 2)}\n`)
  }
}

let active: FreezeController | undefined

export function configureFreezeController(controller: FreezeController | undefined): void {
  active = controller
}

export function activeFreezeController(): FreezeController | undefined {
  return active
}