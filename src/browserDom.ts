import type { Page } from "playwright-core"
import type {
  BrowserElementSummary,
  BrowserHeading,
  BrowserPageMeta,
  BrowserPageSnapshot,
  BrowserSnapshotOptions,
} from "./browserTypes.js"

const REF_ATTR = "data-agentbot-ref"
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
        querySelectorAll: (sel: string) => ArrayLike<DomElement>
        getBoundingClientRect: () => DomRect
      }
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
