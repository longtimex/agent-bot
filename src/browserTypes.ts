export interface BrowserViewport {
  width: number
  height: number
}

export type BrowserButton = "left" | "right" | "middle"

export interface BrowserTabView {
  index: number
  url?: string
  title?: string
  active: boolean
}

export interface BrowserDownloadView {
  name: string
  path: string
  bytes: number
  url?: string
  completedAt: number
}

export interface BrowserProfileInfo {
  name: string
  updatedAt: number
  bytes: number
}

export interface BrowserPageMeta {
  scrollX: number
  scrollY: number
  scrollWidth: number
  scrollHeight: number
  viewportWidth: number
  viewportHeight: number
  lang?: string
  description?: string
}

export interface BrowserHeading {
  level: number
  text: string
}

export interface BrowserElementSummary {
  index: number
  tag: string
  role?: string
  inputType?: string
  label: string
  value?: string
  placeholder?: string
  selector: string
  x: number
  y: number
  width: number
  height: number
  inViewport: boolean
  href?: string
}

export interface BrowserPageSnapshot {
  url?: string
  title?: string
  text: string
  meta: BrowserPageMeta
  headings: BrowserHeading[]
  elements: BrowserElementSummary[]
}

export interface BrowserSnapshotOptions {
  selector?: string
  maxChars?: number
}

export interface BrowserLaunchOptions {
  proxyUrl?: string
  storageState?: unknown
}

export interface BrowserPage {
  goto(url: string): Promise<void>
  url(): string
  title(): Promise<string>
  screenshot(): Promise<Buffer>
  /** Optional Chromium CDP `Page.startScreencast` push stream (0 CPU when page is static). */
  startScreencast?(fps: number, onFrame: (jpeg: Buffer) => void): Promise<() => void>
  click(x: number, y: number, button: BrowserButton): Promise<void>
  clickElement?(ref: { index?: number; selector?: string; button?: BrowserButton }): Promise<void>
  fillElement?(ref: { index?: number; selector?: string; text: string; submit?: boolean }): Promise<void>
  uploadElement?(ref: { index?: number; selector?: string; files: string[] }): Promise<void>
  type(text: string): Promise<void>
  press(key: string): Promise<void>
  scroll(deltaX: number, deltaY: number): Promise<void>
  goBack(): Promise<void>
  goForward(): Promise<void>
  reload(): Promise<void>
  tabs?(): Promise<BrowserTabView[]>
  activeTabIndex?(): number
  newTab?(url?: string): Promise<void>
  selectTab?(index: number): Promise<void>
  closeTab?(index?: number): Promise<{ remaining: number }>
  downloads?(): BrowserDownloadView[]
  exportState?(): Promise<unknown>
  setObserver?(fn: (() => void) | undefined): void
  lastDialog?(): string | undefined
  clearLastDialog?(): void
  snapshot?(options?: BrowserSnapshotOptions): Promise<BrowserPageSnapshot>
  close(): Promise<void>
}

export interface BrowserRuntimeFactory {
  launch(options?: BrowserLaunchOptions): Promise<BrowserPage>
}

export type BrowserInput =
  | { type: "click"; x: number; y: number; button: BrowserButton }
  | { type: "click_ref"; index?: number; selector?: string; button: BrowserButton }
  | { type: "fill_ref"; index?: number; selector?: string; text: string; submit?: boolean }
  | { type: "upload_ref"; index?: number; selector?: string; files: string[] }
  | { type: "type"; text: string }
  | { type: "key"; key: string }
  | { type: "scroll"; deltaX: number; deltaY: number }

export type BrowserTabAction =
  | { action: "new"; url?: string }
  | { action: "select"; index: number }
  | { action: "close"; index?: number }

/** The lease holder allowed to mutate the page. Viewing and frame-rate changes stay open to both. */
export type BrowserControl = "agent" | "user"

export interface BrowserSessionView {
  id: string
  status: "ready" | "loading" | "closed" | "failed"
  viewport: BrowserViewport
  url?: string
  title?: string
  createdAt: number
  lastActiveAt: number
  /** Requested viewer refresh rate, exposed so the App can show and change it. */
  fps: number
  /** Mutating actions from the other actor are rejected until control is handed over. */
  control: BrowserControl
  /** Open tabs/popups in this browser context (`tabs[activeTab]` is the visible page). */
  tabs: BrowserTabView[]
  activeTab: number
  /** Files downloaded by the browser into `data/outbox/` during this session. */
  downloads: BrowserDownloadView[]
  /** Encrypted persistent storage profile bound to this session, if any. */
  profile?: string
  /** Masked `/proxy` URL currently bound to this browser session, if any. */
  proxy?: string
  /** Most recent JavaScript `alert`/`confirm`/`prompt` message handled on the page. */
  lastDialog?: string
  error?: string
}

export interface BrowserFrame {
  seq: number
  mime: "image/jpeg"
  width: number
  height: number
  data: string
}

export type BrowserStreamEvent =
  | { type: "frame"; frame: BrowserFrame }
  | { type: "state"; browser: BrowserSessionView }
  | { type: "closed" }

export class BrowserError extends Error {
  readonly status: number

  constructor(status: number, message: string) {
    super(message)
    this.name = "BrowserError"
    this.status = status
  }
}

const MAX_URL_LENGTH = 4_096

/** Allows Playwright key names (Enter, Backspace, Control+a) and single printable punctuation keys. */
export const SAFE_BROWSER_KEY_RE = /^(?:[A-Za-z0-9+_.-]{1,40}|[/:;,.?!@#%^&*()[\]{}=~`\\|-])$/

export function normalizeBrowserUrl(rawUrl: string, allowPrivateNetwork = false): string {
  const trimmed = rawUrl.trim()
  if (!trimmed || trimmed.length > MAX_URL_LENGTH) {
    throw new BrowserError(400, "URL 不能为空且不能超过 4096 字符")
  }
  if (/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//.test(trimmed) || /^(?:about|data|blob|file|javascript|mailto):/i.test(trimmed)) {
    return trimmed
  }
  if (
    allowPrivateNetwork &&
    /^(?:localhost|127\.|10\.|192\.168\.|172\.(?:1[6-9]|2\d|3[01])\.|\[::1\])(?::|\/|$)/i.test(trimmed)
  ) {
    return `http://${trimmed}`
  }
  return `https://${trimmed}`
}
