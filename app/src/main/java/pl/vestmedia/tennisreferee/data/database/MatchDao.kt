package pl.vestmedia.tennisreferee.data.database

import androidx.room.*
import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object dla meczów
 */
@Dao
interface MatchDao {
    
    @Query("SELECT * FROM matches ORDER BY matchStartTime DESC")
    fun getAllMatches(): Flow<List<MatchEntity>>
    
    @Query("SELECT * FROM matches WHERE id = :matchId")
    suspend fun getMatchById(matchId: Long): MatchEntity?
    
    @Query("SELECT COUNT(*) FROM matches")
    suspend fun getMatchCount(): Int
    
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMatch(match: MatchEntity): Long
    
    @Delete
    suspend fun deleteMatch(match: MatchEntity)

    @Query("DELETE FROM matches")
    suspend fun deleteAllMatches()

    @Query(
        "SELECT * FROM matches WHERE syncState = 'PENDING' AND clientMatchUuid IS NOT NULL " +
            "AND matchEndTime IS NOT NULL AND matchEndTime >= :notBeforeMs ORDER BY matchEndTime ASC"
    )
    suspend fun getPendingFinalSync(notBeforeMs: Long): List<MatchEntity>

    @Query("SELECT COUNT(*) FROM matches WHERE syncState = 'PENDING'")
    fun observePendingCount(): Flow<Int>

    @Query(
        "UPDATE matches SET syncState = :syncState, serverMatchId = :serverMatchId " +
            "WHERE clientMatchUuid = :clientMatchUuid"
    )
    suspend fun updateSyncState(clientMatchUuid: String, syncState: String, serverMatchId: Int)

    @Query("UPDATE matches SET syncState = :syncState WHERE clientMatchUuid = :clientMatchUuid")
    suspend fun updateSyncStateOnly(clientMatchUuid: String, syncState: String)
}
