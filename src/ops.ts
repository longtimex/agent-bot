import { spawn } from "node:child_process"
import {
  chmodSync,
  closeSync,
  existsSync,
  mkdirSync,
  openSync,
  readdirSync,
  readFileSync,
  readSync,
  statSync,
  statfsSync,
  unlinkSync,
  writeFileSync,
} from "node:fs"
import { freemem, totalmem } from "node:os"
import { join, resolve } from "node:path"
import process from "node:process"
import { StringDecoder } from "node:string_decoder"
import { childEnv, installerChildEnv } from "./binPath.js"
import { redactSecrets, resolveCcSwitchBin, stripAnsi } from "./ccswitch.js"
import { whichSync } from "./agentCli.js"
import { EXIT_DRAIN_MS, terminateProcess } from "./childKill.js"
import { flushAllPendingWritesSync } from "./jsonStore.js"
import { rotateLogIfNeeded } from "./logger.js"
import type { Logger } from "./logger.js"
import { clipTail } from "./messages.js"
import {
  envListFromFile,
  envSetInFile,
  envUnsetInFile,
  type OpsEnvList,
  type OpsEnvResult,
} from "./opsEnv.js"
import { ReleaseManager, type ReleaseState } from "./releaseManager.js"
import { processCommandLine } from "./runtime.js"
import { buildReleaseDiagnostics, resolveUpdateTarget, UpdateChecker, type ReleaseDiagnostics } from "./updateChecker.js"
import { UpdateOrchestrator } from "./updateOrchestrator.js"
import { readStartupSelfCheck, type StartupSelfCheck } from "./startupSelfCheck.js"
import { buildReleaseOverview, type ReleaseOverview } from "./releaseStatus.js"
import { summarizeStepOutput } from "./failureDigest.js"
import { fileStamp } from "./clock.js"

export {
  OPS_COMMAND_MANAGED_KEYS,
  OPS_ENV_KEYS,
  OPS_ENV_RULES,
  OPS_HOT_ENV_KEYS,
  type EnvRule,
  type OpsEnvEntry,
  type OpsEnvList,
  type OpsEnvResult,
} from "./opsEnv.js"

/** The data directory's local secret; see secretKey.ts. Backed up, unlike the pairing secrets. */
const ACCOUNT_KEY_FILE = "accounts.key"

const DEFAULT_TIMEOUT_MS = 10 * 60_000
const MAX_OUTPUT_CHARS = 4 * 1024 * 1024
const LOG_TAIL_BYTES = 256 * 1024
const OPENCODE_START_WAIT_MS = 8_000
const VERSION_RE = /^(?:latest|v?\d+\.\d+\.\d+(?:[-.][A-Za-z0-9.-]+)?)$/

export interface OpsCommandResult {
  code: number | null
  stdout: string
  stderr: string
  timedOut?: boolean
}

export interface OpsStep {
  label: string
  ok: boolean
  code: number | null
  output: string
}

export interface OpsResult {
  ok: boolean
  message: string
  steps: OpsStep[]
  /** Absolute path of the artifact the operation produced (data backup). */
  file?: string
}

export interface OpsDiagnostics {
  node: string
  platform: string
  pid: number
  systemd: boolean
  projectDir: string
  uptimeSec: number
  git?: { branch: string; commit: string; dirty: boolean }
  opencode: { url: string; reachable: boolean; managed: boolean; onDemand: boolean; pid?: number }
  ccSwitch?: { bin: string; version?: string }
  log: { path: string; bytes: number }
  opencodeLog: { path: string; bytes: number }
  disk?: { freeBytes: number; totalBytes: number }
  memory: { freeBytes: number; totalBytes: number }
  /** Epoch ms of the newest archive in data/backups/, undefined when never backed up. */
  lastBackupAt?: number
  /** Managed release state; absent on a plain checkout before the first update. */
  release?: ReleaseDiagnostics
  /** Update channel/fork target this installation follows. */
  update?: { channel: string; ref: string }
  /** Last startup self-check; undefined before the first successful/failed start. */
  startup?: StartupSelfCheck
}

export interface OpsLogResult {
  ok: boolean
  missing: boolean
  path: string
  bytes: number
  text: string
}

export interface OpsServiceOptions {
  projectDir: string
  dataDir: string
  opencodeUrl: string
  opencodeOnDemand?: boolean
  ccSwitchBin?: string
  logPath?: string
  envPath?: string
  proxyEnv?: () => Record<string, string>
  health?: () => Promise<boolean>
  run?: (
    command: string,
    args: string[],
    options: { cwd: string; env: NodeJS.ProcessEnv; timeoutMs: number },
  ) => Promise<OpsCommandResult>
  spawnDetached?: (command: string, args: string[], options: { cwd: string; env: NodeJS.ProcessEnv }) => number | undefined
  spawnService?: (
    command: string,
    args: string[],
    options: { cwd: string; env: NodeJS.ProcessEnv; logPath: string },
  ) => number | undefined
  which?: (bin: string) => string | undefined
  kill?: (pid: number, signal: NodeJS.Signals) => void
  sleep?: (ms: number) => Promise<void>
  systemd?: boolean
  nodeVersion?: string
  /** Release directory manager; defaults to data/releases beside the checkout. */
  releases?: ReleaseManager
}

function firstLine(text: string): string {
  return stripAnsi(text).split(/\r?\n/, 1)[0]?.trim() ?? ""
}

export class OpsService {
  readonly #projectDir: string
  readonly #dataDir: string
  readonly #opencodeUrl: string
  readonly #opencodeOnDemand: boolean
  readonly #ccSwitchBin?: string
  readonly #logPath: string
  readonly #opencodeLogPath: string
  readonly #pidPath: string
  readonly #envPath: string
  readonly #proxyEnv?: () => Record<string, string>
  readonly #healthFn?: () => Promise<boolean>
  readonly #runOverride?: OpsServiceOptions["run"]
  readonly #spawnDetachedOverride?: OpsServiceOptions["spawnDetached"]
  readonly #spawnServiceOverride?: OpsServiceOptions["spawnService"]
  readonly #which: (bin: string) => string | undefined
  readonly #kill: (pid: number, signal: NodeJS.Signals) => void
  readonly #sleep: (ms: number) => Promise<void>
  readonly #systemd: boolean
  readonly #nodeVersion: string
  readonly #log?: Logger
  readonly #releases: ReleaseManager
  readonly #updates: UpdateOrchestrator
  readonly #updateChecker: UpdateChecker

  constructor(options: OpsServiceOptions, logger?: Logger) {
    this.#projectDir = resolve(options.projectDir)
    this.#dataDir = resolve(options.dataDir)
    this.#opencodeUrl = options.opencodeUrl
    this.#opencodeOnDemand = options.opencodeOnDemand ?? false
    this.#ccSwitchBin = options.ccSwitchBin
    this.#log = logger
    const logFromEnv = process.env.BOT_LOG_FILE?.trim()
    this.#logPath = options.logPath
      ? resolve(options.logPath)
      : logFromEnv
        ? resolve(logFromEnv)
        : join(this.#dataDir, "bot.log")
    this.#opencodeLogPath = join(this.#dataDir, "opencode.log")
    this.#pidPath = join(this.#dataDir, "opencode.pid")
    this.#envPath = options.envPath ? resolve(options.envPath) : join(this.#projectDir, ".env")
    this.#proxyEnv = options.proxyEnv
    this.#healthFn = options.health
    this.#runOverride = options.run
    this.#spawnDetachedOverride = options.spawnDetached
    this.#spawnServiceOverride = options.spawnService
    this.#which = options.which ?? ((bin) => whichSync(bin))
    this.#kill = options.kill ?? ((pid, signal) => process.kill(pid, signal))
    this.#sleep = options.sleep ?? ((ms) => new Promise((resolvePromise) => setTimeout(resolvePromise, ms)))
    this.#systemd = options.systemd ?? Boolean(process.env.INVOCATION_ID || process.env.SYSTEMD_EXEC_PID)
    this.#nodeVersion = options.nodeVersion ?? process.version
    this.#releases =
      options.releases ??
      new ReleaseManager({
        projectDir: this.#projectDir,
        dataDir: this.#dataDir,
        run: (command, args, options) => this.#runCommandIn(options.cwd, command, args, options.timeoutMs, options.env),
        which: this.#which,
        env: process.env,
      })
    this.#updateChecker = new UpdateChecker({
      run: (command, args, timeoutMs) => this.#runCommand(command, args, timeoutMs),
      which: this.#which,
      releaseState: () => this.releaseState(),
    })
    this.#updates = new UpdateOrchestrator({
      projectDir: this.#projectDir,
      releases: this.#releases,
      releaseState: () => this.releaseState(),
      backup: () => this.backupData("pre-update"),
      updateTarget: () => this.updateTarget(),
      releaseVersion: () => this.#gitVersionFallback(),
      hasGit: () => Boolean(this.#which("git")),
      hasNpm: () => Boolean(this.#which("npm")),
    })
  }

  releaseState(): ReleaseState {
    return this.#releases.readState()
  }

  #gitVersionFallback(): string {
    try {
      const pkg = JSON.parse(readFileSync(join(this.#projectDir, "package.json"), "utf8")) as { version?: string }
      return pkg.version || "dev"
    } catch {
      return "dev"
    }
  }

  get logPath(): string {
    return this.#logPath
  }

  get opencodeLogPath(): string {
    return this.#opencodeLogPath
  }

  get systemd(): boolean {
    return this.#systemd
  }

  async diagnostics(): Promise<OpsDiagnostics> {
    const [git, reachable, ccSwitch] = await Promise.all([
      this.#gitInfo(),
      this.#checkHealth(),
      this.#ccSwitchInfo(),
    ])
    const pid = this.#managedPid()
    let disk: OpsDiagnostics["disk"]
    try {
      const info = statfsSync(this.#projectDir)
      disk = { freeBytes: info.bavail * info.bsize, totalBytes: info.blocks * info.bsize }
    } catch {
      disk = undefined
    }
    const startup = readStartupSelfCheck(this.#dataDir)
    return {
      node: this.#nodeVersion,
      platform: `${process.platform} ${process.arch}`,
      pid: process.pid,
      systemd: this.#systemd,
      projectDir: this.#projectDir,
      uptimeSec: Math.round(process.uptime()),
      git,
      opencode: { url: this.#opencodeUrl, reachable, managed: pid !== undefined, onDemand: this.#opencodeOnDemand, pid },
      ccSwitch,
      log: { path: this.#logPath, bytes: this.#fileSize(this.#logPath) },
      opencodeLog: { path: this.#opencodeLogPath, bytes: this.#fileSize(this.#opencodeLogPath) },
      disk,
      memory: { freeBytes: freemem(), totalBytes: totalmem() },
      // 恒为数字（0 = 从未备份）：编码器会丢弃 undefined,而 App 模型按必填解码
      lastBackupAt: this.#lastBackupAt() ?? 0,
      ...this.#releaseDiagnostics(),
      ...(startup ? { startup } : {}),
    }
  }

  /** Newest archive's mtime from data/backups/; undefined when never backed up. */
  #lastBackupAt(): number | undefined {
    const backupDir = join(this.#dataDir, "backups")
    if (!existsSync(backupDir)) return undefined
    try {
      const newest = readdirSync(backupDir)
        .filter((name) => name.startsWith("backup-") && name.endsWith(".tar.gz"))
        .sort()
        .pop()
      // Kotlin Long rejects the fractional sub-millisecond precision statSync exposes.
      return newest ? Math.floor(statSync(join(backupDir, newest)).mtimeMs) : undefined
    } catch {
      return undefined
    }
  }

  /** Dry-run update check: fetch upstream and count new commits; changes nothing locally. */
  /**
   * Packs the JSON state stores into data/backups/ (latest 5 kept) for migration
   * or safekeeping. The pairing token is deliberately excluded: it is a secret,
   * and a fresh machine regenerates one on first start anyway.
   */
  async backupData(label?: "pre-update"): Promise<OpsResult & { file?: string }> {
    if (!this.#which("tar")) return { ok: false, message: "未找到 tar，无法打包备份。", steps: [] }
    flushAllPendingWritesSync()
    const steps: OpsStep[] = []

    // 配对令牌与消息加密密钥都属于秘密，不进备份：令牌在新机自动重生，加密密钥
    // 重新扫码配对即可获得——把任何一个打进 tar.gz 都等于把它们发到聊天里。
    // A missing/unreadable data dir simply means there is nothing to back up yet.
    const files = existsSync(this.#dataDir)
      ? readdirSync(this.#dataDir).filter(
          (name) => name.endsWith(".json") && name !== "api-token.json" && name !== "api-enc-key.json",
        )
      : []
    // The account key is not like the pairing secrets above: nothing regenerates it. The vault,
    // the relay credentials and the per-model endpoint keys are ciphertext under it, so a backup
    // without it restored every password as unreadable bytes, silently. It goes in the archive,
    // and the reply says plainly that the archive now has to be guarded like a password.
    const withKey = files.length > 0 && existsSync(join(this.#dataDir, ACCOUNT_KEY_FILE))
    if (withKey) files.push(ACCOUNT_KEY_FILE)
    if (files.length === 0) {
      return { ok: false, message: "data 目录里还没有可备份的状态文件。", steps }
    }
    const backupDir = join(this.#dataDir, "backups")
    mkdirSync(backupDir, { recursive: true, mode: 0o700 })
    chmodSync(backupDir, 0o700)
    // Milliseconds in the name: two backups in the same second must not overwrite each other.
    // Keep tar paths relative to dataDir so Windows bsdtar does not mistake `E:\...` for a host.
    const archiveName = `backup-${fileStamp(Date.now(), { millis: true })}${label ? `-${label}` : ""}.tar.gz`
    const out = join(backupDir, archiveName)
    const tar = await this.#runCommandIn(this.#dataDir, "tar", ["-czf", `backups/${archiveName}`, "--", ...files], 60_000)
    steps.push(this.#step("打包状态文件", tar))
    if (tar.code !== 0) {
      return { ok: false, message: "打包失败，请根据输出排查。", steps }
    }
    chmodSync(out, 0o600)

    // Newest 5 of each kind: frequent updates must not push the user's own backups out
    const archives = readdirSync(backupDir)
      .filter((name) => name.startsWith("backup-") && name.endsWith(".tar.gz") && name.includes("-pre-update") === Boolean(label))
      .sort()
    const cutoff = Math.max(0, archives.length - 5)
    for (const stale of archives.slice(0, cutoff)) unlinkSync(join(backupDir, stale))
    for (const kept of archives.slice(cutoff)) if (kept !== out) chmodSync(join(backupDir, kept), 0o600)

    const kb = (statSync(out).size / 1024).toFixed(1)
    return {
      ok: true,
      file: out,
      message:
        `📦 已备份 ${files.length} 个状态文件（${kb} KB）。配对令牌未包含：新机器首次启动会自动重新生成。` +
        (withKey
          ? "\n⚠️ 备份内含账号库密钥 `accounts.key`，可解密已存密码与中转站密钥：请像保管密码一样保管这个备份，不要转发或上传到公开位置。"
          : ""),
      steps,
    }
  }

  updateTarget(): { channel: string; ref: string } {
    return resolveUpdateTarget()
  }

  /** Dry-run update check: fetch upstream and count new commits; changes nothing locally. */
  checkUpdate(): Promise<OpsResult> {
    return this.#updateChecker.check()
  }

  updateProject(): Promise<OpsResult> {
    return this.#updates.updateProject()
  }

  cancelPendingRelease(): OpsResult {
    return this.#updates.cancelPending()
  }

  rollbackRelease(): OpsResult {
    return this.#updates.rollback()
  }

  #releaseDiagnostics(): Pick<OpsDiagnostics, "release" | "update"> {
    return buildReleaseDiagnostics(this.releaseState(), this.updateTarget())
  }

  /**
   * Cheap payload for the App's release card; avoids the full diagnostics probes.
   */
  releaseOverview(): ReleaseOverview {
    return buildReleaseOverview(
      this.releaseState(),
      this.updateTarget(),
      readStartupSelfCheck(this.#dataDir),
      this.#lastBackupAt() ?? 0,
    )
  }

  async runCheck(): Promise<OpsResult> {
    const npm = this.#which("npm")
    if (!npm) return { ok: false, message: "未找到 npm，无法运行检查。", steps: [] }
    // The checks execute code from the repo (tsc, tests, build scripts), so they get
    // the same credential-free environment as an install
    const result = await this.#runCommand(npm, ["run", "check"], 15 * 60_000, this.#installerEnv())
    return {
      ok: result.code === 0,
      message:
        result.code === 0
          ? "检查通过（类型检查 + 单元测试 + 构建）。"
          : "检查失败，请根据输出修复后重试；Bot 仍在运行旧版本。",
      steps: [this.#step("npm run check", result)],
    }
  }

  async restartBot(): Promise<OpsResult> {
    if (this.#systemd) {
      return {
        ok: false,
        message:
          "当前 Bot 由 systemd 管理，已拒绝使用脚本重启，避免与 systemd 争抢实例锁。\n" +
          "请执行 `sudo systemctl restart telegram-bot`（或你的服务名）；新 release 会在启动时生效，健康检查失败时请手动切回上一版。",
        steps: [],
      }
    }
    const applyScript = join(this.#projectDir, "scripts", "apply-release.sh")
    const restartScript = join(this.#projectDir, "scripts", "restart.sh")
    const script = existsSync(applyScript) ? applyScript : restartScript
    if (!existsSync(script)) return { ok: false, message: "未找到 scripts/restart.sh 或 scripts/apply-release.sh，无法重启。", steps: [] }
    // An update is activated from data/releases/store, so the checkout's dist/index.js
    // may be absent or older than the running release. Accept either a usable current
    // release or, for a plain checkout, the built dist entrypoint.
    if (!this.#releases.currentEntry() && !existsSync(join(this.#projectDir, "dist", "index.js"))) {
      return { ok: false, message: "未找到可启动的 release 或 dist/index.js，请先运行构建（/ops 中的「运行检查」或 /update）。", steps: [] }
    }
    const pid = this.#spawnDetached("bash", [script])
    if (!pid) return { ok: false, message: "重启进程启动失败，请检查脚本权限与 Node 环境。", steps: [] }
    return {
      ok: true,
      message:
        `已触发重启（脚本 PID ${pid}），Bot 将在数秒内重新连接。` +
        (existsSync(applyScript) ? "新版本启动后会做健康检查，失败会自动回滚。" : ""),
      steps: [],
    }
  }

  async opencodeStatus(): Promise<{ reachable: boolean; managed: boolean; onDemand: boolean; pid?: number; url: string }> {
    const reachable = await this.#checkHealth()
    const pid = this.#managedPid()
    return { reachable, managed: pid !== undefined, onDemand: this.#opencodeOnDemand, pid, url: this.#opencodeUrl }
  }

  async startOpencode(): Promise<OpsResult> {
    const status = await this.opencodeStatus()
    if (status.reachable) {
      return {
        ok: true,
        message: `OpenCode 已在运行${status.pid ? `（PID ${status.pid}）` : ""}。`,
        steps: [],
      }
    }
    // The pid file is only reported while that process is really an `opencode serve`, so
    // starting another one here would leave two servers fighting for the port and would
    // overwrite the pid file with the newcomer's.
    if (status.managed && status.pid) {
      return {
        ok: false,
        message:
          `OpenCode 进程已在运行（PID ${status.pid}），但健康检查未通过。\n` +
          `请查看日志：${this.#opencodeLogPath}；需要重新启动时请先在 /ops 中停止 OpenCode。`,
        steps: [],
      }
    }
    const target = this.#loopbackTarget()
    if (!target) {
      return {
        ok: false,
        message: "OPENCODE_URL 指向非本机地址，Bot 无法在远端主机上管理 OpenCode 服务。",
        steps: [],
      }
    }
    const bin = this.#which("opencode")
    if (!bin) {
      return {
        ok: false,
        message: "未找到 opencode 可执行文件。请先在服务器安装 OpenCode CLI（`npm install -g opencode-ai`）后重试。",
        steps: [],
      }
    }

    mkdirSync(this.#dataDir, { recursive: true })
    rotateLogIfNeeded(this.#opencodeLogPath)
    const args = ["serve", "--port", String(target.port), "--hostname", target.host]
    const pid = this.#spawnService(bin, args)
    if (!pid) {
      return {
        ok: false,
        message: `OpenCode 启动失败，请查看日志：${this.#opencodeLogPath}`,
        steps: [],
      }
    }
    this.#writePid(pid)
    this.#log?.info(`started opencode serve (pid ${pid}) on ${target.host}:${target.port}`)

    const deadline = Date.now() + OPENCODE_START_WAIT_MS
    while (Date.now() < deadline) {
      if (await this.#checkHealth()) {
        return {
          ok: true,
          message: `OpenCode 已启动（PID ${pid}，${target.host}:${target.port}）。`,
          steps: [],
        }
      }
      if (!this.#alive(pid)) break
      await this.#sleep(500)
    }
    return {
      ok: false,
      message: `OpenCode 进程已启动（PID ${pid}），但健康检查未通过。请查看日志：${this.#opencodeLogPath}`,
      steps: [],
    }
  }

  async stopOpencode(): Promise<OpsResult> {
    const pid = this.#managedPid()
    const reachable = await this.#checkHealth()
    if (!pid) {
      if (reachable) {
        return {
          ok: false,
          message:
            "OpenCode 正在运行，但不是由 Bot 启动的（未找到 data/opencode.pid），已拒绝停止。\n" +
            "请手动停止后，再用 Bot 启动以接管。",
          steps: [],
        }
      }
      return { ok: true, message: "OpenCode 未在运行。", steps: [] }
    }

    try {
      this.#kill(pid, "SIGTERM")
    } catch {
      this.#removePid()
      return { ok: true, message: `OpenCode（PID ${pid}）已不存在。`, steps: [] }
    }

    const deadline = Date.now() + 5_000
    while (Date.now() < deadline) {
      // Identity check, not mere liveness: a recycled or zombie pid must not be SIGKILLed
      if (!this.#isOpencodeProcess(pid)) break
      await this.#sleep(200)
    }
    if (this.#isOpencodeProcess(pid)) {
      try {
        this.#kill(pid, "SIGKILL")
      } catch {
        // already gone
      }
      await this.#sleep(200)
    }
    this.#removePid()
    this.#log?.info(`stopped opencode serve (pid ${pid})`)
    return { ok: true, message: `已停止 OpenCode（PID ${pid}）。`, steps: [] }
  }

  async restartOpencode(): Promise<OpsResult> {
    const status = await this.opencodeStatus()
    if (status.reachable && !status.managed) {
      return {
        ok: false,
        message:
          "OpenCode 正在运行，但不是由 Bot 启动的（未找到 data/opencode.pid），已拒绝重启。\n" +
          "请手动停止后，再用 Bot 启动以接管。",
        steps: [],
      }
    }
    if (status.managed) {
      const stopped = await this.stopOpencode()
      if (!stopped.ok) return stopped
    }
    return this.startOpencode()
  }

  async installCcSwitch(force = false, version = "latest"): Promise<OpsResult> {
    if (!VERSION_RE.test(version)) {
      return { ok: false, message: "版本号格式无效，只接受 latest 或 v1.2.3。", steps: [] }
    }
    const script = join(this.#projectDir, "scripts", "install-cc-switch.sh")
    if (!existsSync(script)) {
      return { ok: false, message: "未找到 scripts/install-cc-switch.sh。", steps: [] }
    }
    const args = [script, version, ...(force ? ["--force"] : [])]
    // The script downloads and unpacks a binary; it has no use for provider keys.
    const result = await this.#runCommand("bash", args, 5 * 60_000, this.#installerEnv())
    const step = this.#step("install-cc-switch.sh", result)
    if (result.code !== 0) {
      return { ok: false, message: "cc-switch 安装/更新失败，请查看输出。", steps: [step] }
    }
    const info = await this.#ccSwitchInfo()
    return {
      ok: true,
      message: info?.version
        ? `cc-switch 已就绪：${info.version}`
        : "cc-switch 安装命令已完成。发送 /cc 验证是否可用。",
      steps: [step],
    }
  }

  tailLogs(source: "bot" | "opencode" = "bot", lines = 80): OpsLogResult {
    const path = source === "opencode" ? this.#opencodeLogPath : this.#logPath
    const limit = Math.min(400, Math.max(1, Math.floor(lines)))
    if (!existsSync(path)) {
      return { ok: false, missing: true, path, bytes: 0, text: "" }
    }
    const size = this.#fileSize(path)
    const start = Math.max(0, size - LOG_TAIL_BYTES)
    let text = ""
    try {
      const length = size - start
      const buffer = Buffer.alloc(length)
      const fd = openSync(path, "r")
      try {
        // A single readSync may legally return fewer bytes than requested
        let read = 0
        while (read < length) {
          const chunk = readSync(fd, buffer, read, length - read, start + read)
          if (chunk === 0) break
          read += chunk
        }
      } finally {
        closeSync(fd)
      }
      text = buffer.toString("utf8")
      if (start > 0) {
        const newline = text.indexOf("\n")
        if (newline >= 0) text = text.slice(newline + 1)
      }
    } catch (err) {
      return {
        ok: false,
        missing: false,
        path,
        bytes: size,
        text: err instanceof Error ? err.message : String(err),
      }
    }
    const cleaned = stripAnsi(redactSecrets(text)).trim()
    const all = cleaned ? cleaned.split(/\r?\n/) : []
    return { ok: true, missing: false, path, bytes: size, text: all.slice(-limit).join("\n") }
  }

  envList(): OpsEnvList {
    return envListFromFile(this.#envPath)
  }

  envSet(rawKey: string, rawValue: string, managed = false): OpsEnvResult {
    return envSetInFile(this.#envPath, rawKey, rawValue, managed, this.#log)
  }

  envUnset(rawKey: string): OpsEnvResult {
    return envUnsetInFile(this.#envPath, rawKey, this.#log)
  }

  async #gitInfo(): Promise<OpsDiagnostics["git"]> {
    if (!this.#which("git")) return undefined
    const [branch, commit, status] = await Promise.all([
      this.#runCommand("git", ["rev-parse", "--abbrev-ref", "HEAD"], 10_000),
      this.#runCommand("git", ["rev-parse", "--short", "HEAD"], 10_000),
      this.#runCommand("git", ["status", "--porcelain"], 30_000),
    ])
    if (branch.code !== 0 || commit.code !== 0) return undefined
    return {
      branch: firstLine(branch.stdout) || "HEAD",
      commit: firstLine(commit.stdout) || "unknown",
      dirty: Boolean(stripAnsi(status.stdout).trim()),
    }
  }

  async #ccSwitchInfo(): Promise<OpsDiagnostics["ccSwitch"]> {
    const bin = resolveCcSwitchBin(this.#ccSwitchBin, this.#projectDir, process.env)
    if (!bin) return undefined
    const result = await this.#runCommand(bin, ["--version"], 8_000)
    const version = firstLine(result.stdout || result.stderr)
    return { bin, version: version || undefined }
  }

  async #checkHealth(): Promise<boolean> {
    if (!this.#healthFn) return false
    try {
      return await this.#healthFn()
    } catch {
      return false
    }
  }

  #loopbackTarget(): { host: string; port: number } | undefined {
    let url: URL
    try {
      url = new URL(this.#opencodeUrl)
    } catch {
      return undefined
    }
    const hostname = url.hostname.replace(/^\[|\]$/g, "")
    if (!["127.0.0.1", "localhost", "::1"].includes(hostname)) return undefined
    const port = url.port ? Number(url.port) : 4096
    if (!Number.isInteger(port) || port < 1 || port > 65535) return undefined
    return { host: hostname === "localhost" ? "127.0.0.1" : hostname, port }
  }

  #managedPid(): number | undefined {
    let raw: string
    try {
      raw = readFileSync(this.#pidPath, "utf8").trim()
    } catch {
      return undefined
    }
    const pid = Number(raw)
    if (!Number.isInteger(pid) || pid <= 0 || !this.#isOpencodeProcess(pid)) {
      this.#removePid()
      return undefined
    }
    return pid
  }

  #isOpencodeProcess(pid: number): boolean {
    if (!this.#alive(pid)) return false
    const cmdline = processCommandLine(pid)
    return cmdline === undefined || (/\bopencode\b/i.test(cmdline) && /\bserve\b/i.test(cmdline))
  }

  #alive(pid: number): boolean {
    try {
      process.kill(pid, 0)
      return true
    } catch {
      return false
    }
  }

  #writePid(pid: number): void {
    try {
      mkdirSync(this.#dataDir, { recursive: true })
      writeFileSync(this.#pidPath, `${pid}\n`, { mode: 0o600 })
      chmodSync(this.#pidPath, 0o600)
    } catch (err) {
      this.#log?.warn(`failed to write ${this.#pidPath}:`, (err as Error).message)
    }
  }

  #removePid(): void {
    try {
      unlinkSync(this.#pidPath)
    } catch {
      // already gone
    }
  }

  #fileSize(path: string): number {
    try {
      return statSync(path).size
    } catch {
      return 0
    }
  }

  #env(): NodeJS.ProcessEnv {
    return childEnv({ ...process.env, ...this.#proxyEnv?.() })
  }

  /**
   * `npm install` runs lifecycle scripts written by package authors, so it gets the
   * same credential-free environment as `/agents install`; opencode itself keeps its keys.
   */
  #installerEnv(): NodeJS.ProcessEnv {
    return installerChildEnv({ ...process.env, ...this.#proxyEnv?.() })
  }

  #spawnDetached(command: string, args: string[]): number | undefined {
    const env = this.#env()
    if (this.#spawnDetachedOverride) {
      return this.#spawnDetachedOverride(command, args, { cwd: this.#projectDir, env })
    }
    try {
      const child = spawn(command, args, { cwd: this.#projectDir, env, detached: true, stdio: "ignore" })
      child.unref()
      child.on("error", () => {})
      return child.pid
    } catch (err) {
      this.#log?.warn(`failed to spawn ${command}:`, (err as Error).message)
      return undefined
    }
  }

  #spawnService(command: string, args: string[]): number | undefined {
    const env = this.#env()
    if (this.#spawnServiceOverride) {
      return this.#spawnServiceOverride(command, args, {
        cwd: this.#projectDir,
        env,
        logPath: this.#opencodeLogPath,
      })
    }
    let fd: number
    try {
      mkdirSync(this.#dataDir, { recursive: true })
      fd = openSync(this.#opencodeLogPath, "a", 0o600)
    } catch (err) {
      this.#log?.warn(`failed to open ${this.#opencodeLogPath}:`, (err as Error).message)
      return undefined
    }
    try {
      const child = spawn(command, args, {
        cwd: this.#projectDir,
        env,
        detached: true,
        stdio: ["ignore", fd, fd],
      })
      child.unref()
      child.on("error", () => {})
      return child.pid
    } catch (err) {
      this.#log?.warn(`failed to spawn opencode:`, (err as Error).message)
      return undefined
    } finally {
      closeSync(fd)
    }
  }

  #runCommand(
    command: string,
    args: string[],
    timeoutMs = DEFAULT_TIMEOUT_MS,
    env: NodeJS.ProcessEnv = this.#env(),
  ): Promise<OpsCommandResult> {
    return this.#runCommandIn(this.#projectDir, command, args, timeoutMs, env)
  }

  #runCommandIn(
    cwd: string,
    command: string,
    args: string[],
    timeoutMs = DEFAULT_TIMEOUT_MS,
    env: NodeJS.ProcessEnv = this.#env(),
  ): Promise<OpsCommandResult> {
    if (this.#runOverride) return this.#runOverride(command, args, { cwd, env, timeoutMs })
    return new Promise((resolvePromise) => {
      // detached puts npm/bash in its own process group, so a timeout stops the lifecycle
      // scripts and downloads it started instead of leaving them mutating node_modules
      // while a retry runs. Output is capped like everywhere else, not rejected.
      const child = spawn(command, args, {
        cwd,
        env,
        detached: true,
        stdio: ["ignore", "pipe", "pipe"],
      })
      let stdout = ""
      let stderr = ""
      let settled = false
      let timedOut = false
      let drainTimer: NodeJS.Timeout | null = null
      const out = new StringDecoder("utf8")
      const err = new StringDecoder("utf8")
      const finish = (code: number | null, extra?: string): void => {
        if (settled) return
        settled = true
        clearTimeout(timer)
        if (drainTimer) clearTimeout(drainTimer)
        child.stdout?.destroy()
        child.stderr?.destroy()
        stdout = clipTail(stdout + out.end(), MAX_OUTPUT_CHARS)
        stderr = clipTail(stderr + err.end(), MAX_OUTPUT_CHARS)
        const message = extra ? (stderr ? `${stderr}\n${extra}` : extra) : stderr
        resolvePromise({ code, stdout, stderr: message, ...(timedOut ? { timedOut } : {}) })
      }
      const timer = setTimeout(() => {
        timedOut = true
        terminateProcess(child)
      }, timeoutMs)
      timer.unref()

      child.stdout?.on("data", (chunk: Buffer) => {
        stdout = clipTail(stdout + out.write(chunk), MAX_OUTPUT_CHARS)
        armDrain()
      })
      child.stderr?.on("data", (chunk: Buffer) => {
        stderr = clipTail(stderr + err.write(chunk), MAX_OUTPUT_CHARS)
        armDrain()
      })
      // `close` waits for every pipe to reach EOF, and a lifecycle script or npm hook that
      // leaves a detached helper holding the write end open never delivers it — the step
      // would hang with #opsActionRunning set, blocking every later action. Once the
      // process is gone, keep waiting only while output still arrives.
      const armDrain = (): void => {
        if (settled || (child.exitCode === null && child.signalCode === null)) return
        if (drainTimer) clearTimeout(drainTimer)
        drainTimer = setTimeout(() => {
          // Signal while the read ends are still open, so the orphan that holds the pipes
          // is actually stopped; finish() destroys them and would mark them drained
          terminateProcess(child)
          finish(child.exitCode)
        }, EXIT_DRAIN_MS)
        drainTimer.unref()
      }
      child.once("exit", armDrain)
      child.on("error", (error) => finish(null, error.message))
      child.on("close", (code) => finish(code))
    })
  }

  #step(label: string, result: OpsCommandResult): OpsStep {
    return {
      label,
      ok: result.code === 0,
      code: result.code,
      output: this.#output(result),
    }
  }

  #output(result: OpsCommandResult): string {
    const text = stripAnsi(redactSecrets(`${result.stdout}\n${result.stderr}`)).trim()
    return text ? summarizeStepOutput(text) : ""
  }
}
