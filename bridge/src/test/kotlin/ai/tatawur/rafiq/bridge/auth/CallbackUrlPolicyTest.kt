package ai.tatawur.rafiq.bridge.auth

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The URL rules of ADR 0015 as a table. Each refused URL names the attack from the ADR's list it stands for. The
 * flow waits on `http://localhost:8085/callback` with `state=st-123`.
 */
class CallbackUrlPolicyTest {
    private val spec = CallbackSpec(host = "localhost", port = PORT, path = "/callback", state = "st-123")
    private val good = "http://localhost:$PORT/callback?code=c-abc&state=st-123"

    @Test
    fun the_redirect_the_flow_waits_for_is_accepted_with_its_path_and_query() {
        assertEquals("/callback?code=c-abc&state=st-123", CallbackUrlPolicy.check(good, spec)?.requestTarget)
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "http://127.0.0.1:8085/callback?code=c-abc&state=st-123",
            "http://[::1]:8085/callback?code=c-abc&state=st-123",
            "http://LOCALHOST:8085/callback?code=c-abc&state=st-123",
            "http://localhost:8085/callback?state=st-123&code=c-abc",
            "http://localhost:8085/callback?code=c%2Fabc&state=st%2D123",
        ],
    )
    fun the_other_loopback_spellings_and_an_encoded_state_are_accepted(url: String) {
        assertNotNull(CallbackUrlPolicy.check(url, spec))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // 1: another host.
            "http://169.254.169.254/latest/meta-data/",
            "http://169.254.169.254:8085/callback?code=c-abc&state=st-123",
            // 2: another port, a missing port, a port written with a leading zero.
            "http://localhost:8086/callback?code=c-abc&state=st-123",
            "http://localhost/callback?code=c-abc&state=st-123",
            "http://localhost:08085/callback?code=c-abc&state=st-123",
            "http://localhost:/callback?code=c-abc&state=st-123",
            // 3: names that resolve to loopback. The bridge never resolves.
            "http://127.0.0.1.nip.io:8085/callback?code=c-abc&state=st-123",
            "http://localtest.me:8085/callback?code=c-abc&state=st-123",
            "http://localhost.evil.test:8085/callback?code=c-abc&state=st-123",
            // 4: user info, either way round.
            "http://localhost@evil.test:8085/callback?code=c-abc&state=st-123",
            "http://evil.test@localhost:8085/callback?code=c-abc&state=st-123",
            "http://user:pass@localhost:8085/callback?code=c-abc&state=st-123",
            // 5: IPv4 obfuscations and IPv6 forms other than [::1].
            "http://2130706433:8085/callback?code=c-abc&state=st-123",
            "http://0x7f.0.0.1:8085/callback?code=c-abc&state=st-123",
            "http://127.1:8085/callback?code=c-abc&state=st-123",
            "http://017700000001:8085/callback?code=c-abc&state=st-123",
            "http://127.0.0.2:8085/callback?code=c-abc&state=st-123",
            "http://0.0.0.0:8085/callback?code=c-abc&state=st-123",
            "http://[::ffff:127.0.0.1]:8085/callback?code=c-abc&state=st-123",
            "http://[0:0:0:0:0:0:0:1]:8085/callback?code=c-abc&state=st-123",
            "http://::1:8085/callback?code=c-abc&state=st-123",
            "http://[::1]8085/callback?code=c-abc&state=st-123",
            // 6: other schemes, and http in capitals.
            "https://localhost:8085/callback?code=c-abc&state=st-123",
            "HTTP://localhost:8085/callback?code=c-abc&state=st-123",
            "ftp://localhost:8085/callback",
            "file:///etc/passwd",
            "gopher://localhost:8085/_GET",
            "//localhost:8085/callback?code=c-abc&state=st-123",
            // 7: backslash, control characters, encoded CR LF, % in the host, a trailing dot, a space.
            "http://localhost:8085\\callback?code=c-abc&state=st-123",
            "http://localhost:8085/callback?code=c\\abc&state=st-123",
            "http://localhost:8085/callback?code=c-abc&state=st-123\r\nX-Injected: 1",
            "http://localhost:8085/callback\n?code=c-abc&state=st-123",
            "http://localhost:8085/callback?code=c-abc%0d%0aX-Injected:%201&state=st-123",
            "http://localhost:8085/callback%0A?code=c-abc&state=st-123",
            "http://localhost:8085/callback?code=c-abc%00&state=st-123",
            "http://local%68ost:8085/callback?code=c-abc&state=st-123",
            "http://localhost.:8085/callback?code=c-abc&state=st-123",
            "http://localhost:8085/callback?code=c abc&state=st-123",
            "http://localhost:8085/callback?code=c-%zzabc&state=st-123",
            "http://localhost:8085/callback?code=c-abc&state=st-123%",
            "http://localhost:8085/callback?code=c-äbc&state=st-123",
            // 8: a fragment.
            "http://localhost:8085/callback?code=c-abc&state=st-123#x",
            "http://localhost:8085/callback#?code=c-abc&state=st-123",
            // 9: another path.
            "http://localhost:8085/callback/../admin?code=c-abc&state=st-123",
            "http://localhost:8085/CALLBACK?code=c-abc&state=st-123",
            "http://localhost:8085/callback/?code=c-abc&state=st-123",
            "http://localhost:8085//callback?code=c-abc&state=st-123",
            "http://localhost:8085/admin?code=c-abc&state=st-123",
            "http://localhost:8085?code=c-abc&state=st-123",
            "http://localhost:8085/%63allback?code=c-abc&state=st-123",
            // 10: state missing, twice, or different.
            "http://localhost:8085/callback?code=c-abc",
            "http://localhost:8085/callback?code=c-abc&state=st-123&state=st-123",
            "http://localhost:8085/callback?code=c-abc&state=st-124",
            "http://localhost:8085/callback?code=c-abc&state=",
            "http://localhost:8085/callback?code=c-abc&State=st-123",
            // 10: a second state hidden by escaping its name, which the tool would decode. Any escaped name refuses.
            "http://localhost:8085/callback?code=c-abc&state=st-123&st%61te=evil",
            "http://localhost:8085/callback?code=c-abc&%73tate=evil&state=st-123",
            "http://localhost:8085/callback?c%6fde=c-abc&state=st-123",
        ],
    )
    fun every_attack_url_is_refused(url: String) {
        assertNull(CallbackUrlPolicy.check(url, spec))
    }

    @Test
    fun a_url_one_character_over_the_limit_is_refused() {
        val head = "http://localhost:$PORT/callback?state=st-123&code="
        val atLimit = head + "a".repeat(LIMIT - head.length)

        assertNotNull(CallbackUrlPolicy.check(atLimit, spec))
        assertNull(CallbackUrlPolicy.check(atLimit + "a", spec))
    }

    @Test
    fun without_a_state_in_the_sign_in_url_any_query_is_accepted() {
        val noState = CallbackSpec("localhost", PORT, "/callback", state = null)

        assertNotNull(CallbackUrlPolicy.check("http://localhost:$PORT/callback?code=c-abc", noState))
        assertNotNull(CallbackUrlPolicy.check("http://localhost:$PORT/callback", noState))
    }

    @Test
    fun a_fragment_is_refused_even_when_no_state_is_compared() {
        val noState = CallbackSpec("localhost", PORT, "/callback", state = null)

        assertNull(CallbackUrlPolicy.check("http://localhost:$PORT/callback?code=c-abc#frag", noState))
        assertNull(CallbackUrlPolicy.check("http://localhost:$PORT/callback#frag", noState))
    }

    @Test
    fun a_sign_in_url_gives_its_callback_port_path_and_state() {
        val callback =
            CallbackUrlPolicy.signInCallback(
                "https://accounts.example.com/o/oauth2/auth?client_id=weather-app&state=st%2D123" +
                    "&redirect_uri=http%3A%2F%2F127.0.0.1%3A8085%2Fcallback&code_challenge=x",
            )

        assertEquals("127.0.0.1", callback?.host)
        assertEquals(PORT, callback?.port)
        assertEquals("/callback", callback?.path)
        assertEquals("st-123", callback?.state)
    }

    @Test
    fun a_redirect_uri_with_no_path_waits_on_the_root() {
        val callback =
            CallbackUrlPolicy.signInCallback("https://accounts.example.com/auth?redirect_uri=http://localhost:8085")

        assertEquals("/", callback?.path)
        assertNotNull(CallbackUrlPolicy.check("http://localhost:8085/?code=c-abc", assertNotNull(callback)))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            // 22: a redirect_uri that is https, on another host, with user info, a fragment or no port.
            "https://accounts.example.com/auth?redirect_uri=https%3A%2F%2Flocalhost%3A8085%2Fcallback",
            "https://accounts.example.com/auth?redirect_uri=http%3A%2F%2Fevil.test%3A8085%2Fcallback",
            "https://accounts.example.com/auth?redirect_uri=http%3A%2F%2F169.254.169.254%3A80%2F",
            "https://accounts.example.com/auth?redirect_uri=http%3A%2F%2Fa%40localhost%3A8085%2Fcallback",
            "https://accounts.example.com/auth?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcallback%23x",
            "https://accounts.example.com/auth?redirect_uri=http%3A%2F%2Flocalhost%2Fcallback",
            "https://accounts.example.com/auth?redirect_uri=http%3A%2F%2F127.1%3A8085%2Fcallback",
            // Two redirect_uri values, two states, none at all.
            "https://accounts.example.com/auth?redirect_uri=http://localhost:8085/a&redirect_uri=http://localhost:9/b",
            "https://accounts.example.com/auth?redirect_uri=http://localhost:8085/a&state=1&state=2",
            "https://accounts.example.com/auth?redirect_uri=http://localhost:8085/a&state=1&st%61te=2",
            "https://accounts.example.com/auth?redirect_uri=http://localhost:8085/a&redirect%5Furi=http://evil.test/",
            "https://accounts.example.com/auth?client_id=weather-app",
            // A control character hidden in the encoding.
            "https://accounts.example.com/auth?redirect_uri=http%3A%2F%2Flocalhost%3A8085%2Fcb%0d%0a",
        ],
    )
    fun a_sign_in_url_without_one_loopback_http_redirect_uri_has_no_callback(url: String) {
        assertNull(CallbackUrlPolicy.signInCallback(url))
    }

    @Test
    fun printing_a_callback_never_shows_the_state_or_the_code() {
        assertEquals(false, spec.toString().contains("st-123"))
        assertEquals(false, CallbackUrlPolicy.check(good, spec).toString().contains("c-abc"))
    }

    private companion object {
        const val PORT = 8085
        const val LIMIT = 4096
    }
}
