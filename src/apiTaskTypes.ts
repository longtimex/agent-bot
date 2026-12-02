import type { ResolvedModel } from "./engineCall.js"
import type { MediaKind } from "./media.js"
import type { SavedAttachment } from "./attachments.js"
import type { TaskCheckpoint, TaskMode } from "./taskControl.js"
import type { WorkspaceSnapshot } from "./workspaceChanges.js"

export interface ApiTaskView {
  id: string
  status: "queued" | "running" | "paused" | "done" | "failed" | "cancelled"
  /** "run" performs the task; "dry-run" is a read-only OpenCode preview. */
  mode?: TaskMode
  text: string
  engine: string
  model?: string
  progress?: string
  /** The answer so far while OpenCode writes it; dropped once the task settles. */
  partial?: string
  reply?: string
  error?: string
  /** Stable machine-readable failure class, also present for cancelled tasks. */
  errorCode?: ApiTaskErrorCode
  /** Why a default engine was replaced for this task (e.g. OpenCode was unreachable). */
  engineNote?: string
  createdAt: number
  startedAt?: number
  pausedAt?: number
  /** A paused task can be resumed from this checkpoint; it is not a precise tool-call cursor. */
  canResume?: boolean
  checkpoint?: TaskCheckpoint
  resumeCount?: number
  finishedAt?: number
  /** Attachments ride along on submit; only the count is echoed back. */
  attachmentCount?: number
  /** Media produced by the task, mirroring what Telegram receives. */
  media?: ApiTaskMediaView[]
  /** Secrets the Agent asked for with `[[secret: NAME | 用途]]`; the App shows a card for each. */
  secretRequests?: ApiSecretRequest[]
}

export interface ApiSecretRequest {
  name: string
  purpose?: string
  provided: boolean
}

export type ApiTaskErrorCode =
  | "ENGINE_UNAVAILABLE"
  | "CLI_ARGUMENT_INVALID"
  | "AUTH_FAILED"
  | "MODEL_UNAVAILABLE"
  | "TASK_TIMEOUT"
  | "TASK_CANCELLED"
  | "SYSTEM_FROZEN"
  | "DRY_RUN_UNSUPPORTED"
  | "DRY_RUN_NOT_READ_ONLY"
  | "ATTACHMENT_FAILED"
  | "UNKNOWN"

export interface ApiTaskMediaView {
  index: number
  kind: MediaKind
  label: string
  name: string
  size: number
  remote: boolean
}

export interface ApiTaskMedia {
  kind: MediaKind
  name: string
  size: number
  remote: boolean
  /** Local absolute path inside data/outbox, or the original URL when remote. */
  target: string
}

export interface ApiTask extends Omit<ApiTaskView, "media" | "canResume"> {
  key: string
  controller?: AbortController
  /** True only when neither the request nor the session stored an engine choice. */
  autoEngine?: boolean
  /** Attachments saved to the inbox at submit time; the base64 payload is never retained. */
  savedAttachments?: SavedAttachment[]
  media?: ApiTaskMedia[]
  /** OpenCode pin resolved from `model` at submit; CLI engines use `model` directly. */
  modelRef?: ResolvedModel
  /** Runtime-only request flags: a controller abort means pause, not stop. */
  pauseRequested?: boolean
  /** Monotonic execution owner; pause invalidates the old run before resuming. */
  runGeneration?: number
  /** The continuation prompt used by the next run; the original text stays untouched for retry/audit. */
  resumeText?: string
  /** Snapshot captured by engineCall so a pause can summarize partial workspace changes. */
  workspaceSnapshot?: WorkspaceSnapshot
}

export interface ApiAttachment {
  name: string
  mime: string
  data: string
}
