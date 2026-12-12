package ai.tatawur.rafiq.client

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

/** Image blocks carry their picture inline. Anything else is never fetched. */
class DataUriTest {
    @Test
    fun a_base64_data_uri_gives_its_bytes() {
        assertContentEquals(byteArrayOf(1, 2, 3), dataUriBytes("data:image/jpeg;base64,AQID"))
    }

    @Test
    fun a_web_address_plain_data_or_broken_base64_gives_nothing() {
        assertNull(dataUriBytes("https://example.com/cat.png"))
        assertNull(dataUriBytes("data:text/plain,hello"))
        assertNull(dataUriBytes("data:image/png;base64,***"))
    }
}
