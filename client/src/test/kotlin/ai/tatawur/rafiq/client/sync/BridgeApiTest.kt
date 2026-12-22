package ai.tatawur.rafiq.client.sync

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.client.ConnectionState
import ai.tatawur.rafiq.client.PortOpen
import ai.tatawur.rafiq.client.SignInStart
import ai.tatawur.rafiq.protocol.FileChangeKind
import ai.tatawur.rafiq.protocol.api.AuthCallbackResponse
import ai.tatawur.rafiq.protocol.api.AuthErrorCodes
import ai.tatawur.rafiq.protocol.api.AuthRelayErrorCodes
import ai.tatawur.rafiq.protocol.api.BusyPreview
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import ai.tatawur.rafiq.protocol.api.ImageErrorCodes
import ai.tatawur.rafiq.protocol.api.PortPreviewResponse
import ai.tatawur.rafiq.protocol.api.PreviewErrorCodes
import ai.tatawur.rafiq.protocol.api.PreviewOpenResponse
import ai.tatawur.rafiq.protocol.api.SignInRefusal
import ai.tatawur.rafiq.protocol.api.UploadedImage
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import java.io.IOException
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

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
                    work = StandardTestDispatcher(testScheduler),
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
                    work = StandardTestDispatcher(testScheduler),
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
    fun an_image_goes_up_as_raw_bytes_and_its_id_comes_back_in_the_prompt() =
        runTest {
            val requests = mutableListOf<HttpRequest>()
            val uploaded = """{"image_id":"img-1","mime_type":"image/png","size_bytes":4,"expires_at_ms":1}"""
            val api =
                BridgeApi({ request -> HttpResponse(201, uploaded).also { requests += request } }) {
                    BridgeCredentials("https://bridge.example.ts.net", "test-token")
                }
            val bytes = byteArrayOf(1, 2, 3, 4)

            val result = api.uploadImage("ses weather", bytes, "image/png")
            api.prompt("ses weather", "What is wrong here?", clientId = "c-1", imageIds = listOf("img-1"))

            assertEquals(UploadedImage("img-1", "image/png", 4, 1), (result as CommandResult.Ok).value)
            val upload = requests[0]
            assertEquals(HttpMethod.POST, upload.method)
            assertEquals("https://bridge.example.ts.net/sessions/ses%20weather/images", upload.url)
            assertEquals(null, upload.jsonBody)
            assertContentEquals(bytes, upload.fileBody?.bytes)
            assertEquals("image/png", upload.fileBody?.contentType)
            assertEquals(
                """{"text":"What is wrong here?","client_id":"c-1","image_ids":["img-1"]}""",
                requests[1].jsonBody,
            )
        }

    @Test
    fun an_upload_to_a_server_without_the_route_says_the_server_is_too_old() =
        runTest {
            val noRoute = """{"error":{"code":"not_found","message":"No such route."}}"""
            val old = BridgeApi({ HttpResponse(404, noRoute) }) { BridgeCredentials("https://b.example.ts.net", "t") }
            val gone =
                BridgeApi(
                    answer(404, error("session_not_found")),
                ) { BridgeCredentials("https://b.example.ts.net", "t") }
            val refused =
                BridgeApi(answer(415, error(ImageErrorCodes.UNSUPPORTED_IMAGE))) {
                    BridgeCredentials("https://b.example.ts.net", "t")
                }

            assertEquals(
                BridgeApi.IMAGES_UNAVAILABLE,
                (old.uploadImage("s", byteArrayOf(1), "image/png") as CommandResult.Failed).code,
            )
            assertEquals(CommandResult.NotFound, gone.uploadImage("s", byteArrayOf(1), "image/png"))
            assertEquals(
                ImageErrorCodes.UNSUPPORTED_IMAGE,
                (refused.uploadImage("s", byteArrayOf(1), "image/png") as CommandResult.Failed).code,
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

    @Test
    fun a_sign_in_callback_posts_the_redirect_and_reads_back_only_the_status() =
        runTest {
            val requests = mutableListOf<HttpRequest>()
            val api =
                BridgeApi({ request ->
                    requests += request
                    HttpResponse(200, """{"delivered":true,"upstream_status":302}""")
                }) { BridgeCredentials("https://bridge.example.ts.net", "test-token") }

            val result = api.postAuthCallback("au/1", "http://localhost:53682/callback?code=placeholder&state=s1")

            assertEquals(CommandResult.Ok(AuthCallbackResponse(delivered = true, upstreamStatus = 302)), result)
            assertEquals(HttpMethod.POST, requests.single().method)
            assertEquals("https://bridge.example.ts.net/auth/au%2F1/callback", requests.single().url)
            assertEquals(
                """{"url":"http://localhost:53682/callback?code=placeholder&state=s1"}""",
                requests.single().jsonBody,
            )
        }

    @Test
    fun sign_in_and_preview_refusals_keep_the_code_the_screen_branches_on() =
        runTest {
            fun api(transport: HttpTransport) =
                BridgeApi(transport) { BridgeCredentials("https://bridge.example.ts.net", "test-token") }

            assertEquals(
                CommandResult.Failed(AuthRelayErrorCodes.AUTH_ALREADY_USED, "Not now."),
                api(answer(409, error(AuthRelayErrorCodes.AUTH_ALREADY_USED))).postAuthCallback("au_1", "http://x"),
            )
            assertEquals(
                CommandResult.Failed(AuthRelayErrorCodes.AUTH_EXPIRED, "Not now."),
                api(answer(410, error(AuthRelayErrorCodes.AUTH_EXPIRED))).postAuthCallback("au_1", "http://x"),
            )
            assertEquals(
                CommandResult.NotFound,
                api(answer(404, error(AuthRelayErrorCodes.UNKNOWN_AUTH))).postAuthCallback("au_1", "http://x"),
            )
            assertEquals(
                CommandResult.Failed(PreviewErrorCodes.PREVIEW_ENDED, "Not now."),
                api(answer(410, error(PreviewErrorCodes.PREVIEW_ENDED))).openPreview("pv_1"),
            )
        }

    @Test
    fun opening_a_preview_posts_to_its_route_and_returns_the_ticket_address() =
        runTest {
            val requests = mutableListOf<HttpRequest>()
            val body = """{"url":"https://server.example.ts.net:8443/__rafiq/enter?ticket=t","expires_at_ms":60000}"""
            val api =
                BridgeApi({ request -> HttpResponse(200, body).also { requests += request } }) {
                    BridgeCredentials("https://bridge.example.ts.net", "test-token")
                }

            val result = api.openPreview("pv_1")

            assertEquals(
                CommandResult.Ok(
                    PreviewOpenResponse("https://server.example.ts.net:8443/__rafiq/enter?ticket=t", 60_000),
                ),
                result,
            )
            assertEquals(HttpMethod.POST, requests.single().method)
            assertEquals("https://bridge.example.ts.net/previews/pv_1/open", requests.single().url)
        }

    @Test
    fun opening_a_preview_names_its_path_only_when_it_is_not_the_root() =
        runTest {
            val requests = mutableListOf<HttpRequest>()
            val body = """{"url":"https://server.example.ts.net:8443/__rafiq/enter?ticket=t","expires_at_ms":60000}"""
            val api =
                BridgeApi({ request -> HttpResponse(200, body).also { requests += request } }) {
                    BridgeCredentials("https://bridge.example.ts.net", "test-token")
                }

            api.openPreview("pv_1", "/settings?tab=2")
            api.openPreview("pv_1", "/")
            api.openPreview("pv_1")

            // A bridge that predates paths reads the same `{}` it always did for the root.
            assertEquals(
                listOf("""{"path":"/settings?tab=2"}""", "{}", "{}"),
                requests.map { it.jsonBody },
            )
        }

    @Test
    fun opening_a_port_maps_each_answer_to_what_the_ports_list_branches_on() =
        runTest {
            val requests = mutableListOf<HttpRequest>()

            fun api(
                status: Int,
                body: String,
            ) = BridgeApi({ request -> HttpResponse(status, body).also { requests += request } }) {
                BridgeCredentials("https://bridge.example.ts.net", "test-token")
            }
            val opened =
                """{"id":"pv_1","url":"https://server.example.ts.net:8443","label":"node on port 5173",""" +
                    """"port":5173}"""
            val busy =
                """{"error":{"code":"slots_busy","message":"Not now."},"previews":[{"id":"pv_2",""" +
                    """"session_id":"ses_docs_site","port":3000,"label":"node on port 3000",""" +
                    """"last_used_at_ms":60000}]}"""

            assertEquals(
                CommandResult.Ok(
                    PortOpen.Opened(
                        PortPreviewResponse("pv_1", "https://server.example.ts.net:8443", "node on port 5173", 5173),
                    ),
                ),
                api(200, opened).openPort("ses/1", 5173),
            )
            assertEquals(HttpMethod.POST, requests.single().method)
            assertEquals("https://bridge.example.ts.net/sessions/ses%2F1/ports/5173/preview", requests.single().url)
            assertEquals(
                CommandResult.Ok(
                    PortOpen.SlotsBusy(listOf(BusyPreview("pv_2", "ses_docs_site", 3000, "node on port 3000", 60_000))),
                ),
                api(409, busy).openPort("ses_1", 5173),
            )
            assertEquals(
                CommandResult.NotFound,
                api(404, error(PreviewErrorCodes.PORT_NOT_ELIGIBLE)).openPort("ses_1", 5173),
            )
            // Only port_not_eligible means the port is gone. A gone session, or a bridge without the route, says so.
            assertEquals(
                CommandResult.Failed("session_not_found", "Not now."),
                api(404, error("session_not_found")).openPort("ses_1", 5173),
            )
            assertEquals(
                CommandResult.Failed("http_404", "The bridge answered with HTTP 404."),
                api(404, "").openPort("ses_1", 5173),
            )
            assertEquals(
                CommandResult.Failed("turn_in_progress_elsewhere", "Not now."),
                api(409, error("turn_in_progress_elsewhere")).openPort("ses_1", 5173),
            )
            assertEquals(
                CommandResult.RateLimited(retryAfterMs = 2_000),
                BridgeApi({ HttpResponse(429, error("too_many_attempts"), retryAfterSeconds = 2) }) {
                    BridgeCredentials("https://bridge.example.ts.net", "test-token")
                }.openPort("ses_1", 5173),
            )
        }

    @Test
    fun closing_a_preview_posts_to_its_route() =
        runTest {
            val requests = mutableListOf<HttpRequest>()
            val api =
                BridgeApi({ request -> HttpResponse(204, "").also { requests += request } }) {
                    BridgeCredentials("https://bridge.example.ts.net", "test-token")
                }

            assertEquals(CommandResult.Ok(Unit), api.closePreview("pv_1"))
            assertEquals(HttpMethod.POST, requests.single().method)
            assertEquals("https://bridge.example.ts.net/previews/pv_1/close", requests.single().url)
            assertEquals(
                CommandResult.NotFound,
                BridgeApi(answer(404, error(PreviewErrorCodes.UNKNOWN_PREVIEW))) {
                    BridgeCredentials("https://bridge.example.ts.net", "test-token")
                }.closePreview("pv_1"),
            )
        }

    @Test
    fun a_tapped_sign_in_sends_its_url_in_the_body_only_and_reads_back_the_auth_id_or_the_refusal() =
        runTest {
            val requests = mutableListOf<HttpRequest>()

            fun api(
                status: Int,
                body: String,
            ) = BridgeApi({ request -> HttpResponse(status, body).also { requests += request } }) {
                BridgeCredentials("https://bridge.example.ts.net", "test-token")
            }
            val url = "https://login.example.com/authorize?redirect_uri=http://localhost:53682/cb&state=placeholder"
            val refused = """{"error":{"code":"sign_in_refused","message":"No."},"refusal":"port_not_in_session"}"""

            assertEquals(
                CommandResult.Ok(SignInStart.Started("au_1")),
                api(200, """{"auth_id":"au_1"}""").startSignIn("ses_1", url),
            )
            assertEquals(HttpMethod.POST, requests.single().method)
            assertEquals("https://bridge.example.ts.net/sessions/ses_1/sign-in", requests.single().url)
            assertEquals("""{"url":"$url"}""", requests.single().jsonBody)
            assertEquals(
                CommandResult.Ok(SignInStart.Refused(SignInRefusal.PORT_NOT_IN_SESSION)),
                api(422, refused).startSignIn("ses_1", url),
            )
            assertEquals(CommandResult.NotFound, api(404, error("session_not_found")).startSignIn("ses_1", url))
            assertEquals(
                CommandResult.Failed("invalid_request", "Not now."),
                api(422, error("invalid_request")).startSignIn("ses_1", url),
            )
            assertTrue(requests.none { "placeholder" in it.toString() })
        }

    private fun answer(
        status: Int,
        body: String,
    ) = HttpTransport { HttpResponse(status, body) }

    private fun error(code: String) = """{"error":{"code":"$code","message":"Not now."}}"""
}
