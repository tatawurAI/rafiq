package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.protocol.FileChangeKind
import ai.tatawur.rafiq.protocol.api.AuthErrorCodes
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

/** Screens branch on the kind of [CommandResult], so each bridge answer must map to the right one. */
class BridgeApiTest {
    @Test
    fun each_bridge_answer_maps_to_the_result_kind_the_screens_branch_on() =
        runTest {
            val cases =
                listOf(
                    answer(401, error("unauthorized")) to CommandResult.Unauthorized,
                    answer(409, error("approval_gone")) to CommandResult.Gone,
                    answer(409, error("turn_in_progress")) to CommandResult.Busy,
                    answer(409, error("something_new")) to CommandResult.Failed("something_new", "Not now."),
                    answer(404, error("not_found")) to CommandResult.NotFound,
                    HttpTransport { HttpResponse(429, error("too_many_requests"), retryAfterSeconds = 3) } to
                        CommandResult.RateLimited(retryAfterMs = 3_000),
                    answer(500, "not json") to CommandResult.Failed("http_500", "The bridge answered with HTTP 500."),
                    HttpTransport { throw IOException("Network is unreachable") } to CommandResult.Offline,
                )
            for ((transport, expected) in cases) {
                val api = BridgeApi(transport) { BridgeCredentials("https://bridge.example.ts.net", "test-token") }
                assertEquals(expected, api.approve("apr_1", "allow_once"), "approve")
                assertEquals(expected, api.prompt("ses_weather_app", "Run the tests."), "prompt")
            }
        }

    @Test
    fun an_approval_refused_with_401_moves_the_connection_to_unauthorized() =
        runTest {
            val repository =
                SyncingSessionRepository(
                    http = answer(401, error("unauthorized")),
                    source = { _, _ -> throw IOException("This test opens no sockets.") },
                    store = InMemoryEventStore(),
                    conditions = FakeConditions(),
                    credentials = pairedWith(),
                    scope = backgroundScope,
                    nowMs = { testScheduler.currentTime },
                    random = Random(seed = 1),
                )

            repository.approve("apr_1", "allow_once")
            testScheduler.runCurrent()

            assertEquals(ConnectionState.Unauthorized, repository.connection.value)
        }

    @Test
    fun a_refusal_noted_from_a_call_made_elsewhere_shows_in_the_connection() =
        runTest {
            // File reads go through their own BridgeApi and report back with noteResult.
            val repository =
                SyncingSessionRepository(
                    http = { throw IOException("This test sends nothing.") },
                    source = { _, _ -> throw IOException("This test opens no sockets.") },
                    store = InMemoryEventStore(),
                    conditions = FakeConditions(),
                    credentials = pairedWith(),
                    scope = backgroundScope,
                    nowMs = { testScheduler.currentTime },
                    random = Random(seed = 1),
                )

            repository.noteResult(CommandResult.Failed(AuthErrorCodes.IDENTITY_MISMATCH, "x"))
            testScheduler.runCurrent()
            assertEquals(ConnectionState.IdentityRefused, repository.connection.value)

            repository.noteResult(CommandResult.Unauthorized)
            testScheduler.runCurrent()
            assertEquals(ConnectionState.Unauthorized, repository.connection.value)
        }

    @Test
    fun the_wave_two_routes_send_what_the_bridge_reads() =
        runTest {
            val requests = mutableListOf<HttpRequest>()
            val api =
                BridgeApi({ request -> HttpResponse(200, "{}").also { requests += request } }) {
                    BridgeCredentials("https://bridge.example.ts.net", "test-token")
                }

            api.prompt("tmux-weather-app", "!ls", clientId = "c-1")
            api.removeHooks("tmux-weather-app", "h1")
            api.terminalHistory("tmux-weather-app", window = 2, lines = 5000)

            assertEquals("""{"text":"!ls","client_id":"c-1"}""", requests[0].jsonBody)
            assertEquals(HttpMethod.DELETE, requests[1].method)
            assertEquals("""{"preview_hash":"h1","add_git_exclude":false}""", requests[1].jsonBody)
            assertEquals(
                "https://bridge.example.ts.net/terminal/history?session=tmux-weather-app&window=2&lines=5000",
                requests[2].url,
            )
        }

    @Test
    fun the_file_routes_encode_paths_and_cursors_as_query_values() =
        runTest {
            val requests = mutableListOf<HttpRequest>()
            val api =
                BridgeApi({ request -> HttpResponse(200, """{"path":""}""").also { requests += request } }) {
                    BridgeCredentials("https://bridge.example.ts.net", "test-token")
                }

            api.files("tmux-weather-app")
            api.files("tmux-weather-app", "src/main app", after = "b&c.kt")
            api.fileContent("tmux-weather-app", "docs/read me#1.md")
            api.gitDiff("tmux-weather-app")
            api.gitDiff("tmux-weather-app", DiffScope.STAGED, path = "src/a+b.kt")

            val base = "https://bridge.example.ts.net"
            assertEquals(
                listOf(
                    "$base/files?session=tmux-weather-app&path=",
                    "$base/files?session=tmux-weather-app&path=src%2Fmain%20app&after=b%26c.kt",
                    "$base/files/content?session=tmux-weather-app&path=docs%2Fread%20me%231.md",
                    "$base/git/diff?session=tmux-weather-app&scope=head",
                    "$base/git/diff?session=tmux-weather-app&scope=staged&path=src%2Fa%2Bb.kt",
                ),
                requests.map { it.url },
            )
            assertEquals(List(5) { HttpMethod.GET }, requests.map { it.method })
        }

    @Test
    fun a_diff_answer_decodes_with_its_files_and_a_refusal_keeps_its_code() =
        runTest {
            val body =
                """{"scope":"head","files":[{"path":"b.kt","old_path":"a.kt","change":"renamed",""" +
                    """"additions":1,"deletions":0},{"path":".env","change":"modified","withheld":true}],""" +
                    """"patch":"diff --git a/b.kt b/b.kt\n","untracked":["notes.md"]}"""
            val ok =
                BridgeApi({ HttpResponse(200, body) }) { BridgeCredentials("https://bridge.example.ts.net", "t") }
            val diff = (ok.gitDiff("tmux-weather-app") as CommandResult.Ok).value
            assertEquals(DiffScope.HEAD, diff.scope)
            assertEquals(FileChangeKind.RENAMED, diff.files[0].change)
            assertEquals("a.kt", diff.files[0].oldPath)
            assertEquals(true, diff.files[1].withheld)
            assertEquals(listOf("notes.md"), diff.untracked)

            val refused =
                BridgeApi({ HttpResponse(409, error(FileErrorCodes.NOT_A_REPO)) }) {
                    BridgeCredentials("https://bridge.example.ts.net", "t")
                }
            assertEquals(
                CommandResult.Failed(FileErrorCodes.NOT_A_REPO, "Not now."),
                refused.gitDiff("tmux-weather-app"),
            )
        }

    private fun answer(
        status: Int,
        body: String,
    ) = HttpTransport { HttpResponse(status, body) }

    private fun error(code: String) = """{"error":{"code":"$code","message":"Not now."}}"""
}
