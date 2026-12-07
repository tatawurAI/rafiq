package ai.tatawur.rafiq.client.web

import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.CsvSource
import kotlin.test.assertEquals

/** Every host rule compares the canonical host, so two spellings of one host must come out the same. */
class WebUrlTest {
    @ParameterizedTest(name = "{0} is {1}")
    @CsvSource(
        "Box.Example.TS.net., box.example.ts.net",
        "box.example.ts.net.., box.example.ts.net",
        "2130706433, 127.0.0.1",
        "0x7f.1, 127.0.0.1",
        "[0::1], [::1]",
        "[::01], [::1]",
        "[0:0:0:0:0:0:0:1], [::1]",
        "[::127.0.0.1], [::7f00:1]",
        "[::FFFF:127.0.0.1], [::ffff:7f00:1]",
        "[2001:db8:0:0:1:0:0:1], [2001:db8::1:0:0:1]",
        "bücher.example, xn--bcher-kva.example",
    )
    fun spellings_of_one_host_canonicalise_to_one_form(
        written: String,
        canonical: String,
    ) {
        assertEquals(canonical, canonicalHost(written))
        assertEquals(canonical, WebUrl.parse("https://$written/")?.host)
    }
}
