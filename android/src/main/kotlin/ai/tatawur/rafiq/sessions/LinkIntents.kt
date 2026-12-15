package ai.tatawur.rafiq.sessions

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PersistableBundle

/**
 * Opens [url], a public page you confirmed, in your phone's own browser (ADR 0017). The intent goes to an app in
 * the browser category, so a verified App Link cannot hand the page to some other app. Only when no browser is
 * installed does it fall back to any app that views the link. False when nothing could open it. The caller says
 * so without the URL.
 */
internal fun openInPhoneBrowser(
    context: Context,
    url: String,
): Boolean {
    val view =
        Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .addCategory(Intent.CATEGORY_BROWSABLE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    val browser =
        Intent(
            view,
        ).apply { selector = Intent.makeMainSelectorActivity(Intent.ACTION_MAIN, Intent.CATEGORY_APP_BROWSER) }
    return start(context, browser) || start(context, view)
}

// A link from a session decides what the intent holds, so any refusal to start it is a "could not open".
private fun start(
    context: Context,
    intent: Intent,
): Boolean =
    try {
        context.startActivity(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: IllegalArgumentException) {
        false
    } catch (_: SecurityException) {
        false
    }

/**
 * Puts [url] on the clipboard. A sign-in link carries the flow's state, so it is marked sensitive and the system
 * does not show it in its clipboard preview.
 */
internal fun copyLink(
    context: Context,
    label: String,
    url: String,
    sensitive: Boolean,
) {
    val clip = ClipData.newPlainText(label, url)
    if (sensitive && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    }
    context.getSystemService(ClipboardManager::class.java)?.setPrimaryClip(clip)
}
