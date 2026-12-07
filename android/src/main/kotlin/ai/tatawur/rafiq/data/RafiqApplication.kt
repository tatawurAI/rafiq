package ai.tatawur.rafiq.data

import ai.tatawur.rafiq.web.WebStore
import android.app.Application

/** The app's process. It owns the one [AppContainer], built on first use from the main thread. */
class RafiqApplication : Application() {
    /** The app's repositories. Screens read it as `(application as RafiqApplication).container`. */
    val container: AppContainer by lazy { AppContainer(this) }

    override fun onCreate() {
        super.onCreate()
        // A sign-in or preview page that was open when the app was killed left its cookies and storage behind.
        WebStore.wipeLeftOver(this)
    }
}
