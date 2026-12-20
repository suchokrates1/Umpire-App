package pl.vestmedia.tennisreferee.data.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import pl.vestmedia.tennisreferee.data.api.MatchTimestamps
import pl.vestmedia.tennisreferee.data.api.dto.MatchConfigDto
import pl.vestmedia.tennisreferee.data.api.dto.MatchFinishReasonDto
import pl.vestmedia.tennisreferee.data.api.dto.PlayerStatsDto
import pl.vestmedia.tennisreferee.data.api.dto.ReconcileMatchItemDto
import pl.vestmedia.tennisreferee.data.api.dto.ReconcileMatchesRequestDto
import pl.vestmedia.tennisreferee.data.api.dto.ReconcileMatchesResponseDto
import pl.vestmedia.tennisreferee.data.api.dto.ReconcileScoreDto
import pl.vestmedia.tennisreferee.data.api.dto.ReconcileStatisticsDto
import pl.vestmedia.tennisreferee.data.api.dto.apiJson
import pl.vestmedia.tennisreferee.data.api.dto.toDto
import pl.vestmedia.tennisreferee.data.api.TennisApiService
import pl.vestmedia.tennisreferee.data.database.MatchEntity
import pl.vestmedia.tennisreferee.data.database.MatchSyncState
import pl.vestmedia.tennisreferee.data.repository.MatchHistoryRepository
import pl.vestmedia.tennisreferee.domain.match.model.MatchFinishReason
import pl.vestmedia.tennisreferee.utils.AppLogger
import retrofit2.Response
import java.io.IOException

/** How far back a finished match is still offered to the server. */
const val FINAL_SYNC_WINDOW_MS = 14L * 24 * 60 * 60 * 1000

const val RECONCILE_BATCH_SIZE = 50

interface FinalMatchSyncStore {
    suspend fun pendingMatches(): List<MatchEntity>
    suspend fun markReconciled(clientMatchUuid: String, syncState: MatchSyncState, serverMatchId: Int?)
}

interface MatchReconcileApi {
    suspend fun reconcile(request: ReconcileMatchesRequestDto): Response<ReconcileMatchesResponseDto>
}

data class ReconcileRun(
    val sent: Int,
    val updated: Int,
    val stopped: Boolean,
)

/**
 * Sends the tablet's final score for every finished match the server has not confirmed.
 * Live scoring still uses the outbox; this is a second, state-based pass.
 * One run at a time, so a flush and the network watcher cannot post the same rows twice.
 */
class MatchReconciler(
    private val store: FinalMatchSyncStore,
    private val api: MatchReconcileApi,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    private val isOnline: () -> Boolean = { true },
) {
    suspend fun reconcilePending(): ReconcileRun {
        if (!isOnline()) return ReconcileRun(sent = 0, updated = 0, stopped = false)
        return lock.withLock { reconcileLocked() }
    }

    private suspend fun reconcileLocked(): ReconcileRun {
        val notBefore = nowMs() - FINAL_SYNC_WINDOW_MS
        val pending = store.pendingMatches().filter { it.eligibleForReconcile(notBefore) }
        if (pending.isEmpty()) return ReconcileRun(sent = 0, updated = 0, stopped = false)

        var sent = 0
        var updated = 0
        for (batch in pending.chunked(RECONCILE_BATCH_SIZE)) {
            val request = ReconcileMatchesRequestDto(batch.map { it.toReconcileItem() })
            val response = try {
                api.reconcile(request)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: IOException) {
                AppLogger.info("Reconcile stopped, rows stay pending: ${error.message}")
                return ReconcileRun(sent, updated, stopped = true)
            } catch (error: Exception) {
                AppLogger.error("Reconcile", error)
                return ReconcileRun(sent, updated, stopped = true)
            }

            sent += batch.size
            if (!response.isSuccessful || leavesPending(response.code())) {
                AppLogger.info("Reconcile HTTP ${response.code()}, rows stay pending")
                return ReconcileRun(sent, updated, stopped = true)
            }

            val results = response.body()?.results.orEmpty()
            for (result in results) {
                val syncState = syncStateForReconcileStatus(result.status) ?: continue
                store.markReconciled(result.clientMatchUuid, syncState, result.matchId)
                updated++
            }
        }
        return ReconcileRun(sent, updated, stopped = false)
    }

    private fun leavesPending(code: Int): Boolean =
        code == 401 || code == 408 || code == 429 || code in 500..599 || code == 404

    companion object {
        private val lock = Mutex()
    }
}

/**
 * confirmed / applied / created all mean the server now has this final state.
 * conflict and rejected are kept so the tablet does not send the row again.
 */
fun syncStateForReconcileStatus(status: String): MatchSyncState? = when (status) {
    "confirmed", "applied", "created" -> MatchSyncState.CONFIRMED
    "conflict" -> MatchSyncState.CONFLICT
    "rejected" -> MatchSyncState.REJECTED
    else -> null
}

fun MatchEntity.eligibleForReconcile(notBeforeMs: Long): Boolean {
    val ended = matchEndTime ?: return false
    return syncState == MatchSyncState.PENDING &&
        !clientMatchUuid.isNullOrBlank() &&
        isCompleted &&
        ended >= notBeforeMs
}

fun MatchEntity.toReconcileItem(): ReconcileMatchItemDto {
    val side1 = player1FullName?.takeIf { it.isNotBlank() } ?: getPlayer1SideFullName()
    val side2 = player2FullName?.takeIf { it.isNotBlank() } ?: getPlayer2SideFullName()
    val reason = finishReason
        ?.let { runCatching { MatchFinishReason.valueOf(it) }.getOrNull() }
        ?: MatchFinishReason.NORMAL
    val config = matchConfigJson
        ?.takeIf { it.isNotBlank() }
        ?.let { runCatching { apiJson.decodeFromString(MatchConfigDto.serializer(), it) }.getOrNull() }
    return ReconcileMatchItemDto(
        clientMatchUuid = clientMatchUuid.orEmpty(),
        courtId = courtCode?.takeIf { it.isNotBlank() } ?: courtId.toString(),
        scheduleId = scheduleId,
        player1Name = side1,
        player2Name = side2,
        player1FullName = side1,
        player2FullName = side2,
        matchConfig = config,
        startedAt = matchStartTime.takeIf { it > 0L }?.let { MatchTimestamps.isoOffset(it) },
        endedAt = matchEndTime?.let { MatchTimestamps.isoOffset(it) },
        durationSeconds = (matchDuration.coerceAtLeast(0L) / 1000L)
            .coerceAtMost(Int.MAX_VALUE.toLong())
            .toInt(),
        finishReason = reason.toDto(),
        winnerName = winnerName,
        injuredPlayerName = injuredPlayerName,
        resultNote = resultNote,
        score = ReconcileScoreDto(
            player1Sets = player1Sets,
            player2Sets = player2Sets,
            setsHistory = setsHistory.map { it.toDto() }
        ),
        statistics = toReconcileStatistics(side1, side2, config?.statsMode)
    )
}

private fun MatchEntity.toReconcileStatistics(
    side1: String,
    side2: String,
    statsMode: String?,
): ReconcileStatisticsDto {
    return ReconcileStatisticsDto(
        player1Name = side1,
        player2Name = side2,
        player1Stats = playerStats(
            aces = player1Aces,
            doubleFaults = player1DoubleFaults,
            winners = player1Winners,
            forcedErrors = player1ForcedErrors,
            unforcedErrors = player1UnforcedErrors,
            firstServes = player1FirstServesTotal,
            firstServesIn = player1FirstServesIn
        ),
        player2Stats = playerStats(
            aces = player2Aces,
            doubleFaults = player2DoubleFaults,
            winners = player2Winners,
            forcedErrors = player2ForcedErrors,
            unforcedErrors = player2UnforcedErrors,
            firstServes = player2FirstServesTotal,
            firstServesIn = player2FirstServesIn
        ),
        matchDurationMs = matchDuration,
        winner = winnerName,
        statsMode = statsMode
    )
}

class RoomFinalMatchSyncStore(
    private val history: MatchHistoryRepository,
) : FinalMatchSyncStore {
    override suspend fun pendingMatches(): List<MatchEntity> = history.pendingFinalSync(notBeforeMs = 0L)

    override suspend fun markReconciled(
        clientMatchUuid: String,
        syncState: MatchSyncState,
        serverMatchId: Int?,
    ) {
        history.markReconciled(clientMatchUuid, syncState, serverMatchId)
    }
}

class RetrofitMatchReconcileApi(
    private val apiService: TennisApiService,
) : MatchReconcileApi {
    override suspend fun reconcile(request: ReconcileMatchesRequestDto): Response<ReconcileMatchesResponseDto> =
        apiService.reconcileMatches(request)
}

private fun playerStats(
    aces: Int,
    doubleFaults: Int,
    winners: Int,
    forcedErrors: Int,
    unforcedErrors: Int,
    firstServes: Int,
    firstServesIn: Int,
): PlayerStatsDto {
    val percentage = if (firstServes > 0) {
        ((firstServesIn.toFloat() / firstServes) * 100).toInt().toDouble()
    } else {
        0.0
    }
    return PlayerStatsDto(
        aces = aces,
        doubleFaults = doubleFaults,
        winners = winners,
        forcedErrors = forcedErrors,
        unforcedErrors = unforcedErrors,
        firstServes = firstServes,
        firstServesIn = firstServesIn,
        firstServePercentage = percentage
    )
}
