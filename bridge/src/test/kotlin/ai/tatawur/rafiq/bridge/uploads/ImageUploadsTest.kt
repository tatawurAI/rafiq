package ai.tatawur.rafiq.bridge.uploads

import ai.tatawur.rafiq.bridge.sessions.SessionException
import ai.tatawur.rafiq.protocol.api.ImageErrorCodes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours

/** The upload folder: what it takes, how long it keeps a file, and that a file is checked again before use. */
class ImageUploadsTest {
    @TempDir
    lateinit var root: Path

    private var nowMs = 1_000_000_000_000L
    private val dir: Path by lazy { root.resolve("rafiq").resolve("uploads") }

    private fun uploads(maxTotalBytes: Long = ImageUploads.MAX_TOTAL_BYTES) =
        ImageUploads(dir, Dispatchers.IO, maxTotalBytes = maxTotalBytes, nowMs = { nowMs }, thumbnail = {
            _,
            _,
            ->
            null
        })

    @Test
    fun an_upload_is_deleted_and_forgotten_once_a_day_has_passed() =
        runTest {
            val uploads = uploads().also { it.prepare() }
            val stored = uploads.store("ses_1", PNG)
            Files.setLastModifiedTime(stored.path, FileTime.fromMillis(nowMs))

            nowMs += 24.hours.inWholeMilliseconds
            uploads.sweep()

            assertFalse(stored.path.exists())
            val refused = assertFailsWith<SessionException.NotFound> { uploads.resolve("ses_1", listOf(stored.id)) }
            assertEquals(ImageErrorCodes.UNKNOWN_IMAGE, refused.code)
        }

    // The release bridge once shipped a Java runtime without javax.imageio: the thumbnail threw
    // NoClassDefFoundError, an Error, and every upload from the phone failed with a 500.
    @Test
    fun a_runtime_that_cannot_make_thumbnails_still_takes_the_upload() =
        runTest {
            val uploads =
                ImageUploads(dir, Dispatchers.IO, nowMs = { nowMs }, thumbnail = { _, _ ->
                    throw NoClassDefFoundError("javax/imageio/ImageIO")
                }).also { it.prepare() }

            val stored = uploads.store("ses_1", PNG)

            assertTrue(stored.path.exists())
            assertEquals(null, stored.thumbnail)
            assertEquals(listOf(stored.id), uploads.resolve("ses_1", listOf(stored.id)).map { it.stored.id })
        }

    // The sweep runs hourly, so an image can outlive its day by up to an hour on disk. It is refused all the same.
    @Test
    fun an_expired_upload_is_refused_before_the_next_sweep_deletes_it() =
        runTest {
            val uploads = uploads().also { it.prepare() }
            val stored = uploads.store("ses_1", PNG)

            nowMs += 24.hours.inWholeMilliseconds

            val refused = assertFailsWith<SessionException.NotFound> { uploads.resolve("ses_1", listOf(stored.id)) }
            assertEquals(ImageErrorCodes.UNKNOWN_IMAGE, refused.code)
        }

    @Test
    fun at_start_expired_files_of_an_earlier_run_go_and_younger_ones_and_other_files_stay() =
        runTest {
            Files.createDirectories(dir)
            val old = file("0123456789abcdef0123456789abcdef.png", ageHours = 25)
            val young = file("fedcba9876543210fedcba9876543210.jpg", ageHours = 1)
            val notOurs = file("notes.txt", ageHours = 100)

            uploads().prepare()

            assertFalse(old.exists())
            assertTrue(young.exists())
            assertTrue(notOurs.exists())
        }

    @Test
    fun the_folder_is_made_private_even_when_it_was_there_already() =
        runTest {
            Files.createDirectories(
                dir,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwxr-xr-x")),
            )

            uploads().prepare()

            assertEquals("rwx------", PosixFilePermissions.toString(Files.getPosixFilePermissions(dir)))
        }

    @Test
    fun a_symlink_in_place_of_the_folder_fails_the_start() =
        runTest {
            Files.createDirectories(dir.parent)
            Files.createSymbolicLink(dir, Files.createDirectory(root.resolve("elsewhere")))

            assertFailsWith<IllegalStateException> { uploads().prepare() }
        }

    @Test
    fun an_image_is_only_ever_sent_for_the_session_it_was_uploaded_to() =
        runTest {
            val uploads = uploads().also { it.prepare() }
            val stored = uploads.store("ses_1", PNG)

            assertEquals(
                stored.path,
                uploads
                    .resolve("ses_1", listOf(stored.id))
                    .single()
                    .image.path,
            )
            assertFailsWith<SessionException.NotFound> { uploads.resolve("ses_2", listOf(stored.id)) }
        }

    @Test
    fun a_file_swapped_for_a_link_after_the_upload_is_refused() =
        runTest {
            val uploads = uploads().also { it.prepare() }
            val stored = uploads.store("ses_1", PNG)
            val secret = root.resolve("token").also { it.writeBytes(PNG) }
            Files.delete(stored.path)
            Files.createSymbolicLink(stored.path, secret)

            assertFailsWith<SessionException.NotFound> { uploads.resolve("ses_1", listOf(stored.id)) }
        }

    @Test
    fun a_file_whose_contents_changed_after_the_upload_is_refused() =
        runTest {
            val uploads = uploads().also { it.prepare() }
            val stored = uploads.store("ses_1", PNG)
            stored.path.writeBytes(PNG + byteArrayOf(1))

            assertFailsWith<SessionException.NotFound> { uploads.resolve("ses_1", listOf(stored.id)) }
        }

    @Test
    fun an_upload_past_the_total_the_folder_may_hold_is_refused() =
        runTest {
            val uploads = uploads(maxTotalBytes = PNG.size * 2L).also { it.prepare() }
            uploads.store("ses_1", PNG)
            uploads.store("ses_1", PNG)

            val refused = assertFailsWith<ImageRefused> { uploads.store("ses_1", PNG) }

            assertEquals(ImageErrorCodes.UPLOADS_FULL, refused.code)
        }

    @Test
    fun each_type_is_told_by_its_first_bytes_and_a_riff_that_is_not_webp_is_refused() {
        assertEquals(ImageType.PNG, ImageType.sniff(PNG))
        assertEquals(ImageType.JPEG, ImageType.sniff(bytes(0xFF, 0xD8, 0xFF, 0xE0)))
        assertEquals(ImageType.GIF, ImageType.sniff("GIF89a....".toByteArray()))
        assertEquals(ImageType.WEBP, ImageType.sniff("RIFF\u0000\u0000\u0000\u0000WEBPVP8 ".toByteArray()))
        assertEquals(null, ImageType.sniff("RIFF\u0000\u0000\u0000\u0000WAVEfmt ".toByteArray()))
        assertEquals(null, ImageType.sniff("<svg xmlns=\"http://www.w3.org/2000/svg\"/>".toByteArray()))
    }

    @Test
    fun the_folder_is_under_the_cache_folder_xdg_names_or_under_dot_cache() {
        val home = Path.of("/home/someone")

        assertEquals(
            Path.of("/var/cache/someone/rafiq/uploads"),
            ImageUploads.defaultDir(mapOf("XDG_CACHE_HOME" to "/var/cache/someone"), home),
        )
        assertEquals(Path.of("/home/someone/.cache/rafiq/uploads"), ImageUploads.defaultDir(emptyMap(), home))
        assertEquals(
            Path.of("/home/someone/.cache/rafiq/uploads"),
            ImageUploads.defaultDir(mapOf("XDG_CACHE_HOME" to "relative/cache"), home),
        )
    }

    private fun file(
        name: String,
        ageHours: Int,
    ): Path {
        val path = dir.resolve(name).also { it.writeBytes(PNG) }
        Files.setLastModifiedTime(path, FileTime.fromMillis(nowMs - ageHours.hours.inWholeMilliseconds))
        return path
    }

    private companion object {
        fun bytes(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }

        val PNG = bytes(0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0, 0, 0, 13)
    }
}
