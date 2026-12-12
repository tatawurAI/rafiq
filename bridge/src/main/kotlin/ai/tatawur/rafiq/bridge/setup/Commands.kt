package ai.tatawur.rafiq.bridge.setup

import ai.tatawur.rafiq.bridge.DeviceCli
import ai.tatawur.rafiq.bridge.bridgeVersion
import java.io.PrintStream

/**
 * The `rafiq-bridge` subcommands that run and exit instead of starting the bridge: `setup`, `service`, the device
 * commands `pair`, `devices` and `revoke`, and `--help` and `--version`. Only no arguments at all starts the bridge,
 * so a mistyped command never starts a server.
 */
object Commands {
    /**
     * Runs the subcommand [args] names and returns its exit code, or null when [args] is empty and the bridge
     * should start. Device commands get the merged settings, so they find a `RAFIQ_DATA_DIR` from `bridge.conf`.
     */
    fun run(
        args: List<String>,
        environment: Map<String, String>,
        out: PrintStream = System.out,
        err: PrintStream = System.err,
        version: () -> String = ::bridgeVersion,
    ): Int? =
        when (args.firstOrNull()) {
            null -> {
                null
            }

            in VERSION -> {
                out.println("rafiq-bridge ${version()}")
                OK
            }

            in HELP -> {
                out.print(USAGE)
                OK
            }

            in DeviceCli.COMMANDS -> {
                settingsOrNull(environment, err)?.let { DeviceCli.run(args, it.values, out, err) } ?: FAILED
            }

            SetupCli.COMMAND -> {
                if (args.size != 1) {
                    err.println("Usage: rafiq-bridge setup")
                    USAGE_ERROR
                } else {
                    setupCli(environment, out, err).run()
                }
            }

            ServiceInstall.COMMAND -> {
                ServiceInstall.run(args, environment, out, err, ProcessCommandRunner(), ServiceInstall.locateProgram())
            }

            else -> {
                err.println("Unknown command: ${args.first()}")
                err.print(USAGE)
                USAGE_ERROR
            }
        }

    private fun setupCli(
        environment: Map<String, String>,
        out: PrintStream,
        err: PrintStream,
    ): SetupCli {
        val runner = ProcessCommandRunner()
        val program = ServiceInstall.locateProgram()
        val platform = ServiceInstall.platformFor(System.getProperty("os.name"))
        return SetupCli(
            environment = environment,
            console = StreamConsole(System.`in`.bufferedReader(), out),
            programs = ProgramFinder.onPath(environment["PATH"]),
            runner = runner,
            pair = { settings, name -> DeviceCli.run(listOf("pair", "--name", name), settings, out, err) },
            installService =
                if (program != null && platform != null) {
                    { _ -> ServiceInstall.run(listOf("service", "install"), environment, out, err, runner, program) }
                } else {
                    null
                },
        )
    }

    private fun settingsOrNull(
        environment: Map<String, String>,
        err: PrintStream,
    ): LoadedSettings? =
        try {
            LoadedSettings.load(environment)
        } catch (failure: IllegalArgumentException) {
            err.println(failure.message)
            null
        }

    private val VERSION = setOf("--version", "-V", "version")
    private val HELP = setOf("--help", "-h", "help")

    internal val USAGE =
        """
        Usage: rafiq-bridge [command]

        With no command, the bridge starts.

        Commands:
          setup                     Set up this machine and pair your phone.
          pair --name <device>      Pair a phone.
          devices                   List paired phones.
          revoke <id>               Revoke a paired phone.
          service install           Run the bridge in the background, and at login.
          service uninstall         Stop running it in the background.
          --help                    Show this help.
          --version                 Show the version.

        """.trimIndent() + "\n"

    private const val OK = 0
    private const val FAILED = 1
    private const val USAGE_ERROR = 2
}
