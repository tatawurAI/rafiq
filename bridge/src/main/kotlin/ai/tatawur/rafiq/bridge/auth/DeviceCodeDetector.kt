package ai.tatawur.rafiq.bridge.auth

/**
 * A device-code sign-in found in command output: open [url] on any device and enter [code].
 *
 * @property provider who you sign in to, such as `GitHub`, or the page's host name for a provider without a rule.
 */
data class DeviceCodeSighting(
    val provider: String,
    val url: String,
    val code: String,
)

/**
 * Finds a device-code sign-in in the text a command prints, so the bridge can put the URL and code on your phone.
 *
 * It looks for an https URL and a code introduced by the word "code" a few lines from it, or a code carried in
 * the URL's `user_code` parameter. GitHub, Microsoft, Google and AWS pages are recognised by their address. Any
 * other page counts only when the text also tells you to visit or open it.
 *
 * It errs towards finding nothing, because a wrong card on your phone sends you to a page you did not need:
 * - Only https URLs on public host names count, see [SignInPage.parse].
 * - A URL with no code near it, or a code with no URL near it, is nothing.
 * - Lines added or removed in a unified diff are skipped, so a diff that adds a sample code is not a sign-in.
 * - Placeholder codes such as `XXXX-XXXX` or `ABCD-1234` are ignored.
 *
 * ANSI escapes are removed first, and a URL or code that a terminal wrapped onto the next line is put back
 * together.
 */
object DeviceCodeDetector {
    /** The sign-in in [text], a command's output, or null when there is none. */
    fun detect(text: String): DeviceCodeSighting? = scan(terminalLines(text))

    /**
     * The sign-in in a capture of a Claude Code pane while a shell command runs, or null when there is none.
     * Only the lines below the newest shell step, `Bash(...)` or `PowerShell(...)`, are read. Earlier conversation
     * on the screen may quote a sign-in, and it never counts.
     */
    fun detectInPane(capture: String): DeviceCodeSighting? {
        val lines = terminalLines(capture)
        val step = lines.indexOfLast { COMMAND_STEP.containsMatchIn(it) }
        return if (step < 0) null else scan(lines.drop(step + 1))
    }

    private fun scan(lines: List<String>): DeviceCodeSighting? {
        val pages = lines.indices.flatMap { index -> pagesOnLine(lines, index) }
        // A URL that carries the code is the best link: opening it fills the code in.
        return pages.firstNotNullOfOrNull { (index, page) -> withCodeInUrl(lines, index, page) }
            ?: pages.firstNotNullOfOrNull { (index, page) -> withCodeNearby(lines, index, page) }
            ?: githubWithoutUrl(lines)
    }

    private fun withCodeInUrl(
        lines: List<String>,
        index: Int,
        page: SignInPage,
    ): DeviceCodeSighting? {
        val code = page.userCode?.takeIf(::isPlausibleCode)
        val provider = providerFor(page, window(lines, index))
        return if (code != null && provider != null) DeviceCodeSighting(provider, page.text, code) else null
    }

    private fun withCodeNearby(
        lines: List<String>,
        index: Int,
        page: SignInPage,
    ): DeviceCodeSighting? {
        val nearby = window(lines, index)
        val provider = providerFor(page, nearby)
        val code = provider?.let { codesIn(nearby).firstOrNull() }
        return if (provider != null && code != null) DeviceCodeSighting(provider, page.text, code) else null
    }

    /** A known provider's page, or any other page the text tells you to visit, named by its host. */
    private fun providerFor(
        page: SignInPage,
        nearby: String,
    ): String? = page.provider ?: page.host.takeIf { VISIT.containsMatchIn(nearby) }

    /** `gh auth login` without a browser names only `github.com`: "Press Enter to open github.com in your browser". */
    private fun githubWithoutUrl(lines: List<String>): DeviceCodeSighting? =
        lines.withIndex().firstNotNullOfOrNull { (index, line) ->
            val code =
                ONE_TIME_CODE
                    .find(line)
                    ?.groupValues
                    ?.get(1)
                    ?.takeIf(::isPlausibleCode)
            val next = lines.subList(index + 1, minOf(lines.size, index + 1 + GITHUB_HINT_LINES))
            if (code != null && next.any { GITHUB_HOST.containsMatchIn(it) }) {
                DeviceCodeSighting(GITHUB, GITHUB_DEVICE_URL, code)
            } else {
                null
            }
        }

    /** The lines around a URL that its code and instructions may be on. */
    private fun window(
        lines: List<String>,
        index: Int,
    ): String {
        val from = maxOf(0, index - NEARBY_LINES)
        val to = minOf(lines.size, index + NEARBY_LINES + 1)
        return lines.subList(from, to).joinToString("\n")
    }

    private fun codesIn(text: String): List<String> =
        CODE_AFTER_CUE
            .findAll(text)
            .map { it.groupValues[1].replace("\n", "") }
            .filter(::isPlausibleCode)
            .toList()

    /**
     * The sign-in pages on line [index], each with the line it starts on. A URL that runs to the end of its line
     * may continue on the next, where the terminal wrapped it. The two parts are joined when that makes a known
     * provider's page, or when the line fills the terminal's width.
     */
    private fun pagesOnLine(
        lines: List<String>,
        index: Int,
    ): List<Pair<Int, SignInPage>> {
        val line = lines[index]
        val width = lines.maxOf { it.length }
        val wrapped = line.length >= width && width >= MIN_WRAP_WIDTH
        return URL
            .findAll(line)
            .mapNotNull { match ->
                val printed = match.value.trimEnd { it in URL_TRAILING }
                val continuation =
                    lines
                        .getOrNull(index + 1)
                        ?.takeIf { match.range.last == line.lastIndex && match.value == printed }
                        ?.let { URL_CONTINUATION.find(it)?.value?.trimEnd { char -> char in URL_TRAILING } }
                val alone = SignInPage.parse(printed)
                val joined = continuation?.let { SignInPage.parse(printed + it) }
                val chosen =
                    when {
                        joined == null || alone?.provider != null -> alone
                        joined.provider != null || wrapped -> joined
                        else -> alone
                    }
                chosen?.let { index to it }
            }.toList()
    }

    private const val GITHUB_DEVICE_URL = "https://github.com/login/device"

    /** How many lines above and below a URL its code may be. AWS prints the code four lines below. */
    private const val NEARBY_LINES = 6

    /** How many lines after GitHub's one-time code its host name may be. */
    private const val GITHUB_HINT_LINES = 3

    /** Below this width a full line is more likely short output than a terminal's wrap. */
    private const val MIN_WRAP_WIDTH = 40

    private const val URL_TRAILING = ".,;:!?)]}>*"
    private val URL = Regex("""(?i)\bhttps://[^\s<>"'`]+""")
    private val URL_CONTINUATION = Regex("""^[^\s<>"'`]+""")

    // "code" then at most "is", punctuation and two line breaks, then the code itself in capitals and digits.
    // A dash may be split from either half by a line break where the terminal wrapped.
    private val CODE_AFTER_CUE =
        Regex(
            """(?i:\bcode)\b(?:[ \t]+(?i:is))?[ \t:"'`*]*(?:\n[ \t]*){0,2}""" +
                """([A-Z0-9]{3,}(?:\n?-\n?[A-Z0-9]{3,}){0,2})(?![A-Za-z0-9-])""",
        )
    private val ONE_TIME_CODE = Regex("""(?i:one-time code)[ \t:]*([A-Z0-9]{4}-[A-Z0-9]{4})(?![A-Za-z0-9-])""")
    private val GITHUB_HOST = Regex("""(?i)\bgithub\.com\b""")
    private val VISIT = Regex("""(?i)\b(visit|open|go to|navigate to|browser|sign in at|log in at)\b""")
    private val COMMAND_STEP = Regex("""\b(?:Bash|PowerShell)\(""")
}
