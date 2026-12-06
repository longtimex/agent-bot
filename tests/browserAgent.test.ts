import assert from "node:assert/strict"
import { createServer } from "node:http"
import { mkdtempSync, rmSync, existsSync, writeFileSync } from "node:fs"
import { tmpdir } from "node:os"
import { join, resolve } from "node:path"
import { spawn } from "node:child_process"
import test from "node:test"

const root = resolve(".")
const script = join(root, "scripts", "browser-agent.mjs")
const token = "browser-agent-test-token-123456"

async function readBody(req: import("node:http").IncomingMessage): Promise<string> {
  const chunks: Buffer[] = []
  for await (const chunk of req) chunks.push(Buffer.from(chunk))
  return Buffer.concat(chunks).toString("utf8")
}

test("browser agent helper drives multi-tab, DOM ref actions, snapshots, and bypasses ambient HTTP_PROXY", async () => {
  const dataDir = mkdtempSync(join(tmpdir(), "browser-agent-test-"))
  let current: Record<string, unknown> | undefined
  let tabs = [{ index: 0, url: "https://example.com/", title: "Example", active: true }]
  let activeTab = 0
  const mutations: Array<{ action: string; body: Record<string, unknown> | null }> = []
  const snapshotQueries: string[] = []
  const server = createServer(async (req, res) => {
    const rawUrl = new URL(req.url ?? "/", "http://127.0.0.1")
    const path = rawUrl.pathname
    const record = async (action: string): Promise<Record<string, unknown> | null> => {
      const raw = await readBody(req)
      const body = raw ? JSON.parse(raw) as Record<string, unknown> : null
      mutations.push({ action, body })
      return body
    }
    res.setHeader("content-type", "application/json")
    if (path === "/api/v1/browser" && req.method === "POST") {
      const body = await record("open") ?? {}
      tabs = [{ index: 0, url: String(body.url ?? "about:blank"), title: "Example", active: true }]
      activeTab = 0
      current = {
        id: "b1",
        status: "ready",
        fps: 5,
        control: body.control ?? "user",
        ...(body.profile ? { profile: body.profile } : {}),
        url: body.url ?? "about:blank",
        tabs,
        activeTab,
        downloads: [{ name: "file.zip", path: "outbox/browser-1-file.zip", bytes: 256, completedAt: 1 }],
        viewport: { width: 412, height: 915 },
        createdAt: 1,
        lastActiveAt: 1,
      }
      res.statusCode = 202
      res.end(JSON.stringify({ browser: current }))
      return
    }
    if (path === "/api/v1/browser/profiles" && req.method === "GET") {
      res.end(JSON.stringify({ profiles: [{ name: "work", updatedAt: 1, bytes: 512 }] }))
      return
    }
    if (path === "/api/v1/browser/profiles/work" && req.method === "DELETE") {
      await record("profile-delete")
      res.end(JSON.stringify({ deleted: true }))
      return
    }
    if (path === "/api/v1/browser/b1/profile" && req.method === "POST") {
      const body = await record("profile-save")
      current = { ...current, profile: body?.name }
      res.end(JSON.stringify({ profile: { name: body?.name, updatedAt: 2, bytes: 512 }, browser: current }))
      return
    }
    if (path === "/api/v1/browser" && req.method === "GET") {
      res.end(JSON.stringify({ browser: current ?? null }))
      return
    }
    if (path === "/api/v1/browser/b1/snapshot" && req.method === "GET") {
      snapshotQueries.push(rawUrl.search)
      res.end(
        JSON.stringify({
          browser: current,
          snapshot: {
            url: current?.url,
            title: "Example",
            text: "Hello Browser World",
            meta: { scrollX: 0, scrollY: 0, scrollWidth: 412, scrollHeight: 915, viewportWidth: 412, viewportHeight: 915 },
            headings: [{ level: 1, text: "Main" }],
            elements: [
              { index: 1, tag: "button", label: "Login", selector: "#login", x: 100, y: 200, width: 80, height: 32, inViewport: true },
              { index: 2, tag: "input", inputType: "text", label: "Search", selector: "#q", x: 100, y: 120, width: 200, height: 32, inViewport: true },
            ],
          },
        }),
      )
      return
    }
    if (path === "/api/v1/browser/b1/tabs" && req.method === "GET") {
      res.end(JSON.stringify({ browser: current, tabs, activeTab }))
      return
    }
    if (path === "/api/v1/browser/b1/tabs" && req.method === "POST") {
      const body = await record("tabs")
      if (body?.action === "new") {
        tabs = tabs.map((t) => ({ ...t, active: false }))
        tabs.push({ index: tabs.length, url: String(body.url ?? "about:blank"), title: "Tab 2", active: true })
        activeTab = tabs.length - 1
      } else if (body?.action === "select") {
        activeTab = Number(body.index ?? 0)
        tabs = tabs.map((t, i) => ({ ...t, active: i === activeTab }))
      } else if (body?.action === "close") {
        const idx = Number(body.index ?? activeTab)
        tabs.splice(idx, 1)
        activeTab = Math.max(0, Math.min(activeTab, tabs.length - 1))
        tabs = tabs.map((t, i) => ({ ...t, index: i, active: i === activeTab }))
      }
      current = { ...current, tabs, activeTab, url: tabs[activeTab]?.url }
      res.end(JSON.stringify({ closed: false, browser: current }))
      return
    }
    if (path === "/api/v1/browser/b1/input" && req.method === "POST") {
      await record("input")
      res.end(JSON.stringify({ browser: current }))
      return
    }
    if (path === "/api/v1/browser/b1/control" && req.method === "POST") {
      const body = await record("control")
      current = { ...current, control: body?.control }
      res.end(JSON.stringify({ browser: current }))
      return
    }
    if (path === "/api/v1/browser/b1/navigate" && req.method === "POST") {
      const body = await record("navigate")
      current = { ...current, url: body?.url, title: "Next" }
      res.end(JSON.stringify({ browser: current }))
      return
    }
    if (path === "/api/v1/browser/b1/frame-rate" && req.method === "POST") {
      const body = await record("frame-rate")
      current = { ...current, fps: body?.fps }
      res.end(JSON.stringify({ browser: current }))
      return
    }
    if (/^\/api\/v1\/browser\/b1\/(back|forward|reload)$/.test(path) && req.method === "POST") {
      const action = path.slice(path.lastIndexOf("/") + 1)
      await record(action)
      res.end(JSON.stringify({ browser: current }))
      return
    }
    if (path === "/api/v1/browser/b1/screenshot" && req.method === "GET") {
      const bytes = Buffer.from([0xff, 0xd8, 0xff, 0xd9])
      res.setHeader("content-type", "image/jpeg")
      res.setHeader("content-length", String(bytes.length))
      res.end(bytes)
      return
    }
    if (path === "/api/v1/browser/b1/find" && req.method === "POST") {
      const body = await record("find")
      res.setHeader("content-type", "application/json")
      res.end(
        JSON.stringify({
          browser: current,
          result: { query: String(body?.query ?? ""), activeMatch: body?.action === "clear" ? 0 : 1, totalMatches: body?.action === "clear" ? 0 : 2 },
        }),
      )
      return
    }
    if (path === "/api/v1/browser/b1/close" && req.method === "POST") {
      await record("close")
      current = undefined
      res.end("{}")
      return
    }
    res.statusCode = 404
    res.end(JSON.stringify({ error: "not found" }))
  })
  await new Promise<void>((resolveBind) => server.listen(0, "127.0.0.1", resolveBind))
  const address = server.address()
  if (!address || typeof address === "string") throw new Error("test server did not bind")
  // Deliberately inject a dead HTTP_PROXY + NODE_USE_ENV_PROXY=1 to prove directAgent stays direct.
  const env = {
    ...process.env,
    API_TOKEN: token,
    API_LOCAL_URL: `http://127.0.0.1:${address.port}`,
    DATA_DIR: dataDir,
    HTTP_PROXY: "http://127.0.0.1:9",
    HTTPS_PROXY: "http://127.0.0.1:9",
    NODE_USE_ENV_PROXY: "1",
  }
  const run = (...args: string[]): Promise<{ status: number | null; stdout: string; stderr: string }> =>
    new Promise((resolveRun) => {
      const child = spawn(process.execPath, [script, ...args], { cwd: root, env })
      let stdout = ""
      let stderr = ""
      child.stdout.on("data", (chunk) => { stdout += String(chunk) })
      child.stderr.on("data", (chunk) => { stderr += String(chunk) })
      child.on("close", (status) => resolveRun({ status, stdout, stderr }))
    })
  try {
    const opened = await run("open", "--profile", "work", "https://example.com/")
    assert.equal(opened.status, 0, opened.stderr)
    assert.match(opened.stdout, /"id":"b1"/)
    assert.match(opened.stdout, /"profile":"work"/)
    const state = await run("state")
    assert.equal(state.status, 0, state.stderr)
    assert.match(state.stdout, /https:\/\/example\.com\//)
    for (const args of [
      ["navigate", "https://example.com/next"],
      ["click", "10", "20"],
      ["click-ref", "1"],
      ["fill", "2", "agent query", "--submit"],
      ["upload", "2", "inbox/doc.pdf"],
      ["downloads"],
      ["profile", "save", "work"],
      ["profiles"],
      ["type", "hello"],
      ["key", "Enter"],
      ["scroll", "240", "12"],
      ["tab", "new", "https://example.org/popup"],
      ["tabs"],
      ["tab", "0"],
      ["tab", "close", "1"],
      ["back"],
      ["forward"],
      ["reload"],
      ["frame-rate", "10"],
      ["find", "Hello", "next"],
      ["find", "clear"],
      ["takeover"],
    ]) {
      const result = await run(...args)
      assert.equal(result.status, 0, `${args.join(" ")}: ${result.stderr || result.stdout}`)
    }
    // Also verify reading scoped `browser-agent.auth` and passing selector + --max to snapshot
    writeFileSync(
      join(dataDir, "browser-agent.auth"),
      JSON.stringify({ url: `http://127.0.0.1:${address.port}/api/v1`, token }),
    )
    const runViaScopedFile = (...args: string[]): Promise<{ status: number | null; stdout: string; stderr: string }> => {
      const cleanEnv: NodeJS.ProcessEnv = { ...process.env, DATA_DIR: dataDir }
      delete cleanEnv.API_TOKEN
      delete cleanEnv.API_LOCAL_URL
      delete cleanEnv.BROWSER_API_URL
      delete cleanEnv.BROWSER_AGENT_TOKEN
      return new Promise((resolveRun) => {
        const child = spawn(process.execPath, [script, ...args], { cwd: root, env: cleanEnv })
        let stdout = ""
        let stderr = ""
        child.stdout.on("data", (chunk) => { stdout += String(chunk) })
        child.stderr.on("data", (chunk) => { stderr += String(chunk) })
        child.on("close", (status) => resolveRun({ status, stdout, stderr }))
      })
    }
    const snapRes = await runViaScopedFile("snapshot", "main", "--max", "600")
    assert.equal(snapRes.status, 0, snapRes.stderr)
    assert.match(snapRes.stdout, /Hello Browser World/)
    assert.ok(snapshotQueries.includes("?selector=main&maxChars=600"))
    const elemRes = await runViaScopedFile("elements")
    assert.equal(elemRes.status, 0, elemRes.stderr)
    assert.match(elemRes.stdout, /"label":"Login"/)
    const textRes = await runViaScopedFile("text")
    assert.equal(textRes.status, 0, textRes.stderr)
    assert.match(textRes.stdout, /Hello Browser World/)

    const shot = await run("screenshot")
    assert.equal(shot.status, 0, shot.stderr)
    const shotName = /"path":"outbox\/(browser-[0-9]+\.jpg)"/.exec(shot.stdout)?.[1]
    assert.ok(shotName, shot.stdout)
    assert.ok(existsSync(join(dataDir, "outbox", shotName)))
    const closed = await run("close")
    assert.equal(closed.status, 0, closed.stderr)
    assert.equal(current, undefined)
    const deletedProfile = await run("profile", "delete", "work")
    assert.equal(deletedProfile.status, 0, deletedProfile.stderr)

    for (const mutation of mutations.filter((item) => item.action !== "close" && item.action !== "profile-delete")) {
      assert.equal(mutation.body?.control, "agent", `${mutation.action} must carry the Agent lease`)
    }
    assert.deepEqual(
      mutations.filter((item) => item.action === "input").map((item) => item.body?.type),
      ["click", "click_ref", "fill_ref", "upload_ref", "type", "key", "scroll"],
    )
    const fillBody = mutations.find((item) => item.action === "input" && item.body?.type === "fill_ref")?.body
    assert.equal(fillBody?.index, 2)
    assert.equal(fillBody?.text, "agent query")
    assert.equal(fillBody?.submit, true)
    assert.deepEqual(
      mutations.filter((item) => item.action === "tabs").map((item) => item.body?.action),
      ["new", "select", "close"],
    )
  } finally {
    await new Promise<void>((resolveClose) => server.close(() => resolveClose()))
    rmSync(dataDir, { recursive: true, force: true })
  }
})
