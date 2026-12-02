import assert from "node:assert/strict"
import { mkdtempSync, rmSync, writeFileSync } from "node:fs"
import { tmpdir } from "node:os"
import { join } from "node:path"
import test from "node:test"
import { FreezeController } from "../src/freeze.js"
import { buildDryRunPrompt, buildResumePrompt } from "../src/taskControl.js"
import { TASK_ERROR_CODES, classifyTaskError } from "../src/taskErrors.js"

const log = { debug() {}, info() {}, warn() {}, error() {} }

test("dry-run prompt states the read-only contract and asks for a plan", () => {
  const prompt = buildDryRunPrompt("升级依赖")
  assert.match(prompt, /只读演练/)
  assert.match(prompt, /不要修改文件/)
  assert.match(prompt, /不要执行 shell 命令/)
  assert.match(prompt, /拟修改的文件/)
  assert.match(prompt, /升级依赖/)
})

test("resume prompt carries the checkpoint without pretending tool calls can be replayed", () => {
  const prompt = buildResumePrompt("修复测试", {
    pausedAt: 1,
    reason: "用户暂停",
    progress: "已定位失败测试",
    partial: "正在修改 src/foo.ts",
    workspace: "1 file changed",
  }, 2)
  assert.match(prompt, /第 2 次/)
  assert.match(prompt, /不能保证恢复被中断的单个工具调用/)
  assert.match(prompt, /已定位失败测试/)
  assert.match(prompt, /src\/foo\.ts/)
  assert.match(prompt, /1 file changed/)
})

test("new safety failures have stable task error codes", () => {
  assert.ok(TASK_ERROR_CODES.includes("SYSTEM_FROZEN"))
  assert.ok(TASK_ERROR_CODES.includes("DRY_RUN_UNSUPPORTED"))
  assert.ok(TASK_ERROR_CODES.includes("DRY_RUN_NOT_READ_ONLY"))
  assert.equal(classifyTaskError("系统已全局冻结（维护），任务未启动。"), "SYSTEM_FROZEN")
  assert.equal(classifyTaskError("只读演练需要 Git 工作区，以便服务端核验执行前后差异。"), "DRY_RUN_UNSUPPORTED")
  assert.equal(classifyTaskError("只读演练期间检测到工作区改动；为保护仓库"), "DRY_RUN_NOT_READ_ONLY")
})
test("freeze controller refuses to report success when its state cannot be persisted", () => {
  const dir = mkdtempSync(join(tmpdir(), "task-control-freeze-fail-"))
  try {
    const blocker = join(dir, "not-a-directory")
    writeFileSync(blocker, "x")
    const controller = new FreezeController(join(blocker, "freeze.json"), log)
    assert.throws(() => controller.freeze("磁盘失败"), /ENOTDIR|EEXIST|not a directory|no such file|EACCES/i)
    assert.equal(controller.isFrozen, false)
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})

test("freeze controller blocks tasks and persists until explicitly unfreezed", () => {
  const dir = mkdtempSync(join(tmpdir(), "task-control-freeze-"))
  try {
    const path = join(dir, "freeze.json")
    const first = new FreezeController(path, log)
    assert.equal(first.isFrozen, false)
    const status = first.freeze("测试冻结")
    assert.equal(status.active, true)
    assert.match(first.status.reason ?? "", /测试冻结/)
    assert.throws(() => first.assertCanRun(), /全局冻结/)

    const reloaded = new FreezeController(path, log)
    assert.equal(reloaded.isFrozen, true)
    assert.equal(reloaded.status.reason, "测试冻结")
    reloaded.unfreeze()
    assert.equal(reloaded.isFrozen, false)
    assert.doesNotThrow(() => reloaded.assertCanRun())
  } finally {
    rmSync(dir, { recursive: true, force: true })
  }
})