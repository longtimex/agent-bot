import { chmodSync, mkdirSync } from "node:fs"
import { resolve } from "node:path"
import { ApiServer, resolveApiToken, resolveEncKey } from "./api.js"
import { AgentCliRegistry, AgentCliService } from "./agentCli.js"
import { pruneInbox } from "./attachments.js"
import { CcSwitchService } from "./ccswitch.js"
import { configureFileClock } from "./clock.js"
import { MagpieService } from "./magpie.js"
import { ConfigError, hasControlClientEvidence, loadConfig, StartupConfigError, type BotConfig } from "./config.js"
import { migrateDataDirectory } from "./dataMigration.js"
import { writeStartupFailure, writeStartupSelfCheck } from "./startupSelfCheck.js"
import { AndroidReleaseService } from "./androidRelease.js"
import { createFeishuConnection, createFeishuRuntime, type FeishuRuntime } from "./feishuRuntime.js"
import { acquireLock } from "./lock.js"
import { createLogger, formatFatalError, pruneRotatedLogs, rotateLogIfNeeded } from "./logger.js"
import { pruneOutbox } from "./media.js"
import { ModelAdmin } from "./modelAdmin.js"
import { Opencode } from "./opencode.js"
import { OpencodeSupervisor, configureOpencodeSupervisor } from "./opencodeSupervisor.js"
import { ProxyService } from "./proxy.js"
import { runtimePaths } from "./runtime.js"
import { canRunSetup, setupFromCli } from "./setup.js"
import { SettingsStore } from "./settings.js"
import { AgentCustomModelStore } from "./agentCustomModels.js"
import { AgentProviderStore } from "./agentProviders.js"
import { resolveDefaultEngine } from "./engineDefault.js"
import { EngineHealthMonitor } from "./engineHealth.js"
import { freezeJobJournals } from "./jobJournal.js"
import { configureFreezeController, FreezeController } from "./freeze.js"
import { configureBrowserCliBridge } from "./browserCliHint.js"
import { flushAllPendingWritesSync } from "./jsonStore.js"
import { configureSecretVault, SecretVault } from "./secretVault.js"
import { SessionStore } from "./store.js"
import { TelegramBridge } from "./telegram.js"
import { appVersion } from "./version.js"
import { workspaceChanges } from "./workspaceChanges.js"

function setupHint(detail: string): string {
  return (
    `${detail}\n\n首次连接控制端：\n` +
    "导引式配置：在终端运行 npm run setup（或 npm run clients），可多选 Telegram、安卓 App、飞书。\n\n" +
    "Telegram：向 @BotFather 发送 /newbot 获取 Token，向 @userinfobot 获取数字用户 ID，填写 TELEGRAM_BOT_TOKEN / TELEGRAM_ALLOW_USERS。\n\n" +
    "安卓 App：设置 API_ENABLED=1，并把 API_BIND 设为手机可达的具体地址，或填写 API_PUBLIC_URL；只监听 0.0.0.0 / :: 无法自动得到配对地址。也可在向导中生成 API_TOKEN 后直接配对。\n\n" +
    "飞书：在开放平台创建企业自建应用，启用机器人能力，填写 FEISHU_APP_ID / FEISHU_APP_SECRET / FEISHU_ALLOW_OPEN_IDS。"
  )
}

const runtimeSecrets = new Set<string>()

function trackSecrets(...values: Array<string | undefined>): void {
  for (const value of values) {
    if (value) runtimeSecrets.add(value)
  }
}

/** Crash output lands in bot.log and is read by whoever tails it, so it must never carry credentials. */
function fatalText(err: unknown): string {
  return formatFatalError(err, runtimeSecrets)
}

function installCrashGuards(): void {
  process.on("unhandledRejection", (reason) => {
    // One stray rejection must not take down other chats' in-flight tasks
    console.error(`unhandled rejection (kept running): ${fatalText(reason)}`)
  })
  process.on("uncaughtException", (err) => {
    console.error(`uncaught exception, exiting: ${fatalText(err)}`)
    process.exit(1)
  })
}

async function loadConfigOrSetup(): Promise<BotConfig> {
  try {
    return loadConfig()
  } catch (err) {
    if (!(err instanceof ConfigError)) throw err
    // Any partial client block (bad Feishu credentials, a loopback-only API, ...) needs its own
    // validation error, not a first-run wizard that could overwrite the operator's choices.
    if (hasControlClientEvidence(process.env)) throw err
    if (!canRunSetup()) throw new ConfigError(setupHint(err.message))

    console.log("检测到尚未配置控制端，进入首次连接向导…\n")
    const result = await setupFromCli()
    if (!result.ok) {
      throw new ConfigError("未完成控制端配置。可重新运行 npm run setup 或 npm run clients。")
    }
    // loadEnvFile does not override values that were already present (sometimes empty) in the
    // process environment, so apply what the wizard wrote before re-reading the config.
    for (const [key, value] of Object.entries(result.updates ?? {})) process.env[key] = value
    console.log("\n✅ 配置已就绪，继续启动 Bot…\n")
    return loadConfig()
  }
}

async function main(): Promise<void> {
  // Seed pre-config env secrets so even a failure inside loadConfigOrSetup cannot leak them.
  trackSecrets(
    process.env.TELEGRAM_BOT_TOKEN,
    process.env.FEISHU_APP_SECRET,
    process.env.FEISHU_CALLBACK_VERIFICATION_TOKEN,
    process.env.FEISHU_CALLBACK_ENCRYPT_KEY,
    process.env.OPENCODE_SERVER_PASSWORD,
    process.env.STT_API_KEY,
    process.env.API_TOKEN,
  )
  installCrashGuards()
  const cfg = await loadConfigOrSetup()
  trackSecrets(
    cfg.telegram.token,
    cfg.feishu?.appSecret,
    cfg.feishu?.callback?.verificationToken,
    cfg.feishu?.callback?.encryptKey,
    cfg.opencode.password,
    cfg.stt?.apiKey,
    cfg.api.token,
  )
  const log = createLogger(cfg.logLevel)
  // Until the bridge exists the configured zone is the live one; it takes over below
  const freeze = new FreezeController(resolve(cfg.dataDir, "freeze.json"), log)
  configureFreezeController(freeze)
  configureFileClock(() => cfg.reminderTimezone)
  mkdirSync(cfg.dataDir, { recursive: true })
  // Reply artifacts and inbound files can carry private chats or configs. The startup
  // directories must not inherit a permissive host umask, and `mode` alone does not
  // tighten an existing directory from an older release.
  mkdirSync(cfg.outboxDir, { recursive: true, mode: 0o700 })
  chmodSync(cfg.outboxDir, 0o700)
  mkdirSync(cfg.inboxDir, { recursive: true, mode: 0o700 })
  chmodSync(cfg.inboxDir, 0o700)

  const migration = migrateDataDirectory(cfg.dataDir, log)
  if (!migration.ok) log.warn(migration.message)
  if (migration.warning) log.warn(migration.warning)

  const releaseLock = acquireLock(resolve(cfg.dataDir, "bot.lock"), log)
  process.once("exit", releaseLock)

  const pruneFiles = (): void => {
    const outbox = pruneOutbox(cfg.outboxDir)
    if (outbox > 0) log.info(`pruned ${outbox} expired file(s) from outbox`)
    const inbox = pruneInbox(cfg.inboxDir)
    if (inbox > 0) log.info(`pruned ${inbox} expired file(s) from inbox`)
  }

  pruneFiles()
  const pruneTimer = setInterval(pruneFiles, 24 * 60 * 60 * 1000).unref()

  // Read before the supervisor so both ends agree on the address a saved setting names
  const settings = new SettingsStore(resolve(cfg.dataDir, "settings.json"), log)

  // A bot that mostly answers on CLI engines should not keep a resident OpenCode server.
  // Stopping it is safe: sessions are persisted on disk, so the next task picks up where
  // the chat left off.
  configureOpencodeSupervisor(
    new OpencodeSupervisor({
      paths: runtimePaths(process.cwd(), process.env),
      // The supervisor launches the server, so it needs the same address the client dials
      env: settings.opencodeUrl
        ? { ...process.env, OPENCODE_URL: settings.opencodeUrl }
        : process.env,
      log,
      onDemand: cfg.opencode.onDemand,
      idleStopMs: cfg.opencode.idleStopMs,
    }),
  )

  // restart.sh passes the redirected log path so long-running instances still rotate
  const logFile = process.env.BOT_LOG_FILE
  if (logFile) {
    const pruned = pruneRotatedLogs(logFile)
    if (pruned > 0) log.info(`pruned ${pruned} old rotated log(s)`)
  }
  const logTimer = logFile
    ? setInterval(() => {
        const rotated = rotateLogIfNeeded(logFile)
        if (rotated) {
          log.info(`rotated log ${logFile} -> ${rotated}`)
          pruneRotatedLogs(logFile)
        }
      }, 60_000).unref()
    : undefined

  const effectiveOpencodeUrl = settings.opencodeUrl ?? cfg.opencode.url
  const runtimeCfg: BotConfig =
    effectiveOpencodeUrl === cfg.opencode.url
      ? cfg
      : { ...cfg, opencode: { ...cfg.opencode, url: effectiveOpencodeUrl } }
  const oc = new Opencode(
    effectiveOpencodeUrl,
    cfg.opencode.username,
    cfg.opencode.password,
  )
  if (await oc.health()) {
    log.info(`opencode server reachable at ${effectiveOpencodeUrl}`)
  } else if (cfg.opencode.onDemand) {
    // Expected in on-demand mode: the first OpenCode task starts it
    log.info(`opencode server not running at ${effectiveOpencodeUrl}; it will start on demand`)
  } else {
    log.warn(`opencode server not reachable at ${effectiveOpencodeUrl}; start it with: npm run serve`)
  }

  const proxies = new ProxyService(resolve(cfg.dataDir, "proxies.json"), log)
  const agentRegistry = new AgentCliRegistry({ path: cfg.agentCli.configPath, log })
  const customModels = new AgentCustomModelStore(
    resolve(cfg.dataDir, "agent-custom-models.json"),
    resolve(cfg.dataDir, "accounts.key"),
    log,
  )
  const agentProviders = new AgentProviderStore(
    resolve(cfg.dataDir, "agent-providers.json"),
    // Shares the account key: the relay credential is encrypted exactly like a password
    resolve(cfg.dataDir, "accounts.key"),
    log,
  )
  // Resolved per call so changing the default in the App takes effect without a restart
  const store = new SessionStore(
    resolve(cfg.dataDir, "sessions.json"),
    log,
    () => resolveDefaultEngine(agentRegistry, settings.defaultEngine, cfg.defaultEngine),
  )
  const agents = new AgentCliService(
    process.cwd(),
    store,
    log,
    cfg.taskTimeoutMs,
    cfg.taskMaxTimeoutMs,
    () => proxies.env(),
    agentRegistry,
    // A model may carry its own endpoint; otherwise the engine-level relay applies
    (engine, model) =>
      agentProviders.envFor(engine, model ? customModels.endpointFor(engine, model) : undefined),
  )
  const allProfiles = agentRegistry.list()
  const detectedAgents = allProfiles.filter((profile) => agentRegistry.binPath(profile))
  const installable = allProfiles.filter((profile) => profile.installSpec && !agentRegistry.binPath(profile))
  log.info(
    `agent CLI detection: ${detectedAgents.length}/${allProfiles.length} installed` +
      (detectedAgents.length > 0 ? ` (${detectedAgents.map((profile) => profile.label).join(", ")})` : ""),
  )
  if (installable.length > 0) {
    log.info(
      `installable from Telegram with /agents install <id>: ${installable.map((profile) => profile.id).join(", ")}`,
    )
  }
  log.info("recommended engine: opencode (multi-model, tools, attachments, scheduling)")
  const ccswitch = new CcSwitchService({
    bin: cfg.ccswitch.bin,
    app: cfg.ccswitch.app,
    projectDir: process.cwd(),
    proxyEnv: () => proxies.env(),
  })
  const magpie = new MagpieService({
    bin: cfg.magpie.bin,
    gatewayUrl: cfg.magpie.gatewayUrl,
    projectDir: process.cwd(),
    proxyEnv: () => proxies.env(),
  })
  if (!magpie.available) {
    log.info("magpie CLI 未安装；/magpie 面板可用但需要先安装 magpie")
  }
  if (!ccswitch.available) {
    log.info("cc-switch CLI 未安装；/cc 面板可用但需要先运行 npm run cc-switch:install")
  }
  const models = new ModelAdmin(
    resolve(cfg.dataDir, "models.json"),
    process.cwd(),
    cfg.opencode.agent ?? "assistant",
    store,
  )

  // 安全输入: secrets the user typed into a card, readable by tasks but never sent to a model
  configureSecretVault(new SecretVault(cfg.dataDir, log))
  workspaceChanges.configure(resolve(cfg.dataDir, "workspace-changes.json"), log)
  const feishuConnection = createFeishuConnection(cfg, log)
  const tgBridge = new TelegramBridge(
    runtimeCfg,
    oc,
    agents,
    store,
    log,
    proxies,
    undefined,
    ccswitch,
    models,
    undefined,
    undefined,
    magpie,
    feishuConnection?.resolver,
    feishuConnection?.client,
  )
  // /timezone and the App switcher change this live; file names follow without a restart
  configureFileClock(() => tgBridge.currentTimezone)

  // ENGINE_HEALTH_ALERTS=0 turns the proactive engine checks off
  const healthMonitor =
    process.env.ENGINE_HEALTH_ALERTS?.trim() === "0"
      ? undefined
      : new EngineHealthMonitor({
          engines: () => [store.defaultEngine(), ...store.explicitEngines()],
          label: (engine) => agentRegistry.label(engine),
          opencodeOnDemand: cfg.opencode.onDemand,
          opencodeHealthy: () => oc.health(),
          cliInstalled: (engine) => {
            const profile = agentRegistry.get(engine)
            return profile ? Boolean(agentRegistry.binPath(profile)) : undefined
          },
          recentOutcomes: (engine) => {
            const history = tgBridge.historyStore
            return history.keys().flatMap((key) => history.list(key, 10).filter((entry) => entry.engine === engine))
          },
          send: async (text) => {
            // The App mailbox and the owner's chat both hear it; either one is enough
            let delivered = false
            if (cfg.api.enabled) {
              tgBridge.noticeStore.push({ kind: "system", text })
              delivered = true
            }
            const owner = tgBridge.ownerChatId
            if (owner !== undefined) {
              await tgBridge.bot.api.sendMessage(owner, text)
              delivered = true
            }
            if (!delivered) throw new Error("没有可推送的聊天，也没有启用 App")
          },
          log,
        })

  let apiServer: ApiServer | undefined
  let apiError: string | undefined
  if (cfg.api.enabled) {
    try {
      const apiToken = resolveApiToken(cfg)
      const encKey = resolveEncKey(cfg)
      trackSecrets(apiToken, encKey?.toString("base64"))
      apiServer = new ApiServer(
        {
          cfg,
          oc,
          agents,
          store,
          log,
          usage: tgBridge.usageStore,
          history: tgBridge.historyStore,
          reminders: tgBridge.sharedReminders,
          schedules: tgBridge.sharedSchedules,
          models,
          timezone: () => tgBridge.currentTimezone,
          setTimezone: (zone) => tgBridge.setTimezone(zone),
          ops: tgBridge.opsService,
          installer: tgBridge.agentInstaller,
          androidRelease: new AndroidReleaseService({ projectDir: process.cwd() }),
          proxies,
          aliases: tgBridge.aliasStore,
          settings,
          opencodeUrlEffective: effectiveOpencodeUrl,
          customModels,
          providers: agentProviders,
          accounts: tgBridge.accountStore,
          notices: tgBridge.noticeStore,
          transcripts: tgBridge.transcriptStore,
          budget: tgBridge.budgetStore,
          approvals: tgBridge.approvalManager,
          webhooks: tgBridge.webhookStore,
          notifyOwner: (text) => tgBridge.notifyOwner(text),
          ccswitch: tgBridge.ccSwitch,
          magpie,
          fetchMedia: (target) => tgBridge.fetchRemoteMedia(target),
          access: {
            list: () => tgBridge.accessState,
            add: (ids) => tgBridge.addAccess(ids),
            remove: (ids) => tgBridge.removeAccess(ids),
          },
          ownerChatId: () => tgBridge.ownerChatId,
          ownerUserId: () => tgBridge.ownerUserId,
          channel: feishuConnection?.resolver,
          version: appVersion(),
          freeze,
        },
        apiToken,
        encKey,
      )
      await apiServer.start()
      configureBrowserCliBridge({
        projectDir: process.cwd(),
        dataDir: cfg.dataDir,
        apiUrl: () => apiServer?.browserAgentEndpoint,
        token: () => apiServer?.browserAgentToken,
      })
    } catch (err) {
      apiServer = undefined
      apiError = (err as Error).message
      log.error(`failed to start the HTTP API: ${apiError} (聊天控制端继续正常运行)`)
    }
  }

  // Feishu is optional and independent. It is created after the API so a fatal
  // long-connection failure can tell whether another control surface remains.
  let feishu: FeishuRuntime | undefined
  let shuttingDown = false
  const shutdown = async (signal: string, code = 0): Promise<void> => {
    if (shuttingDown) return
    shuttingDown = true
    // Before anything is cancelled: the queues on disk must keep what a restart should resume
    freezeJobJournals()
    log.info(`received ${signal}, shutting down`)
    process.exitCode = code
    clearInterval(pruneTimer)
    if (logTimer) clearInterval(logTimer)
    healthMonitor?.dispose()
    tgBridge.approvalManager.rejectAll()
    await feishu?.stop()
    await agents.dispose(1_000).catch(() => {})
    configureBrowserCliBridge(undefined)
    proxies.dispose()
    if (apiServer) await apiServer.stop().catch(() => {})
    await tgBridge.stop().catch(() => {})
    flushAllPendingWritesSync()
    releaseLock()
    setTimeout(() => process.exit(code), 100).unref()
  }

  // A supervisor reads startup-check.json after the process exits. When a
  // control surface aborts startup, overwrite the previous successful record
  // before shutting down so the release health probe cannot accept it.
  const failStartup = async (reason: string): Promise<void> => {
    writeStartupFailure(cfg.dataDir, reason, { version: appVersion(), pid: process.pid })
    await shutdown(reason, 1).catch((fatal: unknown) => {
      console.error(`shutdown failed: ${fatalText(fatal)}`)
      process.exit(1)
    })
  }

  try {
    feishu = createFeishuRuntime(
      { cfg, bridge: tgBridge, log, connection: feishuConnection },
      {
        onFatal: (err) => {
          log.error(`飞书控制端不可用：${err.message}`)
          if (cfg.telegram.token || apiServer) {
            log.error("飞书长连接已停止，但 Telegram 或 HTTP API 仍可使用")
            return
          }
          void shutdown(`Feishu long connection stopped (${err.message})`, 1).catch((fatal: unknown) => {
            console.error(`shutdown failed: ${fatalText(fatal)}`)
            process.exit(1)
          })
        },
      },
    )
  } catch (err) {
    log.error(`Failed to configure Feishu: ${(err as Error).message}`)
  }

  let telegramReconnecting = false
  try {
    const started = await tgBridge.start({
      // A polling loop that stopped for good must not linger: systemd/the restart
      // script only recover when the process actually exits.
      onFatal: (err) => {
        // A Telegram outage is not fatal when Feishu or the App can still
        // drive the same bridge. Exit only when no control surface remains.
        if (feishu || apiServer) {
          log.error(`Telegram polling stopped (${err.message}); other control surfaces remain available`)
          return
        }
        void shutdown(`polling stopped (${err.message})`, 1).catch((fatal: unknown) => {
          console.error(`shutdown failed: ${fatalText(fatal)}`)
          process.exit(1)
        })
      },
    })
    telegramReconnecting = started.reconnecting
  } catch (err) {
    log.error((err as Error).message)
    if (!feishu && !apiServer) {
      await failStartup(`Telegram 启动失败：${(err as Error).message}`)
      return
    }
    log.error("Telegram 启动失败，但飞书/HTTP API 仍可使用")
  }

  feishu?.start()
  if (cfg.feishu && !feishu) {
    // A configured but unusable Feishu client must not silently leave a process
    // supervising nothing when Telegram is absent.
    if (!cfg.telegram.token && !apiServer) {
      log.error("飞书未成功初始化，且没有 Telegram 或 HTTP API 可用，退出以便修复配置")
      await failStartup("飞书未成功初始化，且没有 Telegram 或 HTTP API 可用")
      return
    }
  }
  if (telegramReconnecting && !feishu && !apiServer) {
    // Telegram is down and there is no HTTP API or Feishu to serve: nothing
    // would answer on any channel, so the supervisor's restart is the way back.
    log.error("Telegram 未连接，且飞书与 HTTP API 均不可用，退出以便重启恢复")
    await failStartup("Telegram 未连接，且飞书与 HTTP API 均不可用")
    return
  }

  // A release supervisor reads this after restart. Write it only after the
  // control transports have been started, not immediately after binding the
  // API: a hung Telegram init must not look like a successful release. The
  // release health probe rejects any record older than this launch.
  try {
    const state = tgBridge.opsService.releaseState()
    writeStartupSelfCheck(cfg.dataDir, {
      at: new Date().toISOString(),
      version: appVersion(),
      pid: process.pid,
      ...(state.current?.commit ? { commit: state.current.commit } : {}),
      release: state.current?.id ?? "checkout",
      ...(state.previous ? { previousRelease: state.previous.id } : {}),
      migration: {
        ok: migration.ok,
        ...(migration.fromVersion !== undefined ? { fromVersion: migration.fromVersion } : {}),
        toVersion: migration.toVersion,
        message: migration.message,
        ...(migration.warning ? { warning: migration.warning } : {}),
      },
      api: {
        requested: cfg.api.enabled,
        reachable: Boolean(apiServer),
        ...(apiError ? { error: apiError } : {}),
      },
      engine: store.getEngine("api:app"),
      notes: [
        apiServer ? "HTTP API 已启动" : "HTTP API 未启动（聊天控制端仍可用）",
        cfg.telegram.token ? (telegramReconnecting ? "Telegram 正在后台重连" : "Telegram 已连接") : "未配置 Telegram",
        cfg.feishu ? (feishu ? "飞书长连接已启动" : "飞书长连接未初始化") : "未配置飞书",
        migration.ok ? "数据迁移检查通过" : "数据迁移未完成，详见 migration.message",
      ],
    })
  } catch (err) {
    log.warn(`failed to write startup self-check: ${(err as Error).message}`)
  }

  healthMonitor?.start()

  const onSignal = (signal: string): void => {
    shutdown(signal).catch((err: unknown) => {
      console.error(`shutdown failed: ${fatalText(err)}`)
      process.exit(1)
    })
  }
  process.once("SIGINT", () => onSignal("SIGINT"))
  process.once("SIGTERM", () => onSignal("SIGTERM"))
}

main().catch((err: unknown) => {
  // Startup configuration problems already carry user-facing guidance: no stack
  const message = err instanceof StartupConfigError ? err.message : fatalText(err)
  console.error(message)
  // The supervisor must not interpret an old successful self-check as this release starting.
  writeStartupFailure(process.env.DATA_DIR ?? "./data", message, { version: appVersion() })
  process.exit(1)
})
