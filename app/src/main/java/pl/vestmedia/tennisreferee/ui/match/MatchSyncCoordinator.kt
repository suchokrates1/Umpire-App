package pl.vestmedia.tennisreferee.ui.match

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.serializerOrNull
import pl.vestmedia.tennisreferee.data.api.MatchApiPayloadFactory
import pl.vestmedia.tennisreferee.data.api.dto.apiJson
import pl.vestmedia.tennisreferee.data.api.TennisApiService
import pl.vestmedia.tennisreferee.data.model.MatchEventFactory
import pl.vestmedia.tennisreferee.domain.match.model.FinishMatchRequest
import pl.vestmedia.tennisreferee.domain.match.model.MatchFinishReason
import pl.vestmedia.tennisreferee.domain.match.model.MatchState
import pl.vestmedia.tennisreferee.data.repository.MatchHistoryRepository
import retrofit2.Response

class MatchSyncCoordinator(
    private val apiClient: MatchApiClient,
    private val matchHistorySaver: MatchHistorySaver,
    private val batteryInfoProvider: () -> MatchBatteryInfo,
    private val onSyncStatus: (SyncStatus) -> Unit,
    private val onBracketWarning: (warning: String, matchId: Int) -> Unit,
    private val retryDelay: RetryDelay = CoroutineRetryDelay,
    private val logger: MatchSyncLogger = AppLoggerMatchSyncLogger,
    private val onSyncDiagnostics: (SyncStatus, String?) -> Unit = { _, _ -> },
    private val outboxFlusher: MatchOutboxFlusher? = null,
    private val onFinishedMatchSaved: suspend () -> Unit = {},
) {
    constructor(
        apiService: TennisApiService,
        matchHistoryRepository: MatchHistoryRepository,
        batteryInfoProvider: () -> MatchBatteryInfo,
        onSyncStatus: (SyncStatus) -> Unit,
        onBracketWarning: (warning: String, matchId: Int) -> Unit,
        onSyncDiagnostics: (SyncStatus, String?) -> Unit = { _, _ -> },
        outboxFlusher: MatchOutboxFlusher? = null,
        onFinishedMatchSaved: suspend () -> Unit = {},
    ) : this(
        apiClient = RetrofitMatchApiClient(apiService),
        matchHistorySaver = RoomMatchHistorySaver(matchHistoryRepository),
        batteryInfoProvider = batteryInfoProvider,
        onSyncStatus = onSyncStatus,
        onBracketWarning = onBracketWarning,
        onSyncDiagnostics = onSyncDiagnostics,
        outboxFlusher = outboxFlusher,
        onFinishedMatchSaved = onFinishedMatchSaved,
    )

    suspend fun logMatchEvent(state: MatchState, eventType: String) {
        val event = try {
            val batteryInfo = batteryInfoProvider()
            MatchEventFactory.create(
                state = state,
                eventType = eventType,
                batteryLevel = batteryInfo.level,
                isCharging = batteryInfo.isCharging
            )
        } catch (e: Exception) {
            e.rethrowIfCancelled()
            logger.error("logMatchEvent", "$eventType: ${e.message}")
            return
        }

        try {
            val response = requestWithRetry("log $eventType") { apiClient.logMatchEvent(event) }
            if (!response.isSuccessful) {
                logger.error("logMatchEvent", "HTTP ${response.code()} for $eventType")
                enqueueIfRetryable(response.code(), state.clientMatchUuid, "EVENT", state.matchId, event)
            }
        } catch (e: Exception) {
            if (e !is CancellationException) logger.error("logMatchEvent", "$eventType: ${e.message}")
            enqueueToOutbox(state.clientMatchUuid, "EVENT", state.matchId, event)
            e.rethrowIfCancelled()
        }
    }

    suspend fun syncMatch(state: MatchState) {
        tryFlushOutbox()

        val payload = MatchApiPayloadFactory.toMatch(state)
        try {
            if (state.matchId == null) {
                val response = requestWithRetry("create match") { apiClient.createMatch(payload) }

                if (response.isSuccessful && response.body() != null) {
                    val created = response.body()!!
                    state.matchId = created.id
                    logger.api("createMatch", "OK id=${state.matchId} phase=${created.phase}")

                    created.bracketWarning?.let { warning ->
                        onBracketWarning(warning, created.id)
                    }
                } else {
                    logger.api("createMatch", "FAIL ${response.code()}")
                    enqueueIfRetryable(response.code(), state.clientMatchUuid, "CREATE", null, payload)
                }
            } else {
                val response = requestWithRetry("update match") {
                    apiClient.updateMatch(state.matchId!!, payload)
                }

                if (!response.isSuccessful) {
                    logger.api("updateMatch", "FAIL ${response.code()}")
                    enqueueIfRetryable(response.code(), state.clientMatchUuid, "UPDATE", state.matchId, payload)
                }
            }
        } catch (e: Exception) {
            if (e !is CancellationException) logger.error("syncMatchWithServer", e)
            enqueueToOutbox(
                state.clientMatchUuid,
                if (state.matchId == null) "CREATE" else "UPDATE",
                state.matchId,
                payload
            )
            e.rethrowIfCancelled()
        }
    }

    suspend fun finalizeMatch(
        state: MatchState,
        finishRequest: FinishMatchRequest = MatchApiPayloadFactory.toFinishRequest(state)
    ) {
        val request = MatchApiPayloadFactory.finishRequestWithClock(state, finishRequest)
        tryFlushOutbox()

        try {
            try {
                if (state.matchId == null) {
                    val matchPayload = MatchApiPayloadFactory.toMatch(state)
                    val response = requestWithRetry("create final match") { apiClient.createMatch(matchPayload) }
                    if (response.isSuccessful && response.body() != null) {
                        state.matchId = response.body()!!.id
                        logger.api("createFinalMatch", "OK id=${state.matchId}")
                    } else {
                        enqueueIfRetryable(response.code(), state.clientMatchUuid, "CREATE", null, matchPayload)
                    }
                }

                state.matchId?.let { matchId ->
                    val updatePayload = MatchApiPayloadFactory.toMatch(state)
                    val response = requestWithRetry("sync final state") { apiClient.updateMatch(matchId, updatePayload) }
                    if (!response.isSuccessful) {
                        enqueueIfRetryable(response.code(), state.clientMatchUuid, "UPDATE", matchId, updatePayload)
                    }
                }
            } catch (e: Exception) {
                if (e !is CancellationException) logger.error("finalizeMatch", "sync final state: ${e.message}")
                enqueueToOutbox(
                    state.clientMatchUuid,
                    if (state.matchId == null) "CREATE" else "UPDATE",
                    state.matchId,
                    MatchApiPayloadFactory.toMatch(state)
                )
                e.rethrowIfCancelled()
            }

            if (state.matchId == null) {
                logger.error("finalizeMatch", "match id missing after final sync — queueing FINISH/STATS behind CREATE")
            }

            try {
                val batteryInfo = batteryInfoProvider()
                val event = MatchEventFactory.create(
                    state = state,
                    eventType = "match_end",
                    batteryLevel = batteryInfo.level,
                    isCharging = batteryInfo.isCharging
                )
                val response = requestWithRetry("match_end event") { apiClient.logMatchEvent(event) }
                if (!response.isSuccessful) {
                    enqueueIfRetryable(response.code(), state.clientMatchUuid, "EVENT", state.matchId, event)
                }
            } catch (e: Exception) {
                e.rethrowIfCancelled()
                logger.error("finalizeMatch", "match_end event: ${e.message}")
            }

            val finishMatchId = state.matchId
            if (finishMatchId != null) {
                try {
                    val response = requestWithRetry("finish match") { apiClient.finishMatch(finishMatchId, request) }
                    if (!response.isSuccessful) {
                        enqueueIfRetryable(response.code(), state.clientMatchUuid, "FINISH", finishMatchId, request)
                    }
                } catch (e: Exception) {
                    if (e !is CancellationException) logger.error("finalizeMatch", "finish: ${e.message}")
                    enqueueToOutbox(state.clientMatchUuid, "FINISH", finishMatchId, request)
                    e.rethrowIfCancelled()
                }
            } else {
                // CREATE is waiting in the outbox (e.g. 401 before the first server id).
                // FINISH must sit behind it with a null serverMatchId so flush can propagate the id.
                enqueueToOutbox(state.clientMatchUuid, "FINISH", null, request)
            }

            if (request.finishReason != MatchFinishReason.TEST) MatchApiPayloadFactory.toStatisticsRequest(state)?.let { statisticsRequest ->
                if (state.matchId == null) {
                    enqueueToOutbox(state.clientMatchUuid, "STATS", null, statisticsRequest)
                } else {
                    try {
                        val response = requestWithRetry("send statistics") { apiClient.sendMatchStatistics(statisticsRequest) }
                        if (!response.isSuccessful) {
                            enqueueIfRetryable(response.code(), state.clientMatchUuid, "STATS", state.matchId, statisticsRequest)
                        }
                    } catch (e: Exception) {
                        if (e !is CancellationException) logger.error("finalizeMatch", "statistics: ${e.message}")
                        enqueueToOutbox(state.clientMatchUuid, "STATS", state.matchId, statisticsRequest)
                        e.rethrowIfCancelled()
                    }
                }
            }
        } catch (e: Exception) {
            e.rethrowIfCancelled()
            logger.error("finalizeMatch", "overall: ${e.message}")
        }

        if (request.finishReason != MatchFinishReason.TEST) {
            try {
                matchHistorySaver.saveMatch(state)
            } catch (e: Exception) {
                e.rethrowIfCancelled()
                logger.error("finalizeMatch", "local save: ${e.message}")
                return
            }
            try {
                onFinishedMatchSaved()
            } catch (e: Exception) {
                e.rethrowIfCancelled()
                logger.error("finalizeMatch", "reconcile: ${e.message}")
            }
        }
    }

    private suspend fun <T> requestWithRetry(
        operation: String,
        maxAttempts: Int = 3,
        call: suspend () -> Response<T>
    ): Response<T> {
        updateSyncStatus(SyncStatus.SYNCING)
        var lastException: Exception? = null
        var lastResponse: Response<T>? = null

        repeat(maxAttempts) { attempt ->
            try {
                val response = call()
                if (response.isSuccessful) {
                    updateSyncStatus(SyncStatus.SYNCED)
                    return response
                }

                lastResponse = response
                if (!response.shouldRetry()) {
                    updateSyncStatus(SyncStatus.FAILED, "$operation: HTTP ${response.code()}")
                    return response
                }
                logger.api(operation, "retryable HTTP ${response.code()} attempt=${attempt + 1}")
            } catch (e: Exception) {
                e.rethrowIfCancelled()
                lastException = e
                logger.error(operation, "attempt=${attempt + 1}: ${e.message}")
            }

            if (attempt < maxAttempts - 1) {
                retryDelay.waitBeforeNextAttempt(attempt + 1)
            }
        }

        val errorMessage = lastException?.message
            ?: lastResponse?.let { "HTTP ${it.code()}" }
            ?: "$operation failed"
        updateSyncStatus(SyncStatus.OFFLINE, "$operation: $errorMessage")
        lastResponse?.let { return it }
        throw lastException ?: IllegalStateException("$operation failed")
    }

    private fun updateSyncStatus(status: SyncStatus, errorMessage: String? = null) {
        onSyncStatus(status)
        onSyncDiagnostics(status, errorMessage)
    }

    /** Cancellation means the caller went away, not that the network failed: let it through. */
    private fun Exception.rethrowIfCancelled() {
        if (this is CancellationException) throw this
    }

    private fun Response<*>.shouldRetry(): Boolean = isRetryable(code())

    private fun isRetryable(code: Int): Boolean = code in 500..599 || code == 408 || code == 429

    /** Sends what is waiting in the outbox; safe to call when there is nothing. */
    suspend fun flushOutbox() = tryFlushOutbox()

    private suspend fun tryFlushOutbox() {
        try {
            outboxFlusher?.flushPending()
        } catch (e: Exception) {
            e.rethrowIfCancelled()
            logger.error("outboxFlush", e)
        }
    }

    private suspend fun enqueueToOutbox(
        clientMatchUuid: String,
        type: String,
        serverMatchId: Int?,
        payload: Any
    ) {
        try {
            // A cancelled caller is exactly when this matters: what was in flight must land somewhere.
            withContext(NonCancellable) {
                outboxFlusher?.enqueue(clientMatchUuid, type, serverMatchId, payloadJson(payload))
            }
        } catch (e: Exception) {
            logger.error("outboxEnqueue", "Failed to enqueue $type: ${e.message}")
        }
    }

    @OptIn(ExperimentalSerializationApi::class)
    private fun payloadJson(payload: Any): String {
        val serializer = apiJson.serializersModule.serializerOrNull(payload.javaClass)
            ?: error("${payload.javaClass.simpleName} is not @Serializable and cannot wait in the outbox")
        @Suppress("UNCHECKED_CAST")
        return apiJson.encodeToString(serializer as SerializationStrategy<Any>, payload)
    }

    private suspend fun enqueueIfRetryable(
        code: Int,
        clientMatchUuid: String,
        type: String,
        serverMatchId: Int?,
        payload: Any
    ) {
        if (isRetryable(code) || waitsForCourtSession(code, type)) {
            enqueueToOutbox(clientMatchUuid, type, serverMatchId, payload)
        }
    }

    /**
     * A 401 means the court session ran out, not that the request is wrong: the score,
     * the finish and the statistics wait in the outbox for the next PIN. Point events
     * are left out, they only repaint the live view and the queued score supersedes them.
     */
    private fun waitsForCourtSession(code: Int, type: String): Boolean =
        code == 401 && type != "EVENT"
}
