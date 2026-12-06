export interface BrowserViewport {
  width: number
  height: number
  dpr?: number
  mobile?: boolean
}

export type BrowserButton = "left" | "right" | "middle"

export interface BrowserSelectOption {
  value: string
  label: string
  selected: boolean
}

export interface BrowserFocusedElement {
  tag: string
  inputType?: string
  label: string
  /** Masked as empty string when `isPassword` or `isFile` is true. */
  value: string
  placeholder?: string
  isEditable: boolean
  isPassword: boolean
  isFile: boolean
  multiline: boolean
  selector?: string
  x: number
  y: number
  options: BrowserSelectOption[]
}

export interface BrowserActionTrace {
  actor: BrowserControl
  kind: string
  summary: string
  x?: number
  y?: number
  at: number
}

export interface BrowserHitTarget {
  tag: string
  text: string
  href?: string
  src?: string
  alt?: string
  isEditable: boolean
  selector: string
  x: number
  y: number
}

export type BrowserFindAction = "find" | "next" | "prev" | "clear"

export interface BrowserFindResult {
  query: string
  activeMatch: number
  totalMatches: number
}

export interface BrowserPageMetrics {
  scrollY: number
  scrollHeight: number
  canGoBack: boolean
  canGoForward: boolean
}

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
  viewport?: BrowserViewport
}

export interface BrowserPage {
  goto(url: string): Promise<void>
  url(): string
  title(): Promise<string>
  screenshot(): Promise<Buffer>
  /** Optional Chromium CDP `Page.startScreencast` push stream (0 CPU when page is static). */
  startScreencast?(fps: number, onFrame: (jpeg: Buffer) => void): Promise<() => void>
  /** Signals active user/agent motion so adaptive screencast can send a crisp still frame after settle. */
  notifyInteraction?(): void
  setViewport?(viewport: BrowserViewport): Promise<void>
  focusedElement?(): Promise<BrowserFocusedElement | undefined>
  fillFocused?(text: string, submit?: boolean): Promise<void>
  selectOption?(ref: { index?: number; selector?: string; value: string }): Promise<void>
  pageMetrics?(): Promise<BrowserPageMetrics | undefined>
  inspectAt?(x: number, y: number): Promise<BrowserHitTarget | undefined>
  findInPage?(query: string, action?: BrowserFindAction): Promise<BrowserFindResult>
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
  | { type: "fill_focused"; text: string; submit?: boolean }
  | { type: "select_option"; index?: number; selector?: string; value: string }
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
  /** Current document vertical scroll offset and total scrollable height in CSS pixels. */
  scrollY: number
  scrollHeight: number
  /** Whether the active tab has back/forward navigation history entries. */
  canGoBack: boolean
  canGoForward: boolean
  /** Files downloaded by the browser into `data/outbox/` during this session. */
  downloads: BrowserDownloadView[]
  /** Encrypted persistent storage profile bound to this session, if any. */
  profile?: string
  /** Masked `/proxy` URL currently bound to this browser session, if any. */
  proxy?: string
  /** Most recent JavaScript `alert`/`confirm`/`prompt` message handled on the page. */
  lastDialog?: string
  /** Currently focused interactive form control on the active page, if any. */
  focusedElement?: BrowserFocusedElement
  /** Most recent user or Agent interaction trace for visual cursor/subtitle feedback. */
  lastAction?: BrowserActionTrace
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

const DEFAULT_SEARCH_URL_TEMPLATE = "https://www.bing.com/search?q={query}"

export function buildBrowserSearchUrl(query: string, template?: string): string {
  const tpl = (template ?? process.env.BROWSER_SEARCH_URL)?.trim() || DEFAULT_SEARCH_URL_TEMPLATE
  const encoded = encodeURIComponent(query.trim())
  return tpl.includes("{query}") ? tpl.replaceAll("{query}", encoded) : `${tpl}${encoded}`
}

export function normalizeBrowserUrl(rawUrl: string, allowPrivateNetwork = false): string {
  const trimmed = rawUrl.trim()
  if (!trimmed || trimmed.length > MAX_URL_LENGTH) {
    throw new BrowserError(400, "URL 不能为空且不能超过 4096 字符")
  }
  if (/^[a-zA-Z][a-zA-Z0-9+.-]*:\/\//.test(trimmed) || /^(?:about|data|blob|file|javascript|mailto):/i.test(trimmed)) {
    return trimmed
  }
  if (/^(?:localhost|127\.|10\.|192\.168\.|172\.(?:1[6-9]|2\d|3[01])\.|\[::1\])(?::|\/|$)/i.test(trimmed)) {
    return `${allowPrivateNetwork ? "http" : "https"}://${trimmed}`
  }
  if (
    !/\s/.test(trimmed) &&
    (/^[^\s/?#]+\.[a-zA-Z0-9]{1,24}(?:[:/?#]|$)/.test(trimmed) ||
      /^\[[0-9a-fA-F:]+\](?::\d+)?(?:\/|$)/.test(trimmed) ||
      /^[a-zA-Z0-9-]+:\d+(?:\/|$)/.test(trimmed))
  ) {
    return `https://${trimmed}`
  }
  return buildBrowserSearchUrl(trimmed)
}
