package ai.tatawur.rafiq.files

import ai.tatawur.rafiq.client.CommandResult
import ai.tatawur.rafiq.protocol.FileChangeKind
import ai.tatawur.rafiq.protocol.api.DiffFile
import ai.tatawur.rafiq.protocol.api.DiffScope
import ai.tatawur.rafiq.protocol.api.FileContent
import ai.tatawur.rafiq.protocol.api.FileEntry
import ai.tatawur.rafiq.protocol.api.FileErrorCodes
import ai.tatawur.rafiq.protocol.api.FileKind
import ai.tatawur.rafiq.protocol.api.FileListing
import ai.tatawur.rafiq.protocol.api.GitDiff
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class ProjectModelTest {
    private val units = DiffFile("src/Units.kt", change = FileChangeKind.MODIFIED, additions = 1, deletions = 1)
    private val unitsPatch = "@@ -1 +1 @@\n-old\n+new\n"

    /** Answers from maps, or holds an answer back until the test completes it. */
    private class FakeFiles : ProjectFiles {
        val diffs = mutableMapOf<Pair<DiffScope, String?>, CommandResult<GitDiff>>()
        val held = mutableMapOf<Pair<DiffScope, String?>, CompletableDeferred<CommandResult<GitDiff>>>()
        val listings = mutableMapOf<Pair<String, String?>, CommandResult<FileListing>>()
        val contents = mutableMapOf<String, CommandResult<FileContent>>()
        val asked = mutableListOf<String>()

        override suspend fun listing(
            sessionId: String,
            path: String,
            after: String?,
        ): CommandResult<FileListing> {
            asked += "list $path ${after.orEmpty()}".trim()
            return listings[path to after] ?: CommandResult.Ok(FileListing(path))
        }

        override suspend fun content(
            sessionId: String,
            path: String,
        ): CommandResult<FileContent> {
            asked += "read $path"
            return contents[path] ?: CommandResult.NotFound
        }

        override suspend fun diff(
            sessionId: String,
            scope: DiffScope,
            path: String?,
        ): CommandResult<GitDiff> {
            asked += "diff ${scope.wireName} ${path.orEmpty()}".trim()
            held[scope to path]?.let { return it.await() }
            return diffs[scope to path] ?: CommandResult.Ok(GitDiff(scope))
        }
    }

    private fun TestScope.model(
        files: FakeFiles,
        changedPath: String? = null,
    ): ProjectModel {
        val dispatcher = UnconfinedTestDispatcher(testScheduler)
        return ProjectModel(files, "s-1", TestScope(dispatcher), dispatcher, changedPath).also { it.start() }
    }

    @Test
    fun opening_a_changed_file_shows_its_patch_as_lines() =
        runTest {
            val files = FakeFiles()
            files.diffs[DiffScope.HEAD to null] = CommandResult.Ok(GitDiff(DiffScope.HEAD, listOf(units)))
            files.diffs[DiffScope.HEAD to "src/Units.kt"] =
                CommandResult.Ok(GitDiff(DiffScope.HEAD, listOf(units), patch = unitsPatch, truncated = true))
            val model = model(files)

            model.openChange(units)

            val viewer = assertIs<Viewer.Change>(model.state.value.viewer)
            val patch = assertIs<ChangeBody.Patch>(assertIs<Loadable.Ready<ChangeBody>>(viewer.body).value)
            assertEquals(
                listOf("old", "new"),
                patch.code.lines
                    .drop(1)
                    .map { it.text },
            )
            assertTrue(patch.truncated)
        }

    @Test
    fun a_withheld_or_binary_change_is_never_fetched() =
        runTest {
            val files = FakeFiles()
            val model = model(files)
            files.asked.clear()

            model.openChange(DiffFile(".env", change = FileChangeKind.MODIFIED, withheld = true))
            assertEquals(Loadable.Ready(ChangeBody.Withheld), (model.state.value.viewer as Viewer.Change).body)
            model.openChange(DiffFile("logo.png", change = FileChangeKind.ADDED, binary = true))
            assertEquals(Loadable.Ready(ChangeBody.Binary), (model.state.value.viewer as Viewer.Change).body)

            assertEquals(emptyList(), files.asked)
        }

    @Test
    fun a_tool_card_path_opens_the_matching_change_once_the_list_arrives() =
        runTest {
            val files = FakeFiles()
            files.diffs[DiffScope.HEAD to null] = CommandResult.Ok(GitDiff(DiffScope.HEAD, listOf(units)))
            files.diffs[DiffScope.HEAD to "src/Units.kt"] =
                CommandResult.Ok(GitDiff(DiffScope.HEAD, patch = unitsPatch))

            val model = model(files, changedPath = "/srv/weather-app/src/Units.kt")

            val viewer = assertIs<Viewer.Change>(model.state.value.viewer)
            assertEquals(units, viewer.file)
            assertIs<Loadable.Ready<ChangeBody>>(viewer.body)
            // The absolute path never goes to your server.
            assertTrue(files.asked.none { "/srv" in it })
        }

    @Test
    fun a_tool_card_path_with_no_changes_says_so_and_offers_only_relative_files() =
        runTest {
            val relative = model(FakeFiles(), changedPath = "src/Gone.kt")
            assertEquals(
                Loadable.Ready(ChangeBody.Unchanged(canOpen = true)),
                (relative.state.value.viewer as Viewer.Change).body,
            )

            val absolute = model(FakeFiles(), changedPath = "/srv/weather-app/src/Gone.kt")
            assertEquals(
                Loadable.Ready(ChangeBody.Unchanged(canOpen = false)),
                (absolute.state.value.viewer as Viewer.Change).body,
            )
        }

    @Test
    fun a_folder_outside_git_shows_files_only_and_opens_the_card_file_there() =
        runTest {
            val files = FakeFiles()
            files.diffs[DiffScope.HEAD to null] = CommandResult.Failed(FileErrorCodes.NOT_A_REPO, "x")
            files.contents["notes.md"] = CommandResult.Ok(FileContent("notes.md", 4, text = "hi\n"))

            val model = model(files, changedPath = "notes.md")

            val state = model.state.value
            assertFalse(state.hasGit)
            assertEquals(ProjectTab.FILES, state.tab)
            val viewer = assertIs<Viewer.File>(state.viewer)
            val text = assertIs<FileBody.Text>(assertIs<Loadable.Ready<FileBody>>(viewer.body).value)
            assertEquals(listOf("hi"), text.code.lines.map { it.text })
        }

    @Test
    fun a_late_answer_for_the_old_scope_never_replaces_the_new_one() =
        runTest {
            val files = FakeFiles()
            val slowHead = CompletableDeferred<CommandResult<GitDiff>>()
            files.held[DiffScope.HEAD to null] = slowHead
            files.diffs[DiffScope.STAGED to null] = CommandResult.Ok(GitDiff(DiffScope.STAGED))
            val model = model(files)

            model.setScope(DiffScope.STAGED)
            slowHead.complete(CommandResult.Ok(GitDiff(DiffScope.HEAD, listOf(units))))

            val diff = assertIs<Loadable.Ready<GitDiff>>(model.state.value.changes.diff).value
            assertEquals(DiffScope.STAGED, diff.scope)
        }

    @Test
    fun switching_scope_shows_the_open_change_again_in_the_new_scope() =
        runTest {
            val files = FakeFiles()
            files.diffs[DiffScope.HEAD to null] = CommandResult.Ok(GitDiff(DiffScope.HEAD, listOf(units)))
            files.diffs[DiffScope.HEAD to "src/Units.kt"] =
                CommandResult.Ok(GitDiff(DiffScope.HEAD, patch = unitsPatch))
            files.diffs[DiffScope.STAGED to null] = CommandResult.Ok(GitDiff(DiffScope.STAGED))
            val model = model(files)
            model.openChange(units)

            model.setScope(DiffScope.STAGED)

            val viewer = assertIs<Viewer.Change>(model.state.value.viewer)
            assertEquals("src/Units.kt", viewer.path)
            assertEquals(Loadable.Ready(ChangeBody.Unchanged(canOpen = true)), viewer.body)
        }

    @Test
    fun paging_adds_the_next_page_and_stops_at_the_last() =
        runTest {
            val files = FakeFiles()
            val a = FileEntry("a.kt", FileKind.FILE, 1)
            val b = FileEntry("b.kt", FileKind.FILE, 1)
            files.listings["" to null] = CommandResult.Ok(FileListing("", listOf(a), nextCursor = "c1"))
            files.listings["" to "c1"] = CommandResult.Ok(FileListing("", listOf(b), nextCursor = null))
            val model = model(files)

            model.loadMore()
            model.loadMore()

            val page = assertIs<Loadable.Ready<FolderPage>>(model.state.value.folder.listing).value
            assertEquals(listOf(a, b), page.entries)
            assertNull(page.nextCursor)
            assertEquals(1, files.asked.count { it.endsWith(" c1") })
        }

    @Test
    fun an_entry_a_later_page_repeats_is_listed_once() =
        runTest {
            val files = FakeFiles()
            val a = FileEntry("a.kt", FileKind.FILE, 1)
            val b = FileEntry("b.kt", FileKind.FILE, 1)
            files.listings["" to null] = CommandResult.Ok(FileListing("", listOf(a), nextCursor = "c1"))
            files.listings["" to "c1"] = CommandResult.Ok(FileListing("", listOf(a, b)))
            val model = model(files)

            model.loadMore()

            val page = assertIs<Loadable.Ready<FolderPage>>(model.state.value.folder.listing).value
            assertEquals(listOf(a, b), page.entries)
        }

    @Test
    fun a_failed_page_keeps_the_entries_already_shown() =
        runTest {
            val files = FakeFiles()
            val a = FileEntry("a.kt", FileKind.FILE, 1)
            files.listings["" to null] = CommandResult.Ok(FileListing("", listOf(a), nextCursor = "c1"))
            files.listings["" to "c1"] = CommandResult.Offline
            val model = model(files)

            model.loadMore()

            val page = assertIs<Loadable.Ready<FolderPage>>(model.state.value.folder.listing).value
            assertEquals(listOf(a), page.entries)
            assertEquals(MorePage.Failed(Loadable.Failed(FileProblem.OFFLINE)), page.more)
        }

    @Test
    fun a_withheld_entry_opens_without_asking_for_its_contents() =
        runTest {
            val files = FakeFiles()
            val model = model(files)
            files.asked.clear()

            model.openEntry(FileEntry(".env", FileKind.FILE, 10, withheld = true))

            assertEquals(Loadable.Ready(FileBody.Withheld), (model.state.value.viewer as Viewer.File).body)
            assertEquals(emptyList(), files.asked)
        }

    @Test
    fun back_closes_the_viewer_then_climbs_folders_then_leaves() =
        runTest {
            val files = FakeFiles()
            files.contents["src/a.kt"] = CommandResult.Ok(FileContent("src/a.kt", 1, text = "x"))
            val model = model(files)
            model.selectTab(ProjectTab.FILES)
            model.openFolder("src")
            model.openFile("src/a.kt")

            assertTrue(model.back())
            assertNull(model.state.value.viewer)
            assertTrue(model.back())
            assertEquals("", model.state.value.folder.path)
            assertFalse(model.back())
        }

    @Test
    fun one_page_request_is_in_flight_however_often_the_end_row_asks() =
        runTest {
            val files = FakeFiles()
            val a = FileEntry("a.kt", FileKind.FILE, 1)
            files.listings["" to null] = CommandResult.Ok(FileListing("", listOf(a), nextCursor = "c1"))
            // A dispatcher that queues work, so the second call comes while the first is still on its way.
            val dispatcher = StandardTestDispatcher(testScheduler)
            val model = ProjectModel(files, "s-1", TestScope(dispatcher), dispatcher).also { it.start() }
            testScheduler.runCurrent()

            model.loadMore()
            model.loadMore()
            testScheduler.runCurrent()

            assertEquals(1, files.asked.count { it.endsWith(" c1") })
        }

    @Test
    fun a_patch_from_the_old_scope_never_lands_after_a_scope_switch() =
        runTest {
            val files = FakeFiles()
            files.diffs[DiffScope.HEAD to null] = CommandResult.Ok(GitDiff(DiffScope.HEAD, listOf(units)))
            val slowPatch = CompletableDeferred<CommandResult<GitDiff>>()
            files.held[DiffScope.HEAD to "src/Units.kt"] = slowPatch
            val slowStaged = CompletableDeferred<CommandResult<GitDiff>>()
            files.held[DiffScope.STAGED to null] = slowStaged
            val model = model(files)
            model.openChange(units)

            // The old patch arrives while the new scope's list is still on its way.
            model.setScope(DiffScope.STAGED)
            slowPatch.complete(CommandResult.Ok(GitDiff(DiffScope.HEAD, patch = unitsPatch)))
            assertEquals(Loadable.Loading, (model.state.value.viewer as Viewer.Change).body)

            slowStaged.complete(CommandResult.Ok(GitDiff(DiffScope.STAGED)))
            val viewer = assertIs<Viewer.Change>(model.state.value.viewer)
            assertEquals(Loadable.Ready(ChangeBody.Unchanged(canOpen = true)), viewer.body)
        }

    @Test
    fun retrying_the_viewer_asks_again_and_shows_the_new_answer() =
        runTest {
            val files = FakeFiles()
            files.contents["src/a.kt"] = CommandResult.Failed(FileErrorCodes.READ_TIMED_OUT, "x")
            val model = model(files)
            model.openFile("src/a.kt")
            assertEquals(
                Loadable.Failed(FileProblem.READ_TIMED_OUT),
                (model.state.value.viewer as Viewer.File).body,
            )

            files.contents["src/a.kt"] = CommandResult.Ok(FileContent("src/a.kt", 2, text = "ok"))
            model.retryViewer()

            assertIs<Loadable.Ready<FileBody>>((model.state.value.viewer as Viewer.File).body)
            assertEquals(2, files.asked.count { it == "read src/a.kt" })
        }

    @Test
    fun a_viewer_closed_while_it_loads_stays_closed() =
        runTest {
            val files = FakeFiles()
            files.diffs[DiffScope.HEAD to null] = CommandResult.Ok(GitDiff(DiffScope.HEAD, listOf(units)))
            val slowPatch = CompletableDeferred<CommandResult<GitDiff>>()
            files.held[DiffScope.HEAD to "src/Units.kt"] = slowPatch
            val model = model(files)
            model.openChange(units)

            model.closeViewer()
            slowPatch.complete(CommandResult.Ok(GitDiff(DiffScope.HEAD, patch = unitsPatch)))

            assertNull(model.state.value.viewer)
        }

    @Test
    fun a_card_path_that_leaves_the_project_is_never_offered_or_sent() =
        runTest {
            val files = FakeFiles()
            files.diffs[DiffScope.HEAD to null] = CommandResult.Failed(FileErrorCodes.NOT_A_REPO, "x")
            val model = model(files, changedPath = "../../etc/passwd")
            assertTrue(files.asked.none { "passwd" in it })

            model.openFile("src/../../x")
            assertEquals(Loadable.Failed(FileProblem.INVALID_PATH), (model.state.value.viewer as Viewer.File).body)
            assertTrue(files.asked.none { it.startsWith("read") })

            val inGit = model(FakeFiles(), changedPath = "~/.ssh/config")
            assertEquals(
                Loadable.Ready(ChangeBody.Unchanged(canOpen = false)),
                (inGit.state.value.viewer as Viewer.Change).body,
            )
        }

    @Test
    fun a_rate_limited_answer_keeps_how_long_to_wait() =
        runTest {
            val files = FakeFiles()
            files.diffs[DiffScope.HEAD to null] = CommandResult.RateLimited(retryAfterMs = 30_000)
            val model = model(files)

            assertEquals(Loadable.Failed(FileProblem.RATE_LIMITED, 30_000), model.state.value.changes.diff)
        }
}
