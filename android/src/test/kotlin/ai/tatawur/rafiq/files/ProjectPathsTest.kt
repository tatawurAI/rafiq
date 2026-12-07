package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.protocol.FileChangeKind
import ai.tatawur.rafiq.protocol.ToolCallKind
import ai.tatawur.rafiq.protocol.api.DiffFile
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ProjectPathsTest {
    @Test
    fun breadcrumbs_run_from_the_project_folder_down() {
        assertEquals(
            listOf(Crumb("", ""), Crumb("src", "src"), Crumb("forecast", "src/forecast")),
            crumbsOf("src/forecast"),
        )
        assertEquals(listOf(Crumb("", "")), crumbsOf(""))
    }

    @Test
    fun child_and_parent_paths_meet_at_the_project_folder() {
        assertEquals("src", childPath("", "src"))
        assertEquals("src/Units.kt", childPath("src", "Units.kt"))
        assertEquals("src", parentOf("src/forecast"))
        assertEquals("", parentOf("src"))
        assertNull(parentOf(""))
    }

    @Test
    fun an_edit_card_names_its_file_and_other_cards_name_none() {
        assertEquals(
            "/srv/weather-app/src/Units.kt",
            editTarget(ToolCallKind.EDIT, "Edit: /srv/weather-app/src/Units.kt"),
        )
        assertEquals("src/UnitsTest.kt", editTarget(ToolCallKind.EDIT, "[test-writer] Write: src/UnitsTest.kt"))
        assertEquals("src/forecast/Units.kt", editTarget(ToolCallKind.EDIT, "src/forecast/Units.kt +48"))
        assertEquals("README.md", editTarget(ToolCallKind.EDIT, "Edit `README.md`"))
        assertEquals("src/my file.kt", editTarget(ToolCallKind.EDIT, "Write: src/my file.kt"))
        assertEquals("src/my file.kt", editTarget(ToolCallKind.EDIT, "src/my file.kt +3 -1"))
        assertNull(editTarget(ToolCallKind.EDIT, "v1.2 notes"))
        assertNull(editTarget(ToolCallKind.EDIT, "Edited 3 files"))
        assertNull(editTarget(ToolCallKind.EDIT, "Edit"))
        assertNull(editTarget(ToolCallKind.FETCH, "https://example.com/a.json"))
        assertNull(editTarget(ToolCallKind.COMMAND, "./gradlew test"))
    }

    @Test
    fun only_clean_paths_inside_the_project_count_as_project_relative() {
        assertTrue(isProjectRelative("src/Units.kt"))
        assertTrue(isProjectRelative("src/my file.kt"))
        for (path in listOf(
            "",
            "../../etc/passwd",
            "src/../../x",
            "~/.ssh/config",
            "./src/a.kt",
            "C:\\proj\\a.kt",
            "c:/proj/a.kt",
            "//srv/x",
            "/srv/x",
            "src//a.kt",
            "src/a.kt/",
            "src\\a.kt",
        )) {
            assertFalse(isProjectRelative(path), path)
        }
    }

    @Test
    fun an_edit_card_naming_a_path_that_leaves_the_project_offers_no_link() {
        for (path in listOf(
            "../../etc/passwd",
            "src/../../x",
            "~/.ssh/config",
            "./src/a.kt",
            "C:\\proj\\a.kt",
            "//srv/x",
        )) {
            assertNull(editTarget(ToolCallKind.EDIT, "Edit: $path"), path)
        }
    }

    @Test
    fun a_card_path_matches_the_changed_file_it_names() {
        val units = DiffFile("src/Units.kt", change = FileChangeKind.MODIFIED)
        val nested = DiffFile("app/src/Units.kt", change = FileChangeKind.MODIFIED)
        val renamed = DiffFile("src/Wind.kt", oldPath = "src/Breeze.kt", change = FileChangeKind.RENAMED)
        val changed = listOf(units, nested, renamed)

        assertEquals(units, matchChangedFile("src/Units.kt", changed))
        assertEquals(renamed, matchChangedFile("src/Breeze.kt", changed))
        assertEquals(nested, matchChangedFile("/srv/weather-app/app/src/Units.kt", changed))
        assertEquals(units, matchChangedFile("/srv/weather-app/src/Units.kt", changed))
        // A relative path never matches by its end, and an absolute one only at a folder boundary.
        assertNull(matchChangedFile("lib/src/Units.kt", changed))
        assertNull(matchChangedFile("/srv/weather-app/oldsrc/Units.kt", listOf(units)))
        // An absolute path can name where a renamed file was.
        assertEquals(renamed, matchChangedFile("/srv/weather-app/src/Breeze.kt", changed))
    }

    @Test
    fun every_file_error_code_has_its_own_problem() {
        val expected =
            mapOf(
                FileErrorCodes.MISSING_SESSION to FileProblem.OUT_OF_STEP,
                FileErrorCodes.SESSION_NOT_FOUND to FileProblem.NOT_FOUND,
                FileErrorCodes.NO_PROJECT to FileProblem.NO_PROJECT_FOLDER,
                FileErrorCodes.INVALID_PATH to FileProblem.INVALID_PATH,
                FileErrorCodes.OUTSIDE_PROJECT to FileProblem.OUTSIDE_PROJECT,
                FileErrorCodes.GIT_INTERNALS to FileProblem.GIT_INTERNALS,
                FileErrorCodes.WITHHELD to FileProblem.WITHHELD,
                FileErrorCodes.FILE_NOT_FOUND to FileProblem.NOT_FOUND,
                FileErrorCodes.NOT_A_FOLDER to FileProblem.NOT_A_FOLDER,
                FileErrorCodes.NOT_A_FILE to FileProblem.NOT_A_FILE,
                FileErrorCodes.INVALID_SCOPE to FileProblem.OUT_OF_STEP,
                FileErrorCodes.NOT_A_REPO to FileProblem.NOT_A_REPO,
                FileErrorCodes.GIT_FAILED to FileProblem.GIT_FAILED,
                FileErrorCodes.READ_TIMED_OUT to FileProblem.READ_TIMED_OUT,
            )
        for ((code, problem) in expected) {
            assertEquals(problem, CommandResult.Failed(code, "ignored").fileProblem(), code)
        }
        assertEquals(FileProblem.UNEXPECTED, CommandResult.Failed("http_500", "x").fileProblem())
        assertEquals(FileProblem.NOT_FOUND, CommandResult.NotFound.fileProblem())
        assertEquals(FileProblem.OFFLINE, CommandResult.Offline.fileProblem())
    }
}
