import { resolveBrowserUploadFiles } from "./browserProfiles.js"
import {
  BrowserError,
  normalizeBrowserUrl,
  SAFE_BROWSER_KEY_RE,
  type BrowserActionTrace,
  type BrowserControl,
  type BrowserInput,
  type BrowserPage,
  type BrowserTabAction,
  type BrowserViewport,
} from "./browserTypes.js"
import { assertNotCloudMetadataUrl, assertUrlAllowed, isPrivateAddress } from "./media.js"

export function normalizeViewportSpec(raw: Partial<BrowserViewport>, fallback: BrowserViewport): BrowserViewport {
  const width = raw.width !== undefined ? Math.floor(Number(raw.width)) : fallback.width
  const height = raw.height !== undefined ? Math.floor(Number(raw.height)) : fallback.height
  if (!Number.isFinite(width) || !Number.isFinite(height) || width < 240 || width > 1_920 || height < 240 || height > 2_400) {
    throw new BrowserError(400, "浏览器视口宽高需在 240–1920 × 240–2400 像素之间")
  }
  const rawDpr = raw.dpr !== undefined ? Number(raw.dpr) : (fallback.dpr ?? 2)
  const dpr = rawDpr >= 2 ? 2 : 1
  const mobile = raw.mobile !== undefined ? Boolean(raw.mobile) : (fallback.mobile ?? true)
  return { width, height, dpr, mobile }
}

export function describeInputTrace(
  actor: BrowserControl,
  input: BrowserInput,
  prepared: PreparedBrowserInput,
  maskText = false,
): BrowserActionTrace {
  const at = Date.now()
  switch (input.type) {
    case "click":
      return {
        actor,
        kind: "click",
        summary: input.button === "right" ? "右键点击" : "点击画面",
        x: Math.round(prepared.clampedClick!.x),
        y: Math.round(prepared.clampedClick!.y),
        at,
      }
    case "click_ref":
      return {
        actor,
        kind: "click_ref",
        summary: `点击元素 ${input.selector || `#${input.index}`}`,
        at,
      }
    case "fill_ref": {
      const preview = maskText ? "•••" : input.text.replace(/\s+/g, " ").trim().slice(0, 24)
      return {
        actor,
        kind: "fill_ref",
        summary: `填写 ${input.selector || `#${input.index}`}：${preview || "(清空)"}`,
        at,
      }
    }
    case "fill_focused": {
      const preview = maskText ? "•••" : input.text.replace(/\s+/g, " ").trim().slice(0, 24)
      return {
        actor,
        kind: "fill_focused",
        summary: `输入内容：${preview || "(清空)"}`,
        at,
      }
    }
    case "select_option":
      return {
        actor,
        kind: "select_option",
        summary: `选择下拉项：${input.value.slice(0, 24)}`,
        at,
      }
    case "upload_ref":
      return {
        actor,
        kind: "upload_ref",
        summary: `上传 ${input.files.length} 个文件`,
        at,
      }
    case "type": {
      const preview = maskText ? "•••" : input.text.replace(/\s+/g, " ").trim().slice(0, 20)
      return { actor, kind: "type", summary: `键入：${preview}`, at }
    }
    case "key":
      return { actor, kind: "key", summary: `按键 ${input.key}`, at }
    case "scroll":
      return {
        actor,
        kind: "scroll",
        summary: input.deltaY >= 0 ? "向下滚动页面" : "向上滚动页面",
        at,
      }
  }
}

export async function validateBrowserTargetUrl(
  url: string,
  allowPrivateNetwork: boolean,
  usingProxy: boolean,
): Promise<void> {
  if (usingProxy) {
    const parsed = await assertNotCloudMetadataUrl(url)
    if (!allowPrivateNetwork) {
      const host = parsed.hostname.replace(/^\[|\]$/g, "").toLowerCase()
      if (host === "localhost" || host.endsWith(".localhost") || isPrivateAddress(host)) {
        throw new Error("不允许访问本机或内网地址的浏览器链接")
      }
    }
    return
  }
  await assertUrlAllowed(url, allowPrivateNetwork)
}

export function clampViewportPoint(viewport: BrowserViewport, x: number, y: number): { x: number; y: number } {
  if (
    !Number.isFinite(x) ||
    !Number.isFinite(y) ||
    x < 0 ||
    y < 0 ||
    x > viewport.width ||
    y > viewport.height
  ) {
    throw new BrowserError(400, "点击坐标超出浏览器视口")
  }
  return {
    x: Math.min(x, viewport.width - 1),
    y: Math.min(y, viewport.height - 1),
  }
}

export interface PreparedBrowserInput {
  clampedClick?: { x: number; y: number }
  resolvedUploads?: string[]
}

export function prepareBrowserInput(
  input: BrowserInput,
  viewport: BrowserViewport,
  dirs: { inboxDir?: string; outboxDir?: string },
): PreparedBrowserInput {
  const clampedClick = input.type === "click" ? clampViewportPoint(viewport, input.x, input.y) : undefined
  if (input.type === "type" && (!input.text || input.text.length > 4_000)) {
    throw new BrowserError(400, "输入文本不能为空且不能超过 4000 字符")
  }
  if (input.type === "fill_ref" && input.text.length > 4_000) {
    throw new BrowserError(400, "填充文本不能超过 4000 字符")
  }
  if (input.type === "fill_focused" && input.text.length > 4_000) {
    throw new BrowserError(400, "填充文本不能超过 4000 字符")
  }
  if (input.type === "select_option" && input.value.length > 1_000) {
    throw new BrowserError(400, "下拉选项值过长")
  }
  if (
    (input.type === "click_ref" || input.type === "fill_ref" || input.type === "upload_ref") &&
    !input.selector?.trim() &&
    (!input.index || input.index < 1)
  ) {
    throw new BrowserError(400, "请指定目标元素编号 index（≥1）或 CSS selector")
  }
  const resolvedUploads =
    input.type === "upload_ref" ? resolveBrowserUploadFiles(input.files, dirs) : undefined
  if (input.type === "key" && !SAFE_BROWSER_KEY_RE.test(input.key)) {
    throw new BrowserError(400, "不支持的键盘按键")
  }
  return { clampedClick, resolvedUploads }
}

/** Executes a pre-validated `BrowserInput` on `page`. Returns `true` when metadata/state changed. */
export async function executeBrowserInput(
  page: BrowserPage,
  input: BrowserInput,
  prepared: PreparedBrowserInput,
): Promise<boolean> {
  switch (input.type) {
    case "click":
      await page.click(prepared.clampedClick!.x, prepared.clampedClick!.y, input.button)
      return true
    case "click_ref":
      if (!page.clickElement) throw new BrowserError(400, "当前浏览器运行时不支持按元素引用点击")
      await page.clickElement({ index: input.index, selector: input.selector, button: input.button })
      return true
    case "fill_ref":
      if (!page.fillElement) throw new BrowserError(400, "当前浏览器运行时不支持按元素引用填充")
      await page.fillElement({
        index: input.index,
        selector: input.selector,
        text: input.text,
        submit: input.submit,
      })
      return true
    case "fill_focused":
      if (page.fillFocused) {
        await page.fillFocused(input.text, input.submit)
      } else {
        if (input.text) await page.type(input.text)
        if (input.submit) await page.press("Enter")
      }
      return true
    case "select_option":
      if (!page.selectOption) throw new BrowserError(400, "当前浏览器运行时不支持下拉框选项选择")
      await page.selectOption({ index: input.index, selector: input.selector, value: input.value })
      return true
    case "upload_ref":
      if (!page.uploadElement) throw new BrowserError(400, "当前浏览器运行时不支持网页文件上传")
      await page.uploadElement({
        index: input.index,
        selector: input.selector,
        files: prepared.resolvedUploads!,
      })
      return true
    case "type":
      await page.type(input.text)
      return false
    case "key":
      await page.press(input.key)
      return true
    case "scroll":
      await page.scroll(Number.isFinite(input.deltaX) ? input.deltaX : 0, input.deltaY)
      return false
  }
}

export async function executeBrowserTabAction(
  page: BrowserPage,
  tabAction: BrowserTabAction,
  hooks: {
    allowPrivateNetwork: boolean
    usingProxy: boolean
    syncProxy: () => Promise<void>
    runLoading: (fn: () => Promise<void>) => Promise<void>
  },
): Promise<{ closeWholeSession: boolean }> {
  if (tabAction.action === "new") {
    await hooks.syncProxy()
    let targetUrl: string | undefined
    if (tabAction.url?.trim()) {
      targetUrl = normalizeBrowserUrl(tabAction.url, hooks.allowPrivateNetwork)
      try {
        await validateBrowserTargetUrl(targetUrl, hooks.allowPrivateNetwork, hooks.usingProxy)
      } catch (err) {
        throw new BrowserError(
          400,
          (err instanceof Error ? err.message : "浏览器地址不可用").replaceAll("媒体", "浏览器"),
        )
      }
    }
    await hooks.runLoading(async () => {
      if (page.newTab) await page.newTab(targetUrl)
      else if (targetUrl) await page.goto(targetUrl)
    })
    return { closeWholeSession: false }
  }
  if (tabAction.action === "select") {
    if (!Number.isInteger(tabAction.index) || tabAction.index < 0) {
      throw new BrowserError(400, "标签页序号必须是非负整数")
    }
    try {
      if (page.selectTab) await page.selectTab(tabAction.index)
      else if (tabAction.index !== 0) throw new Error("当前运行时仅有一个标签页")
    } catch (err) {
      throw new BrowserError(400, err instanceof Error ? err.message : String(err))
    }
    return { closeWholeSession: false }
  }
  if (tabAction.index !== undefined && (!Number.isInteger(tabAction.index) || tabAction.index < 0)) {
    throw new BrowserError(400, "标签页序号必须是非负整数")
  }
  if (!page.closeTab) return { closeWholeSession: true }
  let result: { remaining: number }
  try {
    result = await page.closeTab(tabAction.index)
  } catch (err) {
    throw new BrowserError(400, err instanceof Error ? err.message : String(err))
  }
  return { closeWholeSession: result.remaining === 0 }
}
