package ai.tatawur.rafiq.bridge.files

/**
 * File names that by convention hold secrets: environment files, private keys, key stores and credential files.
 * The file routes list such a file with `withheld` set, never send its contents, and leave it out of a diff's
 * patch. The match is on the name alone, ignoring case, so it costs nothing and cannot be fooled by contents.
 *
 * It is a guard against showing a secret on your phone by accident, not a boundary: the agent in the session can
 * read these files anyway.
 */
internal object SecretNames {
    /** Whole names. Public keys such as `id_ed25519.pub` are not on the list. */
    private val exact =
        setOf(
            ".env",
            ".netrc",
            ".pgpass",
            ".npmrc",
            ".pypirc",
            ".git-credentials",
            ".htpasswd",
            "credentials",
            "credentials.json",
            "id_rsa",
            "id_dsa",
            "id_ecdsa",
            "id_ed25519",
            "keystore.properties",
            "local.properties",
        )

    /** Name starts. `.env.example` is withheld too, so a diff can exclude every `.env.` file with one pattern. */
    private val prefixes = listOf(".env.")

    /** Name ends. */
    private val suffixes = listOf(".pem", ".key", ".p12", ".pfx", ".jks", ".keystore", ".kdbx")

    /** True when a file called [name], the last part of a path, is withheld. */
    fun isWithheld(name: String): Boolean {
        val lower = name.lowercase()
        return lower in exact || prefixes.any(lower::startsWith) || suffixes.any(lower::endsWith)
    }

    /**
     * git pathspecs that exclude every withheld name in any folder, for `git diff -- . <these>`. They use the same
     * lists as [isWithheld], so the patch and the `withheld` flags agree.
     */
    fun gitExcludes(): List<String> =
        exact.map { ":(exclude,glob,icase)**/$it" } +
            prefixes.map { ":(exclude,glob,icase)**/$it*" } +
            suffixes.map { ":(exclude,glob,icase)**/*$it" }
}
