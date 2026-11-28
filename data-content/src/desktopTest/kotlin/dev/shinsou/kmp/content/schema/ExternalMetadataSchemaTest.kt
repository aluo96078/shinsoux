package dev.shinsou.kmp.content.schema

import app.cash.sqldelight.db.QueryResult
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.jdbc.sqlite.JdbcSqliteDriver
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * docs/architecture/0011 section 6.2: a database is marked with format 6 by the first commit of a manifest kept in a metadata blob. This
 * version opens 5 and 6 as they are; an app of before (it reads up to 5) refuses a database of 6 with the format in its message, before it
 * reads or changes a row, and keeps opening one of 5.
 */
class ExternalMetadataSchemaTest {
    private val driver: SqlDriver = JdbcSqliteDriver(JdbcSqliteDriver.IN_MEMORY)

    @AfterTest
    fun close() = driver.close()

    /** The content component as the apps before metadata blobs declared it. */
    private val olderApp = SchemaComponent(
        name = "content",
        version = ContentTransactionSchema.VERSION,
        create = {},
        unrecordedVersion = { null },
        versionStore = SchemaVersionStore.Singleton(TABLE_SCHEMA),
    )

    @Test
    fun anOlderAppOpensADatabaseWithoutMetadataBlobsAndRefusesOneWithThem() {
        ContentTransactionSchema.create(driver)
        assertEquals(5, format())
        assertNull(SchemaMigrator.tooNew(driver, listOf(olderApp)))
        SchemaMigrator.migrate(driver, olderApp)

        driver.execute(null, "UPDATE $TABLE_SCHEMA SET format_version = 6 WHERE singleton_id = 1", 0).value
        assertEquals(6, SchemaMigrator.tooNew(driver, listOf(olderApp))?.found)
        val refused = assertFailsWith<SchemaTooNewException> { SchemaMigrator.migrate(driver, olderApp) }
        assertTrue("format 6" in refused.message.orEmpty() && "up to 5" in refused.message.orEmpty(), refused.message)
        assertEquals(6, format(), "nothing was changed")

        // This version opens it, and leaves the mark.
        assertNull(SchemaMigrator.tooNew(driver, listOf(ContentTransactionSchema.component)))
        ContentTransactionSchema.create(driver)
        assertEquals(6, format())
    }

    @Test
    fun aComponentCannotReadBelowItsOwnVersion() {
        assertFailsWith<IllegalArgumentException> {
            SchemaComponent("x", 3, {}, unrecordedVersion = { null }, versionStore = SchemaVersionStore.Shared("x"), readsUpTo = 2)
        }
    }

    private fun format(): Long = driver.executeQuery(
        null,
        "SELECT format_version FROM $TABLE_SCHEMA WHERE singleton_id = 1",
        { cursor -> QueryResult.Value(if (cursor.next().value) cursor.getLong(0) ?: -1L else -1L) },
        0,
    ).value
}
