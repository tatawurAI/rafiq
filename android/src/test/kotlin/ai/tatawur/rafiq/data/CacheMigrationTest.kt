package ai.tatawur.rafiq.data

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Test
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import kotlin.test.assertEquals

/**
 * An update of the app migrates the cache it finds and keeps its cached histories. Each migration runs on SQLite
 * against the schema Room wrote for the version before, and must end with the tables Room expects of the next.
 */
class CacheMigrationTest {
    @Test
    fun a_version_1_cache_gains_the_fold_snapshots_and_keeps_its_events() {
        sqlite().use { db ->
            db.create(schema(1))
            db.run(
                "INSERT INTO events (session_id, seq, ts_ms, payload_json) " +
                    "VALUES ('ses_weather', 1, 1765584000000, '{\"type\":\"file_changed\",\"path\":\"a.kt\"}')",
            )

            CacheDatabase.MIGRATION_1_2_SQL.forEach { db.run(it) }

            assertEquals(sqlite().use { it.create(schema(2)).tables() }, db.tables())
            assertEquals(1, db.count("SELECT COUNT(*) FROM events WHERE session_id = 'ses_weather'"))
        }
    }

    private fun sqlite(): Connection = DriverManager.getConnection("jdbc:sqlite::memory:")

    private fun schema(version: Int): JsonObject =
        Json
            .parseToJsonElement(File("schemas/ai.tatawur.rafiq.data.CacheDatabase/$version.json").readText())
            .jsonObject
            .getValue("database")
            .jsonObject

    /** The tables of [schema] as Room creates them for a new install. */
    private fun Connection.create(schema: JsonObject): Connection =
        apply {
            for (entity in schema.getValue("entities").jsonArray.map { it.jsonObject }) {
                val table = entity.getValue("tableName").jsonPrimitive.content
                run(
                    entity
                        .getValue("createSql")
                        .jsonPrimitive.content
                        .replace("\${TABLE_NAME}", table),
                )
            }
        }

    /** Each table with its columns as Room checks them: name, type, not null, default and place in the key. */
    private fun Connection.tables(): Map<String, List<List<String?>>> {
        val names = query("SELECT name FROM sqlite_master WHERE type = 'table' ORDER BY name") { it.getString(1) }
        return names.associateWith { table ->
            query("PRAGMA table_info(`$table`)") { row -> (2..6).map { row.getString(it) } }
        }
    }

    private fun Connection.run(sql: String) {
        createStatement().use { it.execute(sql) }
    }

    private fun Connection.count(sql: String): Int = query(sql) { it.getInt(1) }.single()

    private fun <T> Connection.query(
        sql: String,
        row: (java.sql.ResultSet) -> T,
    ): List<T> =
        createStatement().use { statement ->
            statement.executeQuery(sql).use { rows ->
                buildList { while (rows.next()) add(row(rows)) }
            }
        }
}
