package ai.tatawur.rafiq.bridge.auth

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/**
 * The detector against output shaped like the real CLIs print it, with placeholder codes. Each false-positive
 * test pins one guard: removing that guard makes it fail.
 */
class DeviceCodeDetectorTest {
    @Test
    fun gh_auth_login_with_colours_is_a_github_sign_in() {
        // gh colours the "!" yellow and the code bold.
        val output =
            "\u001B[0;33m!\u001B[0m First copy your one-time code: \u001B[0;1;39mWDJB-MJHT\u001B[0m\n" +
                "Press Enter to open https://github.com/login/device in your browser... "

        assertEquals(
            DeviceCodeSighting("GitHub", "https://github.com/login/device", "WDJB-MJHT"),
            DeviceCodeDetector.detect(output),
        )
    }

    @Test
    fun gh_auth_login_that_names_only_the_host_is_still_a_github_sign_in() {
        val output =
            "! First copy your one-time code: WDJB-MJHT\n" +
                "Press Enter to open github.com in your browser... \n"

        assertEquals(
            DeviceCodeSighting("GitHub", "https://github.com/login/device", "WDJB-MJHT"),
            DeviceCodeDetector.detect(output),
        )
    }

    @Test
    fun az_login_with_a_device_code_is_a_microsoft_sign_in() {
        val output =
            "To sign in, use a web browser to open the page https://microsoft.com/devicelogin and enter the code " +
                "F7XK2M9QP to authenticate.\n"

        assertEquals(
            DeviceCodeSighting("Microsoft", "https://microsoft.com/devicelogin", "F7XK2M9QP"),
            DeviceCodeDetector.detect(output),
        )
    }

    @Test
    fun the_newer_microsoft_device_page_is_recognised() {
        val output =
            "To sign in, use a web browser to open the page https://login.microsoft.com/device and enter the code " +
                "F7XK2M9QP to authenticate.\n"

        assertEquals("Microsoft", DeviceCodeDetector.detect(output)?.provider)
    }

    @Test
    fun a_google_device_page_with_its_code_is_a_google_sign_in() {
        val output =
            "Go to the following link in your browser:\n\n" +
                "    https://www.google.com/device\n\n" +
                "Enter verification code: QRST-UVWX\n"

        assertEquals(
            DeviceCodeSighting("Google", "https://www.google.com/device", "QRST-UVWX"),
            DeviceCodeDetector.detect(output),
        )
    }

    @Test
    fun aws_sso_login_prefers_the_link_that_fills_the_code_in() {
        val output =
            """
            Browser will not be automatically opened.
            Please visit the following URL:

            https://device.sso.eu-west-1.amazonaws.com/

            Then enter the code:

            QRST-UVWX

            Alternatively, you may visit the following URL which will autofill the code upon loading:
            https://device.sso.eu-west-1.amazonaws.com/?user_code=QRST-UVWX
            """.trimIndent()

        assertEquals(
            DeviceCodeSighting("AWS", "https://device.sso.eu-west-1.amazonaws.com/?user_code=QRST-UVWX", "QRST-UVWX"),
            DeviceCodeDetector.detect(output),
        )
    }

    @Test
    fun a_portal_on_a_shared_aws_domain_is_named_by_its_host_not_as_aws() {
        val output =
            "If the browser does not open or you wish to use a different device to authorize this request, " +
                "open the following URL:\n\n" +
                "https://weather-app.awsapps.com/start/#/device\n\n" +
                "Then enter the code:\n\n" +
                "QRST-UVWX\n"

        assertEquals(
            // Anyone can have a name under awsapps.com, so the card must not vouch for the page as AWS.
            DeviceCodeSighting(
                "weather-app.awsapps.com",
                "https://weather-app.awsapps.com/start/#/device",
                "QRST-UVWX",
            ),
            DeviceCodeDetector.detect(output),
        )
    }

    @Test
    fun any_page_you_are_told_to_visit_with_a_code_is_a_sign_in_named_by_its_host() {
        val output = "Please visit https://auth.example.com/activate and enter code KLMN-PQRS to continue.\n"

        assertEquals(
            DeviceCodeSighting("auth.example.com", "https://auth.example.com/activate", "KLMN-PQRS"),
            DeviceCodeDetector.detect(output),
        )
    }

    @Test
    fun a_url_the_terminal_wrapped_is_joined_again() {
        val output =
            "To sign in, use a web browser to open the page https://microsoft.com/devi\n" +
                "celogin and enter the code F7XK2M9QP to authenticate.\n"

        assertEquals("https://microsoft.com/devicelogin", DeviceCodeDetector.detect(output)?.url)
    }

    @Test
    fun a_code_the_terminal_wrapped_at_its_dash_is_joined_again() {
        val output =
            "Open https://device.sso.eu-west-1.amazonaws.com/ in a browser. Then enter the code QRST-\n" +
                "UVWX\n"

        assertEquals("QRST-UVWX", DeviceCodeDetector.detect(output)?.code)
    }

    @Test
    fun a_claude_code_pane_is_read_below_the_running_step() {
        val pane =
            """
            ⏺ I will sign in to GitHub first.

            ⏺ Bash(gh auth login --web --git-protocol https)
              ⎿  ! First copy your one-time code: WDJB-MJHT
                 Open this URL to continue in your web browser: https://github.com/login/device
                 Running…
            ────────────────────────────────────────
            ❯
            ────────────────────────────────────────
            """.trimIndent()

        assertEquals(
            DeviceCodeSighting("GitHub", "https://github.com/login/device", "WDJB-MJHT"),
            DeviceCodeDetector.detectInPane(pane),
        )
    }

    @Test
    fun a_sign_in_quoted_above_the_running_step_in_a_pane_is_not_a_sign_in() {
        val pane =
            """
            ⏺ The README says: visit https://github.com/login/device and enter the code WDJB-MJHT.

            ⏺ Bash(npm test)
              ⎿  Running…
            ────────────────────────────────────────
            ❯
            ────────────────────────────────────────
            """.trimIndent()

        assertNull(DeviceCodeDetector.detectInPane(pane))
    }

    @Test
    fun a_readme_with_the_device_page_but_no_code_is_not_a_sign_in() {
        val readme =
            "## Signing in\n\n" +
                "Run `gh auth login`, then visit https://github.com/login/device and enter the code shown in your " +
                "terminal.\n"

        assertNull(DeviceCodeDetector.detect(readme))
    }

    @Test
    fun a_plain_http_page_is_not_a_sign_in() {
        assertNull(DeviceCodeDetector.detect("Visit http://auth.example.com/activate and enter code KLMN-PQRS\n"))
    }

    @Test
    fun a_page_on_a_private_or_local_address_is_not_a_sign_in() {
        val hosts =
            listOf("localhost", "auth.localhost", "100.64.0.1", "192.168.1.20", "[::1]", "devbox", "devbox.local")
                .plus(listOf("devbox.example.ts.net", "auth.home.arpa", "auth.internal"))
        for (host in hosts) {
            val output = "Visit https://$host/activate and enter code KLMN-PQRS\n"
            assertNull(DeviceCodeDetector.detect(output), host)
        }
    }

    @Test
    fun a_page_on_another_port_or_with_a_user_name_is_not_a_sign_in() {
        assertNull(DeviceCodeDetector.detect("Visit https://auth.example.com:8443/activate and enter code KLMN-PQRS"))
        assertNull(DeviceCodeDetector.detect("Visit https://me@auth.example.com/activate and enter code KLMN-PQRS"))
    }

    @Test
    fun a_diff_that_adds_a_sample_sign_in_is_not_a_sign_in() {
        val diff =
            """
            diff --git a/docs/sign-in.md b/docs/sign-in.md
            index 3b18e51..a9c4f02 100644
            --- a/docs/sign-in.md
            +++ b/docs/sign-in.md
            @@ -1,3 +1,4 @@
             # Signing in
            +Open https://github.com/login/device and enter the code WDJB-MJHT.
             Then come back here.
            """.trimIndent()

        assertNull(DeviceCodeDetector.detect(diff))
    }

    @Test
    fun a_code_far_from_the_page_is_not_a_sign_in() {
        val output =
            "Docs: open https://github.com/login/device in a browser.\n" +
                (1..10).joinToString("") { "build step $it ok\n" } +
                "release code: WDJB-MJHT\n"

        assertNull(DeviceCodeDetector.detect(output))
    }

    @Test
    fun a_placeholder_code_is_not_a_sign_in() {
        for (code in listOf("XXXX-XXXX", "ABCD-1234")) {
            val output = "Open https://github.com/login/device and enter the code $code\n"
            assertNull(DeviceCodeDetector.detect(output), code)
        }
    }

    @Test
    fun a_code_longer_than_sixteen_characters_is_not_a_sign_in() {
        assertNull(
            DeviceCodeDetector.detect("Open https://github.com/login/device and enter the code KLMNP-QRSTV-WXYZ2\n"),
        )
    }

    @Test
    fun an_unknown_page_you_are_not_told_to_visit_is_not_a_sign_in() {
        val output = "GET https://api.example.com/v1/forecast returned status code KLMN-PQRS\n"

        assertNull(DeviceCodeDetector.detect(output))
    }
}
