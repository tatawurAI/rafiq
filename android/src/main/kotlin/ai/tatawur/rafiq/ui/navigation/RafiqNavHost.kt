package ai.tatawur.rafiq.ui.navigation

import ai.tatawur.rafiq.R
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.SessionRepository
import ai.tatawur.rafiq.files.ProjectFiles
import ai.tatawur.rafiq.files.filesAction
import ai.tatawur.rafiq.files.filesRoutes
import ai.tatawur.rafiq.files.showChangeAction
import ai.tatawur.rafiq.sessions.ApprovalGate
import ai.tatawur.rafiq.sessions.HookSetupRoute
import ai.tatawur.rafiq.sessions.HookSetupViewModel
import ai.tatawur.rafiq.sessions.NewSessionRoute
import ai.tatawur.rafiq.sessions.NewSessionViewModel
import ai.tatawur.rafiq.sessions.SessionListRoute
import ai.tatawur.rafiq.sessions.SessionListViewModel
import ai.tatawur.rafiq.sessions.SessionRoute
import ai.tatawur.rafiq.sessions.SessionViewModel
import ai.tatawur.rafiq.terminal.TerminalAccess
import ai.tatawur.rafiq.ui.fold.CoverReturn
import ai.tatawur.rafiq.ui.fold.OnScreen
import ai.tatawur.rafiq.ui.fold.UnfoldLanding
import ai.tatawur.rafiq.ui.fold.forgets
import ai.tatawur.rafiq.ui.theme.RafiqTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavBackStackEntry
import androidx.navigation.NavHostController
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * The app's screens and how you move between them. Screens get [sessions] through their view
 * models and never build a repository themselves.
 *
 * While no bridge is paired the app shows [pairing], and it returns there whenever the pairing is
 * lost. It also leaves [pairing] on its own once a bridge is paired, so a start screen picked from
 * an early connection value never strands a paired user there. Pairing is its own screen, so it
 * comes in as a slot.
 *
 * @param pairing the pairing screen. It calls `onPaired` once a bridge is paired.
 * @param onPairAgain forgets the refused pairing when you tap "Pair again". The connection then
 *   reads as not paired and the app moves to [pairing].
 * @param terminal offers Terminal on sessions your server serves as a terminal, or null for none.
 * @param settings the settings screen. It calls `onBack` to leave.
 * @param approvals the optional biometric check before answering an approval, or null for none.
 * @param openRequest a session a notification asked to open, or null. [onOpened] says it was opened.
 * @param onSessionShown the session now on screen, or null when none is, so push does not notify twice.
 * @param coverReturn the app came back to the main screen, as after unfolding, and has not acted on it yet.
 *   [onCoverReturnHandled] says it did, with the session the cover memory must forget, if any.
 * @param nowMs the phone's clock in milliseconds since the Unix epoch.
 * @param files a session's project files and changes, or null to offer none.
 * @param bridgeUrl the paired server's URL, which the sign-in and preview browsers block. They open nothing without it.
 */
@Suppress("LongMethod") // One destination per screen; splitting them would hide the graph.
@Composable
fun RafiqNavHost(
    sessions: SessionRepository,
    pairing: @Composable (onPaired: () -> Unit) -> Unit,
    onPairAgain: () -> Unit,
    modifier: Modifier = Modifier,
    terminal: TerminalAccess? = null,
    settings: @Composable (onBack: () -> Unit) -> Unit = {},
    navController: NavHostController = rememberNavController(),
    approvals: ApprovalGate? = null,
    openRequest: StateFlow<String?> = MutableStateFlow(null),
    onOpened: (String) -> Unit = {},
    onSessionShown: (String?) -> Unit = {},
    coverReturn: StateFlow<CoverReturn?> = MutableStateFlow(null),
    onCoverReturnHandled: (CoverReturn, forgetSessionId: String?) -> Unit = { _, _ -> },
    nowMs: () -> Long = System::currentTimeMillis,
    files: ProjectFiles? = null,
    bridgeUrl: () -> String? = { null },
) {
    val connection by sessions.connection.collectAsStateWithLifecycle()
    val start = remember { if (connection == ConnectionState.NotPaired) Routes.PAIRING else Routes.SESSIONS }
    val current by navController.currentBackStackEntryAsState()
    LaunchedEffect(connection, current) {
        val route = current?.destination?.route ?: return@LaunchedEffect
        val target = pairingRedirect(connection, route) ?: return@LaunchedEffect
        navController.navigate(target) {
            popUpTo(navController.graph.id) { inclusive = true }
            launchSingleTop = true
        }
    }

    // Push: open the session a notification names, once paired, and report the session on screen.
    val pendingOpen by openRequest.collectAsStateWithLifecycle()
    LaunchedEffect(pendingOpen, connection) {
        val id = pendingOpen ?: return@LaunchedEffect
        if (connection == ConnectionState.NotPaired) return@LaunchedEffect
        navController.openSession(id)
        onOpened(id)
    }

    // Unfold continuity: open the session the cover screen showed, unless that would cost you something.
    // Unsent text per back stack entry, so two screens of one session never share a flag. An entry's flag goes
    // when the entry is popped and destroyed.
    val drafts = remember { HashMap<String, Boolean>() }
    var landAtLatest by remember { mutableStateOf<String?>(null) }
    UnfoldLandingEffect(coverReturn, current, drafts, openPending = pendingOpen != null, nowMs) { back, landing ->
        when (landing) {
            // A new entry, not launchSingleTop, which would replace the session on top: Back returns to it.
            is UnfoldLanding.Open -> navController.navigate(Routes.session(landing.sessionId))

            is UnfoldLanding.Latest -> landAtLatest = landing.sessionId

            is UnfoldLanding.Stay -> Unit
        }
        onCoverReturnHandled(back, landing.forgets(back))
    }
    LaunchedEffect(current) {
        val entry = current
        onSessionShown(
            entry?.arguments?.getString(Routes.SESSION_ID)?.takeIf {
                entry.destination.route ==
                    Routes.SESSION
            },
        )
    }

    NavHost(navController = navController, startDestination = start, modifier = modifier) {
        composable(Routes.PAIRING) {
            pairing {
                navController.navigate(Routes.SESSIONS) {
                    popUpTo(Routes.PAIRING) { inclusive = true }
                    launchSingleTop = true
                }
            }
        }
        composable(Routes.SESSIONS) {
            val viewModel = viewModel { SessionListViewModel(sessions) }
            SessionListRoute(
                viewModel = viewModel,
                onOpen = { id -> navController.navigate(Routes.session(id)) },
                onNewSession = { navController.navigate(Routes.NEW_SESSION) },
                onPairAgain = onPairAgain,
                onOpenSettings = { navController.navigate(Routes.SETTINGS) },
                approvals = approvals,
            )
        }
        composable(Routes.SETTINGS) {
            settings { navController.popBackStack() }
        }
        composable(Routes.NEW_SESSION) {
            val viewModel = viewModel { NewSessionViewModel(sessions) }
            NewSessionRoute(
                viewModel = viewModel,
                onBack = { navController.popBackStack() },
                onCreated = { id ->
                    navController.navigate(Routes.session(id)) { popUpTo(Routes.NEW_SESSION) { inclusive = true } }
                },
            )
        }
        composable(
            route = Routes.SESSION,
            arguments = listOf(navArgument(Routes.SESSION_ID) { type = NavType.StringType }),
        ) { entry ->
            val sessionId = entry.arguments?.getString(Routes.SESSION_ID) ?: return@composable
            val viewModel = viewModel(key = sessionId) { SessionViewModel(sessions, sessionId) }
            // Read through derivedStateOf, so a streamed delta does not recompose this whole destination.
            val uiState = viewModel.state.collectAsStateWithLifecycle()
            val hasDraft = remember(uiState) { derivedStateOf { uiState.value.draft.isNotBlank() } }.value
            // Remembered: new lambdas each pass would rebuild SessionActions and recompose every timeline item.
            val openFiles = remember(files, sessionId) { navController.filesAction(files, sessionId) }
            val showChange = remember(files, sessionId) { navController.showChangeAction(files, sessionId) }
            SideEffect {
                val first = !drafts.containsKey(entry.id)
                drafts[entry.id] = hasDraft
                if (first) entry.forgetOnDestroy(drafts)
            }
            // A landing this screen did not take, as when it left first, must not fire on a later visit.
            DisposableEffect(entry.id) { onDispose { if (landAtLatest == sessionId) landAtLatest = null } }
            SessionRoute(
                viewModel = viewModel,
                landAtLatest = landAtLatest == sessionId,
                onLandedAtLatest = { landAtLatest = null },
                onBack = { navController.popBackStack() },
                onPairAgain = onPairAgain,
                terminal = terminal,
                approvals = approvals,
                onOpenHooks = { navController.navigate(Routes.hooks(sessionId)) },
                onOpenFiles = openFiles,
                onShowChange = showChange,
                onOpenSignIn = { authId -> navController.openSignIn(sessionId, authId) },
                onOpenPreview = { previewId -> navController.openPreview(sessionId, previewId) },
            )
        }
        composable(
            route = Routes.HOOKS,
            arguments = listOf(navArgument(Routes.SESSION_ID) { type = NavType.StringType }),
        ) { entry ->
            val sessionId = entry.arguments?.getString(Routes.SESSION_ID) ?: return@composable
            val viewModel = viewModel(key = "hooks:$sessionId") { HookSetupViewModel(sessions, sessionId) }
            HookSetupRoute(viewModel = viewModel, onBack = { navController.popBackStack() })
        }
        if (files != null) filesRoutes(files, navController, onPairAgain)
        webBrowsers(sessions, navController, bridgeUrl)
    }
}

// Opens one session as a notification tap does. With launchSingleTop it replaces a session already on top.
private fun NavHostController.openSession(id: String) {
    navigate(Routes.session(id)) { launchSingleTop = true }
}

/**
 * Decides, once per [coverReturn], where the app lands after coming back to the main screen, and hands the
 * decision to [onDecided]. It waits until a screen other than pairing is up. While no server is paired it never
 * decides, and the return is dropped when the app next leaves the main screen.
 */
@Composable
private fun UnfoldLandingEffect(
    coverReturn: StateFlow<CoverReturn?>,
    current: NavBackStackEntry?,
    drafts: Map<String, Boolean>,
    openPending: Boolean,
    nowMs: () -> Long,
    onDecided: (CoverReturn, UnfoldLanding) -> Unit,
) {
    val returned by coverReturn.collectAsStateWithLifecycle()
    LaunchedEffect(returned, current, openPending) {
        // Read now, not from the composed value, which may still hold a return handled a frame ago.
        val back = coverReturn.value ?: return@LaunchedEffect
        val entry = current ?: return@LaunchedEffect
        // Pairing can show for a moment on a cold start, before the redirect, so it waits for the next screen.
        val onScreen = onScreen(entry, drafts) ?: return@LaunchedEffect
        onDecided(back, UnfoldLanding.decide(back, nowMs(), onScreen, openPending))
    }
}

private fun onScreen(
    entry: NavBackStackEntry,
    drafts: Map<String, Boolean>,
): OnScreen? {
    val sessionId = entry.arguments?.getString(Routes.SESSION_ID)
    return when {
        entry.destination.route == Routes.PAIRING -> {
            null
        }

        entry.destination.route == Routes.SESSIONS -> {
            OnScreen.SessionList
        }

        entry.destination.route == Routes.SESSION && sessionId != null -> {
            OnScreen.Session(sessionId, hasDraft = drafts[entry.id] == true)
        }

        else -> {
            OnScreen.Elsewhere
        }
    }
}

// Removes this entry's draft flag once the entry is popped. Added once per entry, when its flag is first set.
private fun NavBackStackEntry.forgetOnDestroy(drafts: MutableMap<String, Boolean>) {
    lifecycle.addObserver(
        LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_DESTROY) drafts.remove(id) },
    )
}
