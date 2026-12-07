package ai.tatawur.rafiq.bridge.auth

import java.net.URI
import java.net.URISyntaxException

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
 * - Only https URLs on public host names count. Never `localhost`, an IP address, a port other than 443, or a
 *   private name such as `*.local` or a tailnet's `*.ts.net`.
 * - A URL with no code near it, or a code with no URL near it, is nothing.
 * - Lines added or removed in a unified diff are skipped, so a diff that adds a sample code is not a sign-in.
 * - Placeholder codes such as `XXXX-XXXX` or `ABCD-1234` are ignored.
 *
 * ANSI escapes are removed first, and a URL or code that a terminal wrapped onto the next line is put back
 * together.
 */
object DeviceCodeDetector {
    /** The sign-in in [text], a command's output, or null when there is none. */
    fun detect(text: String): DeviceCodeSighting? = scan(cleanLines(text))

    /**
     * The sign-in in a capture of a Claude Code pane while a shell command runs, or null when there is none.
     * Only the lines below the newest shell step, `Bash(...)` or `PowerShell(...)`, are read, so earlier conversation on the screen, which
     * may quote a sign-in, never counts.
     */
    fun detectInPane(capture: String): DeviceCodeSighting? {
        val lines = cleanLines(capture)
        val step = lines.indexOfLast { COMMAND_STEP.containsMatchIn(it) }
        return if (step < 0) null else scan(lines.drop(step + 1))
    }

    private fun scan(lines: List<String>): DeviceCodeSighting? {
        val urls = lines.flatMapIndexed { index, _ -> urlsOnLine(lines, index) }
        // A URL that carries the code is the best link: opening it fills the code in.
        return urls.firstNotNullOfOrNull { (index, url) -> withCodeInUrl(lines, index, url) }
            ?: urls.firstNotNullOfOrNull { (index, url) -> withCodeNearby(lines, index, url) }
            ?: githubWithoutUrl(lines)
    }

    private fun withCodeInUrl(
        lines: List<String>,
        index: Int,
        url: Address,
    ): DeviceCodeSighting? {
        val code = url.userCode?.takeIf(::plausibleCode) ?: return null
        val provider = url.provider ?: url.host.takeIf { tellsYouToVisit(window(lines, index)) } ?: return null
        return DeviceCodeSighting(provider, url.text, code)
    }

    private fun withCodeNearby(
        lines: List<String>,
        index: Int,
        url: Address,
    ): DeviceCodeSighting? {
        val nearby = window(lines, index)
        val provider = url.provider ?: url.host.takeIf { tellsYouToVisit(nearby) } ?: return null
        val code = codesIn(nearby).firstOrNull() ?: return null
        return DeviceCodeSighting(provider, url.text, code)
    }

    /** `gh auth login` without a browser names only `github.com`: "Press Enter to open github.com in your browser". */
    private fun githubWithoutUrl(lines: List<String>): DeviceCodeSighting? {
        for ((index, line) in lines.withIndex()) {
            val code =
                ONE_TIME_CODE
                    .find(line)
                    ?.groupValues
                    ?.get(1)
                    ?.takeIf(::plausibleCode) ?: continue
            val next = lines.subList(index + 1, minOf(lines.size, index + 1 + GITHUB_HINT_LINES))
            if (next.any { GITHUB_HOST.containsMatchIn(it) }) return DeviceCodeSighting(GITHUB, GITHUB_DEVICE_URL, code)
        }
        return null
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

    private fun tellsYouToVisit(text: String): Boolean = VISIT.containsMatchIn(text)

    private fun codesIn(text: String): List<String> =
        CODE_AFTER_CUE
            .findAll(text)
            .map { it.groupValues[1].replace("\n", "") }
            .filter(::plausibleCode)
            .toList()

    private fun plausibleCode(code: String): Boolean {
        val symbols = code.replace("-", "")
        return symbols.length in CODE_LENGTH &&
            symbols.toSet().size > 1 &&
            symbols !in PLACEHOLDER_CODES
    }

    /**
     * The public https URLs on line [index], each with the line it starts on. A URL that runs to the end of a line
     * that fills the terminal's width continues on the next line, so the two parts are joined.
     */
    private fun urlsOnLine(
        lines: List<String>,
        index: Int,
    ): List<Pair<Int, Address>> {
        val line = lines[index]
        val width = lines.maxOf { it.length }
        return URL
            .findAll(line)
            .mapNotNull { match ->
                val printed = match.value.trimEnd(*URL_TRAILING)
                val continuation =
                    lines
                        .getOrNull(index + 1)
                        ?.let { URL_CONTINUATION.find(it)?.value?.trimEnd(*URL_TRAILING) }
                        ?.takeIf { match.range.last == line.lastIndex && match.value == printed }
                val joined = continuation?.let { address(printed + it) }
                val alone = address(printed)
                val chosen =
                    when {
                        joined == null -> alone
                        alone?.provider != null -> alone
                        joined.provider != null -> joined
                        line.length >= width && width >= MIN_WRAP_WIDTH -> joined
                        else -> alone
                    }
                chosen?.let { index to it }
            }.toList()
    }

    private class Address(
        val text: String,
        val host: String,
        val provider: String?,
        val userCode: String?,
    )

    /** The URL as an [Address], or null when it is not a public https page. */
    private fun address(text: String): Address? {
        val uri =
            try {
                URI(text)
            } catch (_: URISyntaxException) {
                return null
            }
        val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
        val public =
            uri.scheme.equals("https", ignoreCase = true) &&
                uri.rawUserInfo == null &&
                (uri.port == -1 || uri.port == HTTPS_PORT) &&
                isPublicHostName(host)
        if (!public) return null
        val userCode =
            uri.rawQuery
                ?.split('&')
                ?.firstOrNull { it.startsWith("user_code=") }
                ?.substringAfter('=')
                ?.uppercase()
        return Address(text, host, providerOf(host, uri.path.orEmpty().trimEnd('/'), uri.rawFragment), userCode)
    }

    /**
     * True for a host name that is reachable on the public internet by name: no IP literal, no single label, and
     * none of the names kept for local or private networks.
     */
    private fun isPublicHostName(host: String): Boolean {
        val labels = host.split('.')
        return labels.size >= 2 &&
            labels.all { HOST_LABEL.matches(it) } &&
            !labels.last().all(Char::isDigit) &&
            PRIVATE_SUFFIXES.none { host == it || host.endsWith(".$it") }
    }

    private fun providerOf(
        host: String,
        path: String,
        fragment: String?,
    ): String? =
        when {
            host in GITHUB_HOSTS && path.startsWith("/login/device") -> GITHUB
            host in MICROSOFT_HOSTS && path.equals("/devicelogin", ignoreCase = true) -> MICROSOFT
            host == "login.microsoft.com" && path == "/device" -> MICROSOFT
            host == "login.microsoftonline.com" && path.endsWith("/deviceauth") -> MICROSOFT
            host in GOOGLE_HOSTS && path == "/device" -> GOOGLE
            AWS_DEVICE_HOST.matches(host) -> AWS
            host.endsWith(".awsapps.com") && fragment.orEmpty().contains("device") -> AWS
            else -> null
        }

    /** Splits [text] into lines as a terminal shows them, without escapes, gutters or diff changes. */
    private fun cleanLines(text: String): List<String> {
        val lines =
            text
                .replace(OSC, "")
                .replace(CSI, "")
                .replace(OTHER_ESCAPE, "")
                .split('\n')
                .map { raw ->
                    // A carriage return redraws the line, so only the text after the last one is on screen.
                    raw
                        .removeSuffix("\r")
                        .substringAfterLast('\r')
                        .replace(GUTTER, "")
                        .replace(RIGHT_BORDER, "")
                }
        if (lines.none { DIFF_HUNK.containsMatchIn(it) }) return lines
        return lines.filterNot { line -> DIFF_LINE_STARTS.any { line.startsWith(it) } }
    }

    private const val GITHUB = "GitHub"
    private const val MICROSOFT = "Microsoft"
    private const val GOOGLE = "Google"
    private const val AWS = "AWS"
    private const val GITHUB_DEVICE_URL = "https://github.com/login/device"
    private const val HTTPS_PORT = 443

    /** How many lines above and below a URL its code may be. AWS prints the code four lines below. */
    private const val NEARBY_LINES = 6

    /** How many lines after GitHub's one-time code its host name may be. */
    private const val GITHUB_HINT_LINES = 3

    /** Below this width a full line is more likely short output than a terminal's wrap. */
    private const val MIN_WRAP_WIDTH = 40

    /** Letters and digits in a code, without dashes. Real codes have 8 or 9. */
    private val CODE_LENGTH = 6..16

    private val GITHUB_HOSTS = setOf("github.com", "www.github.com")
    private val MICROSOFT_HOSTS = setOf("microsoft.com", "www.microsoft.com", "aka.ms")
    private val GOOGLE_HOSTS = setOf("google.com", "www.google.com")
    private val AWS_DEVICE_HOST = Regex("""device\.sso\.[a-z0-9-]+\.amazonaws\.com""")

    private val PLACEHOLDER_CODES = setOf("ABCD1234", "ABCDEFGH", "12345678", "1234ABCD", "ABCDEF", "123456")

    /** Names that only resolve on your own machine or network. */
    private val PRIVATE_SUFFIXES =
        listOf(
            "localhost",
            "local",
            "localdomain",
            "internal",
            "intranet",
            "lan",
            "home",
            "home.arpa",
            "corp",
            "ts.net",
        )

    private val HOST_LABEL = Regex("[a-z0-9]([a-z0-9-]*[a-z0-9])?")

    private val URL = Regex("""(?i)\bhttps://[^\s<>"'`]+""")
    private val URL_CONTINUATION = Regex("""^[^\s<>"'`]+""")
    private val URL_TRAILING = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '}', '>', '*')

    // "code" then at most "is", punctuation and two line breaks, then the code itself in capitals and digits.
    // A dash may be split from either half by a line break where the terminal wrapped.
    private val CODE_AFTER_CUE =
        Regex(
            """(?i:\bcode)\b(?:[ \t]+(?i:is))?[ \t:"'`*]*(?:\n[ \t]*){0,2}""" +
                """([A-Z0-9]{3,}(?:\n?-\n?[A-Z0-9]{3,}){0,2})(?![A-Za-z0-9-])""",
        )
    private val ONE_TIME_CODE = Regex("""(?i:one-time code)[ \t:]*([A-Z0-9]{4}-[A-Z0-9]{4})(?![A-Za-z0-9-])""")
    private val GITHUB_HOST = Regex("""(?i)\bgithub\.com\b""")
    private val VISIT =
        Regex("""(?i)\b(visit|open|go to|navigate to|browser|sign in at|log in at)\b""")
    private val COMMAND_STEP = Regex("""\b(?:Bash|PowerShell)\(""")

    private val CSI = Regex("""\u001B\[[0-?]*[ -/]*[@-~]""")
    private val OSC = Regex("""\u001B\][^\u0007\u001B]*(?:\u0007|\u001B\\)""")
    private val OTHER_ESCAPE = Regex("""\u001B[@-Z\\-_]""")

    // The marks Claude Code and boxed output put at the start of a line: indentation, the result hook and the
    // step dot. They are not part of the text.
    private val GUTTER = Regex("""^[\s\u23BF\u2502\u2503\u23FA\u25CF]+""")
    private val RIGHT_BORDER = Regex("""[\s\u2502\u2503]+$""")
    private val DIFF_HUNK = Regex("""^@@ -\d+(?:,\d+)? \+\d+(?:,\d+)? @@""")
    private val DIFF_LINE_STARTS = listOf("+", "-", "@@", "diff --git", "index ")
}
