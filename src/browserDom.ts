import type { Page } from "playwright-core"
import type {
  BrowserElementSummary,
  BrowserFindAction,
  BrowserFindResult,
  BrowserFocusedElement,
  BrowserHeading,
  BrowserHitTarget,
  BrowserPageMeta,
  BrowserPageMetrics,
  BrowserPageSnapshot,
  BrowserSelectOption,
  BrowserSnapshotOptions,
} from "./browserTypes.js"

const REF_ATTR = "data-agentbot-ref"

interface DomRect {
  left: number
  top: number
  right: number
  bottom: number
  width: number
  height: number
}

interface DomElement {
  id?: string
  tagName: string
  innerText?: string
  textContent?: string
  value?: string
  placeholder?: string
  href?: string
  type?: string
  disabled?: boolean
  checked?: boolean
  selectedIndex?: number
  options?: ArrayLike<{ text?: string }>
  labels?: ArrayLike<{ innerText?: string; textContent?: string }>
  parentElement?: DomElement | null
  children?: ArrayLike<DomElement>
  getAttribute: (name: string) => string | null
  setAttribute: (name: string, value: string) => void
  removeAttribute: (name: string) => void
  closest: (sel: string) => DomElement | null
  querySelector: (sel: string) => DomElement | null
  querySelectorAll: (sel: string) => ArrayLike<DomElement>
  getBoundingClientRect: () => DomRect
}
const INTERACTIVE_QUERY = [
  "a[href]",
  "button",
  "input:not([type='hidden'])",
  "textarea",
  "select",
  "summary",
  "[role='button']",
  "[role='link']",
  "[role='tab']",
  "[role='menuitem']",
  "[role='option']",
  "[role='checkbox']",
  "[role='radio']",
  "[role='switch']",
  "[role='combobox']",
  "[role='textbox']",
  "[role='searchbox']",
  "[contenteditable='true']",
  "[onclick]",
].join(", ")

/**
 * Evaluates inside the Chromium page to extract clean visible text, document headings,
 * scroll/viewport metrics, and interactive elements (stamping each with `data-agentbot-ref`
 * so subsequent `click_ref` / `fill_ref` calls can target elements reliably even off-screen).
 */
export async function extractPageSnapshot(
  page: Page,
  options: BrowserSnapshotOptions = {},
): Promise<BrowserPageSnapshot> {
  const maxChars = Math.min(Math.max(options.maxChars ?? 8_000, 200), 30_000)
  const scopeSelector = options.selector?.trim() || ""

  const evaluated = await page.evaluate(
    ({ attr, interactiveSel, scopeSel, textCap }) => {
      interface DomDocument {
        title?: string
        documentElement?: {
          lang?: string
          scrollWidth?: number
          scrollHeight?: number
          clientWidth?: number
          clientHeight?: number
        }
        body?: DomElement & { scrollWidth?: number; scrollHeight?: number }
        querySelector: (sel: string) => DomElement | null
        querySelectorAll: (sel: string) => ArrayLike<DomElement>
        getElementById: (id: string) => DomElement | null
      }

      const g = globalThis as unknown as {
        document?: DomDocument
        innerWidth?: number
        innerHeight?: number
        scrollX?: number
        scrollY?: number
        getComputedStyle?: (el: DomElement) => { display?: string; visibility?: string; opacity?: string }
        CSS?: { escape?: (ident: string) => string }
      }
      const doc = g.document
      const vw = Math.round(g.innerWidth ?? doc?.documentElement?.clientWidth ?? 412)
      const vh = Math.round(g.innerHeight ?? doc?.documentElement?.clientHeight ?? 915)
      const scrollX = Math.round(g.scrollX ?? 0)
      const scrollY = Math.round(g.scrollY ?? 0)
      const scrollWidth = Math.max(vw, Math.round(doc?.documentElement?.scrollWidth ?? doc?.body?.scrollWidth ?? vw))
      const scrollHeight = Math.max(vh, Math.round(doc?.documentElement?.scrollHeight ?? doc?.body?.scrollHeight ?? vh))

      const meta: BrowserPageMeta = {
        scrollX,
        scrollY,
        scrollWidth,
        scrollHeight,
        viewportWidth: vw,
        viewportHeight: vh,
      }
      if (!doc || !doc.body) {
        return { text: "", meta, headings: [] as BrowserHeading[], elements: [] as BrowserElementSummary[] }
      }

      const lang = doc.documentElement?.lang?.trim()
      if (lang) meta.lang = lang.slice(0, 32)
      const descMeta = doc.querySelector("meta[name='description'], meta[property='og:description']")
      const desc = descMeta?.getAttribute("content")?.replace(/\s+/g, " ").trim()
      if (desc) meta.description = desc.slice(0, 240)

      let root: DomElement = doc.body
      if (scopeSel) {
        try {
          const matched = doc.querySelector(scopeSel)
          if (matched) root = matched
        } catch {
          throw new Error(`无效的 CSS 选择器: ${scopeSel}`)
        }
      }

      const isVisible = (el: DomElement): boolean => {
        if (g.getComputedStyle) {
          const style = g.getComputedStyle(el)
          if (style.display === "none" || style.visibility === "hidden" || style.opacity === "0") return false
        }
        const rect = el.getBoundingClientRect()
        return rect.width >= 3 && rect.height >= 3
      }

      const cssEscape = (raw: string): string =>
        g.CSS?.escape ? g.CSS.escape(raw) : raw.replace(/([^a-zA-Z0-9_-])/g, "\\$1")

      const buildSelector = (el: DomElement): string => {
        const id = el.id?.trim()
        if (id) return `#${cssEscape(id)}`
        const testId = el.getAttribute("data-testid")?.trim()
        if (testId && !testId.includes('"')) return `[data-testid="${testId}"]`
        const tag = el.tagName.toLowerCase()
        const name = el.getAttribute("name")?.trim()
        if (name && !name.includes('"')) {
          const candidate = `${tag}[name="${name}"]`
          try {
            if (doc.querySelectorAll(candidate).length === 1) return candidate
          } catch {
            // Fall through to structural path.
          }
        }
        const parts: string[] = []
        let cur: DomElement | null | undefined = el
        while (cur && cur !== doc.body && parts.length < 5) {
          const t = cur.tagName.toLowerCase()
          if (cur.id?.trim()) {
            parts.unshift(`#${cssEscape(cur.id.trim())}`)
            break
          }
          const parent: DomElement | null | undefined = cur.parentElement
          if (!parent || !parent.children) {
            parts.unshift(t)
            break
          }
          let sameTagIndex = 0
          let sameTagTotal = 0
          for (let i = 0; i < parent.children.length; i += 1) {
            const sib = parent.children[i]!
            if (sib.tagName.toLowerCase() === t) {
              sameTagTotal += 1
              if (sib === cur) sameTagIndex = sameTagTotal
            }
          }
          parts.unshift(sameTagTotal > 1 ? `${t}:nth-of-type(${sameTagIndex})` : t)
          cur = parent
        }
        return parts.join(" > ") || tag
      }

      const labelFor = (el: DomElement, tag: string, inputType?: string): string => {
        const ariaLabel = el.getAttribute("aria-label")?.trim()
        if (ariaLabel) return ariaLabel
        const labelledBy = el.getAttribute("aria-labelledby")?.trim()
        if (labelledBy) {
          const joined = labelledBy
            .split(/\s+/)
            .map((id) => doc.getElementById(id)?.innerText?.trim() || "")
            .filter(Boolean)
            .join(" ")
          if (joined) return joined
        }
        if (el.labels && el.labels.length > 0) {
          const lText = (el.labels[0]?.innerText || el.labels[0]?.textContent || "").trim()
          if (lText) return lText
        }
        const wrappingLabel = el.closest("label")
        if (wrappingLabel) {
          const wText = (wrappingLabel.innerText || "").trim()
          if (wText) return wText
        }
        if (tag !== "input" && tag !== "select" && tag !== "textarea") {
          const inner = (el.innerText || el.textContent || "").trim()
          if (inner) return inner
        }
        return (
          el.placeholder ||
          el.getAttribute("placeholder") ||
          el.getAttribute("title") ||
          el.getAttribute("alt") ||
          el.getAttribute("name") ||
          (inputType !== "password" ? el.value : "") ||
          ""
        )
      }

      // Clear previous ref stamps so indices strictly match the latest snapshot.
      const prevStamped = doc.querySelectorAll(`[${attr}]`)
      for (let i = 0; i < prevStamped.length; i += 1) {
        prevStamped[i]!.removeAttribute(attr)
      }

      const headings: BrowserHeading[] = []
      const headingNodes = root.querySelectorAll("h1, h2, h3, h4")
      for (let i = 0; i < headingNodes.length && headings.length < 30; i += 1) {
        const h = headingNodes[i]!
        if (!isVisible(h)) continue
        const hText = (h.innerText || h.textContent || "").replace(/\s+/g, " ").trim().slice(0, 140)
        if (!hText) continue
        const level = Number(h.tagName.slice(1)) || 1
        headings.push({ level, text: hText })
      }

      const rawCandidates = Array.from(root.querySelectorAll(interactiveSel))
      const withRects = rawCandidates
        .filter((el) => !el.disabled && isVisible(el))
        .map((el) => ({ el, rect: el.getBoundingClientRect() }))
        .sort((a, b) => (Math.abs(a.rect.top - b.rect.top) > 6 ? a.rect.top - b.rect.top : a.rect.left - b.rect.left))

      const elements: BrowserElementSummary[] = []
      for (const { el, rect } of withRects) {
        if (elements.length >= 80) break
        const tag = el.tagName.toLowerCase()
        const inputType = tag === "input" ? (el.getAttribute("type") || el.type || "text").toLowerCase() : undefined
        if (inputType === "hidden") continue
        const cx = Math.round(rect.left + rect.width / 2)
        const cy = Math.round(rect.top + rect.height / 2)
        const inViewport = rect.bottom > 0 && rect.right > 0 && rect.top < vh && rect.left < vw
        const index = elements.length + 1
        el.setAttribute(attr, String(index))

        const role = el.getAttribute("role")?.trim() || undefined
        const cleanLabel = labelFor(el, tag, inputType).replace(/\s+/g, " ").trim().slice(0, 100)
        const placeholder = (el.placeholder || el.getAttribute("placeholder") || "").replace(/\s+/g, " ").trim().slice(0, 80) || undefined

        let currentVal: string | undefined
        if (inputType === "password") {
          currentVal = el.value ? "***" : undefined
        } else if (inputType === "checkbox" || inputType === "radio") {
          currentVal = el.checked ? "checked" : "unchecked"
        } else if (tag === "select" && el.options && typeof el.selectedIndex === "number" && el.selectedIndex >= 0) {
          currentVal = (el.options[el.selectedIndex]?.text || el.value || "").trim().slice(0, 60) || undefined
        } else if ((tag === "input" || tag === "textarea") && el.value) {
          currentVal = el.value.replace(/\s+/g, " ").trim().slice(0, 60) || undefined
        }

        elements.push({
          index,
          tag,
          ...(role ? { role } : {}),
          ...(inputType ? { inputType } : {}),
          label: cleanLabel,
          ...(currentVal ? { value: currentVal } : {}),
          ...(placeholder ? { placeholder } : {}),
          selector: buildSelector(el),
          x: cx,
          y: cy,
          width: Math.round(rect.width),
          height: Math.round(rect.height),
          inViewport,
          ...(typeof el.href === "string" && /^https?:/i.test(el.href) ? { href: el.href.slice(0, 240) } : {}),
        })
      }

      const text = (root.innerText || root.textContent || "")
        .replace(/[ \t]+\n/g, "\n")
        .replace(/\n{3,}/g, "\n\n")
        .trim()
        .slice(0, textCap)

      return { text, meta, headings, elements }
    },
    { attr: REF_ATTR, interactiveSel: INTERACTIVE_QUERY, scopeSel: scopeSelector, textCap: maxChars },
  )

  const rawUrl = page.url()
  const title = await page.title().catch(() => undefined)
  return {
    ...(rawUrl && rawUrl !== "about:blank" ? { url: rawUrl } : {}),
    ...(title && title !== "about:blank" ? { title } : {}),
    text: evaluated.text,
    meta: evaluated.meta,
    headings: evaluated.headings,
    elements: evaluated.elements,
  }
}

async function resolveTargetLocator(page: Page, ref: { index?: number; selector?: string }) {
  if (typeof ref.selector === "string" && ref.selector.trim()) {
    const loc = page.locator(ref.selector.trim()).first()
    if ((await loc.count()) === 0) throw new Error(`未找到匹配选择器的元素: ${ref.selector.trim()}`)
    return loc
  }
  if (typeof ref.index === "number" && Number.isInteger(ref.index) && ref.index >= 1) {
    let loc = page.locator(`[${REF_ATTR}="${ref.index}"]`).first()
    if ((await loc.count()) === 0) {
      // Stamp fresh refs if snapshot() was not called yet on the current DOM.
      await extractPageSnapshot(page)
      loc = page.locator(`[${REF_ATTR}="${ref.index}"]`).first()
    }
    if ((await loc.count()) === 0) throw new Error(`未找到编号为 #${ref.index} 的可交互元素，请先重新执行 snapshot`)
    return loc
  }
  throw new Error("请提供元素编号 index 或 CSS selector")
}

export async function clickPageElement(
  page: Page,
  ref: { index?: number; selector?: string; button?: "left" | "right" | "middle" },
): Promise<void> {
  const loc = await resolveTargetLocator(page, ref)
  await loc.scrollIntoViewIfNeeded({ timeout: 5_000 }).catch(() => undefined)
  await loc.click({ button: ref.button ?? "left", timeout: 10_000 })
}

export async function fillPageElement(
  page: Page,
  ref: { index?: number; selector?: string; text: string; submit?: boolean },
): Promise<void> {
  const loc = await resolveTargetLocator(page, ref)
  await loc.scrollIntoViewIfNeeded({ timeout: 5_000 }).catch(() => undefined)
  await loc.click({ timeout: 5_000 }).catch(() => undefined)
  try {
    await loc.fill(ref.text, { timeout: 10_000 })
  } catch {
    // Fallback for custom non-input widgets: select all and insertText.
    await page.keyboard.press(process.platform === "darwin" ? "Meta+a" : "Control+a").catch(() => undefined)
    await page.keyboard.press("Backspace").catch(() => undefined)
    await page.keyboard.insertText(ref.text)
  }
  if (ref.submit) await page.keyboard.press("Enter")
}

export async function uploadPageElement(
  page: Page,
  ref: { index?: number; selector?: string; files: string[] },
): Promise<void> {
  const loc = await resolveTargetLocator(page, ref)
  await loc.scrollIntoViewIfNeeded({ timeout: 5_000 }).catch(() => undefined)
  const isFileInput = await loc
    .evaluate((el) => {
      const node = el as { tagName?: string; type?: string; getAttribute?: (k: string) => string | null }
      return (
        node.tagName?.toLowerCase() === "input" &&
        (node.getAttribute?.("type") || node.type || "").toLowerCase() === "file"
      )
    })
    .catch(() => false)
  if (isFileInput) {
    await loc.setInputFiles(ref.files, { timeout: 10_000 })
    return
  }
  const [chooser] = await Promise.all([
    page.waitForEvent("filechooser", { timeout: 8_000 }),
    loc.click({ timeout: 8_000 }),
  ])
  await chooser.setFiles(ref.files)
}

/**
 * Fast (<2ms) inspection of `document.activeElement` after a tap or key press so mobile
 * clients can automatically surface a smart input bar, password mask, `<select>` picker,
 * or native file uploader without running a full DOM snapshot.
 */
export async function inspectFocusedElement(page: Page): Promise<BrowserFocusedElement | undefined> {
  return page
    .evaluate(() => {
      interface ActiveNode {
        id?: string
        tagName?: string
        type?: string
        value?: string
        placeholder?: string
        innerText?: string
        textContent?: string
        isContentEditable?: boolean
        disabled?: boolean
        readOnly?: boolean
        options?: ArrayLike<{ value?: string; text?: string; label?: string; selected?: boolean }>
        labels?: ArrayLike<{ innerText?: string; textContent?: string }>
        getAttribute?: (k: string) => string | null
        closest?: (s: string) => { innerText?: string } | null
        getBoundingClientRect?: () => { left: number; top: number; width: number; height: number }
      }
      const g = globalThis as unknown as {
        document?: {
          activeElement?: ActiveNode | null
          body?: unknown
          documentElement?: unknown
        }
        CSS?: { escape?: (ident: string) => string }
      }
      const doc = g.document
      const active = doc?.activeElement
      if (!active || active === doc?.body || active === doc?.documentElement || active.disabled) return undefined
      const tag = (active.tagName || "").toLowerCase()
      if (!tag) return undefined

      const rawType = tag === "input" ? (active.getAttribute?.("type") || active.type || "text").toLowerCase() : undefined
      const nonTextInputs = new Set(["button", "submit", "reset", "checkbox", "radio", "file", "image", "hidden", "range", "color"])
      const isFile = tag === "input" && rawType === "file"
      const isPassword = tag === "input" && rawType === "password"
      const isContentEditable = Boolean(active.isContentEditable)
      const isSelect = tag === "select"
      const isEditable =
        !active.readOnly &&
        (tag === "textarea" || isContentEditable || (tag === "input" && !nonTextInputs.has(rawType || "text")))

      if (!isEditable && !isFile && !isSelect) return undefined

      const labelRaw =
        active.getAttribute?.("aria-label")?.trim() ||
        (active.labels && active.labels.length > 0 ? (active.labels[0]?.innerText || active.labels[0]?.textContent || "").trim() : "") ||
        active.closest?.("label")?.innerText?.trim() ||
        active.placeholder ||
        active.getAttribute?.("placeholder") ||
        active.getAttribute?.("name") ||
        tag
      const label = labelRaw.replace(/\s+/g, " ").trim().slice(0, 80) || tag
      const placeholder = (active.placeholder || active.getAttribute?.("placeholder") || "").replace(/\s+/g, " ").trim().slice(0, 80) || undefined

      const rect = active.getBoundingClientRect?.() ?? { left: 0, top: 0, width: 0, height: 0 }
      const x = Math.max(0, Math.round(rect.left + rect.width / 2))
      const y = Math.max(0, Math.round(rect.top + rect.height / 2))

      let selector: string | undefined
      const id = active.id?.trim()
      if (id) {
        const esc = g.CSS?.escape ? g.CSS.escape(id) : id.replace(/([^a-zA-Z0-9_-])/g, "\\$1")
        selector = `#${esc}`
      } else {
        const name = active.getAttribute?.("name")?.trim()
        if (name && !name.includes('"')) selector = `${tag}[name="${name}"]`
      }

      const options: BrowserSelectOption[] = []
      if (isSelect && active.options) {
        for (let i = 0; i < active.options.length && options.length < 60; i += 1) {
          const opt = active.options[i]!
          options.push({
            value: String(opt.value ?? ""),
            label: (opt.label || opt.text || opt.value || "").replace(/\s+/g, " ").trim().slice(0, 80),
            selected: Boolean(opt.selected),
          })
        }
      }

      const rawValue =
        isPassword || isFile
          ? ""
          : tag === "input" || tag === "textarea" || isSelect
            ? String(active.value ?? "")
            : String(active.innerText ?? active.textContent ?? "")

      return {
        tag,
        ...(rawType ? { inputType: rawType } : {}),
        label,
        value: rawValue.slice(0, 4_000),
        ...(placeholder ? { placeholder } : {}),
        isEditable,
        isPassword,
        isFile,
        multiline: tag === "textarea" || isContentEditable,
        ...(selector ? { selector } : {}),
        x,
        y,
        options,
      } satisfies BrowserFocusedElement
    })
    .catch(() => undefined)
}

/** Atomically replaces the text of the currently focused input/textarea/contenteditable. */
export async function fillFocusedElement(page: Page, text: string, submit?: boolean): Promise<void> {
  const handled = await page
    .evaluate((nextText) => {
      const g = globalThis as unknown as {
        document?: { activeElement?: Record<string, unknown> | null }
        HTMLInputElement?: { prototype: object }
        HTMLTextAreaElement?: { prototype: object }
        Event?: new (type: string, init?: { bubbles?: boolean }) => unknown
      }
      const active = g.document?.activeElement
      if (!active) return "none"
      const tag = String(active.tagName || "").toLowerCase()
      if (tag === "input" || tag === "textarea") {
        const proto = tag === "input" ? g.HTMLInputElement?.prototype : g.HTMLTextAreaElement?.prototype
        const desc = proto ? Object.getOwnPropertyDescriptor(proto, "value") : undefined
        if (desc?.set) desc.set.call(active, nextText)
        else active.value = nextText
        if (g.Event) {
          ;(active.dispatchEvent as ((e: unknown) => boolean) | undefined)?.(new g.Event("input", { bubbles: true }))
          ;(active.dispatchEvent as ((e: unknown) => boolean) | undefined)?.(new g.Event("change", { bubbles: true }))
        }
        return "filled"
      }
      if (active.isContentEditable) return "contenteditable"
      return "other"
    }, text)
    .catch(() => "other")

  if (handled === "contenteditable" || handled === "other") {
    await page.keyboard.press(process.platform === "darwin" ? "Meta+a" : "Control+a").catch(() => undefined)
    await page.keyboard.press("Backspace").catch(() => undefined)
    if (text) await page.keyboard.insertText(text)
  }
  if (submit) await page.keyboard.press("Enter")
}

export async function selectPageOption(
  page: Page,
  ref: { index?: number; selector?: string; value: string },
): Promise<void> {
  if ((typeof ref.selector === "string" && ref.selector.trim()) || (typeof ref.index === "number" && ref.index >= 1)) {
    const loc = await resolveTargetLocator(page, ref)
    await loc.selectOption(ref.value, { timeout: 8_000 })
    return
  }
  const ok = await page
    .evaluate((val) => {
      const g = globalThis as unknown as {
        document?: { activeElement?: Record<string, unknown> | null }
        Event?: new (type: string, init?: { bubbles?: boolean }) => unknown
      }
      const active = g.document?.activeElement
      if (!active || String(active.tagName || "").toLowerCase() !== "select") return false
      active.value = val
      if (g.Event) {
        ;(active.dispatchEvent as ((e: unknown) => boolean) | undefined)?.(new g.Event("input", { bubbles: true }))
        ;(active.dispatchEvent as ((e: unknown) => boolean) | undefined)?.(new g.Event("change", { bubbles: true }))
      }
      return true
    }, ref.value)
    .catch(() => false)
  if (!ok) throw new Error("当前焦点不是下拉选择框 <select>")
}

/** Fast (<1.5ms) probe of scroll position and back/forward availability on the active page. */
export async function readPageMetrics(page: Page): Promise<BrowserPageMetrics | undefined> {
  return page
    .evaluate(() => {
      const g = globalThis as unknown as {
        scrollY?: number
        navigation?: { canGoBack?: boolean; canGoForward?: boolean }
        history?: { length?: number }
        location?: { href?: string }
        document?: {
          documentElement?: { scrollTop?: number; scrollHeight?: number }
          body?: { scrollHeight?: number } | null
        }
      }
      const docEl = g.document?.documentElement
      const body = g.document?.body
      const scrollY = Math.max(0, Math.round(g.scrollY ?? docEl?.scrollTop ?? 0))
      const scrollHeight = Math.max(0, Math.round(Math.max(docEl?.scrollHeight ?? 0, body?.scrollHeight ?? 0)))
      const nav = g.navigation
      const href = g.location?.href ?? "about:blank"
      const canGoBack =
        typeof nav?.canGoBack === "boolean"
          ? nav.canGoBack
          : (g.history?.length ?? 0) > 1 && href !== "about:blank"
      const canGoForward = typeof nav?.canGoForward === "boolean" ? nav.canGoForward : false
      return { scrollY, scrollHeight, canGoBack, canGoForward }
    })
    .catch(() => undefined)
}

/** Hit-tests the DOM element at `(x, y)` for mobile long-press context actions (links, images, text). */
export async function inspectPagePoint(page: Page, x: number, y: number): Promise<BrowserHitTarget | undefined> {
  return page
    .evaluate(
      ({ px, py }) => {
        const g = globalThis as unknown as {
          CSS?: { escape?: (s: string) => string }
          getSelection?: () => { toString: () => string } | null
          document?: {
            elementFromPoint?: (x: number, y: number) => DomElement | null
          }
        }
        const el = g.document?.elementFromPoint?.(px, py)
        if (!el) return undefined
        const tag = (el.tagName || "div").toLowerCase()
        const rawType = tag === "input" ? (el.getAttribute("type") || el.type || "text").toLowerCase() : undefined
        const isPassword = rawType === "password"
        const nonTextTypes = new Set(["button", "submit", "reset", "checkbox", "radio", "file", "image", "range", "color", "hidden"])
        const isEditable =
          (tag === "input" && !nonTextTypes.has(rawType ?? "text")) ||
          tag === "textarea" ||
          Boolean((el as unknown as { isContentEditable?: boolean }).isContentEditable)

        const anchor = (tag === "a" ? el : el.closest("a[href]")) as (DomElement & { href?: string }) | null
        const rawHref = anchor?.href || anchor?.getAttribute?.("href") || undefined
        const href = rawHref && /^(?:https?:|mailto:|tel:)/i.test(rawHref) ? rawHref.slice(0, 1_024) : undefined

        const imgEl = (tag === "img" ? el : el.querySelector("img")) as (DomElement & { currentSrc?: string; src?: string }) | null
        const rawSrc = imgEl?.currentSrc || imgEl?.src || imgEl?.getAttribute?.("src") || undefined
        const src = rawSrc && /^(?:https?:|data:image\/)/i.test(rawSrc) ? rawSrc.slice(0, 1_024) : undefined
        const alt = (imgEl?.getAttribute?.("alt") || el.getAttribute("alt") || "").replace(/\s+/g, " ").trim().slice(0, 160) || undefined

        const selected = g.getSelection?.()?.toString().replace(/\s+/g, " ").trim() || ""
        const ownText = isPassword
          ? ""
          : (
              selected ||
              (anchor?.innerText ?? "") ||
              el.innerText ||
              el.textContent ||
              el.getAttribute("aria-label") ||
              el.getAttribute("title") ||
              (tag === "input" || tag === "textarea" ? el.value || "" : "") ||
              alt ||
              ""
            )
              .replace(/\s+/g, " ")
              .trim()
              .slice(0, 600)

        const esc = (s: string): string => (g.CSS?.escape ? g.CSS.escape(s) : s.replace(/([^a-zA-Z0-9_-])/g, "\\$1"))
        let selector = tag
        if (el.id?.trim()) {
          selector = `#${esc(el.id.trim())}`
        } else {
          const name = el.getAttribute("name")?.trim()
          if (name && !name.includes('"')) selector = `${tag}[name="${name}"]`
        }

        return {
          tag,
          text: ownText,
          ...(href ? { href } : {}),
          ...(src ? { src } : {}),
          ...(alt ? { alt } : {}),
          isEditable,
          selector,
          x: Math.round(px),
          y: Math.round(py),
        } satisfies BrowserHitTarget
      },
      { px: x, py: y },
    )
    .catch(() => undefined)
}

/**
 * Non-destructive in-page text search using Chromium's CSS Custom Highlight API (`CSS.highlights`),
 * scrolling the active match into view without mutating React/Vue DOM text nodes.
 */
export async function findInBrowserPage(
  page: Page,
  rawQuery: string,
  action: BrowserFindAction = "find",
): Promise<BrowserFindResult> {
  const query = rawQuery.trim().slice(0, 200)
  if (action === "clear" || !query) {
    await page
      .evaluate(() => {
        const g = globalThis as unknown as {
          CSS?: { highlights?: { delete: (name: string) => void } }
          __abFindState?: unknown
        }
        g.CSS?.highlights?.delete("ab-find")
        g.CSS?.highlights?.delete("ab-find-active")
        g.__abFindState = undefined
      })
      .catch(() => undefined)
    return { query: "", activeMatch: 0, totalMatches: 0 }
  }

  return page
    .evaluate(
      ({ q, act }) => {
        interface DomTextNode {
          nodeType: number
          nodeValue?: string | null
          parentElement?: (DomElement & { scrollIntoView?: (opts?: unknown) => void }) | null
          childNodes?: ArrayLike<DomTextNode>
        }
        interface DomRange {
          setStart(node: DomTextNode, offset: number): void
          setEnd(node: DomTextNode, offset: number): void
          getBoundingClientRect?: () => DomRect
        }
        const g = globalThis as unknown as {
          innerHeight?: number
          scrollBy?: (x: number, y: number) => void
          getComputedStyle?: (el: DomElement) => { display?: string; visibility?: string }
          Range?: new () => DomRange
          Highlight?: new (...ranges: DomRange[]) => unknown
          CSS?: { highlights?: { set: (name: string, hl: unknown) => void; delete: (name: string) => void } }
          __abFindState?: { query: string; index: number }
          document?: {
            head?: { appendChild: (el: unknown) => void } | null
            body?: (DomElement & DomTextNode) | null
            getElementById?: (id: string) => unknown
            createElement?: (tag: string) => { id: string; textContent: string }
            createRange?: () => DomRange
          }
        }
        const doc = g.document
        if (!doc?.body || !doc.createRange) return { query: q, activeMatch: 0, totalMatches: 0 }

        if (!doc.getElementById?.("__ab-find-style") && doc.head && doc.createElement) {
          const styleEl = doc.createElement("style")
          styleEl.id = "__ab-find-style"
          styleEl.textContent =
            "::highlight(ab-find){background-color:#fde047;color:#111827;}::highlight(ab-find-active){background-color:#f97316;color:#ffffff;}"
          doc.head.appendChild(styleEl)
        }

        const needle = q.toLowerCase()
        const skipTags = new Set(["script", "style", "noscript", "svg", "template"])
        const ranges: Array<{ range: DomRange; parent: (DomElement & { scrollIntoView?: (opts?: unknown) => void }) | null }> = []

        const walk = (node: DomTextNode): void => {
          if (ranges.length >= 200) return
          if (node.nodeType === 3) {
            const parent = node.parentElement ?? null
            if (parent) {
              const pTag = (parent.tagName || "").toLowerCase()
              if (skipTags.has(pTag)) return
              const st = g.getComputedStyle?.(parent)
              if (st && (st.display === "none" || st.visibility === "hidden")) return
            }
            const text = node.nodeValue || ""
            const lower = text.toLowerCase()
            let from = 0
            while (ranges.length < 200) {
              const hit = lower.indexOf(needle, from)
              if (hit < 0) break
              const r = doc.createRange!()
              r.setStart(node, hit)
              r.setEnd(node, hit + needle.length)
              ranges.push({ range: r, parent })
              from = hit + Math.max(1, needle.length)
            }
            return
          }
          const children = node.childNodes
          if (!children) return
          for (let i = 0; i < children.length && ranges.length < 200; i += 1) {
            walk(children[i]!)
          }
        }

        walk(doc.body)
        const total = ranges.length
        if (total === 0) {
          g.CSS?.highlights?.delete("ab-find")
          g.CSS?.highlights?.delete("ab-find-active")
          g.__abFindState = { query: q, index: 0 }
          return { query: q, activeMatch: 0, totalMatches: 0 }
        }

        const prev = g.__abFindState
        let idx = 0
        if (prev && prev.query.toLowerCase() === needle) {
          if (act === "next") idx = (prev.index + 1) % total
          else if (act === "prev") idx = (prev.index - 1 + total) % total
          else idx = Math.min(prev.index, total - 1)
        }
        g.__abFindState = { query: q, index: idx }

        const chosen = ranges[idx]!
        if (g.CSS?.highlights && g.Highlight) {
          g.CSS.highlights.set("ab-find", new g.Highlight(...ranges.map((item) => item.range)))
          g.CSS.highlights.set("ab-find-active", new g.Highlight(chosen.range))
        }

        const rect = chosen.range.getBoundingClientRect?.()
        const vh = g.innerHeight || 800
        if (rect && (rect.top < 48 || rect.bottom > vh - 48)) {
          if (g.scrollBy) {
            g.scrollBy(0, rect.top - vh * 0.38)
          } else {
            chosen.parent?.scrollIntoView?.({ block: "center", behavior: "instant" })
          }
        }

        return { query: q, activeMatch: idx + 1, totalMatches: total }
      },
      { q: query, act: action },
    )
    .catch(() => ({ query, activeMatch: 0, totalMatches: 0 }))
}
