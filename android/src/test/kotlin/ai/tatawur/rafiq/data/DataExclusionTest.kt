package ai.tatawur.rafiq.data

import org.junit.jupiter.api.Test
import org.w3c.dom.Element
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * Rafiq's local data, the pairing token included, never leaves your phone through a cloud backup or a
 * device-to-device transfer. These read the manifest and the rules files as the build packages them, so a rule that
 * is dropped, narrowed or no longer referenced fails here.
 */
class DataExclusionTest {
    private val res = File("src/main/res/xml")

    @Test
    fun the_manifest_turns_backup_off_and_points_at_both_rules_files() {
        val manifest = parse(File("src/main/AndroidManifest.xml"))
        val application = manifest.getElementsByTagName("application").item(0) as Element

        assertEquals("false", application.getAttribute("android:allowBackup"))
        assertEquals("@xml/data_extraction_rules", application.getAttribute("android:dataExtractionRules"))
        assertEquals("@xml/backup_rules", application.getAttribute("android:fullBackupContent"))
    }

    @Test
    fun cloud_backup_and_device_transfer_each_exclude_every_domain_whole() {
        val rules = parse(res.resolve("data_extraction_rules.xml"))

        for (section in listOf("cloud-backup", "device-transfer")) {
            val element = assertNotNull(rules.getElementsByTagName(section).item(0) as? Element, "$section is missing")
            assertExcludesEverything(section, element)
        }
    }

    @Test
    fun the_older_backup_rules_exclude_every_domain_whole() {
        assertExcludesEverything("full-backup-content", parse(res.resolve("backup_rules.xml")))
    }

    private fun assertExcludesEverything(
        what: String,
        rules: Element,
    ) {
        assertEquals(0, rules.getElementsByTagName("include").length, "$what includes something")
        val excluded =
            elements(rules, "exclude")
                .filter { it.getAttribute("path") == "." }
                .map { it.getAttribute("domain") }
                .toSet()
        assertEquals(ALL_DOMAINS, excluded, "$what does not exclude every domain whole")
    }

    private fun elements(
        parent: Element,
        tag: String,
    ): List<Element> {
        val nodes = parent.getElementsByTagName(tag)
        return (0 until nodes.length).map { nodes.item(it) as Element }
    }

    private fun parse(file: File): Element =
        DocumentBuilderFactory
            .newInstance()
            .newDocumentBuilder()
            .parse(file)
            .documentElement

    private companion object {
        // Every domain the backup and transfer rules know, including device-protected storage.
        val ALL_DOMAINS =
            setOf(
                "root",
                "file",
                "database",
                "sharedpref",
                "external",
                "device_root",
                "device_file",
                "device_database",
                "device_sharedpref",
            )
    }
}
