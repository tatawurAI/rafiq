package ai.tatawur.rafiq.client.web

import java.net.IDN

/**
 * The one spelling of [host] every rule compares, or null when it is not a host at all.
 *
 * - Lower case, with every trailing dot removed: `Box.ts.net.` and `box.ts.net..` are `box.ts.net`.
 * - An internationalised name in its ASCII (punycode) form.
 * - An IPv4 address in any spelling browsers accept (`2130706433`, `0x7f.1`, `127.1`) as a dotted quad.
 * - An IPv6 address compressed, in brackets: `[0::1]` and `[::01]` are `[::1]`, `[::127.0.0.1]` is `[::7f00:1]`.
 */
fun canonicalHost(host: String): String? {
    val lower = host.lowercase()
    val name = lower.trimEnd('.')
    return when {
        lower.startsWith(
            "[",
        ) && lower.endsWith("]") -> parseIpv6(lower.drop(1).dropLast(1))?.let { "[${formatIpv6(it)}]" }

        lower.startsWith("[") || name.isEmpty() -> null

        else -> parseIpv4Number(name)?.let(::formatIpv4) ?: asciiName(name)
    }
}

// A name the IDN rules refuse, unassigned code points included, is not a host the browsers will compare.
private fun asciiName(name: String): String? =
    runCatching { IDN.toASCII(name) }
        .getOrNull()
        ?.lowercase()
        ?.trimEnd('.')
        ?.ifEmpty { null }

/**
 * True for any host that reaches the device it runs on: `localhost` and its subdomains, the whole of
 * `127.0.0.0/8` in any IPv4 spelling, `0.0.0.0`, and the IPv6 loopback and unspecified addresses, plain or
 * IPv4-mapped. Used to block requests that would probe services on your phone.
 */
internal fun isLoopbackHost(host: String): Boolean {
    val name = canonicalHost(host) ?: return false
    val ipv4 = ipv4Of(name)
    return when {
        name == "localhost" || name.endsWith(".localhost") -> true
        ipv4 != null -> ipv4 ushr IPV4_FIRST_OCTET_SHIFT == LOOPBACK_FIRST_OCTET || ipv4 == 0L
        else -> false
    }
}

/**
 * True for a host that is not a public name on the internet: any IP literal, a single-label name, the names
 * of local and private networks (`.local`, `.internal`, `.lan`, `.corp`, `.home`, `.intranet`, `.localdomain`,
 * `.private`, `.box`, anything under `.arpa`), the special-use names that never resolve publicly (`.test`,
 * `.example`, `.invalid`, `.onion`) and tailnets (`.ts.net`, `.beta.tailscale.net`). The browsers do not let a
 * page reach these, so a sign-in page or a preview cannot probe your phone's network or your tailnet.
 *
 * This is a check on the name only, and that is an accepted limit: a public name that resolves to a private
 * address, such as `*.nip.io` or a DNS record you point at your LAN, cannot be caught by string.
 */
internal fun isPrivateNetworkHost(host: String): Boolean {
    val name = canonicalHost(host) ?: return true
    return name.startsWith("[") ||
        // A numeric last label is never a public name. Browsers read it as an IPv4 address or refuse it. The
        // shape alone decides, so a number too large to parse is refused too.
        NUMERIC_LABEL.matches(name.substringAfterLast('.')) ||
        '.' !in name ||
        PRIVATE_SUFFIXES.any { name == it.removePrefix(".") || name.endsWith(it) }
}

private val PRIVATE_SUFFIXES =
    listOf(
        ".local",
        ".internal",
        ".lan",
        ".corp",
        ".home",
        ".intranet",
        ".localdomain",
        ".private",
        ".box",
        // `.home.arpa` and the reverse-lookup names are all under `.arpa`.
        ".arpa",
        ".test",
        ".example",
        ".invalid",
        ".onion",
        ".ts.net",
        ".beta.tailscale.net",
    )

// Decimal, octal or hex digits only: what a browser would read as the last part of an IPv4 address.
private val NUMERIC_LABEL = Regex("[0-9]+|0[xX][0-9a-fA-F]*")

/** The hosts a sign-in callback may name, exactly as ADR 0015 lists them. */
internal val CALLBACK_HOSTS = setOf("localhost", "127.0.0.1", "[::1]")

/**
 * The IPv4 address [canonical] stands for: a dotted quad, or an IPv6 address that maps or embeds one
 * (`::ffff:a.b.c.d`, `::a.b.c.d`). The IPv6 loopback and unspecified addresses read as 127.0.0.1 and 0.0.0.0,
 * so one check covers both families. Null for a name.
 */
@Suppress("MagicNumber", "ReturnCount") // Byte positions in an IPv6 address, one return per form.
private fun ipv4Of(canonical: String): Long? {
    if (!canonical.startsWith("[")) return parseIpv4Number(canonical)
    val bytes = parseIpv6(canonical.removePrefix("[").removeSuffix("]")) ?: return null
    val head = bytes.copyOfRange(0, 10).all { it == 0.toByte() }
    val mapped = head && bytes[10] == 0xff.toByte() && bytes[11] == 0xff.toByte()
    val compatible = head && bytes[10] == 0.toByte() && bytes[11] == 0.toByte()
    val tail = (12 until 16).fold(0L) { acc, i -> (acc shl 8) or (bytes[i].toLong() and 0xff) }
    return when {
        compatible && tail == 1L -> LOOPBACK_IPV4
        mapped || compatible -> tail
        else -> null
    }
}

private const val IPV4_FIRST_OCTET_SHIFT = 24
private const val LOOPBACK_FIRST_OCTET = 127L
private const val LOOPBACK_IPV4 = 0x7f000001L
