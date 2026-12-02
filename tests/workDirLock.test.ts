import assert from "node:assert/strict"
import { mkdtempSync, rmSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import test from "node:test"
import { withWorkDirLock } from "../src/workDirLock.js"

test("workdir lock serialises runs from different sessions", async () => {
  const dir = mkdtempSync(join(tmpdir(), "bot-workdir-lock-"))
  const events: string[] = []
  try {
    const first = withWorkDirLock(dir, async () => {
      events.push("first:start")
      await new Promise((resolve) => setTimeout(resolve, 30))
      events.push("first:end")
    })
    const second = withWorkDirLock(dir, async () => {
      events.push("second:start")
      events.push("second:end")
    })
    await Promise.all([first, second])
    assert.deepEqual(events, ["first:start", "first:end", "second:start", "second:end"])
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})