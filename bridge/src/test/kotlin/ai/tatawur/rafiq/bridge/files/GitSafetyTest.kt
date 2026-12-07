package ai.tatawur.rafiq.bridge.files

import ai.tatawur.rafiq.bridge.server.git
import ai.tatawur.rafiq.bridge.server.write
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** The checks on a repository that the route tests cannot reach with the folder rules a bridge is started with. */
class GitSafetyTest {
    @TempDir
    lateinit var dir: Path

    @Test
    fun a_worktree_of_a_bare_repository_the_phone_may_not_read_is_refused() {
        val source = Files.createDirectories(dir.resolve("source"))
        git(source, "init", "-q", "-b", "main")
        write(source, "README.md", "# Weather\n")
        git(source, "add", "-A")
        git(source, "commit", "-q", "-m", "Start")
        val shared = Files.createDirectories(dir.resolve("shared"))
        git(shared, "clone", "-q", "--bare", source.toString(), "secret.git")
        val bare = shared.resolve("secret.git").toRealPath()
        val worktree = dir.resolve("weather-app")
        git(bare, "worktree", "add", "-q", "-b", "feature", worktree.toString())
        val root = worktree.toRealPath()
        val gitDir = bare.resolve("worktrees/weather-app")

        // The bare repository's folder may be read, but the repository itself, which is its git folder, may not.
        fun refusal(allowed: (Path) -> Boolean) = GitSafety.refusal(root, root, gitDir, bare, allowed)

        assertEquals(null, refusal { true })
        assertNotNull(refusal { it != bare })
    }
}
