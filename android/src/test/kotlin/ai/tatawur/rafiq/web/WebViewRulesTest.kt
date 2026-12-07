package ai.tatawur.rafiq.web

import org.junit.jupiter.api.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * ADR 0015 rules about the app's WebViews that no JVM test can see at runtime, checked in the source instead:
 * no JavaScript interface anywhere, one place that builds a WebView, no cleartext exception, a sign-in page
 * that screenshots cannot capture, a wipe at app start for a browser the system killed, and WebView debugging
 * in debug builds only.
 * Gradle runs unit tests from the module folder, so paths are relative to `android/`.
 */
class WebViewRulesTest {
    private val main = File("src/main")
    private val kotlinSources = main.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    @Test
    fun no_code_in_the_app_adds_a_javascript_interface() {
        val offenders = kotlinSources.filter { "addJavascriptInterface(" in it.readText() }.map { it.name }

        assertEquals(emptyList(), offenders)
    }

    @Test
    fun only_the_locked_factory_builds_a_web_view() {
        val builders = kotlinSources.filter { WEB_VIEW_CONSTRUCTOR.containsMatchIn(it.readText()) }.map { it.name }

        assertEquals(listOf("LockedWebView.kt"), builders)
    }

    @Test
    fun the_app_keeps_no_cleartext_exception() {
        val manifest = File(main, "AndroidManifest.xml").readText()

        assertTrue("android:usesCleartextTraffic=\"false\"" in manifest)
        assertTrue("networkSecurityConfig" !in manifest)
    }

    @Test
    fun the_sign_in_page_is_kept_out_of_screenshots_and_the_store_is_wiped_after_a_kill() {
        val signIn = File(main, "kotlin/ai/tatawur/rafiq/web/SignInBrowser.kt").readText()
        assertTrue("SecureWindow()" in signIn.substringAfter("is SignInState.Browsing ->"))
        val secure = File(main, "kotlin/ai/tatawur/rafiq/ui/components/SecureWindow.kt").readText()
        assertTrue("addFlags(WindowManager.LayoutParams.FLAG_SECURE)" in secure)
        assertTrue("clearFlags(WindowManager.LayoutParams.FLAG_SECURE)" in secure)

        val application = File(main, "kotlin/ai/tatawur/rafiq/data/RafiqApplication.kt").readText()
        assertTrue("WebStore.wipeLeftOver(this)" in application.substringAfter("override fun onCreate()"))
    }

    @Test
    fun web_view_debugging_follows_the_debug_build_and_is_never_forced_on() {
        val calls =
            kotlinSources.flatMap { file ->
                DEBUGGING_CALL.findAll(file.readText()).map { file.name to it.groupValues[1].trim() }.toList()
            }
        assertEquals(listOf("LockedWebView.kt" to "BuildConfig.DEBUG"), calls)
    }

    private companion object {
        // Every call, whatever it is passed: anything but BuildConfig.DEBUG fails the test.
        val DEBUGGING_CALL = Regex("""setWebContentsDebuggingEnabled\(([^)]*)\)""")

        // `WebView(context)`, qualified or not. Not `LockedWebView(`, and not a type in a signature.
        val WEB_VIEW_CONSTRUCTOR = Regex("""(?<![A-Za-z0-9_])WebView\(""")
    }
}
