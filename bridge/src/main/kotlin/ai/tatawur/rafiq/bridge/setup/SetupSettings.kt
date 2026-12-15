package ai.tatawur.rafiq.bridge.setup

import ai.tatawur.rafiq.bridge.BridgeConfig
import ai.tatawur.rafiq.bridge.preview.PreviewSlot
import java.nio.file.Path

internal const val ADAPTER = "claude-agent-acp"
internal const val ADAPTER_PACKAGE = "@agentclientprotocol/claude-agent-acp"
internal const val DATA_DIR = "RAFIQ_DATA_DIR"
internal const val AGENTS = "RAFIQ_AGENTS"
internal const val ALLOWED_HOSTS = "RAFIQ_ALLOWED_HOSTS"
internal const val DEFAULT_MODES = "RAFIQ_DEFAULT_MODES"
internal const val PREVIEW_SLOTS = "RAFIQ_PREVIEW_SLOTS"
internal const val PREVIEW_HOST = "RAFIQ_PREVIEW_HOST"

/**
 * The preview slots setup offers, as `public:local` pairs: four pages open at once, on HTTPS ports 8443, 10000, 8444
 * and 8445 of your tailnet name. The first two are the slots earlier versions offered, so a rerun keeps them.
 */
internal val DEFAULT_PREVIEW_SLOTS =
    listOf(PreviewSlot(8443, 18443), PreviewSlot(10000, 18444), PreviewSlot(8444, 18445), PreviewSlot(8445, 18446))
private const val CLAUDE_CODE = "claude-code"

/**
 * A setting `setup` offers to write to `bridge.conf`.
 *
 * @property reason one sentence on what the setting does, shown before the question.
 * @property needs another proposed setting this one only makes sense with. When you decline that one, this one is
 *   not asked, so the file never names an agent it does not list.
 * @property defaultYes true when an empty answer means yes, for a setting whose absence is the risky choice.
 * @property alongWith settings written with this one on a yes, with no question of their own, because this one does
 *   not work without them.
 */
internal class ProposedSetting(
    val name: String,
    val value: String,
    val reason: String,
    val needs: String? = null,
    val defaultYes: Boolean = false,
    val alongWith: Map<String, String> = emptyMap(),
) {
    /** Every setting a yes writes: this one first. */
    val writes: Map<String, String> get() = mapOf(name to value) + alongWith
}

/**
 * The settings `setup` offers, given what is already set: a data folder and the Claude Code agent when they are
 * missing, the `default` permission mode for Claude Code when no default mode is set, this machine's `*.ts.net`
 * name when the allowed hosts lack it, and preview slots when there are none and a `*.ts.net` name to serve them on.
 * The slots are those of [DEFAULT_PREVIEW_SLOTS] whose local port [slotPortFree] says is free: four when all four
 * are, fewer when another program holds one, and none when every one is taken. The slots come with
 * `RAFIQ_PREVIEW_HOST` set to that name, unless one is set already, so a second `*.ts.net` name in the allowed hosts
 * cannot leave previews without a host.
 *
 * [fileHosts] is the file's own `RAFIQ_ALLOWED_HOSTS`, which the new name is added to, so hosts you listed by hand
 * stay. The mode matters because `claude-agent-acp` otherwise starts sessions in a mode that edits files without
 * asking.
 */
internal fun proposedSettings(
    environment: Map<String, String>,
    loaded: LoadedSettings,
    agentFound: Boolean,
    dnsName: String?,
    fileHosts: String?,
    slotPortFree: (Int) -> Boolean = { true },
): List<ProposedSetting> {
    fun hosts(raw: String?) =
        raw
            .orEmpty()
            .split(',')
            .map(String::trim)
            .filter(String::isNotEmpty)
    val dataDir = defaultDataDir(environment)
    val proposeAgent = loaded.values[AGENTS].isNullOrBlank() && agentFound
    val listsClaude =
        hosts(loaded.values[AGENTS]).any { it.substringBefore('=').trim() == CLAUDE_CODE }
    val proposeHost =
        dnsName != null && hosts(loaded.values[ALLOWED_HOSTS]).none { it.equals(dnsName, ignoreCase = true) }
    return listOfNotNull(
        ProposedSetting(DATA_DIR, dataDir.toString(), "The bridge keeps its database here.")
            .takeIf { loaded.values[DATA_DIR].isNullOrBlank() && dataDir != null },
        ProposedSetting(AGENTS, "$CLAUDE_CODE=$ADAPTER", "Lets your phone start Claude Code sessions.")
            .takeIf { proposeAgent },
        ProposedSetting(
            DEFAULT_MODES,
            "$CLAUDE_CODE=default",
            "Sessions you start from your phone ask before edits and commands.",
            needs = AGENTS.takeIf { proposeAgent },
            // Without it, phone sessions start in a mode that never asks before edits.
            defaultYes = true,
        ).takeIf { loaded.values[DEFAULT_MODES].isNullOrBlank() && (proposeAgent || listsClaude) },
        dnsName
            ?.takeIf { proposeHost }
            ?.let { name ->
                ProposedSetting(
                    ALLOWED_HOSTS,
                    (hosts(fileHosts) + name).joinToString(","),
                    "Lets your phone reach the bridge as $name.",
                )
            },
        // Previews use the ts.net name in their URLs, so they are offered only along with it.
        dnsName
            ?.takeIf { loaded.values[PREVIEW_SLOTS].isNullOrBlank() }
            ?.let { name ->
                val free = DEFAULT_PREVIEW_SLOTS.filter { slotPortFree(it.localPort) }
                previewSlots(name, free, loaded, needs = ALLOWED_HOSTS.takeIf { proposeHost })
            },
    )
}

/** The slots setting for [slots] on [name], with the preview host unless one is set. Null with no slot. */
private fun previewSlots(
    name: String,
    slots: List<PreviewSlot>,
    loaded: LoadedSettings,
    needs: String?,
): ProposedSetting? {
    if (slots.isEmpty()) return null
    val publicPorts = slots.map { it.publicPort.toString() }
    val listed =
        publicPorts.dropLast(1).joinToString(", ").let { if (it.isEmpty()) "" else "$it and " } + publicPorts.last()
    val ports = if (slots.size == 1) "port" else "ports"
    return ProposedSetting(
        PREVIEW_SLOTS,
        slots.joinToString(",") { "${it.publicPort}:${it.localPort}" },
        "Live previews: your phone can open pages your sessions serve, ${slots.size} at a time, on HTTPS $ports " +
            "$listed of $name. Each needs a tailscale serve command, printed below.",
        needs = needs,
        alongWith = if (loaded.values[PREVIEW_HOST].isNullOrBlank()) mapOf(PREVIEW_HOST to name) else emptyMap(),
    )
}

/**
 * One line per setting the bridge will use, saying where its value came from: the environment, `bridge.conf` or the
 * default. A token and a Tailscale login say where they come from, never what they are.
 */
internal fun originLines(settings: LoadedSettings): List<String> {
    val names = (SHOWN + settings.origins.keys).distinct().sorted()
    val width = names.maxOf(String::length)
    return names.map { name ->
        val origin = settings.origins[name]
        val value =
            when {
                origin == null -> DEFAULTS[name]?.let { "$it (default)" } ?: "not set"
                name in HIDDEN -> "set, value hidden (${origin.label})"
                else -> "${settings.values[name]} (${origin.label})"
            }
        "${name.padEnd(width)}  $value"
    }
}

/** `$XDG_DATA_HOME/rafiq`, or `~/.local/share/rafiq`, as the XDG spec has it. Null with neither set. */
internal fun defaultDataDir(environment: Map<String, String>): Path? {
    fun absolute(name: String) = environment[name]?.takeIf { it.isNotBlank() }?.let(Path::of)?.takeIf { it.isAbsolute }
    val base = absolute("XDG_DATA_HOME") ?: absolute("HOME")?.resolve(".local/share") ?: return null
    return base.resolve("rafiq")
}

private val SHOWN = listOf("RAFIQ_BIND_ADDRESS", "RAFIQ_PORT", DATA_DIR, AGENTS, ALLOWED_HOSTS)
private val DEFAULTS =
    mapOf(
        "RAFIQ_BIND_ADDRESS" to BridgeConfig.DEFAULT_BIND_ADDRESS,
        "RAFIQ_PORT" to BridgeConfig.DEFAULT_PORT.toString(),
    )
private val HIDDEN = setOf("RAFIQ_DEVICE_TOKEN", BridgeConfig.TAILSCALE_LOGIN)
