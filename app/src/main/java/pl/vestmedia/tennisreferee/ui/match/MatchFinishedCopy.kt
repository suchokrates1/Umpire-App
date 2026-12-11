package pl.vestmedia.tennisreferee.ui.match

import android.content.Context
import pl.vestmedia.tennisreferee.R
import pl.vestmedia.tennisreferee.domain.match.model.MatchFinishReason
import pl.vestmedia.tennisreferee.domain.match.model.MatchState

/**
 * The sentence under the finished-screen title, taken from the finish request stored on
 * [MatchState] (reason, winner, injured player, result note).
 */
internal object MatchFinishedCopy {
    fun reasonLine(context: Context, state: MatchState): String {
        val winner = winnerName(state)
        val injured = injuredName(state)
        return when (state.finishReason) {
            MatchFinishReason.NORMAL -> if (winner.isNullOrBlank()) {
                context.getString(R.string.match_finished_normal_no_winner)
            } else {
                context.getString(R.string.match_finished_normal, winner)
            }
            MatchFinishReason.RETIREMENT -> context.getString(
                R.string.match_finished_retirement,
                injured.orEmpty(),
                winner.orEmpty()
            )
            MatchFinishReason.WALKOVER -> context.getString(
                R.string.match_finished_walkover,
                winner.orEmpty()
            )
            MatchFinishReason.TEST -> context.getString(R.string.match_finished_test)
        }
    }

    fun noteLine(state: MatchState): String? =
        state.resultNote?.trim()?.takeIf { it.isNotEmpty() }

    /** A test finish has no winner line. Other finishes show one only when a winner is known. */
    fun showsWinnerLine(state: MatchState): Boolean {
        if (state.finishReason == MatchFinishReason.TEST) return false
        return !winnerName(state).isNullOrBlank()
    }

    fun winnerName(state: MatchState): String? {
        sideLabel(state, state.finishWinnerName)?.let { return it }
        if (state.finishReason == MatchFinishReason.TEST) return null
        return when {
            state.player1Sets > state.player2Sets -> state.getTeam1DisplayName()
            state.player2Sets > state.player1Sets -> state.getTeam2DisplayName()
            else -> null
        }
    }

    fun injuredName(state: MatchState): String? = sideLabel(state, state.injuredPlayerName)

    /**
     * The name the umpire picked, as stored. Doubles shows the pair label already used on
     * the scoreboard ([MatchState.getTeam1DisplayName] / [MatchState.getTeam2DisplayName]),
     * not one player from the pair and not the longer "full / full" form.
     */
    private fun sideLabel(state: MatchState, recorded: String?): String? {
        val name = recorded?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        if (!state.isDoubles) return name
        return when (name) {
            state.getTeam1FullName(), state.getTeam1DisplayName() -> state.getTeam1DisplayName()
            state.getTeam2FullName(), state.getTeam2DisplayName() -> state.getTeam2DisplayName()
            else -> name
        }
    }
}
