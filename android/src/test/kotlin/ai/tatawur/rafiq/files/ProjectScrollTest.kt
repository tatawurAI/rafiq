package ai.tatawur.rafiq.files

import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals

class ProjectScrollTest {
    @Test
    fun a_change_and_a_file_at_one_path_scroll_apart() {
        val change = Viewer.Change("src/Units.kt", null, Loadable.Loading)
        val file = Viewer.File("src/Units.kt", Loadable.Loading)

        assertNotEquals(viewerScrollKey(change), viewerScrollKey(file))
    }
}
