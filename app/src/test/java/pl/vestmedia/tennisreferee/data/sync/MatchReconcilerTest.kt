package pl.vestmedia.tennisreferee.data.sync

import java.io.IOException
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import pl.vestmedia.tennisreferee.data.api.MatchApiPayloadFactory
import pl.vestmedia.tennisreferee.data.api.dto.FinishMatchRequestDto
import pl.vestmedia.tennisreferee.data.api.dto.MatchDto
import pl.vestmedia.tennisreferee.data.api.dto.ReconcileMatchItemDto
import pl.vestmedia.tennisreferee.data.api.dto.ReconcileMatchesRequestDto
import pl.vestmedia.tennisreferee.data.api.dto.ReconcileMatchesResponseDto
import pl.vestmedia.tennisreferee.data.api.dto.ReconcileResultDto
import pl.vestmedia.tennisreferee.data.api.dto.apiJson
import pl.vestmedia.tennisreferee.data.api.dto.toDto
import pl.vestmedia.tennisreferee.domain.match.model.MatchFinishReason
import pl.vestmedia.tennisreferee.domain.match.model.MatchState
import pl.vestmedia.tennisreferee.data.database.MatchEntity
import pl.vestmedia.tennisreferee.data.database.MatchSyncState
import pl.vestmedia.tennisreferee.data.model.Player
import pl.vestmedia.tennisreferee.domain.match.model.SetScore
import retrofit2.Response

class MatchReconcilerTest {
    private val now = 1_700_000_000_000L

    @Test
    fun eachServerStatusBecomesTheLocalSyncStateAndKeepsTheMatchId() = runBlocking {
        val rows = listOf(
            row("confirmed", 1),
            row("applied", 2),
            row("created", 3),
            row("conflict", 4),
            row("rejected", 5),
            row("unknown", 6),
        )
        val store = FakeStore(rows)
        val api = FakeApi { request ->
            Response.success(
                ReconcileMatchesResponseDto(
                    request.matches.map { item ->
                        ReconcileResultDto(
                            clientMatchUuid = item.clientMatchUuid,
                            status = item.clientMatchUuid,
                            matchId = item.clientMatchUuid.hashCode(),
                        )
                    }
                )
            )
        }
        MatchReconciler(store, api, nowMs = { now }).reconcilePending()

        assertEquals(MatchSyncState.CONFIRMED, store.stateOf("confirmed"))
        assertEquals(MatchSyncState.CONFIRMED, store.stateOf("applied"))
        assertEquals(MatchSyncState.CONFIRMED, store.stateOf("created"))
        assertEquals(MatchSyncState.CONFLICT, store.stateOf("conflict"))
        assertEquals(MatchSyncState.REJECTED, store.stateOf("rejected"))
        assertEquals(MatchSyncState.PENDING, store.stateOf("unknown"))
        assertEquals("confirmed".hashCode(), store.serverIdOf("confirmed"))
        assertEquals("conflict".hashCode(), store.serverIdOf("conflict"))
        assertEquals(null, store.serverIdOf("unknown"))
    }

    @Test
    fun sendsFiftyMatchesPerRequest() = runBlocking {
        val rows = (1..51).map { row("uuid-$it", it.toLong()) }
        val store = FakeStore(rows)
        val api = FakeApi { request ->
            Response.success(
                ReconcileMatchesResponseDto(
                    request.matches.map {
                        ReconcileResultDto(it.clientMatchUuid, status = "confirmed", matchId = 9)
                    }
                )
            )
        }
        val run = MatchReconciler(store, api, nowMs = { now }).reconcilePending()

        assertEquals(listOf(50, 1), api.batches.map { it.size })
        assertEquals(51, run.sent)
        assertEquals(51, run.updated)
        assertTrue(store.rows.all { it.syncState == MatchSyncState.CONFIRMED })
    }

    @Test
    fun aSecondSendIsNotMadeOnceTheServerConfirmed() = runBlocking {
        val store = FakeStore(listOf(row("uuid-1", 1)))
        val api = FakeApi { request ->
            Response.success(
                ReconcileMatchesResponseDto(
                    request.matches.map {
                        ReconcileResultDto(it.clientMatchUuid, status = "confirmed", matchId = 41)
                    }
                )
            )
        }
        val reconciler = MatchReconciler(store, api, nowMs = { now })
        reconciler.reconcilePending()
        reconciler.reconcilePending()

        assertEquals(1, api.batches.size)
        assertEquals(41, store.serverIdOf("uuid-1"))
    }

    @Test
    fun networkAndServerFailuresLeaveTheRowPending() = runBlocking {
        val store = FakeStore(listOf(row("uuid-1", 1)))
        val failing = FakeApi { throw IOException("offline") }
        MatchReconciler(store, failing, nowMs = { now }).reconcilePending()
        assertEquals(MatchSyncState.PENDING, store.stateOf("uuid-1"))

        val unauthorized = FakeApi { httpError(401) }
        MatchReconciler(store, unauthorized, nowMs = { now }).reconcilePending()
        assertEquals(MatchSyncState.PENDING, store.stateOf("uuid-1"))

        val serverError = FakeApi { httpError(503) }
        MatchReconciler(store, serverError, nowMs = { now }).reconcilePending()
        assertEquals(MatchSyncState.PENDING, store.stateOf("uuid-1"))
    }

    @Test
    fun oldRowsAndRowsWithoutAClientIdAreNeverSent() = runBlocking {
        val recent = row("recent", 1, end = now - 60_000L)
        val confirmed = row(null, 2, sync = MatchSyncState.CONFIRMED, end = now)
        val noUuid = row(null, 3, sync = MatchSyncState.PENDING, end = now)
        val tooOld = row("old", 4, end = now - FINAL_SYNC_WINDOW_MS - 1)
        val store = FakeStore(listOf(recent, confirmed, noUuid, tooOld))
        val api = FakeApi { request ->
            Response.success(
                ReconcileMatchesResponseDto(
                    request.matches.map {
                        ReconcileResultDto(it.clientMatchUuid, status = "confirmed", matchId = 1)
                    }
                )
            )
        }
        MatchReconciler(store, api, nowMs = { now }).reconcilePending()

        assertEquals(listOf("recent"), api.batches.single().map { it.clientMatchUuid })
        assertEquals(MatchSyncState.CONFIRMED, store.stateOf("recent"))
        assertEquals(MatchSyncState.CONFIRMED, store.byId(2).syncState)
        assertEquals(MatchSyncState.PENDING, store.byId(3).syncState)
        assertEquals(MatchSyncState.PENDING, store.stateOf("old"))
    }

    @Test
    fun reconcileBodyUsesTheContractFieldNames() = runBlocking {
        val store = FakeStore(listOf(row("uuid-1", 1)))
        val api = FakeApi { Response.success(ReconcileMatchesResponseDto()) }
        MatchReconciler(store, api, nowMs = { now }).reconcilePending()

        val body = apiJson.encodeToString(
            ReconcileMatchesRequestDto.serializer(),
            ReconcileMatchesRequestDto(api.batches.single()),
        )
        assertTrue(body.contains("\"started_at\""))
        assertTrue(body.contains("\"ended_at\""))
        assertTrue(body.contains("\"duration_seconds\":2228"))
        assertTrue(body.contains("\"client_match_uuid\""))
        assertTrue(body.contains("\"court_id\":\"t33-4\""))
        assertEquals(false, body.contains("endedAt"))
    }

    @Test
    fun walkoverBeforePlayDoesNotSendEpochStart() {
        val walkover = row("walkover", 9, end = now).copy(
            matchStartTime = 0L,
            matchDuration = 0L,
            finishReason = MatchFinishReason.WALKOVER.name,
            player1Sets = 0,
            player2Sets = 0,
            setsHistory = emptyList(),
            winnerName = "Ada Example",
        )
        val reconcileJson = apiJson.encodeToString(
            ReconcileMatchItemDto.serializer(),
            walkover.toReconcileItem(),
        )
        assertOmitsUnstartedClock(reconcileJson)

        val state = MatchState(
            player1 = walkover.player1,
            player2 = walkover.player2,
            courtId = "t33-4",
            courtName = "Court 4",
            clientMatchUuid = "walkover",
        ).apply {
            isMatchFinished = true
            finishReason = MatchFinishReason.WALKOVER
            finishWinnerName = "Ada Example"
            matchEndTime = now
            matchStartTime = 0L
            matchDuration = 0L
        }
        val matchJson = apiJson.encodeToString(MatchDto.serializer(), MatchApiPayloadFactory.toMatch(state))
        val finishJson = apiJson.encodeToString(
            FinishMatchRequestDto.serializer(),
            MatchApiPayloadFactory.toFinishRequest(state).toDto(),
        )
        assertOmitsUnstartedClock(matchJson)
        assertOmitsUnstartedClock(finishJson)
        assertNull(MatchApiPayloadFactory.toMatch(state).matchStartTimeMs)
    }

    private fun assertOmitsUnstartedClock(body: String) {
        assertFalse(body, body.contains("\"started_at\""))
        assertFalse(body, body.contains("1970"))
    }

    private fun row(
        uuid: String?,
        id: Long,
        sync: MatchSyncState = MatchSyncState.PENDING,
        end: Long? = now,
    ): MatchEntity {
        val ada = Player(id = 1, name = "Ada Example", firstName = "Ada", lastName = "Example")
        val nils = Player(id = 2, name = "Nils Example", firstName = "Nils", lastName = "Example")
        return MatchEntity(
            id = id,
            courtId = 4,
            courtName = "Court 4",
            matchStartTime = (end ?: now) - 2_228_000L,
            matchEndTime = end,
            matchDuration = 2_228_000L,
            player1 = ada,
            player2 = nils,
            player1Sets = 2,
            player2Sets = 0,
            setsHistory = listOf(SetScore(setNumber = 1, player1Games = 4, player2Games = 1)),
            player1Aces = 1,
            player1DoubleFaults = 0,
            player1Winners = 0,
            player1ForcedErrors = 0,
            player1UnforcedErrors = 0,
            player1FirstServesIn = 0,
            player1FirstServesTotal = 0,
            player1SecondServesIn = 0,
            player1SecondServesTotal = 0,
            player2Aces = 0,
            player2DoubleFaults = 0,
            player2Winners = 0,
            player2ForcedErrors = 0,
            player2UnforcedErrors = 0,
            player2FirstServesIn = 0,
            player2FirstServesTotal = 0,
            player2SecondServesIn = 0,
            player2SecondServesTotal = 0,
            winnerId = ada.id,
            clientMatchUuid = uuid,
            syncState = sync,
            finishReason = "NORMAL",
            winnerName = "Ada Example",
            courtCode = "t33-4",
            player1FullName = "Ada Example",
            player2FullName = "Nils Example",
        )
    }

    private fun httpError(code: Int): Response<ReconcileMatchesResponseDto> =
        Response.error(code, "{}".toResponseBody("application/json".toMediaType()))
}

private class FakeStore(rows: List<MatchEntity>) : FinalMatchSyncStore {
    val rows = rows.toMutableList()

    override suspend fun pendingMatches(): List<MatchEntity> = rows.toList()

    override suspend fun markReconciled(clientMatchUuid: String, syncState: MatchSyncState, serverMatchId: Int?) {
        val index = rows.indexOfFirst { it.clientMatchUuid == clientMatchUuid }
        if (index < 0) return
        rows[index] = rows[index].copy(
            syncState = syncState,
            serverMatchId = serverMatchId ?: rows[index].serverMatchId,
        )
    }

    fun stateOf(uuid: String): MatchSyncState = rows.first { it.clientMatchUuid == uuid }.syncState

    fun serverIdOf(uuid: String): Int? = rows.first { it.clientMatchUuid == uuid }.serverMatchId

    fun byId(id: Long): MatchEntity = rows.first { it.id == id }
}

private class FakeApi(
    private val respond: (ReconcileMatchesRequestDto) -> Response<ReconcileMatchesResponseDto>,
) : MatchReconcileApi {
    val batches = mutableListOf<List<ReconcileMatchItemDto>>()

    override suspend fun reconcile(request: ReconcileMatchesRequestDto): Response<ReconcileMatchesResponseDto> {
        batches += request.matches
        return respond(request)
    }
}
