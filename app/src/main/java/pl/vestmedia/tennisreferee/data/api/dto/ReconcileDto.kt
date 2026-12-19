package pl.vestmedia.tennisreferee.data.api.dto

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class ReconcileMatchesRequestDto(
    val matches: List<ReconcileMatchItemDto>
)

@Serializable
data class ReconcileMatchItemDto(
    @SerialName("client_match_uuid")
    val clientMatchUuid: String,

    @SerialName("court_id")
    val courtId: String,

    @SerialName("schedule_id")
    val scheduleId: Int? = null,

    @SerialName("player1_name")
    val player1Name: String,

    @SerialName("player2_name")
    val player2Name: String,

    @SerialName("player1_full_name")
    val player1FullName: String? = null,

    @SerialName("player2_full_name")
    val player2FullName: String? = null,

    @SerialName("match_config")
    val matchConfig: MatchConfigDto? = null,

    @SerialName("started_at")
    val startedAt: String? = null,

    @SerialName("ended_at")
    val endedAt: String? = null,

    @SerialName("duration_seconds")
    val durationSeconds: Int? = null,

    @SerialName("finish_reason")
    val finishReason: MatchFinishReasonDto? = null,

    @SerialName("winner_name")
    val winnerName: String? = null,

    @SerialName("injured_player_name")
    val injuredPlayerName: String? = null,

    @SerialName("result_note")
    val resultNote: String? = null,

    val score: ReconcileScoreDto,

    /** Same fields as POST /match-statistics, without match_id. */
    val statistics: ReconcileStatisticsDto? = null
)

@Serializable
data class ReconcileScoreDto(
    @SerialName("player1_sets")
    val player1Sets: Int,

    @SerialName("player2_sets")
    val player2Sets: Int,

    @SerialName("sets_history")
    val setsHistory: List<SetScoreDto> = emptyList()
)

@Serializable
data class ReconcileStatisticsDto(
    @SerialName("player1_name")
    val player1Name: String,

    @SerialName("player2_name")
    val player2Name: String,

    @SerialName("player1_stats")
    val player1Stats: PlayerStatsDto,

    @SerialName("player2_stats")
    val player2Stats: PlayerStatsDto,

    @SerialName("match_duration_ms")
    val matchDurationMs: Long,

    @SerialName("winner")
    val winner: String? = null,

    @SerialName("stats_mode")
    val statsMode: String? = null
)

@Serializable
data class ReconcileMatchesResponseDto(
    val results: List<ReconcileResultDto> = emptyList()
)

@Serializable
data class ReconcileResultDto(
    @SerialName("client_match_uuid")
    val clientMatchUuid: String,

    val status: String,

    @SerialName("match_id")
    val matchId: Int? = null,

    val reason: String? = null
)
