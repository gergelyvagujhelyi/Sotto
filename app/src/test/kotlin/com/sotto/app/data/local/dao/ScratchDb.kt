package com.sotto.app.data.local.dao

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement

/**
 * The app's newest database schema, empty and in memory, to run a DAO's own SQL on: SQLite's JVM
 * driver here, the same SQL as the app's SQLCipher runs on a phone. Room doesn't run in a unit
 * test, so a DAO keeps the SQL to be tested in a constant that its @Query and the test both use.
 */
internal class ScratchDb : AutoCloseable {
    private val conn: Connection = DriverManager.getConnection("jdbc:sqlite::memory:")
    private val columns = HashMap<String, List<JsonObject>>()

    init {
        val dir = File("schemas/com.sotto.app.data.local.AppDatabase")
        // Gradle runs unit tests in the app module's folder, where Room exports the schemas.
        val newest = dir.listFiles().orEmpty().mapNotNull { it.nameWithoutExtension.toIntOrNull() }.maxOrNull()
            ?: error("No database schema in ${dir.absolutePath}")
        val entities = Json.parseToJsonElement(File(dir, "$newest.json").readText())
            .jsonObject["database"]!!.jsonObject["entities"]!!.jsonArray.map { it.jsonObject }
        conn.createStatement().use { st ->
            for (entity in entities) {
                val table = entity["tableName"]!!.jsonPrimitive.content
                columns[table] = entity["fields"]!!.jsonArray.map { it.jsonObject }
                st.execute(entity["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                (entity["indices"] as? JsonArray)?.forEach {
                    st.execute(it.jsonObject["createSql"]!!.jsonPrimitive.content.replace("\${TABLE_NAME}", table))
                }
            }
        }
    }

    /**
     * Adds a row to [table]: [values] by column, and every other column empty (null where it may
     * be). Rows get their rowid in the order they are added, as messages do in the order they arrive.
     */
    fun insert(table: String, vararg values: Pair<String, Any?>) {
        val given = values.toMap()
        val fields = columns.getValue(table)
        val names = fields.map { it["columnName"]!!.jsonPrimitive.content }
        require(names.containsAll(given.keys)) { "$table has no column ${given.keys - names.toSet()}" }
        val row = fields.map { field ->
            val name = field["columnName"]!!.jsonPrimitive.content
            when {
                name in given -> given[name]
                !(field["notNull"]?.jsonPrimitive?.boolean == true) -> null
                else -> when (field["affinity"]!!.jsonPrimitive.content) {
                    "INTEGER" -> 0
                    "REAL" -> 0.0
                    "BLOB" -> ByteArray(0)
                    else -> ""
                }
            }
        }
        val sql = "INSERT INTO `$table` (${names.joinToString(", ") { "`$it`" }}) VALUES (${row.joinToString(", ") { "?" }})"
        conn.prepareStatement(sql).use { st ->
            row.forEachIndexed { i, value -> st.setObject(i + 1, value) }
            st.executeUpdate()
        }
    }

    /** Runs a DAO's SELECT with [args] by parameter name: its rows, each the list of its columns (whole numbers as Long). */
    fun query(sql: String, vararg args: Pair<String, Any?>): List<List<Any?>> = prepared(sql, args.toMap()) { st ->
        st.executeQuery().use { rs ->
            val count = rs.metaData.columnCount
            buildList {
                while (rs.next()) add((1..count).map { i -> rs.getObject(i).let { if (it is Int || it is Short || it is Byte) (it as Number).toLong() else it } })
            }
        }
    }

    /** Runs a DAO's UPDATE or DELETE with [args] by parameter name: how many rows it changed. */
    fun run(sql: String, vararg args: Pair<String, Any?>): Int = prepared(sql, args.toMap()) { it.executeUpdate() }

    /** As Room does: every `:name` becomes a `?` bound to the argument of that name, a list one `?` per value. */
    private fun <T> prepared(sql: String, args: Map<String, Any?>, use: (PreparedStatement) -> T): T {
        val bound = mutableListOf<Any?>()
        val positional = PARAMETER.replace(sql) { match ->
            val name = match.groupValues[1]
            require(name in args) { "No argument for :$name" }
            when (val value = args[name]) {
                is Collection<*> -> { bound.addAll(value); value.joinToString(", ") { "?" } }
                else -> { bound.add(value); "?" }
            }
        }
        return conn.prepareStatement(positional).use { st ->
            bound.forEachIndexed { i, value -> st.setObject(i + 1, value) }
            use(st)
        }
    }

    override fun close() = conn.close()

    private companion object {
        // None of the SQL run here has a colon inside a quoted text.
        val PARAMETER = Regex(":([A-Za-z_][A-Za-z0-9_]*)")
    }
}
