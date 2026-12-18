package ai.tatawur.rafiq.bridge.preview

import ai.tatawur.rafiq.bridge.net.Loopback
import ai.tatawur.rafiq.bridge.net.SessionPort
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** When a folder lookup is kept, and when it is tried again. */
class PortFoldersTest {
    private val port = SessionPort(5173, 4242, "node", Loopback.V4)
    private val answers = ArrayDeque<Map<Long, String>?>()
    private var runs = 0
    private val folders =
        PortFolders(
            {
                runs++
                answers.removeFirstOrNull()
            },
            home = "/home/someone",
            io = Dispatchers.Unconfined,
        )

    @Test
    fun a_lookup_that_timed_out_is_tried_again_and_its_later_answer_kept() =
        runBlocking {
            answers += listOf(null, mapOf(4242L to "/srv/projects/weather-app"))

            folders.learn(listOf(port))
            assertNull(folders.folder(port))
            folders.learn(listOf(port))
            folders.learn(listOf(port))

            assertEquals("weather-app", folders.folder(port))
            assertEquals(2, runs)
        }

    @Test
    fun a_port_whose_lookup_keeps_failing_stops_being_tried_after_three_attempts() =
        runBlocking {
            repeat(10) { folders.learn(listOf(port)) }

            assertEquals(PortFolders.MAX_TRIES, runs)
            assertNull(folders.folder(port))
        }

    @Test
    fun a_process_left_out_of_an_answer_is_kept_as_having_no_folder() =
        runBlocking {
            answers += emptyMap<Long, String>()
            repeat(3) { folders.learn(listOf(port)) }

            assertEquals(1, runs)
            assertNull(folders.folder(port))
        }
}
