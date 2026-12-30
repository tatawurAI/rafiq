package ai.tatawur.rafiq.bridge

import ai.tatawur.rafiq.bridge.auth.AuthFlows
import ai.tatawur.rafiq.bridge.auth.CallbackRateLimit
import ai.tatawur.rafiq.bridge.auth.SignInStarts
import ai.tatawur.rafiq.bridge.files.FileScope
import ai.tatawur.rafiq.bridge.files.GitDiffer
import ai.tatawur.rafiq.bridge.files.ProjectFileBrowser
import ai.tatawur.rafiq.bridge.hook.HookChannel
import ai.tatawur.rafiq.bridge.hook.HookSettings
import ai.tatawur.rafiq.bridge.hook.HookSetup
import ai.tatawur.rafiq.bridge.hook.NoopHookSink
import ai.tatawur.rafiq.bridge.net.BridgeSessionRoots
import ai.tatawur.rafiq.bridge.projects.FolderCatalog
import ai.tatawur.rafiq.bridge.push.HttpPushSender
import ai.tatawur.rafiq.bridge.push.PushNotifier
import ai.tatawur.rafiq.bridge.push.PushRegistry
import ai.tatawur.rafiq.bridge.push.StorePushRegistry
import ai.tatawur.rafiq.bridge.server.BridgeSecurity
import ai.tatawur.rafiq.bridge.server.DeviceAdminServer
import ai.tatawur.rafiq.bridge.server.DeviceService
import ai.tatawur.rafiq.bridge.server.InMemoryConnectionRegistry
import ai.tatawur.rafiq.bridge.server.LoggingAuditLog
import ai.tatawur.rafiq.bridge.server.installIdentityCheck
import ai.tatawur.rafiq.bridge.sessions.SessionManager
import ai.tatawur.rafiq.bridge.sessions.isTmuxSessionId
import ai.tatawur.rafiq.bridge.setup.Commands
import ai.tatawur.rafiq.bridge.setup.ConfigFile
import ai.tatawur.rafiq.bridge.setup.LoadedSettings
import ai.tatawur.rafiq.bridge.store.DeviceStore
import ai.tatawur.rafiq.bridge.store.EventLog
import ai.tatawur.rafiq.bridge.tmux.AgentDetector
import ai.tatawur.rafiq.bridge.tmux.TerminalGate
import ai.tatawur.rafiq.bridge.tmux.TerminalService
import ai.tatawur.rafiq.bridge.tmux.TmuxSessionSource
import ai.tatawur.rafiq.bridge.tmux.inheritedRafiqVariables
import ai.tatawur.rafiq.bridge.tmux.reader.ClaudeReader
import ai.tatawur.rafiq.bridge.uploads.ImageUploads
import io.ktor.server.application.log
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.util.Properties
import java.util.concurrent.atomic.AtomicReference
import kotlin.system.exitProcess

/** Starts the bridge with settings from `bridge.conf` and the environment, and serves until the process is stopped. */
@Suppress("LongMethod") // Start-up wiring reads top to bottom, one block per feature, in the order it must run.
fun main(args: Array<String>) {
    // Thumbnails of uploaded images are drawn with Java 2D, which must never open a window or a Dock icon.
    System.setProperty("java.awt.headless", "true")
    // `setup`, `service`, and `pair`, `devices` and `revoke` (which talk to the running bridge) run and exit.
    Commands.run(args.toList(), System.getenv())?.let(::exitProcess)
    // The environment wins over bridge.conf (ADR 0014).
    val config = LoadedSettings.load(System.getenv()).config()
    val version = bridgeVersion()
    warnAboutMissingSettings(config)
    val eventLog = EventLog.open(config.dataDir, Dispatchers.IO.limitedParallelism(1))
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val connections = InMemoryConnectionRegistry()
    val deviceStore = DeviceStore.open(config.dataDir, Dispatchers.IO.limitedParallelism(1))
    // The reader is built later, once Terminal is known. A device paired before that has no approval to join.
    val reader = AtomicReference<ClaudeReader?>(null)
    val devices = DeviceService(deviceStore, connections, onPaired = { id -> reader.get()?.devicePaired(id) })
    // The shared token from RAFIQ_DEVICE_TOKEN stays valid as the device "legacy" until it is revoked.
    config.deviceToken?.let { token -> runBlocking { devices.adoptLegacyToken(token) } }
    val security = BridgeSecurity(config.bindAddress, config.allowedHosts, devices)
    val adminServer =
        config.dataDir?.let { dir ->
            val url = DeviceAdminServer.urlFor(config.bindAddress, config.allowedHosts)
            DeviceAdminServer(DeviceAdminServer.socketPathFor(dir), devices, url, scope).start()
        }
    val terminal = terminalServiceFor(config, eventLog)
    // Hooks feed tmux Chat, so the channel and the installer exist only with tmux on and a data folder for them.
    val hookDir = terminal?.let { config.dataDir }
    val hooks = hookDir?.let { hookSetup(it, deviceStore) }
    // Built before the tmux source starts, so the reader sees the source's first scan.
    // Sign-ins (ADR 0015): one registry for every session, so its rules and limits hold across the bridge.
    // The ports a session's own processes listen on. One instance, so the relay and previews cannot disagree. It
    // runs nothing until one of them asks. Session roots come from the session manager, built below, so it is read
    // late.
    val sessionManager = AtomicReference<SessionManager?>(null)
    val sessionRoots = BridgeSessionRoots({ id -> sessionManager.get()?.agentProcessId(id) }, terminal?.gate)
    val sessionPorts = sessionPortsFor(config, sessionRoots)
    runBlocking { AuthFlows.endLeftovers(eventLog::openSignIns) { id, payload -> eventLog.append(id, payload) } }
    val signIns = signInFlowsFor(config, eventLog, scope, sessionPorts)
    val claude = readerFor(terminal, eventLog, scope, config.dataDir, connections, devices, hooks, signIns)
    reader.set(claude)
    val uploads =
        ImageUploads.start(
            ImageUploads.defaultDir(System.getenv(), Path.of(System.getProperty("user.home"))),
            scope,
        )
    val sessions =
        SessionManager(
            eventLog,
            config.agents.map { adapterFor(it, signIns) },
            scope,
            visibility =
                terminal?.source?.let { source -> { id: String -> source.isVisible(id) } } ?: { !isTmuxSessionId(it) },
            tmuxChat = claude,
            present = terminal?.source?.let { source -> source::present } ?: { it },
            defaultModes = config.defaultModes,
            images = uploads,
        )

    sessionManager.set(sessions)
    // Project picker (#35): recent folders come from the sessions you can see, browsing from RAFIQ_PROJECT_ROOTS.
    val projects = FolderCatalog(config.projectRoots, recentPaths = { sessions.sessions().map { it.projectPath } })
    val fileScope = fileScopeFor(config, System.getenv())
    runBlocking {
        sessions.recoverAfterRestart()
        terminal?.prepare()
    }
    // After recovery, so the events recovery writes about the past are never pushed.
    val push = startPush(config, deviceStore, eventLog, sessions, scope)
    val previews =
        runBlocking {
            startPreviews(
                config = config,
                log =
                    PreviewLog(eventLog::openPreviews, eventLog::sessionsWithOpenPorts) { id, payload ->
                        eventLog.append(id, payload)
                    },
                sessionIds = { sessions.sessions().map { it.id } },
                roots = sessionRoots,
                ports = sessionPorts,
                signIns = signIns,
                deviceActive = { id -> devices.devices().any { it.id == id && it.revokedAtMs == null } },
                connections = connections,
                scope = scope,
            )
        }
    // One budget per device for sign-in callbacks and tapped sign-ins together (ADR 0017).
    val signInLimit = CallbackRateLimit()
    val signInStarts =
        SignInStarts(
            flows = signIns,
            sessionExists = { id -> sessions.sessions().any { it.id == id } },
            append = { id, payload -> eventLog.append(id, payload) },
            limit = signInLimit,
            audit = LoggingAuditLog(),
        )
    // Before the server binds, so the first requests after a restart see the tmux sessions tmux has.
    runBlocking { terminal?.source?.start(scope) }
    terminal?.let { warnAboutInheritedSecrets(it) }
    val hookChannel = hookDir?.let { dir -> HookChannel(dir, claude ?: NoopHookSink, scope).start() }
    try {
        embeddedServer(CIO, host = config.bindAddress, port = config.port) {
            log.info("Rafiq bridge {} starting with {}", version, config)
            bridgeModule(
                version,
                eventLog,
                sessions,
                security,
                config.devPage,
                terminal,
                connections,
                devices,
                hooks,
                projects = projects,
                push = push,
                files = ProjectFileBrowser(fileScope),
                diffs = GitDiffer(fileScope),
                signIns = signInRelayFor(config, signIns, sessionPorts, signInLimit),
                signInStarts = signInStarts,
                previews = previews,
                uploads = uploads,
            )
            // After the token check, so a request with no token still gets 401 first.
            installIdentityCheck(config.tailscaleLogin)
        }.start(wait = true)
    } finally {
        // Before the log closes, so each open preview gets its preview_ended.
        runBlocking { previews?.stop() }
        hookChannel?.close()
        runBlocking { claude?.close() }
        adminServer?.close()
        // Before the stores close, so no push worker or reader touches a closed connection.
        scope.cancel()
        deviceStore.close()
        eventLog.close()
    }
}

/**
 * Push (ADR 0010): the registrations for `/devices/me/push`, and the notifier, started. With `RAFIQ_PUSH=0` there is
 * neither, and the route is left out.
 */
internal fun startPush(
    config: BridgeConfig,
    deviceStore: DeviceStore,
    eventLog: EventLog,
    sessions: SessionManager,
    scope: CoroutineScope,
): PushRegistry? {
    if (!config.push) return null
    val notifier =
        PushNotifier(
            subscribe = eventLog::subscribeAll,
            threadsOf = eventLog::threads,
            store = deviceStore,
            visible = sessions::isVisible,
            transport = HttpPushSender(),
            scope = scope,
        )
    runBlocking { notifier.start() }
    return StorePushRegistry(deviceStore)
}

/**
 * What the file and diff views (#22) may read: only inside `RAFIQ_PROJECT_ROOTS` when it is set, and never the data
 * folder or the folder of `bridge.conf`, which hold the database, credentials and settings.
 *
 * @param environment where `bridge.conf` is found, as [ConfigFile.locate] finds it.
 */
internal fun fileScopeFor(
    config: BridgeConfig,
    environment: Map<String, String>,
    home: Path = Path.of(System.getProperty("user.home")),
): FileScope =
    FileScope(
        home = home,
        projectRoots = config.projectRoots,
        privateFolders = listOfNotNull(config.dataDir, ConfigFile.locate(environment)?.parent),
    )

/** With tmux sessions off none of this exists, so no tmux command runs and no tmux session is listed. */
private fun terminalServiceFor(
    config: BridgeConfig,
    eventLog: EventLog,
): TerminalService? =
    config.terminal.takeIf { it.enabled }?.let { settings ->
        val gate = TerminalGate(settings)
        TerminalService(gate, TmuxSessionSource(gate, eventLog, AgentDetector()))
    }

/** The Claude reader for tmux Chat, asking the device service for paired devices and the installer for hooks. */
@Suppress("LongParameterList") // Start-up pieces the reader needs, each built in main.
private fun readerFor(
    terminal: TerminalService?,
    eventLog: EventLog,
    scope: CoroutineScope,
    dataDir: Path?,
    connections: InMemoryConnectionRegistry,
    devices: DeviceService,
    hooks: HookSetup?,
    signIns: AuthFlows,
): ClaudeReader? =
    claudeReaderFor(
        terminal,
        eventLog,
        scope,
        dataDir,
        connections,
        devices = { devices.devices().filter { it.revokedAtMs == null }.map { it.id } },
        hooksInstalled = hooksInstalledBy(hooks),
        signIns = signIns,
    )

/** The hook installer, or null with a warning when the hook program is not where an installed bridge has it. */
private fun hookSetup(
    dataDir: Path?,
    consents: DeviceStore,
): HookSetup? {
    val program = HookSetup.locateProgram()
    if (program == null || dataDir == null) {
        LoggerFactory
            .getLogger("ai.tatawur.rafiq.bridge")
            .warn(
                "hooks/rafiq-hook.py was not found next to the bridge, or it or its folder can be changed by " +
                    "another user, so hooks cannot be installed from the app.",
            )
        return null
    }
    return HookSetup(HookSettings(program.toString(), dataDir.toAbsolutePath().toString()), consents)
}

/** The device token must not reach the panes. Names only: a value is never printed. */
private fun warnAboutInheritedSecrets(terminal: TerminalService) {
    val names = inheritedRafiqVariables(terminal.gate.server)
    if (names.isNotEmpty()) {
        LoggerFactory.getLogger("ai.tatawur.rafiq.bridge").warn(
            "The tmux server's global environment has {}, so every new pane inherits it. Remove it with " +
                "tmux set-environment -g -u <name>, and do not export it in the shell that starts tmux.",
            names.joinToString(", "),
        )
    }
}

/** The version the build wrote into `version.properties`. */
internal fun bridgeVersion(): String {
    val properties = Properties()
    BridgeConfig::class.java.getResourceAsStream("version.properties")?.use(properties::load)
    return properties.getProperty("version") ?: error("version.properties is missing from the bridge resources.")
}

private fun warnAboutMissingSettings(config: BridgeConfig) {
    val log = LoggerFactory.getLogger("ai.tatawur.rafiq.bridge")
    if (config.dataDir == null) {
        log.warn("RAFIQ_DATA_DIR is not set, so events are lost when the bridge stops, and pairing needs it.")
    }
    if (config.deviceToken == null) {
        log.warn("RAFIQ_DEVICE_TOKEN is not set. Pair a phone with: rafiq-bridge pair --name <device>")
    }
    defaultModeWarnings(config).forEach(log::warn)
}

/**
 * One warning per agent with no `RAFIQ_DEFAULT_MODES` entry. Its sessions start in whatever mode the agent picks,
 * which may never ask before edits.
 */
internal fun defaultModeWarnings(config: BridgeConfig): List<String> =
    config.agents.map(AgentSpec::id).filterNot(config.defaultModes::containsKey).map { agent ->
        "RAFIQ_DEFAULT_MODES has no entry for $agent, so its sessions start in the agent's own default mode, " +
            "which may never ask before edits. See docs/setup.md, Project folders and permission modes."
    }
