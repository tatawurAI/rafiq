package ai.tatawur.rafiq.bridge.setup

import ai.tatawur.rafiq.bridge.BridgeConfig
import ai.tatawur.rafiq.bridge.preview.PreviewSlot
import ai.tatawur.rafiq.bridge.server.DeviceAdminServer
import java.io.IOException
import java.io.PrintStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path

/**
 * `rafiq-bridge setup`: the first-run command (ADR 0014). It finds your server's `*.ts.net` name, checks that Claude
 * Code and its ACP adapter are installed, writes `bridge.conf`, offers to publish the bridge with `tailscale serve`
 * and to install it as a service, prints where every setting came from, and ends with a pairing QR code.
 *
 * It asks before every change and before running anything that changes your system. The only programs it runs
 * without asking are read-only: `tailscale status --json` and the lookups on your `PATH`. It never signs you in to
 * anything and never writes a device token: each phone gets its own token when it pairs.
 *
 * @param environment the environment the command runs in.
 * @param programs finds `tailscale`, `claude` and `claude-agent-acp` on your `PATH`.
 * @param runner runs `tailscale`. Tests pass a fake that only records the command.
 * @param pair pairs a phone through the running bridge and prints the code and QR, given the merged settings and a
 *   device name. Returns the exit code.
 * @param installService installs and starts the bridge as a service, or null where that is not possible.
 * @param bridgeRunning true when the bridge's admin socket exists in the given data folder.
 * @param pause waits a moment between checks for a bridge that is still starting.
 * @param portFree true when a local port can be bound on `127.0.0.1` now, so a preview slot on it would work.
 */
@Suppress("LongParameterList") // Each part of the outside world is passed in, so tests replace every one.
class SetupCli(
    private val environment: Map<String, String>,
    private val console: SetupConsole,
    private val programs: ProgramFinder,
    private val runner: CommandRunner,
    private val pair: (settings: Map<String, String>, name: String) -> Int,
    private val installService: ((settings: Map<String, String>) -> Int)?,
    private val bridgeRunning: (dataDir: Path) -> Boolean = { Files.exists(DeviceAdminServer.socketPathFor(it)) },
    private val pause: () -> Unit = { Thread.sleep(WAIT_STEP_MS) },
    private val portFree: (Int) -> Boolean = ::loopbackPortFree,
) {
    private val out = console.out

    /** Runs the whole setup. Returns 0 when it got to the end, 1 when something stopped it. */
    fun run(): Int =
        try {
            runSteps()
        } catch (stop: Stop) {
            out.println(stop.message)
            FAILED
        }

    private fun runSteps(): Int {
        out.println("Rafiq bridge setup. Nothing on your server changes unless you answer yes.")
        val file =
            ConfigFile.locate(environment)
                ?: throw Stop("Neither HOME nor XDG_CONFIG_HOME is set, so there is no place for bridge.conf.")
        out.println("Settings file: $file")
        makeUsable(file)
        val fileText = if (Files.exists(file)) Files.readString(file) else ""
        val loaded = load()

        out.println()
        val agentFound = checkAgent()
        out.println()
        val tailscale = checkTailscale()
        out.println()
        val fileHosts = runCatching { ConfigFile.read(file)[ALLOWED_HOSTS] }.getOrNull()
        val changes =
            askForChanges(
                proposedSettings(environment, loaded, agentFound, tailscale?.dnsName, fileHosts, portFree),
                loaded,
            )
        if (changes.isNotEmpty()) writeChecked(environment, file, fileText, changes, out)
        val settings = load()
        if (tailscale?.running == true) offerTailscaleServe(settings)
        previewServeLines(settings).forEach(out::println)
        out.println()
        out.println("Where each setting comes from")
        originLines(settings).forEach { out.println("  $it") }
        runCatching { settings.config() }.exceptionOrNull()?.let { problem ->
            throw Stop("\nThe bridge would not start with these settings: ${problem.message}")
        }
        out.println()
        return pairPhone(settings, restartNeeded = changes.isNotEmpty())
    }

    /** An existing file must be private before setup reads or changes it. Offers the fix, and stops without it. */
    private fun makeUsable(file: Path) {
        if (!Files.exists(file) || !ConfigFile.isOpenToOthers(file)) return
        out.println(runCatching { ConfigFile.checkPrivate(file) }.exceptionOrNull()?.message)
        if (!console.confirm("Make $file private, readable and writable by you only (chmod 600)?")) {
            throw Stop("The bridge will not read the file until it is private.")
        }
        ConfigFile.makePrivate(file)
        // chmod cannot fix a file that belongs to someone else or a folder others can write to.
        runCatching { ConfigFile.checkPrivate(file) }.exceptionOrNull()?.let { throw Stop(it.message.orEmpty()) }
    }

    private fun load(): LoadedSettings =
        try {
            LoadedSettings.load(environment)
        } catch (failure: IllegalArgumentException) {
            throw Stop(failure.message.orEmpty(), failure)
        }

    /** Checks for Claude Code and its ACP adapter. Returns true when the adapter is on `PATH`. */
    private fun checkAgent(): Boolean {
        out.println("Claude Code")
        val claude = programs.find("claude")
        val adapter = programs.find(ADAPTER)
        out.println(
            claude?.let { "  Found claude at $it. Make sure it is signed in: run claude once and follow its prompts." }
                ?: CLAUDE_MISSING,
        )
        out.println(
            adapter?.let { "  Found $ADAPTER at $it." }
                ?: "  $ADAPTER is not on your PATH. Install it with: npm install -g $ADAPTER_PACKAGE",
        )
        return adapter != null
    }

    /** Reads this machine's Tailscale state, or returns null when Tailscale is not installed. */
    private fun checkTailscale(): TailscaleStatus? {
        out.println("Tailscale")
        val status =
            programs.find("tailscale")?.let {
                TailscaleStatus.parse(runner.run(listOf("tailscale", "status", "--json")).output)
            }
        out.println(
            when {
                status == null -> TAILSCALE_MISSING
                !status.running -> "  Tailscale is not connected. Run: tailscale up"
                status.dnsName == null -> "  This machine has no ts.net name. Turn on MagicDNS in Tailscale."
                else -> "  This machine is ${status.dnsName}."
            },
        )
        return status
    }

    /** Asks about each of [proposals] and returns the ones you said yes to. */
    private fun askForChanges(
        proposals: List<ProposedSetting>,
        loaded: LoadedSettings,
    ): Map<String, String> {
        if (proposals.isEmpty()) {
            out.println("bridge.conf already has everything setup would add.")
            return emptyMap()
        }
        out.println("Settings for bridge.conf")
        val accepted = mutableSetOf<String>()
        return proposals
            .filter { proposal ->
                if (proposal.needs != null && proposal.needs !in accepted) return@filter false
                out.println("  ${proposal.reason}")
                if (loaded.origins[proposal.name] == SettingOrigin.ENVIRONMENT) {
                    out.println("  Your environment sets ${proposal.name}, which wins over the file while it is set.")
                }
                val what = proposal.writes.entries.joinToString(" and ") { (name, value) -> "$name=$value" }
                console
                    .confirm("  Write $what to bridge.conf?", proposal.defaultYes)
                    .also { yes ->
                        if (yes) accepted += proposal.name
                    }
            }.fold(emptyMap()) { all, proposal -> all + proposal.writes }
    }

    private fun offerTailscaleServe(settings: LoadedSettings) {
        val port = settings.values["RAFIQ_PORT"]?.trim()?.toIntOrNull() ?: BridgeConfig.DEFAULT_PORT
        val command = listOf("tailscale", "serve", "--bg", port.toString())
        out.println()
        out.println("Publish the bridge to your tailnet over HTTPS with:")
        out.println("  ${command.joinToString(" ")}")
        if (!console.confirm("Run it now?")) {
            out.println("Run it yourself when you are ready. It stays in place across restarts.")
            return
        }
        val result = runner.run(command)
        if (result.ok) {
            out.println("tailscale serve is on.")
        } else {
            out.println("tailscale serve failed: ${result.output.trim()}")
            out.println("On Linux, run it with sudo, or allow your user once with:")
            out.println("  sudo tailscale set --operator=\$USER")
        }
    }

    /** Ends setup with a pairing code and QR, starting the bridge as a service first if you agree. */
    private fun pairPhone(
        settings: LoadedSettings,
        restartNeeded: Boolean,
    ): Int {
        val dataDir =
            settings.values[DATA_DIR]?.takeIf { it.isNotBlank() }?.let(Path::of)
                ?: throw Stop("Pairing needs $DATA_DIR. Run setup again and let it set one.")
        val alreadyRunning = bridgeRunning(dataDir)
        if (alreadyRunning && restartNeeded) {
            out.println("The bridge is already running. Restart it so it reads the new settings, then pair.")
        }
        val running = alreadyRunning || startAsService(settings, dataDir)
        if (!running) {
            out.println("Start the bridge with rafiq-bridge, then pair your phone with:")
            out.println("  rafiq-bridge pair --name <phone>")
        }
        return if (running) {
            val name = console.ask("Name for your phone, as rafiq-bridge devices will list it:", DEFAULT_DEVICE_NAME)
            pair(settings.values, name)
        } else {
            0
        }
    }

    /** Offers to install the service, and on a yes installs it and waits for the bridge to answer. */
    private fun startAsService(
        settings: LoadedSettings,
        dataDir: Path,
    ): Boolean {
        val installed =
            installService != null &&
                console.confirm("Install the bridge as a service that starts when you log in, and start it now?") &&
                installService.invoke(settings.values) == 0
        // A new service takes a moment to open its admin socket.
        val started =
            installed &&
                (1..WAIT_STEPS).any { attempt ->
                    if (attempt > 1) pause()
                    bridgeRunning(dataDir)
                }
        if (installed && !started) out.println("The bridge did not start within a few seconds. Check its log.")
        return started
    }

    companion object {
        /** The first argument that means "run setup". */
        const val COMMAND = "setup"

        private const val FAILED = 1
        private const val CLAUDE_MISSING =
            "  claude is not on your PATH. Install Claude Code and sign in, then run setup again: " +
                "https://docs.claude.com/en/docs/claude-code/setup"
        private const val TAILSCALE_MISSING =
            "  tailscale is not on your PATH. Install Tailscale, sign in, and run setup again: " +
                "https://tailscale.com/download\n" +
                "  Without it setup cannot fill in RAFIQ_ALLOWED_HOSTS, and without that rafiq-bridge pair prints no " +
                "QR code."
        private const val DEFAULT_DEVICE_NAME = "phone"
        private const val WAIT_STEPS = 20
        private const val WAIT_STEP_MS = 500L
    }
}

/** Ends a setup run with [message], which says what to do. */
private class Stop(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

/**
 * Writes [changes] into [file], whose text is [fileText]. The settings the bridge would read, with [environment]
 * laid over the new file, are checked first, so setup never leaves a file the bridge would refuse to start with:
 * then nothing is written and setup stops, saying why.
 */
private fun writeChecked(
    environment: Map<String, String>,
    file: Path,
    fileText: String,
    changes: Map<String, String>,
    out: PrintStream,
) {
    val newText = ConfigFile.update(fileText, changes)
    val would = LoadedSettings.of(environment, ConfigFile.parse(newText, file), file)
    runCatching { would.config() }.exceptionOrNull()?.let { problem ->
        throw Stop("\nThe bridge would not start with these settings, so $file is unchanged: ${problem.message}")
    }
    ConfigFile.write(file, newText)
    out.println("Wrote $file. Only you can read it.")
}

/**
 * The `tailscale serve` command of each preview slot, to print, or nothing without slots. Setup does not run them:
 * each publishes a port you chose, and the bridge itself never runs `tailscale` (ADR 0015).
 */
internal fun previewServeLines(settings: LoadedSettings): List<String> {
    val slots = runCatching { settings.config().previews.slots }.getOrNull().orEmpty()
    if (slots.isEmpty()) return emptyList()
    return listOf("", "Publish each preview slot to your tailnet over HTTPS, once, with:") +
        slots.map { "  ${previewServeCommand(it).joinToString(" ")}" } +
        "They stay in place across restarts. Until they run, previews open to an error page."
}

/** The `tailscale serve` command that publishes [slot]: its public HTTPS port in front of its loopback port. */
internal fun previewServeCommand(slot: PreviewSlot): List<String> =
    listOf("tailscale", "serve", "--bg", "--https=${slot.publicPort}", "http://127.0.0.1:${slot.localPort}")

/** True when [port] can be bound on `127.0.0.1` right now. Binding sends nothing to whoever else may hold it. */
internal fun loopbackPortFree(port: Int): Boolean =
    try {
        ServerSocket().use { it.bind(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port)) }
        true
    } catch (_: IOException) {
        false
    }
