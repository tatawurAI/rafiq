package ai.tatawur.rafiq.bridge.server

import ai.tatawur.rafiq.bridge.BridgeFixture
import ai.tatawur.rafiq.bridge.TEST_TOKEN
import ai.tatawur.rafiq.bridge.bridgeModule
import ai.tatawur.rafiq.bridge.files.FileScope
import ai.tatawur.rafiq.bridge.files.GitDiffer
import ai.tatawur.rafiq.bridge.files.ProjectFileBrowser
import ai.tatawur.rafiq.bridge.testSecurity
import ai.tatawur.rafiq.protocol.AgentState
import ai.tatawur.rafiq.protocol.AgentThread
import ai.tatawur.rafiq.protocol.Session
import ai.tatawur.rafiq.protocol.ThreadKind
import ai.tatawur.rafiq.protocol.api.ApiError
import ai.tatawur.rafiq.protocol.protocolJson
import io.ktor.client.HttpClient
import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.server.testing.ApplicationTestBuilder
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals

/** The id of the session [startFileBridge] serves, whose project folder is the one passed in. */
const val FILES_SESSION = "ses_files"

/**
 * A bridge in the test host with one session in [project], and a client that sends the device token. [home] stands
 * in for your home folder, so a test can start a session there, and is the one project root: the test's temporary
 * folder is under a system folder on some systems, which the bridge refuses when no roots are set.
 */
fun ApplicationTestBuilder.startFileBridge(
    data: Path,
    project: Path,
    home: Path,
    opened: MutableList<BridgeFixture>,
    scope: FileScope = FileScope(home, projectRoots = listOf(home)),
    differ: GitDiffer = GitDiffer(scope),
    browser: ProjectFileBrowser = ProjectFileBrowser(scope),
): HttpClient {
    val fixture = BridgeFixture(data, visibility = { true }).also(opened::add)
    runBlocking {
        fixture.log.createSession(
            Session(FILES_SESSION, "fake", project.toString(), "weather-app", AgentState.DONE, 1, 1),
            "ref",
            AgentThread("main", FILES_SESSION, null, ThreadKind.MAIN, "weather-app", AgentState.DONE),
        )
    }
    application {
        bridgeModule(
            "test",
            fixture.log,
            fixture.sessions,
            testSecurity(),
            files = browser,
            diffs = differ,
        )
    }
    return createClient { defaultRequest { header(HttpHeaders.Authorization, "Bearer $TEST_TOKEN") } }
}

suspend fun HttpResponse.errorCode(): String =
    protocolJson.decodeFromString(ApiError.serializer(), bodyAsText()).error.code

/**
 * Runs git in [dir] for test setup, away from your own git config, so a global setting such as commit signing
 * cannot change what the test builds.
 */
fun git(
    dir: Path,
    vararg args: String,
) {
    val process =
        ProcessBuilder(listOf("git", "-c", "user.name=Test", "-c", "user.email=test@example.com") + args)
            .directory(dir.toFile())
            .redirectErrorStream(true)
            .also {
                it.environment()["GIT_CONFIG_GLOBAL"] = "/dev/null"
                it.environment()["GIT_CONFIG_NOSYSTEM"] = "1"
            }.start()
    val output = process.inputStream.readBytes().toString(Charsets.UTF_8)
    check(process.waitFor(GIT_SETUP_SECONDS, TimeUnit.SECONDS)) { "git ${args.toList()} hung" }
    assertEquals(0, process.exitValue(), "git ${args.toList()}: $output")
}

/** Writes [text] to [name] under [dir], making folders on the way. */
fun write(
    dir: Path,
    name: String,
    text: String,
): Path = dir.resolve(name).also { Files.createDirectories(it.parent) }.also { Files.writeString(it, text) }

private const val GIT_SETUP_SECONDS = 30L
