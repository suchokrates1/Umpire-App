package pl.vestmedia.tennisreferee.ui.match

import android.content.Context
import android.graphics.Rect
import android.view.View
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import pl.vestmedia.tennisreferee.R
import pl.vestmedia.tennisreferee.data.model.Player
import pl.vestmedia.tennisreferee.domain.match.MatchFinishOutcomeApplier
import pl.vestmedia.tennisreferee.domain.match.model.FinishMatchRequest
import pl.vestmedia.tennisreferee.domain.match.model.MatchFinishReason
import pl.vestmedia.tennisreferee.domain.match.model.MatchState
import pl.vestmedia.tennisreferee.startup.StartupTestApp

@RunWith(RobolectricTestRunner::class)
@Config(application = StartupTestApp::class, sdk = [34], qualifiers = "en")
class MatchFinishedScreenRobolectricTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    private val playerOne = Player(id = 1, name = "Kowalski", firstName = "Jan", lastName = "Kowalski", flag = "PL", gender = "M")
    private val playerTwo = Player(id = 2, name = "Nowak", firstName = "Adam", lastName = "Nowak", flag = "DE", gender = "M")
    private val playerThree = Player(id = 3, name = "Lis", firstName = "Ewa", lastName = "Lis", flag = "PL", gender = "F")
    private val playerFour = Player(id = 4, name = "Wojcik", firstName = "Anna", lastName = "Wojcik", flag = "PL", gender = "F")

    @Before
    fun enableTalkBack() {
        val manager = context.getSystemService(AccessibilityManager::class.java)
        shadowOf(manager).setEnabled(true)
    }

    @After
    fun clearStoredMatch() {
        context.getSharedPreferences("active_match_store", Context.MODE_PRIVATE).edit().clear().commit()
        ActiveMatchStore(context, Dispatchers.Unconfined).resetInMemoryForTests()
    }

    @Test
    fun eachReasonRendersItsLine() {
        assertReason(
            finished(MatchFinishReason.NORMAL) { player1Sets = 2 },
            "Match finished. Kowalski wins."
        )
        assertReason(
            finished(MatchFinishReason.NORMAL),
            "Match finished."
        )
        assertReason(
            finished(MatchFinishReason.RETIREMENT) {
                player1Games = 2
                player2Games = 1
                finishWinnerName = playerOne.getFullName()
                injuredPlayerName = playerTwo.getFullName()
            },
            "Retirement: Adam Nowak. Jan Kowalski wins."
        )
        assertReason(
            finished(MatchFinishReason.WALKOVER) {
                finishWinnerName = playerTwo.getFullName()
            },
            "Walkover. Adam Nowak wins."
        )
        assertReason(
            finished(MatchFinishReason.TEST) {
                finishWinnerName = playerOne.getFullName()
                player1Sets = 1
            },
            "Test match ended. The result will not be saved."
        )
    }

    @Test
    @Config(qualifiers = "pl")
    fun polishCopyMatchesTheUmpireWording() {
        assertReason(
            finished(MatchFinishReason.NORMAL) { player1Sets = 2 },
            "Mecz zakończony. Wygrywa Kowalski."
        )
        assertReason(
            finished(MatchFinishReason.RETIREMENT) {
                finishWinnerName = playerOne.getFullName()
                injuredPlayerName = playerTwo.getFullName()
            },
            "Krecz: Adam Nowak. Wygrywa Jan Kowalski."
        )
        assertReason(
            finished(MatchFinishReason.WALKOVER) {
                finishWinnerName = playerTwo.getFullName()
            },
            "Walkower. Wygrywa Adam Nowak."
        )
        assertReason(
            finished(MatchFinishReason.TEST) { finishWinnerName = playerOne.getFullName() },
            "Koniec meczu testowego. Wynik nie zostanie zapisany."
        )
    }

    @Test
    fun testFinishShowsNoWinnerAndNoSavedClaim() {
        launch(finished(MatchFinishReason.TEST) {
            finishWinnerName = playerOne.getFullName()
            player1Sets = 2
            resultNote = "practice only"
        }) { activity ->
            val reason = activity.findViewById<TextView>(R.id.textMatchFinishedReason)
            assertEquals(
                "Test match ended. The result will not be saved.",
                reason.text.toString()
            )
            assertFalse(reason.text.toString().contains("Kowalski"))
            assertFalse(reason.text.toString().contains("wins"))
            val winner = activity.findViewById<TextView>(R.id.textWinner)
            assertEquals(View.GONE, winner.visibility)
            assertEquals("", winner.text.toString())
            assertEquals("practice only", activity.findViewById<TextView>(R.id.textMatchFinishedNote).text.toString())
            assertSavedOnlyAsWillNotBeSaved(activity)
        }
    }

    @Test
    fun retirementKeepsTheScoreAndANoteOnItsOwnLine() {
        launch(finished(MatchFinishReason.RETIREMENT) {
            player1Sets = 1
            player2Sets = 0
            player1Games = 2
            player2Games = 1
            finishWinnerName = playerOne.getFullName()
            injuredPlayerName = playerTwo.getFullName()
            resultNote = "left knee"
        }) { activity ->
            val reason = activity.findViewById<TextView>(R.id.textMatchFinishedReason).text.toString()
            assertEquals("Retirement: Adam Nowak. Jan Kowalski wins.", reason)
            assertFalse(reason.contains("left knee"))
            assertFalse(reason.contains("2"))
            val note = activity.findViewById<TextView>(R.id.textMatchFinishedNote)
            assertEquals(View.VISIBLE, note.visibility)
            assertEquals("left knee", note.text.toString())
            assertEquals("2", activity.findViewById<TextView>(R.id.textPlayer1Set1).text.toString())
            assertEquals("1", activity.findViewById<TextView>(R.id.textPlayer2Set1).text.toString())
            assertEquals(View.VISIBLE, activity.findViewById<TextView>(R.id.textWinner).visibility)
        }
    }

    @Test
    fun walkoverLineHasNoScore() {
        val state = singles().apply {
            player1Games = 3
            player2Games = 2
        }
        MatchFinishOutcomeApplier.apply(
            state,
            FinishMatchRequest(
                finishReason = MatchFinishReason.WALKOVER,
                winnerName = state.getTeam2FullName()
            ),
            nowMs = 5_000L
        )
        launch(state) { activity ->
            val reason = activity.findViewById<TextView>(R.id.textMatchFinishedReason).text.toString()
            assertEquals("Walkover. Adam Nowak wins.", reason)
            assertFalse(reason.contains("3"))
            assertFalse(reason.contains("2"))
            assertEquals(View.GONE, activity.findViewById<View>(R.id.textMatchFinishedNote).visibility)
        }
    }

    @Test
    fun doublesUsesThePairLabel() {
        val state = doubles().apply {
            isMatchFinished = true
            finishReason = MatchFinishReason.RETIREMENT
            finishWinnerName = getTeam2FullName()
            injuredPlayerName = getTeam1FullName()
            resultNote = "pair note"
        }
        launch(state, doubles = true) { activity ->
            assertEquals(
                "Retirement: Kowalski / Lis. Nowak / Wojcik wins.",
                activity.findViewById<TextView>(R.id.textMatchFinishedReason).text.toString()
            )
            assertEquals(
                "Winner: Nowak / Wojcik",
                activity.findViewById<TextView>(R.id.textWinner).text.toString()
            )
        }
    }

    @Test
    @Config(qualifiers = "en-w360dp-h640dp")
    fun nextMatchButtonsStayOnAPhoneScreen() {
        launch(finished(MatchFinishReason.WALKOVER) {
            finishWinnerName = playerTwo.getFullName()
            resultNote = "a note long enough to add another line under the title"
        }) { activity ->
            val sameSetup = activity.findViewById<View>(R.id.buttonNextMatchSameSetup)
            val newSetup = activity.findViewById<View>(R.id.buttonNextMatchNewSetup)
            assertNotInScrollView(sameSetup)
            assertNotInScrollView(newSetup)
            assertFullyOnScreen(sameSetup)
            assertFullyOnScreen(newSetup)
            val title = activity.findViewById<View>(R.id.textMatchFinishedTitle)
            assertTrue(title.isFocused || title.isAccessibilityFocused)
        }
    }

    @Test
    fun finishedViewHidesFinishMatchAndANewMatchShowsIt() {
        launch(finished(MatchFinishReason.NORMAL) { player1Sets = 2 }) { activity ->
            assertEquals(View.GONE, activity.findViewById<View>(R.id.buttonBack).visibility)
        }
        val fresh = singles()
        launch(fresh) { activity ->
            val button = activity.findViewById<TextView>(R.id.buttonBack)
            assertEquals(View.VISIBLE, button.visibility)
            assertEquals(context.getString(R.string.finish_match), button.text.toString())
            assertEquals(MatchView.SERVER_SELECTION, ViewModelProvider(activity)[MatchViewModel::class.java].currentView.value)
        }
    }

    @Test
    fun finishingFromTheScoreboardHidesFinishMatch() {
        launch(singles().apply { matchStartTime = 1_000L }) { activity ->
            assertEquals(View.VISIBLE, activity.findViewById<View>(R.id.buttonBack).visibility)
            val viewModel = ViewModelProvider(activity)[MatchViewModel::class.java]
            viewModel.finishMatchWithOutcome(
                FinishMatchRequest(
                    finishReason = MatchFinishReason.RETIREMENT,
                    winnerName = playerOne.getFullName(),
                    injuredPlayerName = playerTwo.getFullName(),
                    resultNote = "cramp"
                )
            )
            assertEquals(View.GONE, activity.findViewById<View>(R.id.buttonBack).visibility)
            assertEquals(
                "Retirement: Adam Nowak. Jan Kowalski wins.",
                activity.findViewById<TextView>(R.id.textMatchFinishedReason).text.toString()
            )
            assertEquals("cramp", activity.findViewById<TextView>(R.id.textMatchFinishedNote).text.toString())
        }
    }

    @Test
    fun rotationKeepsTheLineAndTheHiddenButton() {
        val state = finished(MatchFinishReason.RETIREMENT) {
            player1Games = 4
            player2Games = 2
            finishWinnerName = playerOne.getFullName()
            injuredPlayerName = playerTwo.getFullName()
            resultNote = "ankle"
        }
        ActivityScenario.launch<MatchActivity>(MatchActivity.createStateIntent(context, state)).use { scenario ->
            scenario.onActivity { activity ->
                assertEquals(
                    "Retirement: Adam Nowak. Jan Kowalski wins.",
                    activity.findViewById<TextView>(R.id.textMatchFinishedReason).text.toString()
                )
                assertEquals(View.GONE, activity.findViewById<View>(R.id.buttonBack).visibility)
            }
            scenario.recreate()
            ShadowLooper.idleMainLooper()
            scenario.onActivity { activity ->
                assertEquals(
                    "Retirement: Adam Nowak. Jan Kowalski wins.",
                    activity.findViewById<TextView>(R.id.textMatchFinishedReason).text.toString()
                )
                assertEquals("ankle", activity.findViewById<TextView>(R.id.textMatchFinishedNote).text.toString())
                assertEquals("4", activity.findViewById<TextView>(R.id.textPlayer1Set1).text.toString())
                assertEquals(View.GONE, activity.findViewById<View>(R.id.buttonBack).visibility)
                assertTalksAboutTheLine(activity, "Retirement: Adam Nowak. Jan Kowalski wins.")
            }
        }
    }

    @Test
    fun processDeathRestoresTheReasonFromTheStoredMatch() {
        val state = finished(MatchFinishReason.WALKOVER) {
            finishWinnerName = playerTwo.getFullName()
            resultNote = "did not arrive"
        }.copy(clientMatchUuid = "process-death-walkover")
        val store = ActiveMatchStore(context, Dispatchers.Unconfined)
        store.save(state)
        store.resetInMemoryForTests()
        assertEquals(MatchFinishReason.WALKOVER, store.get(state.clientMatchUuid)?.finishReason)
        assertEquals("did not arrive", store.get(state.clientMatchUuid)?.resultNote)

        val intent = MatchActivity.createIntent(context, state.clientMatchUuid, false)
        val controller = Robolectric.buildActivity(MatchActivity::class.java, intent).setup()
        val activity = controller.get()
        assertEquals(
            "Walkover. Adam Nowak wins.",
            activity.findViewById<TextView>(R.id.textMatchFinishedReason).text.toString()
        )
        assertEquals("did not arrive", activity.findViewById<TextView>(R.id.textMatchFinishedNote).text.toString())
        assertEquals(View.GONE, activity.findViewById<View>(R.id.buttonBack).visibility)
        controller.pause().stop().destroy()
    }

    private fun assertReason(state: MatchState, expected: String) {
        launch(state) { activity ->
            val reason = activity.findViewById<TextView>(R.id.textMatchFinishedReason)
            assertEquals(expected, reason.text.toString())
            assertEquals(View.GONE, activity.findViewById<View>(R.id.buttonBack).visibility)
            val title = activity.findViewById<TextView>(R.id.textMatchFinishedTitle)
            assertEquals(View.VISIBLE, title.visibility)
            assertEquals(context.getString(R.string.match_finished_title), title.text.toString())
            assertTalksAboutTheLine(activity, expected)
        }
    }

    private fun assertTalksAboutTheLine(activity: MatchActivity, expected: String) {
        ShadowLooper.idleMainLooper()
        val title = activity.findViewById<View>(R.id.textMatchFinishedTitle)
        val reason = activity.findViewById<View>(R.id.textMatchFinishedReason)
        assertTrue(title.isFocused || title.isAccessibilityFocused)
        assertEquals(R.id.layoutScoreboard, title.accessibilityTraversalBefore)
        assertTrue(
            "scoreboard is ordered after the finished heading",
            activity.findViewById<View>(R.id.layoutScoreboard).accessibilityTraversalAfter == R.id.textMatchFinishedReason ||
                activity.findViewById<View>(R.id.layoutScoreboard).accessibilityTraversalAfter == R.id.textMatchFinishedNote
        )
        val manager = activity.getSystemService(AccessibilityManager::class.java)
        val spoken = shadowOf(manager).sentAccessibilityEvents
            .filter { it.eventType == AccessibilityEvent.TYPE_ANNOUNCEMENT }
            .map { it.text.joinToString() }
        assertTrue("TalkBack announcement missing from $spoken", spoken.any { it.contains(expected) })
        assertEquals(View.IMPORTANT_FOR_ACCESSIBILITY_YES, reason.importantForAccessibility)
    }

    private fun assertSavedOnlyAsWillNotBeSaved(activity: MatchActivity) {
        val root = activity.findViewById<View>(R.id.layoutMatchFinished)
        val texts = mutableListOf<String>()
        collectText(root, texts)
        val savedHits = texts.filter { it.contains("saved", ignoreCase = true) }
        assertEquals(listOf("Test match ended. The result will not be saved."), savedHits)
    }

    private fun collectText(view: View, into: MutableList<String>) {
        if (view is TextView && view.visibility == View.VISIBLE && view.text.isNotBlank()) {
            into += view.text.toString()
        }
        if (view is android.view.ViewGroup) {
            for (i in 0 until view.childCount) collectText(view.getChildAt(i), into)
        }
    }

    private fun assertNotInScrollView(view: View) {
        var parent = view.parent
        while (parent is View) {
            assertFalse("$view is inside a ScrollView", parent is ScrollView)
            parent = parent.parent
        }
    }

    private fun assertFullyOnScreen(view: View) {
        assertTrue(view.height > 0)
        val visible = Rect()
        assertTrue(view.getGlobalVisibleRect(visible))
        assertTrue(
            "visible height ${visible.height()} of ${view.height}",
            visible.height() >= (view.height * 0.9f).toInt()
        )
    }

    private fun launch(
        state: MatchState,
        doubles: Boolean = false,
        check: (MatchActivity) -> Unit
    ) {
        val intent = if (doubles) {
            MatchActivity.createStateIntent(context, state).putExtra(MatchActivity.EXTRA_IS_DOUBLES, true)
        } else {
            MatchActivity.createStateIntent(context, state)
        }
        ActivityScenario.launch<MatchActivity>(intent).use { scenario ->
            ShadowLooper.idleMainLooper()
            scenario.onActivity { check(it) }
        }
    }

    private fun finished(reason: MatchFinishReason, edit: MatchState.() -> Unit = {}): MatchState {
        return singles().apply {
            isMatchFinished = true
            finishReason = reason
            edit()
        }
    }

    private fun singles(): MatchState {
        return MatchState(
            player1 = playerOne,
            player2 = playerTwo,
            courtId = "1",
            courtName = "Court 1"
        )
    }

    private fun doubles(): MatchState {
        return MatchState(
            player1 = playerOne,
            player2 = playerTwo,
            player3 = playerThree,
            player4 = playerFour,
            courtId = "1",
            courtName = "Court 1",
            isDoubles = true
        )
    }
}
