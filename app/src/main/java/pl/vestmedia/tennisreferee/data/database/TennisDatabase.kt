package pl.vestmedia.tennisreferee.data.database

import android.content.Context
import androidx.room.Database
import androidx.room.migration.Migration
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.sqlite.db.SupportSQLiteDatabase

/**
 * Room Database dla aplikacji
 */
@Database(
    entities = [MatchEntity::class, OutboxMutationEntity::class],
    version = 4,
    exportSchema = true
)
@TypeConverters(Converters::class)
abstract class TennisDatabase : RoomDatabase() {
    
    abstract fun matchDao(): MatchDao
    abstract fun outboxMutationDao(): OutboxMutationDao
    
    companion object {
        @Volatile
        private var INSTANCE: TennisDatabase? = null

        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE matches ADD COLUMN player3 TEXT")
                db.execSQL("ALTER TABLE matches ADD COLUMN player4 TEXT")
                db.execSQL("ALTER TABLE matches ADD COLUMN isDoubles INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE matches ADD COLUMN isMixedDoubles INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE matches ADD COLUMN umpireName TEXT")
            }
        }

        private val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS outbox_mutations (" +
                    "id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                    "clientMatchUuid TEXT NOT NULL, " +
                    "type TEXT NOT NULL, " +
                    "payloadJson TEXT NOT NULL, " +
                    "serverMatchId INTEGER, " +
                    "createdAt INTEGER NOT NULL, " +
                    "attempts INTEGER NOT NULL, " +
                    "lastError TEXT, " +
                    "status TEXT NOT NULL)"
                )
            }
        }

        /**
         * Final-state sync columns. Existing rows become CONFIRMED with a null
         * clientMatchUuid so they are never sent to reconcile.
         */
        internal val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE matches ADD COLUMN clientMatchUuid TEXT")
                db.execSQL("ALTER TABLE matches ADD COLUMN serverMatchId INTEGER")
                db.execSQL("ALTER TABLE matches ADD COLUMN syncState TEXT NOT NULL DEFAULT 'CONFIRMED'")
                db.execSQL("ALTER TABLE matches ADD COLUMN finishReason TEXT")
                db.execSQL("ALTER TABLE matches ADD COLUMN winnerName TEXT")
                db.execSQL("ALTER TABLE matches ADD COLUMN scheduleId INTEGER")
                db.execSQL("ALTER TABLE matches ADD COLUMN courtCode TEXT")
                db.execSQL("ALTER TABLE matches ADD COLUMN matchConfigJson TEXT")
                db.execSQL("ALTER TABLE matches ADD COLUMN injuredPlayerName TEXT")
                db.execSQL("ALTER TABLE matches ADD COLUMN resultNote TEXT")
                db.execSQL("ALTER TABLE matches ADD COLUMN player1FullName TEXT")
                db.execSQL("ALTER TABLE matches ADD COLUMN player2FullName TEXT")
            }
        }
        
        fun getDatabase(context: Context): TennisDatabase {
            return INSTANCE ?: synchronized(this) {
                val instance = Room.databaseBuilder(
                    context.applicationContext,
                    TennisDatabase::class.java,
                    "tennis_referee_database"
                )
                    .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
                    .build()
                INSTANCE = instance
                instance
            }
        }
    }
}
