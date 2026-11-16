package com.robin.app

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import com.robin.app.data.AppDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class RoomMigrationTest {

    private val testDbName = "migration-test.db"

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java
    )

    @Test
    fun testMigration1To2PreservesData() {
        // 1. Create database in version 1 schema and insert test item
        helper.createDatabase(testDbName, 1).apply {
            execSQL(
                "INSERT INTO transcriptions (id, text, timestamp, engine, durationSecs, isFavorite) " +
                        "VALUES (1, 'Texto v1 de prueba', 1700000000000, 'Android (Voz)', 5, 1)"
            )
            close()
        }

        // 2. Run migration 1 -> 2 and validate v2 schema
        val migratedDb = helper.runMigrationsAndValidate(testDbName, 2, true, AppDatabase.MIGRATION_1_2)

        // 3. Verify columns and preserved data
        migratedDb.query("SELECT * FROM transcriptions WHERE id = 1").use { cursor ->
            assertTrue("Cursor must have at least 1 record", cursor.moveToFirst())

            val idCol = cursor.getColumnIndex("id")
            val textCol = cursor.getColumnIndex("text")
            val engineCol = cursor.getColumnIndex("engine")
            val sourceCol = cursor.getColumnIndex("source")
            val langCol = cursor.getColumnIndex("language")
            val audioPathCol = cursor.getColumnIndex("audioPath")

            assertTrue("Column 'source' must exist in v2", sourceCol != -1)
            assertTrue("Column 'language' must exist in v2", langCol != -1)
            assertTrue("Column 'audioPath' must exist in v2", audioPathCol != -1)

            assertEquals(1L, cursor.getLong(idCol))
            assertEquals("Texto v1 de prueba", cursor.getString(textCol))
            assertEquals("Android (Voz)", cursor.getString(engineCol))
            assertEquals("app", cursor.getString(sourceCol))
            assertEquals("es", cursor.getString(langCol))
            assertTrue(cursor.isNull(audioPathCol))
        }
    }
}
