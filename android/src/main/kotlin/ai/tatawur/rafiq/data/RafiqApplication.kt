package ai.tatawur.rafiq.data

import ai.tatawur.rafiq.BuildConfig
import ai.tatawur.rafiq.web.WebStore
import android.app.Application
import android.webkit.WebView

/** The app's process. It owns the one [AppContainer], built on first use from the main thread. */
class RafiqApplication : Application() {
    /** The app's repositories. Screens read it as `(application as RafiqApplication).container`. */
    val container: AppContainer by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        // chrome://inspect for the phone checklist, which reads Sec-Fetch-Dest and Sec-Fetch-Site there. Off in
        // release builds: a debugger could read the sign-in page and its cookies.
        WebView.setWebContentsDebuggingEnabled(BuildConfig.DEBUG)
        // A sign-in or preview page that was open when the app was killed left its cookies and storage behind.
        WebStore.wipeLeftOver(this)
    }
}
