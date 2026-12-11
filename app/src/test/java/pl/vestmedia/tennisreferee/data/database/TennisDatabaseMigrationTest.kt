package pl.vestmedia.tennisreferee.data.database

import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import pl.vestmedia.tennisreferee.startup.StartupTestApp

/**
 * Rows saved before final-state sync have no client id and must stay CONFIRMED,
 * so the reconciler does not invent a match the server already stored.
 */
@RunWith(RobolectricTestRunner::class)
@Config(application = StartupTestApp::class, sdk = [34])
class TennisDatabaseMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        TennisDatabase::class.java,
    )

    @Test
    fun migrate3To4KeepsTheScoreAndDoesNotResendOldRows() {
        val db = helper.createDatabase(TEST_DB, 3)
        val player = """{"id":1,"name":"Ada Example","firstName":"Ada","lastName":"Example"}"""
        val opponent = """{"id":2,"name":"Nils Example","firstName":"Nils","lastName":"Example"}"""
        db.execSQL(
            "INSERT INTO matches (courtId, courtName, matchStartTime, matchEndTime, matchDuration, " +
                "player1, player2, isDoubles, isMixedDoubles, player1Sets, player2Sets, setsHistory, " +
                "player1Aces, player1DoubleFaults, player1Winners, player1ForcedErrors, player1UnforcedErrors, " +
                "player1FirstServesIn, player1FirstServesTotal, player1SecondServesIn, player1SecondServesTotal, " +
                "player2Aces, player2DoubleFaults, player2Winners, player2ForcedErrors, player2UnforcedErrors, " +
                "player2FirstServesIn, player2FirstServesTotal, player2SecondServesIn, player2SecondServesTotal, " +
                "isCompleted, winnerId) VALUES (" +
                "4, 'Court 4', 1000, 5000, 4000, ?, ?, 0, 0, 2, 0, '[]', " +
                "0, 0, 0, 0, 0, 0, 0, 0, 0, " +
                "0, 0, 0, 0, 0, 0, 0, 0, 0, " +
                "1, 1)",
            arrayOf(player, opponent),
        )
        db.close()

        val migrated = helper.runMigrationsAndValidate(TEST_DB, 4, true, TennisDatabase.MIGRATION_3_4)
        val cursor = migrated.query(
            "SELECT syncState, clientMatchUuid, courtName, player1Sets, winnerId FROM matches"
        )
        assertTrue(cursor.moveToFirst())
        assertEquals("CONFIRMED", cursor.getString(0))
        assertTrue(cursor.isNull(1))
        assertEquals("Court 4", cursor.getString(2))
        assertEquals(2, cursor.getInt(3))
        assertEquals(1, cursor.getInt(4))
        cursor.close()
        migrated.close()
    }

    companion object {
        private const val TEST_DB = "migration-3-to-4"
    }
}
