package ai.tatawur.rafiq.files

/**
 * One step of the breadcrumb trail above a folder listing.
 *
 * @property name the folder's name, or empty for the project folder, which the screen names itself.
 * @property path the folder, relative to the project folder. Empty for the project folder.
 */
data class Crumb(
    val name: String,
    val path: String,
)

/** The trail from the project folder down to [path], the project folder first. */
fun crumbsOf(path: String): List<Crumb> {
    val parts = path.split('/').filter(String::isNotEmpty)
    val crumbs = ArrayList<Crumb>(parts.size + 1)
    crumbs += Crumb("", "")
    parts.forEachIndexed { index, name ->
        crumbs += Crumb(name, parts.subList(0, index + 1).joinToString("/"))
    }
    return crumbs
}
