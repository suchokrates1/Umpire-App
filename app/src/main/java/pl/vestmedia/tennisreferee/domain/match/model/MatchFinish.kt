package pl.vestmedia.tennisreferee.domain.match.model

import kotlinx.serialization.Serializable

@Serializable
enum class MatchFinishReason {
    NORMAL,

    TEST,

    RETIREMENT,

    WALKOVER
}

@Serializable
data class FinishMatchRequest(
    val finishReason: MatchFinishReason = MatchFinishReason.NORMAL,

    val winnerName: String? = null,

    val injuredPlayerName: String? = null,

    val resultNote: String? = null,

    /** ISO 8601 with offset, device clock, the moment the umpire ended the match. */
    val endedAt: String? = null,

    /** Match clock in whole seconds. */
    val durationSeconds: Int? = null
)
