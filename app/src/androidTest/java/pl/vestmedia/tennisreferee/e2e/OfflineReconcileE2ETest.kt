package pl.vestmedia.tennisreferee.e2e

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.filters.LargeTest
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import pl.vestmedia.tennisreferee.R
import pl.vestmedia.tennisreferee.TennisRefereeApp
import pl.vestmedia.tennisreferee.domain.match.model.MatchConfig
import pl.vestmedia.tennisreferee.domain.match.model.MatchState
import pl.vestmedia.tennisreferee.domain.match.model.StatsMode
import pl.vestmedia.tennisreferee.ui.match.MatchActivity
import java.time.Instant
import java.time.OffsetDateTime
import kotlin.math.abs

/**
 * A match finished with the radio off must reach the server as the final score,
 * with finished_at taken from the tablet's end time rather than the reconnect.
 * Skips when the server has no POST /api/umpire/matches/reconcile yet.
 */
@RunWith(AndroidJUnit4::class)
@LargeTest
class OfflineReconcileE2ETest {

    private val backend = E2EBackendClient()
    private lateinit var fixture: TournamentFixture

    @Before
    fun setUp() {
        setAirplane(false)
        overrideUmpireBackend(backend.baseUrl)
        val marker = "E2E-${System.currentTimeMillis()}-reconcile"
        backend.cleanup(marker)
        fixture = backend.createTournamentFixture(marker)
        runBlocking {
            ApplicationProvider.getApplicationContext<TennisRefereeApp>()
                .matchHistoryRepository
                .deleteAllMatches()
        }
    }

    @After
    fun tearDown() {
        try {
            setAirplane(false)
            if (::fixture.isInitialized) backend.cleanup(fixture.marker)
            runBlocking {
                ApplicationProvider.getApplicationContext<TennisRefereeApp>()
                    .matchHistoryRepository
                    .deleteAllMatches()
            }
        } finally {
            overrideUmpireBackend(null)
            backend.close()
        }
    }

    @Test
    fun matchFinishedOfflineKeepsItsScoreWinnerAndEndTime() {
        assumeFalse(
            "server has no POST /api/umpire/matches/reconcile yet",
            backend.reconcileEndpointMissing(),
        )
        val matchScenario = scenario(
            name = "offline_reconcile",
            playerIndexes = listOf(0, 1),
            config = MatchConfig.tiebreakOnly(points = 7).copy(statsMode = StatsMode.BASIC),
            startInSuperTiebreak = true,
            steps = listOf(Tiebreak(points = List(7) { true })),
            expectedSets = 1 to 0,
            expectedSetScores = listOf(7 to 0),
        )
        val matchState = matchScenario.toMatchState(fixture, courtIndex = 0)
        backend.seedAppCourtSession(matchState.courtId)
        val app = ApplicationProvider.getApplicationContext<TennisRefereeApp>()

        setAirplane(true)
        try {
            ActivityScenario.launch<MatchActivity>(intentFor(matchState)).use {
                UmpireRobot.waitForView(R.id.buttonPlayer1Serves)
                UmpireRobot.clickServerButton(matchScenario.firstServer)
                UmpireRobot(doubles = false, firstServer = matchScenario.firstServer)
                    .playTiebreak(List(7) { true })
                UmpireRobot.waitForView(R.id.textWinner, timeoutMs = 30_000)
            }
            waitUntil("local history saved", timeoutMs = 60_000) {
                runBlocking { app.matchHistoryRepository.getMatchCount() > 0 }
            }
        } finally {
            setAirplane(false)
        }

        val savedEnd = runBlocking {
            app.matchHistoryRepository.allMatches.first().single().matchEndTime
        }
        checkNotNull(savedEnd) { "the tablet did not record when the match ended" }
        app.flushOutboxInBackground()

        val match = backend.waitForMatch(
            marker = fixture.marker,
            timeoutMs = 120_000,
            description = "reconciled final score for ${matchState.getTeam1FullName()}",
        ) { row ->
            val score = row.optJSONObject("score") ?: return@waitForMatch false
            row.optString("status") == "finished" &&
                score.optInt("player1_sets") == 1 &&
                score.optInt("player2_sets") == 0
        }
        val winner = match.optString("winner_name").ifBlank { match.optString("winner") }
        assertEquals("winner on $match", matchState.getTeam1FullName(), winner)
        val finishedAt = parseServerTime(match.optString("finished_at").ifBlank { match.optString("finishedAt") })
        assertTrue(
            "finished_at ${match.optString("finished_at")} is not within a minute of tablet end $savedEnd ($match)",
            abs(finishedAt - savedEnd) <= 60_000L,
        )
    }

    private fun intentFor(matchState: MatchState): Intent =
        MatchActivity.createStateIntent(ApplicationProvider.getApplicationContext(), matchState)

    private fun parseServerTime(value: String): Long {
        check(value.isNotBlank()) { "server match has no finished_at" }
        return try {
            OffsetDateTime.parse(value).toInstant().toEpochMilli()
        } catch (_: Exception) {
            Instant.parse(value).toEpochMilli()
        }
    }

    private fun setAirplane(enabled: Boolean) {
        val command = if (enabled) {
            "cmd connectivity airplane-mode enable"
        } else {
            "cmd connectivity airplane-mode disable"
        }
        val descriptor = InstrumentationRegistry.getInstrumentation().uiAutomation.executeShellCommand(command)
        ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
            stream.readBytes()
        }
    }

    companion object {
        @JvmStatic
        @AfterClass
        fun finishInstrumentation() {
            InstrumentationRegistry.getInstrumentation().finish(Activity.RESULT_OK, Bundle())
        }
    }
}
